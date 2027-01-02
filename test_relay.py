"""Loopback only. No account, external server or active user settings required."""
import base64
import fcntl
import hashlib
import http.client
import json
import os
from pathlib import Path
import shutil
import signal
import socketserver
import sys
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


class RoutingTests(unittest.TestCase):
    def test_core_and_pac_agree(self):
        cases = {
            'direct': ['2.16.20.0', '2.16.21.255', '2001:470:5:5c::1', '77.88.8.8',
                       'cdn.1440.space', 'kp-config-smart-tv.akamaized.net', 'epicgames-download1-12.file.myqcloud.com',
                       'localhost', 'host.lan', '10.0.0.1', '192.168.3.8', '::1', 'fc01::3',
                       'ya.ru', 'поддомен.рф', 'xn--e1afmkfd.xn--p1ai', 'static.yastatic.net', '[::1]',
                       'Yandex。Cloud.', 'img.wildberries.com', 'x.tatar', 'cdn.ozon.global', 'static.vk.company',
                       'client.riotcdn.net', 'blzddist1-a.akamaihd.net', 'api.minecraft-services.net',
                       'LGc.LESTA.RU.', 'cdn.lesta.games', 'auth.lestagames.com', 'login.p1.tanki.su',
                       'update.korabli.su', 'tanksblitz.ru', 'store.steampowered.com', 'steamuserimages-a.akamaihd.net',
                       'account-public-service-prod03.ol.epicgames.com', 'cdn.vkplay.live', 'vkplay.ru', 'www.mine.example'],
            'proxy': ['sub.kp-config-smart-tv.akamaized.net', '1440.space.example', 'notsteamcommunity.com', 'another.akamaihd.net', 'vk.com.example.org', 'tanki.su.example',
                      'notlesta.games', 'notvkplay.live', 'lesta.games.example', 'ya.ru.example', 'api.openai.com',
                      'yandex.cloud.example', 'notriotcdn.net', 'example。org', 'other.akamaized.net', 'googleapis.com',
                      '1.1.1.1', '2606:4700:4700::1111', 'example.org', 'static.unknown.example',
                      'www.facebook.com', 'edge-chat.facebook.com', 'chat-e2ee-mini.facebook.com',
                      'www.messenger.com', 'static.xx.fbcdn.net', 'lookaside.fbsbx.com',
                      '57.144.244.1', '157.240.0.6', '2a03:2880:f11c:8083:face:b00c:0:25de']
        }
        config = r.config(None, r.free_port(), {'direct': 'mine.example, facebook.com, fbcdn.net'})
        hosts = cases['direct'] + cases['proxy']
        expected = [action for action, names in cases.items() for _ in names]
        result = sp.check_output([r.HERE / 'relay-net', 'test', *hosts], input=json.dumps(config), text=True)
        self.assertEqual(result.splitlines(), expected)
        if shutil.which('node'):
            # The core inserts the shared GeoIP/GeoSite index when serving the PAC.
            with sp.Popen([r.HERE / 'relay-net', 'managed'], stdin=sp.PIPE, stdout=sp.PIPE, text=True) as core:
                core.stdin.write(json.dumps(config) + '\n')
                core.stdin.flush()
                self.assertEqual(core.stdout.readline().strip(), f"READY {config['port']}")
                client = http.client.HTTPConnection('127.0.0.1', config['port'], timeout=5)
                try:
                    client.request('GET', '/proxy.pac')
                    pac = client.getresponse().read().decode()
                finally:
                    client.close()
            script = pac + '\nfor(const h of process.argv.slice(2)) console.log(FindProxyForURL("",h)==="DIRECT"?"direct":"proxy")'
            self.assertEqual(sp.check_output(['node', '-', *hosts], input=script, text=True).splitlines(), expected)

    def test_direct_policy_survives_old_modes(self):
        old = dict(direct='example.net', force='steamcommunity.com', selective=True,
                   bypass=False, profile={'file': 'missing.json'})
        with patch.object(r, 'preferences', return_value=old):
            policy = r.config({}, 12345)
        self.assertEqual(policy['final'], 'proxy')
        self.assertEqual([rule['action'] for rule in policy['rules']], ['direct'])
        names = policy['rules'][0]['suffix']
        for name in ('example.net', 'vk.com', 'ru', 'xn--p1ai', 'steamcommunity.com', 'epicgames.com'):
            self.assertIn(name, names)
        for name in ('chatgpt.com', 'antigravity.google', 'googleapis.com', 'facebook.com', 'messenger.com'):
            self.assertNotIn(name, names)

    def test_tcp_redirect_meta_quic_rules(self):
        import importlib.util
        spec = importlib.util.spec_from_file_location('tcp_redirect', r.HERE / 'packaging/tcp_redirect.py')
        mod = importlib.util.module_from_spec(spec)
        spec.loader.exec_module(mod)
        nft = mod.rules(1000, 41321, 'user.slice/user-1000.slice/user@1000.service/relayai.slice')
        self.assertIn('flags owner;', nft)
        self.assertIn('set meta_v4 {', nft)
        self.assertIn('set meta_v6 {', nft)
        self.assertIn('flags interval;', nft)
        self.assertIn('auto-merge;', nft)
        self.assertIn('chain meta_quic {', nft)
        self.assertIn('meta l4proto != udp return', nft)
        self.assertIn('udp dport != 443 return', nft)
        self.assertIn('ip daddr @meta_v4 reject with icmpx type port-unreachable', nft)
        self.assertIn('ip6 daddr @meta_v6 reject with icmpx type port-unreachable', nft)
        self.assertEqual(len(mod.META_IPV4), 25)
        self.assertEqual(len(mod.META_IPV6), 4)
        self.assertIn('57.144.0.0/14', nft)
        self.assertIn('2a03:2880::/29', nft)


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
        for key in (*pl.ENV_KEYS, 'ALL_PROXY', 'all_proxy', 'NODE_USE_ENV_PROXY'):
            os.environ.pop(key, None)
        self.enterContext(patch.object(r, 'apply_system_proxy', lambda port, extra_port=0: None))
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

    def test_valid_cold_probe_needs_no_repeat(self):
        cold = {'ip': '192.0.2.1', 'ms': 1300}
        warm = {'ip': '192.0.2.1', 'ms': 150}
        with patch.object(r, 'probe_url', side_effect=[cold, warm]) as query:
            self.assertEqual(r.probe(3128), cold)
            self.assertEqual(query.call_count, 1)
        with patch.object(r, 'PROBE', 'http://api.ipify.org/'), \
                patch.object(r, 'probe_url', side_effect=[None, warm]) as query:
            self.assertEqual(r.probe(3128), warm)
            self.assertEqual(query.call_count, 2)
            self.assertEqual(query.call_args.args[1], 'http://checkip.amazonaws.com/')

    def test_failed_probe_preserves_connection(self):
        with patch.object(r, 'ensure', return_value=3128), \
             patch.object(r, 'probe', side_effect=r.Problem('offline')), \
             patch.object(r, 'stop') as stop:
            with self.assertRaises(r.Problem):
                r.handle(dict(action='check'))
            stop.assert_not_called()

    def test_disconnect_wins_over_late_success(self):
        with patch.object(r, 'live', side_effect=[{'port': 41321}, None]), \
             patch.object(r, 'probe', return_value={'ip': '192.0.2.1', 'ms': 1}):
            with self.assertRaises(r.Problem):
                r.check_current(41321)
        self.assertFalse(r.STATUS.exists())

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

    def test_supervisor_auto_exits_and_cleans_up_when_all_owners_close(self):
        r.write(r.ROOT / 'routes.json', json.dumps(dict(force='relay.invalid')))
        server = self.enterContext(socketserver.ThreadingTCPServer((r.LOCAL, 0), Endpoint))
        server.socks = False
        threading.Thread(target=server.serve_forever, daemon=True).start()
        self.addCleanup(server.shutdown)

        # Hold tray.lock like a live tray process, then release it to simulate full app close.
        tray_lock = (r.ROOT / 'tray.lock').open('a')
        fcntl.flock(tray_lock, fcntl.LOCK_EX | fcntl.LOCK_NB)
        try:
            proxy = r.parse(f'http://u:p@127.0.0.1:{server.server_address[1]}')
            port = r.free_port()
            r.start(proxy, port, watch_owners=True, owner_grace=0.35)
            # Create ephemeral shell proxy files that supervisor must clean on exit.
            pl._write_shell_env(r.ROOT, port)
            (r.CONFIG / 'fish/conf.d').mkdir(parents=True, exist_ok=True)
            pl._apply_fish_conf(r.ROOT, r.CONFIG, port)
            self.assertIsNotNone(r.live())
            self.assertTrue((r.ROOT / 'proxy.env').is_file())
            self.assertTrue((r.CONFIG / 'fish/conf.d/90-relay-proxy.fish').is_file())
        finally:
            fcntl.flock(tray_lock, fcntl.LOCK_UN)
            tray_lock.close()

        deadline = time.monotonic() + 4.0
        while time.monotonic() < deadline:
            if not r.live() and not (r.ROOT / 'proxy.env').exists():
                break
            time.sleep(0.1)
        self.assertIsNone(r.live(), 'Supervisor should exit automatically when no Relay UI/tray is alive')
        self.assertFalse((r.ROOT / 'proxy.env').exists())
        self.assertFalse((r.CONFIG / 'fish/conf.d/90-relay-proxy.fish').exists())

    def test_disconnect_and_stop_runtime(self):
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
            sp.run([sys.executable, r.HERE / 'relay.py', 'boot'], check=True)
            self.assertFalse(r.live())
            after = r.handle(dict(action='connect'))
            self.assertFalse(after['paused'])
            self.assertTrue(after['running'])
            self.assertEqual(after['port'], before['port'])
            self.assertEqual(after['ip'], '192.0.2.1')

        # stop-runtime stops core & releases system state without flipping paused to True.
        st_rt = r.handle(dict(action='stop-runtime'))
        self.assertFalse(st_rt['running'])
        self.assertFalse(st_rt['paused'])

    def test_cached_http_disconnect_reconnect_and_exit(self):
        server = self.enterContext(socketserver.ThreadingTCPServer((r.LOCAL, 0), Endpoint))
        server.socks = False
        threading.Thread(target=server.serve_forever, daemon=True).start()
        self.addCleanup(server.shutdown)
        tray = self.enterContext((r.ROOT / 'tray.lock').open('a'))
        fcntl.flock(tray, fcntl.LOCK_EX | fcntl.LOCK_NB)
        r.write(r.ROOT / 'routes.json', json.dumps(dict(force='relay.invalid')))
        r.save(r.parse(f'http://u:p@127.0.0.1:{server.server_address[1]}'), None)
        port = r.read(r.SETTINGS)['port']
        for _ in range(2):
            pl._save_lease(r.ROOT / 'proxy-lease.json', dict(port=port, previous={}, applied={}))
            with patch.object(pl, '_snapshot_systemd_env', return_value={}):
                result = r.handle(dict(action='disconnect'))
            self.assertTrue(result['paused'])
            self.assertFalse(result['running'] or r.live())
            cached = r.read(r.PID)
            self.assertTrue(cached['cached_http'])
            self.assertEqual(port, cached['port'])
            conn = http.client.HTTPConnection(r.LOCAL, port, timeout=3)
            try:
                conn.request('GET', '/proxy.pac')
                self.assertIn(b"return 'DIRECT'", conn.getresponse().read())
            finally:
                conn.close()
            self.assertEqual(r.handle(dict(action='connect'))['port'], port)
            self.assertFalse(r.matches(cached['children'][0]))
        r.handle(dict(action='stop-runtime'))
        self.assertFalse(r.PID.exists())

    def test_reload_keeps_port_and_core_and_updates_pac(self):
        proxy = r.parse('http://relay-test-user:relay-test-secret@127.0.0.1:9')
        port = r.free_port()
        r.write(r.SETTINGS, json.dumps(dict(proxy=proxy, port=port)))
        r.start(proxy, port)
        before = r.live()
        r.handle(dict(action='preferences', direct='custom-local.example'))
        self.assertEqual(r.live(), before)
        pac = sp.check_output(['curl', '-qsSf', '--noproxy', '*', r.local(port) + '/proxy.pac'])
        self.assertIn(b'custom-local.example', pac)
        # A domain in GeoSite (icqpassword.com) contains the word "password".
        # Check the credential fields and their actual values instead.
        for key in ('username', 'password'):
            self.assertNotIn(json.dumps(key).encode(), pac)
            self.assertTrue(proxy[key])
            self.assertNotIn(proxy[key].encode(), pac)

    def test_desktop_drops_only_inherited_relay_endpoint(self):
        with patch.dict(os.environ, HTTPS_PROXY=r.local(43123), https_proxy=r.local(43123),
                        HTTP_PROXY='http://elsewhere:8080'):
            env = r.desktop_env(43123)
            self.assertNotIn('HTTPS_PROXY', env)
            self.assertNotIn('https_proxy', env)
            self.assertEqual(env['HTTP_PROXY'], 'http://elsewhere:8080')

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
            self.assertNotIn('HTTPS_PROXY', env)
            items = r.state()['items']
            cli_keys = {i['key'] for i in items if i['group'] == 'cli'}
            self.assertTrue({'codex', 'agy', 'gemini-cli'}.issubset(cli_keys))

    @patch.object(r, 'binary', lambda key: '/usr/bin/' + key)
    def test_launch_routing_and_where_prefs(self):
        # With system proxy ON (default), GUI apps follow dconf live without frozen HTTP_PROXY env vars.
        cmd, env = r.command('openai', 34321, [])
        self.assertIn('-new-tab', cmd)
        self.assertNotIn('-new-instance', cmd)
        self.assertNotIn('-profile', cmd)
        self.assertEqual(cmd[-1], 'https://chatgpt.com')
        self.assertNotIn('HTTPS_PROXY', env)
        self.assertFalse((r.DATA / 'relay-ai/firefox').exists())

        for key in ['chatgpt', 'antigravity', 'discord']:
            cmd, env = r.command(key, 34321, [])
            self.assertEqual(cmd, ['/usr/bin/' + key])
            self.assertNotIn('HTTPS_PROXY', env)

        # CLI tools always receive proxy env directly.
        cmd_cli, env_cli = r.command('codex', 34321, [])
        self.assertEqual(cmd_cli, ['/usr/bin/codex'])
        self.assertEqual(env_cli['HTTPS_PROXY'], r.local(34321))

        # With system proxy OFF, launching GUI apps from Relay explicitly passes --proxy-server and env.
        r.handle(dict(action='where', system=False))
        for key in ['chatgpt', 'antigravity', 'discord']:
            cmd, env = r.command(key, 34321, [])
            self.assertIn('--proxy-server=http://127.0.0.1:34321', cmd)
            self.assertEqual(env['https_proxy'], r.local(34321))

        # Telegram respects prefs['telegram'] toggle.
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
        # Never touch real host systemd --user during unit tests.
        self.enterContext(patch.object(pl, '_snapshot_systemd_env', return_value=None))

    def test_dconf_snapshot_is_atomic(self):
        dump = (b"[/]\nmode='auto'\nautoconfig-url='https://example.test/a?x=1'\n"
                b"[http]\nhost='127.0.0.1'\nport=3128\n[other]\nport=1\n")
        with patch.object(pl.shutil, 'which', return_value='/usr/bin/dconf'), \
                patch.object(pl.sp, 'run', return_value=sp.CompletedProcess([], 0, stdout=dump)) as query:
            snapshot = pl._snapshot_dconf()
            self.assertEqual(query.call_count, 1)
            self.assertEqual(query.call_args.args[0], ['dconf', 'dump', '/system/proxy/'])
            self.assertEqual(snapshot['mode'], "'auto'")
            self.assertEqual(snapshot['autoconfig-url'], "'https://example.test/a?x=1'")
            self.assertEqual(snapshot['http/port'], '3128')
            self.assertIsNone(snapshot['https/port'])
            self.assertNotIn('other/port', snapshot)

    def test_lease_preserves_and_restores_previous_dconf_and_firefox(self):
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
        ff_prof = self.home / '.mozilla/firefox/default.profile'
        ff_prof.mkdir(parents=True)
        (ff_prof / 'prefs.js').write_text('user_pref("network.proxy.type", 0);\n', encoding='utf-8')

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

        with patch.object(pl, '_snapshot_dconf', side_effect=lambda: dict(fake_dconf)), \
             patch.object(pl, '_apply_dconf', side_effect=apply_dconf), \
             patch.object(pl, '_restore_dconf', side_effect=restore_dconf), \
             patch.object(pl, '_snapshot_kde', return_value=None):
            pl.apply(self.root, self.config, self.home, 41234)
            self.assertEqual(fake_dconf['http/port'], '41234')
            self.assertTrue((ff_prof / 'user.js').is_file())
            self.assertIn('network.proxy.type", 5', (ff_prof / 'prefs.js').read_text())

            # Release must restore the pre-existing 10809 proxy AND revert Firefox user.js/prefs.js!
            self.assertTrue(pl.release(self.root, self.config))
            self.assertEqual(fake_dconf['http/port'], '10809')
            self.assertFalse((ff_prof / 'user.js').exists())
            self.assertIn('network.proxy.type", 0', (ff_prof / 'prefs.js').read_text())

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
             patch.object(pl, '_snapshot_kde', return_value=None):
            pl.apply(self.root, self.config, self.home, 42222)
            # Another proxy (e.g. Happ) takes over dconf while Relay is running
            fake_dconf['http/port'] = '10809'
            pl.release(self.root, self.config)
            self.assertEqual(fake_dconf['http/port'], '10809')

    def test_legacy_systemd_env_scrubbing_only_unsets_relay_port(self):
        env_dir = self.config / 'environment.d'
        env_dir.mkdir(parents=True)
        env_file = env_dir / '90-relay-proxy.conf'
        env_file.write_text(pl.MARK + 'HTTP_PROXY=http://127.0.0.1:48109\nNO_PROXY=' + pl.NO_PROXY_VALUE + '\n')

        fake_sys = {
            'HTTP_PROXY': 'http://127.0.0.1:48109',
            'HTTPS_PROXY': 'http://127.0.0.1:10809',  # Owned by Happ, MUST NOT be unset!
            'NO_PROXY': pl.NO_PROXY_VALUE,
        }
        unset_calls = []

        def fake_run(cmd, **kwargs):
            if cmd[:3] == ['systemctl', '--user', 'unset-environment']:
                unset_calls.extend(cmd[3:])
            return sp.CompletedProcess(cmd, 0, b'', b'')

        with patch.object(pl, '_snapshot_systemd_env', return_value=fake_sys), \
             patch.object(pl.shutil, 'which', side_effect=lambda name: '/usr/bin/systemctl' if name == 'systemctl' else None), \
             patch.object(pl.sp, 'run', side_effect=fake_run):
            pl._cleanup_legacy_systemd_env(self.config, {48109})
        self.assertFalse(env_file.exists())
        self.assertIn('HTTP_PROXY', unset_calls)
        self.assertIn('NO_PROXY', unset_calls)
        self.assertNotIn('HTTPS_PROXY', unset_calls)

    def test_transparent_mode_never_freezes_proxy_in_environment(self):
        with patch.object(pl, '_snapshot_dconf', return_value=None), \
             patch.object(pl, '_snapshot_kde', return_value=None), \
             patch.object(pl, '_snapshot_systemd_env', return_value={}), \
             patch.object(pl.sp, 'run') as command:
            pl.apply(self.root, self.config, self.home, 45454, desktop_only=True)
            self.assertFalse((self.root / 'proxy.env').exists())
            command.assert_not_called()
            pl.release(self.root, self.config)
            command.assert_not_called()

    def test_partial_takeover_and_delayed_restore(self):
        current = pl._dconf_values(41555)
        previous = {k: None for k in current}
        current['http/port'] = '3128'
        path = self.root / 'proxy-lease.json'
        pl._save_lease(path, dict(port=41555, previous={'dconf': previous},
                                  applied={'dconf': pl._dconf_values(41555)}))
        with patch.object(pl, '_snapshot_dconf', side_effect=[None, current]), \
             patch.object(pl, '_restore_dconf') as restore:
            pl.release(self.root, self.config)
            self.assertTrue(path.exists())
            pl.release(self.root, self.config)
            restored_keys = restore.call_args.args[1]
            self.assertNotIn('http/host', restored_keys)
            self.assertIn('https/port', restored_keys)
            self.assertFalse(path.exists())

    def test_disconnect_retries_partial_gnome_and_kde_writes(self):
        port = 40987
        gn, kde = pl._dconf_values(port), pl._kde_values(port)
        path = self.root / 'proxy-lease.json'
        previous = {'dconf': dict.fromkeys(gn), 'kde': dict.fromkeys(kde)}
        pl._save_lease(path, dict(port=port, previous=previous, applied={'dconf': gn, 'kde': kde}))
        failed = set()
        def fake_write(cmd, **kwargs):
            if cmd[0] == 'dconf':
                key, dest = cmd[2].removeprefix('/system/proxy/'), gn
            else:
                key, dest = cmd[-2], kde
            if key in ('https/port', 'httpsProxy', 'ProxyType') and key not in failed:
                failed.add(key)
                raise sp.CalledProcessError(1, cmd)
            dest[key] = None
            return sp.CompletedProcess(cmd, 0)
        with patch.object(pl, '_snapshot_dconf', side_effect=gn.copy), \
             patch.object(pl, '_snapshot_kde', side_effect=lambda config: kde.copy()), \
             patch.object(pl, '_kde_tools', return_value=('kread', 'kwrite')), \
             patch.object(pl, '_notify_kde'), patch.object(pl.shutil, 'which', return_value='dconf'), \
             patch.object(pl.sp, 'run', side_effect=fake_write):
            pl.restore_system(self.root, self.config)
        self.assertEqual(failed, {'https/port', 'httpsProxy', 'ProxyType'})
        self.assertEqual(previous, {'dconf': gn, 'kde': kde})
        self.assertFalse(path.exists())

    def test_cached_http_respects_other_desktop_proxies(self):
        lease = dict(port=41123, applied={'dconf': {}, 'kde': {}, 'systemd': ['HTTP_PROXY']})
        with patch.object(pl, '_snapshot_dconf', return_value={'mode': "'none'"}) as gnome, \
             patch.object(pl, '_snapshot_kde', return_value={'ProxyType': '0'}) as kde, \
             patch.object(pl, '_snapshot_systemd_env', return_value={}) as env:
            self.assertTrue(pl.restored_direct(self.config, lease, 41123))
            self.assertFalse(pl.restored_direct(self.config, lease, 41124))
            gnome.return_value = {'mode': "'auto'"}
            self.assertFalse(pl.restored_direct(self.config, lease, 41123))
            gnome.return_value = {'mode': None}
            kde.return_value = {'ProxyType': '1'}
            self.assertFalse(pl.restored_direct(self.config, lease, 41123))
            kde.return_value = {'ProxyType': None}
            env.return_value = {'ALL_PROXY': 'http://other:3128'}
            self.assertFalse(pl.restored_direct(self.config, lease, 41123))
            env.return_value = None
            self.assertFalse(pl.restored_direct(self.config, lease, 41123))

    def test_failed_disconnect_keeps_listener_and_lease(self):
        path = self.root / 'proxy-lease.json'
        pl._save_lease(path, dict(port=41000, previous={}, applied={'systemd': ['HTTP_PROXY']}))
        with patch.multiple(r, ROOT=self.root, CONFIG=self.config, PID=self.root/'pid',
                            SETTINGS=self.root/'settings', STATUS=self.root/'status'), \
             patch.object(r, 'running', return_value=False), \
             patch.object(r, '_kill_entry') as kill:
            r.write(r.PID, json.dumps({'supervisor': {'pid': 31}, 'port': 41000}))
            r.write(r.SETTINGS, json.dumps({'paused': False, 'port': 41000}))
            with self.assertRaises(r.Problem):
                r.handle({'action': 'disconnect'})
            self.assertTrue(path.exists())
            self.assertFalse(r.read(r.SETTINGS)['paused'])
            kill.assert_not_called()
            with patch.object(pl, '_snapshot_systemd_env', return_value={}):
                r.stop()
            kill.assert_called_once()
            self.assertFalse(path.exists())

    def test_fish_dynamic_hook_cleans_already_open_terminal(self):
        if not shutil.which('fish'):
            self.skipTest('fish not installed')
        fish_dir = self.config / 'fish'
        fish_dir.mkdir(parents=True)
        with patch.object(pl, '_snapshot_dconf', return_value=None), \
             patch.object(pl, '_snapshot_kde', return_value=None):
            pl.apply(self.root, self.config, self.home, 43333)
            fish_conf = fish_dir / 'conf.d/90-relay-proxy.fish'
            self.assertTrue(fish_conf.is_file())
            self.assertTrue((self.root / 'proxy.env').is_file())

            # Run a real interactive-style fish sequence:
            # 1. Start with pre-existing user HTTP_PROXY=http://127.0.0.1:10809
            # 2. Source 90-relay-proxy.fish -> switches to Relay's 43333
            # 3. Delete proxy.env (simulating Relay disconnect/exit) -> emit fish_preexec
            # 4. Verify live fish session IMMEDIATELY restored HTTP_PROXY=10809 and unset HTTPS_PROXY!
            script = (
                f"set -gx HTTP_PROXY 'http://127.0.0.1:10809'; "
                f"set -e HTTPS_PROXY; "
                f"source '{fish_conf}'; "
                f'echo "ON:$HTTP_PROXY:$HTTPS_PROXY:$NODE_USE_ENV_PROXY"; '
                f"rm -f '{self.root / 'proxy.env'}'; "
                f"emit fish_preexec; "
                f'echo "OFF:$HTTP_PROXY:$HTTPS_PROXY:$NODE_USE_ENV_PROXY"'
            )
            env = {k: v for k, v in os.environ.items() if 'proxy' not in k.lower()}
            env.update(HOME=str(self.home), XDG_CONFIG_HOME=str(self.config))
            res = sp.run(['fish', '--no-config', '-c', script], env=env, capture_output=True, text=True, check=True)
            lines = res.stdout.strip().splitlines()
            self.assertEqual(lines[0], 'ON:http://127.0.0.1:43333:http://127.0.0.1:43333:1')
            self.assertEqual(lines[1], 'OFF:http://127.0.0.1:10809::')

            pl.release(self.root, self.config)
            self.assertFalse(fish_conf.exists())
            self.assertFalse((self.root / 'proxy.env').exists())


if __name__ == '__main__':
    unittest.main()
