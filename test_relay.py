"""Loopback only. No account, external server or active user settings required."""
import os
import base64
import hashlib
import json
from pathlib import Path
import tempfile
import threading
import socketserver
import subprocess as sp
import shutil
import unittest
from unittest.mock import patch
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
        root = home/'.config/relay-ai'
        root.mkdir(parents=True)
        self.enterContext(patch.multiple(r, HOME=home, ROOT=root, CONFIG=home/'.config',
            DATA=home/'.local/share', SETTINGS=root/'proxy.json', PID=root/'process.json',
            STATUS=root/'status.json', PROBE='http://relay.invalid/'))
        self.enterContext(patch.dict(os.environ, HOME=str(home), XDG_CONFIG_HOME=str(home/'.config'),
                                     XDG_DATA_HOME=str(home/'.local/share')))
        self.enterContext(patch.object(r,"apply_system_proxy",lambda port:None))
        self.addCleanup(r.stop)
        self.enterContext(patch.object(r,'browser_environment',lambda port:dict(DCONF_PROFILE=str(r.ROOT/'browser.dconf'))))

    def test_parse(self):
        for v in ['host:3128:u:p','u:p@host:3128','http://u:p@host:3128/']:
            self.assertEqual(r.parse(v),r.parse('http://host:3128:u:p'))
        self.assertEqual(r.parse('socks5h://u:p%40ss@[::1]:9050')['password'],'p@ss')
        for v in ['ftp://bad:80','host','host:65536','host:0','bad host:1','host:2/path','\n']:
            with self.assertRaises(r.Problem):
                r.parse(v)

    def test_vps_link(self):
        import ssl
        der=min(ssl.create_default_context().get_ca_certs(binary_form=True),key=len)
        proxy=r.parse('https://user:p%40ss@proxy.example.org:18443')
        proxy['cert']=ssl.DER_cert_to_PEM_cert(der)
        link=r.vps_link(proxy)
        expected=base64.urlsafe_b64encode(hashlib.sha256(der).digest()).decode().rstrip('=')
        with patch.object(ssl,'get_server_certificate',side_effect=AssertionError('online certificate fetch')):
            self.assertEqual(r.parse(link),{k:v for k,v in proxy.items() if k!='cert'}|dict(pin=expected))
            with self.assertRaises(r.Problem):r.parse(link.split('#')[0]+'#pin='+'A'*42+'B')
        self.assertLess(len(link),150)
        for bad in [link.replace('https://','http://'),link.split('#')[0]+'#relay-cert=abcd']:
            with self.assertRaises(r.Problem):r.parse(bad)

    def test_offline_short_link(self):
        encode=lambda b:base64.urlsafe_b64encode(b).decode().rstrip('=')
        example=dict(scheme='https',username='relay',server='192.0.2.7',server_port=443,
                     password=encode(os.urandom(32)),pin=encode(os.urandom(32)))
        link=r.vps_link(example,compact=True)
        self.assertEqual(len(link),105)
        self.assertEqual(r.parse(link),example)
        with self.assertRaises(r.Problem):r.parse(link[:-1]+'!')

    def test_warm_latency(self):
        cold={'ip':'192.0.2.1','ms':1300}
        warm={'ip':'192.0.2.1','ms':150}
        with patch.object(r,'probe_url',side_effect=[cold,warm]) as query:
            self.assertEqual(r.probe(3128),warm)
            self.assertEqual(query.call_count,2)
        with patch.object(r,'probe_url',side_effect=[cold,None]):
            self.assertEqual(r.probe(3128),cold)

    def test_failed_probe_preserves_connection(self):
        with patch.object(r,'ensure',return_value=3128), patch.object(r,'probe',side_effect=r.Problem('offline')),patch.object(r,'stop') as stop:
            with self.assertRaises(r.Problem):r.handle(dict(action='check'))
            stop.assert_not_called()

    def test_proxy(self):
        r.write(r.ROOT/'routes.json',json.dumps(dict(force='relay.invalid')))
        server = self.enterContext(socketserver.ThreadingTCPServer((r.LOCAL,0),Endpoint))
        threading.Thread(target=server.serve_forever,daemon=True).start()
        self.addCleanup(server.shutdown)
        for scheme in ['http','socks5']:
            server.socks = scheme == 'socks5'
            proxy = r.parse(f'{scheme}://u:p@127.0.0.1:{server.server_address[1]}')
            self.assertEqual(r.save(proxy,r.read(r.SETTINGS))['ip'],'192.0.2.1')
            self.assertEqual(r.SETTINGS.stat().st_mode & 0o777, 0o600)
            self.assertEqual(r.probe(r.live()['port'])['ip'],'192.0.2.1')
            self.assertNotIn('password',json.dumps(r.state()))
            old = r.read(r.SETTINGS)
            with self.assertRaises(r.Problem):
                r.save(r.parse('127.0.0.1:1'),old)
            self.assertEqual(old,r.read(r.SETTINGS))
            self.assertEqual(r.ensure(old),r.live()['port'])
        r.handle({'action':'forget'})
        self.assertFalse(r.live() or r.SETTINGS.exists())

    def test_disconnect(self):
        server=self.enterContext(socketserver.ThreadingTCPServer((r.LOCAL,0),Endpoint))
        server.socks=False
        threading.Thread(target=server.serve_forever,daemon=True).start()
        self.addCleanup(server.shutdown)
        r.write(r.ROOT/'routes.json',json.dumps(dict(force='relay.invalid')))
        proxy=r.parse(f'http://u:p@127.0.0.1:{server.server_address[1]}')
        r.save(proxy,None)
        for action in ['stop','disconnect']:
            before=r.read(r.SETTINGS)
            state=r.handle(dict(action=action))
            self.assertTrue(state['paused'])
            self.assertFalse(state['running'])
            self.assertEqual(r.read(r.SETTINGS)['proxy'],before['proxy'])
            with self.assertRaises(r.Problem):r.handle(dict(action='check'))
            sp.run(['/usr/bin/python3',r.HERE/'relay.py','boot'],check=True)
            self.assertFalse(r.live())
            after=r.handle(dict(action='connect'))
            self.assertFalse(after['paused'])
            self.assertTrue(after['running'])
            self.assertEqual(after['port'],before['port'])
            self.assertEqual(after['ip'],'192.0.2.1')

    @patch.object(r,'binary',lambda key: '/usr/bin/'+key)
    def test_launch_routing(self):
        cmd,_=r.command('openai',34321,[])
        self.assertIn('-new-tab',cmd)
        self.assertNotIn('-new-instance',cmd)
        self.assertNotIn('-profile',cmd)
        self.assertEqual(cmd[-1],'https://chatgpt.com/')
        self.assertFalse((r.DATA/'relay-ai/firefox').exists())
        for key in ['chatgpt','antigravity','discord']:
            if r.binary(key):
                cmd,env=r.command(key,34321,[])
                self.assertIn('--proxy-server=http://127.0.0.1:34321',cmd)
                self.assertEqual(env['https_proxy'],r.local(34321))

    def test_hooks(self):
        for k in ['codex','claude','chatgpt','antigravity','antigravity-ide','telegram','discord','firefox']:
            if not r.binary(k): continue
            r.toggle(k,True)
            path = r.hook(k)
            if k in r.APPS and shutil.which('desktop-file-validate'):
                sp.run(['desktop-file-validate',path],check=True)
            if k in r.CLI:
                sp.run(['fish','-n',path],check=True)
            cmd, env = r.command(k,34567,['file name'])
            self.assertEqual(cmd[-1],'file name')
            if k=='firefox':
                self.assertEqual(env['DCONF_PROFILE'],str(r.ROOT/'browser.dconf'))
            else:
                self.assertEqual(env['HTTPS_PROXY'],r.local(34567))
            r.toggle(k,False)
            self.assertFalse(path.exists())
            path.write_text('custom')
            with self.assertRaises(r.Problem):
                r.toggle(k,True)
            r.toggle(k,False)
            self.assertEqual(path.read_text(),'custom')
        with patch.object(r,'binary',return_value='/usr/bin/firefox'):
            cmd,_ = r.command('gemini',34567,[])
        self.assertNotIn('-profile',cmd)
        self.assertEqual(cmd[-1],'https://gemini.google.com/')

if __name__ == '__main__':
    unittest.main()
