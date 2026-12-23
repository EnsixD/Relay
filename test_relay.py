"""Loopback only. No account, external server or active user settings required."""
import base64
import hashlib
import json
import os
from pathlib import Path
import signal
import socketserver
import subprocess as sp
import tempfile
import threading
import time
import unittest
from unittest.mock import patch

import proxy_lease as pl
import relay as r


class Endpoint(socketserver.StreamRequestHandler):
    def handle(self):
        if self.server.socks:
            ver, n = self.rfile.read(2)
            assert ver == 5 and 2 in self.rfile.read(n)
            self.wfile.write(b'\x05\x02')
            assert self.rfile.read(5) == b'\x01\x01u\x01p'
            self.wfile.write(b'\x01\x00')
            assert self.rfile.read(4) == b'\x05\x01\x00\x03'
            assert self.rfile.read(self.rfile.read(1)[0]) == b'relay.invalid'
            self.rfile.read(2)
            self.wfile.write(b'\x05\x00\x00\x01\x7f\x00\x00\x01\x00\x50')
        else:
            assert self.rfile.readline().startswith(b'CONNECT relay.invalid:80 ')
            assert b'proxy-authorization: basic dtpw' in self.headers().lower()
            self.wfile.write(b'HTTP/1.1 200 OK\r\n\r\n')
        assert self.rfile.readline().startswith(b'GET / ')
        self.headers()
        self.wfile.write(b'HTTP/1.1 200 OK\r\nContent-Length: 9\r\nConnection: close\r\n\r\n192.0.2.1')

    def headers(self):
        data = b''
        while line := self.rfile.readline():
            if line == b'\r\n':
                break
            data += line
        return data


class Test(unittest.TestCase):
    def setUp(self):
        tmp = tempfile.TemporaryDirectory()
        self.addCleanup(tmp.cleanup)
        home = Path(tmp.name)
        root = home / '.config/relay-ai'
        root.mkdir(parents=True)
        self.enterContext(patch.multiple(
            r,
            HOME=home,
            ROOT=root,
            CONFIG=home / '.config',
            DATA=home / '.local/share',
            SETTINGS=root / 'proxy.json',
            PID=root / 'process.json',
            STATUS=root / 'status.json',
            PROBE='http://relay.invalid/',
        ))
        self.enterContext(patch.dict(
            os.environ,
            HOME=str(home),
            XDG_CONFIG_HOME=str(home / '.config'),
            XDG_DATA_HOME=str(home / '.local/share'),
        ))
        self.enterContext(patch.object(r, 'apply_system_proxy', lambda port: None))
        self.addCleanup(r.stop)

    def test_parse(self):
        for v in ['host:3128:u:p', 'u:p@host:3128', 'http://u:p@host:3128/']:
            self.assertEqual(r.parse(v), r.parse('http://host:3128:u:p'))
        self.assertEqual(r.parse('socks5h://u:p%40ss@[::1]:9050')['password'], 'p@ss')
        for v in ['ftp://bad:80', 'host', 'host:65536', 'host:0', 'bad host:1', 'host:2/path', '\n']:
            with self.assertRaises(r.Problem):
                r.parse(v)

    def test_vps_link(self):
        import ssl
        der = min(ssl.create_default_context().get_ca_certs(binary_form=True), key=len)
        proxy = r.parse('https://user:p%40ss@proxy.example.org:18443')
        proxy['cert'] = ssl.DER_cert_to_PEM_cert(der)
        link = r.vps_link(proxy)
        expected = base64.urlsafe_b64encode(hashlib.sha256(der).digest()).decode().rstrip('=')
        with patch.object(ssl, 'get_server_certificate', side_effect=AssertionError('online certificate fetch')):
            self.assertEqual(r.parse(link), {k: v for k, v in proxy.items() if k != 'cert'} | dict(pin=expected))
            with self.assertRaises(r.Problem):
                r.parse(link.split('#')[0] + '#pin=' + 'A' * 42 + 'B')
        self.assertLess(len(link), 150)
        for bad in [link.replace('https://', 'http://'), link.split('#')[0] + '#relay-cert=abcd']:
            with self.assertRaises(r.Problem):
                r.parse(bad)

    def test_offline_short_link(self):
        encode = lambda b: base64.urlsafe_b64encode(b).decode().rstrip('=')
        example = dict(
            scheme='https',
            username='relay',
            server='192.0.2.7',
            server_port=443,
            password=encode(os.urandom(32)),
            pin=encode(os.urandom(32)),
        )
        link = r.vps_link(example, compact=True)
        self.assertEqual(len(link), 105)
        self.assertEqual(r.parse(link), example)
        with self.assertRaises(r.Problem):
            r.parse(link[:-1] + '!')

    def test_warm_latency(self):
        cold = {'ip': '192.0.2.1', 'ms': 1300}
        warm = {'ip': '192.0.2.1', 'ms': 150}
        with patch.object(r, 'probe_url', side_effect=[cold, warm]) as query:
            self.assertEqual(r.probe(3128), warm)
            self.assertEqual(query.call_count, 2)
        with patch.object(r, 'probe_url', side_effect=[cold, None]):
            self.assertEqual(r.probe(3128), cold)

    def test_failed_probe_preserves_connection(self):
        with patch.object(r, 'ensure', return_value=3128), \
             patch.object(r, 'probe', side_effect=r.Problem('offline')), \
             patch.object(r, 'stop') as stop:
            with self.assertRaises(r.Problem):
                r.handle(dict(action='check'))
            stop.assert_not_called()

    def test_proxy_and_supervisor_recovery(self):
        r.write(r.ROOT / 'routes.json', json.dumps(dict(force='relay.invalid')))
        server = self.enterContext(socketserver.ThreadingTCPServer((r.LOCAL, 0), Endpoint))
        threading.Thread(target=server.serve_forever, daemon=True).start()
        self.addCleanup(server.shutdown)
        for scheme in ['http', 'socks5']:
            server.socks = scheme == 'socks5'
            proxy = r.parse(f'{scheme}://u:p@127.0.0.1:{server.server_address[1]}')
            self.assertEqual(r.save(proxy, r.read(r.SETTINGS))['ip'], '192.0.2.1')
            self.assertEqual(r.SETTINGS.stat().st_mode & 0o777, 0o600)
            rec = r.live()
            self.assertIsNotNone(rec)
            self.assertIn('supervisor', rec)
            self.assertEqual(r.probe(rec['port'])['ip'], '192.0.2.1')
            self.assertNotIn('password', json.dumps(r.state()))
            old = r.read(r.SETTINGS)
            with self.assertRaises(r.Problem):
                r.save(r.parse('127.0.0.1:1'), old)
            self.assertEqual(old, r.read(r.SETTINGS))
            self.assertEqual(r.ensure(old), r.live()['port'])

        # Simulate core crash: supervisor must transparently restart relay-net on the same port.
        rec_before = r.live()
        old_core_pid = rec_before['children'][0]['pid']
        os.kill(old_core_pid, signal.SIGKILL)
        deadline = time.monotonic() + 5.0
        restarted = False
        while time.monotonic() < deadline:
            cur = r.live()
            if cur and cur['children'][0]['pid'] != old_core_pid:
                restarted = True
                break
            time.sleep(0.1)
        self.assertTrue(restarted, 'Supervisor did not restart crashed relay-net')
        self.assertEqual(r.probe(r.live()['port'])['ip'], '192.0.2.1')

        r.handle({'action': 'forget'})
        self.assertFalse(r.live() or r.SETTINGS.exists())

    def test_disconnect(self):
        server = self.enterContext(socketserver.ThreadingTCPServer((r.LOCAL, 0), Endpoint))
        server.socks = False
        threading.Thread(target=server.serve_forever, daemon=True).start()
        self.addCleanup(server.shutdown)
        r.write(r.ROOT / 'routes.json', json.dumps(dict(force='relay.invalid')))
        proxy = r.parse(f'http://u:p@127.0.0.1:{server.server_address[1]}')
        r.save(proxy, None)
        for action in ['stop', 'disconnect']:
            before = r.read(r.SETTINGS)
            st = r.handle(dict(action=action))
            self.assertTrue(st['paused'])
            self.assertFalse(st['running'])
            self.assertEqual(r.read(r.SETTINGS)['proxy'], before['proxy'])
            with self.assertRaises(r.Problem):
                r.handle(dict(action='check'))
            sp.run(['/usr/bin/python3', r.HERE / 'relay.py', 'boot'], check=True)
            self.assertFalse(r.live())
            after = r.handle(dict(action='connect'))
            self.assertFalse(after['paused'])
            self.assertTrue(after['running'])
            self.assertEqual(after['port'], before['port'])
            self.assertEqual(after['ip'], '192.0.2.1')

    def test_normalize_web_url(self):
        self.assertEqual(r.normalize_web_url('example.org'), 'https://example.org')
        self.assertEqual(r.normalize_web_url('example.org:8443/app'), 'https://example.org:8443/app')
        self.assertEqual(r.normalize_web_url('https://chatgpt.com/c/1'), 'https://chatgpt.com/c/1')
        self.assertEqual(r.normalize_web_url('http://example.com'), 'http://example.com')
        for bad in ['', '   ', 'file:///etc/passwd', 'javascript:alert(1)', 'data:text/html,hi', 'https://bad host/']:
            with self.assertRaises(r.Problem):
                r.normalize_web_url(bad)

    def test_autodetect_apps_and_cli(self):
        local_bin = r.HOME / '.local/bin'
        npm_bin = r.HOME / '.npm-global/bin'
        local_bin.mkdir(parents=True)
        npm_bin.mkdir(parents=True)
        for p in (local_bin / 'agy', npm_bin / 'gemini', local_bin / 'codex'):
            p.write_text('#!/bin/sh\n')
            p.chmod(0o755)
        flatpak_tg = r.DATA / 'flatpak/app/org.telegram.desktop'
        flatpak_tg.mkdir(parents=True)

        with patch.dict(os.environ, PATH=''), \
             patch.object(r.shutil, 'which', side_effect=lambda name, path=None: (
                 '/usr/bin/flatpak' if name == 'flatpak'
                 else str(local_bin / name) if (local_bin / name).is_file()
                 else str(npm_bin / name) if (npm_bin / name).is_file()
                 else None
             )):
            self.assertEqual(r.binary('agy'), str(local_bin / 'agy'))
            self.assertEqual(r.binary('gemini-cli'), str(npm_bin / 'gemini'))
            self.assertEqual(r.binary('codex'), str(local_bin / 'codex'))
            self.assertEqual(r.binary('telegram'), 'flatpak:org.telegram.desktop')
            cmd, env = r.command('telegram', 34321, [])
            self.assertEqual(cmd[:3], ['flatpak', 'run', 'org.telegram.desktop'])
            self.assertEqual(env['HTTPS_PROXY'], r.local(34321))
            items = r.state()['items']
            cli_keys = {i['key'] for i in items if i['group'] == 'cli'}
            self.assertTrue({'codex', 'agy', 'gemini-cli'}.issubset(cli_keys))

    @patch.object(r, 'binary', lambda key: '/usr/bin/' + key)
    def test_launch_routing_and_where_prefs(self):
        cmd, env = r.command('openai', 34321, [])
        self.assertIn('-new-tab', cmd)
        self.assertNotIn('-new-instance', cmd)
        self.assertNotIn('-profile', cmd)
        self.assertEqual(cmd[-1], 'https://chatgpt.com')
        self.assertEqual(env['HTTPS_PROXY'], r.local(34321))
        self.assertFalse((r.DATA / 'relay-ai/firefox').exists())

        for key in ['chatgpt', 'antigravity', 'discord']:
            cmd, env = r.command(key, 34321, [])
            self.assertIn('--proxy-server=http://127.0.0.1:34321', cmd)
            self.assertEqual(env['https_proxy'], r.local(34321))

        # Telegram respects prefs['telegram'] toggle
        cmd_on, _ = r.command('telegram', 34321, [])
        self.assertIn('tg://socks?server=127.0.0.1&port=34321', cmd_on)
        r.handle(dict(action='where', telegram=False))
        cmd_off, _ = r.command('telegram', 34321, [])
        self.assertEqual(cmd_off, ['/usr/bin/telegram'])

    def test_cleanup_legacy_hooks_only_removes_managed(self):
        apps_dir = r.DATA / 'applications'
        fish_dir = r.CONFIG / 'fish/functions'
        apps_dir.mkdir(parents=True)
        fish_dir.mkdir(parents=True)
        managed_desktop = apps_dir / 'firefox.desktop'
        custom_desktop = apps_dir / 'custom.desktop'
        managed_fish = fish_dir / 'codex.fish'
        custom_fish = fish_dir / 'myfn.fish'
        managed_desktop.write_text(r.MARK + '[Desktop Entry]\nName=Firefox\n')
        custom_desktop.write_text('[Desktop Entry]\nName=Custom\n')
        managed_fish.write_text(r.MARK + 'function codex\nend\n')
        custom_fish.write_text('function myfn\nend\n')
        (r.ROOT / 'browser.dconf').write_text('user-db:relay_ai_browser\n')

        r.cleanup_legacy_hooks()

        self.assertFalse(managed_desktop.exists())
        self.assertTrue(custom_desktop.exists())
        self.assertFalse(managed_fish.exists())
        self.assertTrue(custom_fish.exists())
        self.assertFalse((r.ROOT / 'browser.dconf').exists())


class ProxyLeaseTests(unittest.TestCase):
    def setUp(self):
        tmp = tempfile.TemporaryDirectory()
        self.addCleanup(tmp.cleanup)
        self.home = Path(tmp.name)
        self.config = self.home / '.config'
        self.root = self.config / 'relay-ai'
        self.root.mkdir(parents=True)

    def test_lease_preserves_and_restores_previous_dconf_and_env(self):
        fake_dconf = {
            'mode': "'manual'",
            'use-same-proxy': 'true',
            'ignore-hosts': "['localhost']",
            'http/host': "'127.0.0.1'",
            'http/port': '10809',
            'https/host': "'127.0.0.1'",
            'https/port': '10809',
            'socks/host': None,
            'socks/port': None,
            'autoconfig-url': None,
        }
        fake_env = {k: None for k in pl.ENV_KEYS}
        fake_env['HTTP_PROXY'] = 'http://127.0.0.1:10809'

        def apply_dconf(port):
            fake_dconf['mode'] = "'manual'"
            fake_dconf['http/host'] = "'127.0.0.1'"
            fake_dconf['http/port'] = str(port)
            fake_dconf['https/host'] = "'127.0.0.1'"
            fake_dconf['https/port'] = str(port)
            return True

        def restore_dconf(previous, applied, current):
            for k in pl.DCONF_KEYS:
                if k in previous and (k not in applied or current.get(k) == applied[k]):
                    fake_dconf[k] = previous[k]

        def apply_env(config_dir, port):
            url = f'http://127.0.0.1:{port}'
            desired = {k: (pl.NO_PROXY_VALUE if k.lower() == 'no_proxy' else url) for k in pl.ENV_KEYS}
            fake_env.update(desired)
            return desired, True

        def restore_env(config_dir, previous, applied, current):
            for k in pl.ENV_KEYS:
                if k in applied and current.get(k) == applied[k]:
                    fake_env[k] = previous.get(k)

        with patch.object(pl, '_snapshot_dconf', side_effect=lambda: dict(fake_dconf)), \
             patch.object(pl, '_apply_dconf', side_effect=apply_dconf), \
             patch.object(pl, '_restore_dconf', side_effect=restore_dconf), \
             patch.object(pl, '_snapshot_kde', return_value=None), \
             patch.object(pl, '_snapshot_systemd_env', side_effect=lambda: dict(fake_env)), \
             patch.object(pl, '_apply_env', side_effect=apply_env), \
             patch.object(pl, '_restore_env', side_effect=restore_env):
            pl.apply(self.root, self.config, self.home, 41234)
            self.assertEqual(fake_dconf['http/port'], '41234')
            self.assertEqual(fake_env['HTTP_PROXY'], 'http://127.0.0.1:41234')

            # Release must restore the pre-existing 10809 proxy!
            self.assertTrue(pl.release(self.root, self.config))
            self.assertEqual(fake_dconf['http/port'], '10809')
            self.assertEqual(fake_env['HTTP_PROXY'], 'http://127.0.0.1:10809')
            self.assertIsNone(fake_env['HTTPS_PROXY'])

    def test_lease_does_not_clobber_another_proxy_taking_over(self):
        fake_dconf = {k: None for k in pl.DCONF_KEYS}
        fake_dconf['mode'] = "'none'"

        def apply_dconf(port):
            fake_dconf['mode'] = "'manual'"
            fake_dconf['http/host'] = "'127.0.0.1'"
            fake_dconf['http/port'] = str(port)
            return True

        def restore_dconf(previous, applied, current):
            raise AssertionError('Should not restore dconf owned by another proxy')

        with patch.object(pl, '_snapshot_dconf', side_effect=lambda: dict(fake_dconf)), \
             patch.object(pl, '_apply_dconf', side_effect=apply_dconf), \
             patch.object(pl, '_restore_dconf', side_effect=restore_dconf), \
             patch.object(pl, '_snapshot_kde', return_value=None), \
             patch.object(pl, '_snapshot_systemd_env', return_value=None):
            pl.apply(self.root, self.config, self.home, 42222)
            # Another proxy takes over dconf while Relay is running
            fake_dconf['http/port'] = '10809'
            pl.release(self.root, self.config)
            self.assertEqual(fake_dconf['http/port'], '10809')

    def test_lease_fish_terminal_env_lifecycle(self):
        fish_dir = self.config / 'fish'
        fish_dir.mkdir(parents=True)
        with patch.object(pl, '_snapshot_dconf', return_value=None), \
             patch.object(pl, '_snapshot_kde', return_value=None), \
             patch.object(pl, '_snapshot_systemd_env', return_value=None), \
             patch.object(pl.shutil, 'which', side_effect=lambda name: '/usr/bin/fish' if name == 'fish' else None):
            pl.apply(self.root, self.config, self.home, 43333)
            fish_conf = fish_dir / 'conf.d/90-relay-proxy.fish'
            self.assertTrue(fish_conf.is_file())
            self.assertIn("http://127.0.0.1:43333", fish_conf.read_text())
            self.assertTrue((self.root / 'proxy.env').is_file())

            pl.release(self.root, self.config)
            self.assertFalse(fish_conf.exists())
            self.assertFalse((self.root / 'proxy.env').exists())


if __name__ == '__main__':
    unittest.main()
