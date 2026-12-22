#!/usr/bin/python3
"""Per-application proxy launcher for Linux. All secrets stay in the backend."""
import fcntl
import base64
import hashlib
import hmac
import ssl
import vps
import routing
from vps import Problem
import ipaddress
import json
import os
from pathlib import Path
import re
import shutil
import signal
import socket
import subprocess as sp
import sys
import tempfile
import threading
import time
from urllib.parse import urlsplit, unquote, quote

HERE = Path(__file__).resolve().parent
HOME = Path.home()
CONFIG = Path(os.getenv('XDG_CONFIG_HOME') or HOME / '.config')
DATA = Path(os.getenv('XDG_DATA_HOME') or HOME / '.local/share')
ROOT = CONFIG / 'relay-ai'
SETTINGS = ROOT / 'proxy.json'
STATUS = ROOT / 'status.json'
PID = ROOT / 'process.json'
RELAY_LINK_PREFIX = 'relay://v1/'
LABEL_DIGESTS = {
    'JBEhA-ZvP8PFxwTymu8XfiGwd3TwTfprb0v2Ehk-VUQ',
    '5LYLZDgxxuTMRZlWlu7fcb8LEFjc7Q18qT2SNyWSPQw',
}
LOCAL = '127.0.0.1'
MARK = '# Managed by Relay AI\n'
APPS = {
    'chatgpt': ('ChatGPT', 'chatgpt'),
    'claude-desktop': ('Claude Desktop', 'claude-desktop'),
    'antigravity': ('Antigravity', 'antigravity'),
    'antigravity-ide': ('Antigravity IDE', 'antigravity-ide'),
    'telegram': ('Telegram', 'Telegram'),
    'discord': ('Discord', 'discord'),
    'firefox': ('Firefox', 'firefox'),
    'codex-desktop': ('Codex', 'codex-desktop'),
    'cursor': ('Cursor', 'cursor'),
    'dictator': ('Dictator', 'dictator'),
}
CLI = {'codex': 'Codex CLI', 'claude': 'Claude Code'}
WEB = {'youtube': ('YouTube','www.youtube.com'), 'webtelegram': ('Telegram','web.telegram.org'),
       'webdiscord': ('Discord','discord.com'), 'instagram': ('Instagram','www.instagram.com'),
       'x': ('X','x.com'), 'reddit': ('Reddit','www.reddit.com'),
       'openai': ('ChatGPT', 'chatgpt.com'), 'anthropic': ('Claude', 'claude.ai'),
       'gemini': ('Gemini', 'gemini.google.com'), 'perplexity': ('Perplexity', 'www.perplexity.ai'),
       'grok': ('Grok', 'grok.com'), 'deepseek': ('DeepSeek', 'chat.deepseek.com')}
PROBE = 'http://api.ipify.org/'

DIRECT = ['ru', 'su', 'xn--p1ai', 'xn--p1acf', 'xn--80adxhks', 'moscow', 'spb.ru',
          'yandex.com', 'yandex.net', 'yastatic.net', 'yandexcloud.net', 'vk.com',
          'vk.me', 'vk-cdn.net', 'userapi.com', 'mycdn.me', 'okcdn.ru', '2gis.com',
          'avito.st', 'wildberries.com', 'wbbasket.net', 'ozonusercontent.com',
          'tbank.com', 'sberbank.com', 'mailru.com', 'rutube.video', 'ya.cc', 'dzeninfra.ru']
SERVICES = ['chatgpt.com', 'openai.com', 'oaistatic.com', 'oaiusercontent.com', 'openaiapi-site.azureedge.net', 'anthropic.com', 'claude.ai', 'claude.com', 'claudeusercontent.com', 'openrouter.ai', 'ollama.com', 'huggingface.co', 'hf.co', 'antigravity.google', 'googleapis.com', 'google.com', 'gstatic.com', 'googleusercontent.com', 'googlevideo.com', 'youtube.com', 'youtu.be', 'youtube-nocookie.com', 'ytimg.com', 'ggpht.com', 'googleadservices.com', 'doubleclick.net', 'telegram.org', 't.me', 'telegram.me', 'telegra.ph', 'telegram-cdn.org', 'discord.com', 'discordapp.com', 'discord.gg', 'discord.media', 'discordapp.net', 'discordcdn.com', 'discordstatus.com', 'instagram.com', 'cdninstagram.com', 'instagr.am', 'fbcdn.net', 'facebook.com', 'fbsbx.com', 'threads.net', 'whatsapp.com', 'whatsapp.net', 'grok.com', 'x.ai', 'x.com', 'twitter.com', 'twimg.com', 't.co', 'reddit.com', 'redd.it', 'redditmedia.com', 'redditstatic.com', 'perplexity.ai', 'deepseek.com', 'gemini.com', 'github.com', 'githubusercontent.com', 'githubassets.com']
SERVICES.extend(['auth0.com','auth0usercontent.com','challenges.cloudflare.com','hcaptcha.com',
                 'recaptcha.net','arkoselabs.com','funcaptcha.com','intercom.io','intercomcdn.com',
                 'googleapis.cn','googleusercontent.com','gvt1.com','gvt2.com','googlevideo.com',
                 'youtubei.googleapis.com','yt.be','googleweblight.com','accounts.google.com',
                 'discordapp.net','discord.co','discord.gift','discord.new','discordassets.com',
                 'cdninstagram.com','cdninstagram.net','instagram.net','threads.com','meta.com',
                 'tiktokcdn.com','x.ai','twitter.com','x.com','redditstatic.com','reddituploads.com',
                 'pplx.ai','perplexityusercontent.com','msftconnecttest.com','detectportal.firefox.com',
                 # File hosters, cloud storage, games/mods & download CDNs
                 'mega.nz','mega.co.nz','mega.io','mega.com','itch.io','itch.zone',
                 'mediafire.com','pixeldrain.com','pixeldrain.net','gofile.io','1fichier.com',
                 'krakenfiles.com','buzzheavier.com','workupload.com','filebin.net','catbox.moe',
                 'dropbox.com','dropboxusercontent.com','dropboxstatic.com','box.com','boxcdn.net',
                 'onedrive.com','1drv.ms','sharepoint.com','sendspace.com','uploadhaven.com',
                 'qiwi.gg','datanodes.to','fuckingfast.co','vikingfile.com','rapidgator.net',
                 'nitroflare.com','turbobit.net','katfile.com','ddownload.com','hexupload.net',
                 'userscloud.com','file.io','wetransfer.com','swisstransfer.com','terabox.com',
                 'teraboxapp.com','pcloud.com','icedrive.net','filen.io','bunkr.cr','bunkr.si',
                 'bunkr.sk','cyberfile.me','filecrypt.cc','filecrypt.co','pastebin.com','paste.ee',
                 'rentry.co','rentry.org','proton.me','protonmail.com','archive.org',
                 'sourceforge.net','fsdn.com','gitlab.com','gitlab-static.net','bitbucket.org',
                 'codeberg.org','npmjs.org','npmjs.com','pypi.org','pythonhosted.org','crates.io',
                 'docker.io','docker.com','ghcr.io','nuget.org',
                 'nexusmods.com','nexus-cdn.com','modrinth.com','curseforge.com','forgecdn.net',
                 'gamebanana.com','moddb.com','indiedb.com','loverslab.com','f95zone.to',
                 'patreon.com','patreonusercontent.com','subscribestar.com','subscribestar.adult',
                 'ko-fi.com','gumroad.com','boosty.to','fanbox.cc','pixiv.net','pximg.net',
                 'deviantart.com','wixmp.com','artstation.com','steampowered.com','steamcommunity.com',
                 'steamstatic.com','steamcontent.com','epicgames.com','unrealengine.com','gog.com',
                 'gog-statics.com','humblebundle.com','roblox.com','rbxcdn.com','minecraft.net',
                 'mojang.com','r2.cloudflarestorage.com','r2.dev','cloudflare.com','cloudflare-ipfs.com',
                 'amazonaws.com','cloudfront.net','wasabisys.com','backblazeb2.com','b2cdn.com',
                 'digitaloceanspaces.com','blob.core.windows.net','azureedge.net','fastly.net',
                 'fastlylb.net','b-cdn.net','bunnycdn.com','bunny.net','akamaized.net','akamaihd.net',
                 'hwcdn.net','stackpathcdn.com','jsdelivr.net','unpkg.com'])
SERVICES = list(dict.fromkeys(SERVICES))
DEFAULTS = dict(bypass=True,direct='',force='',profile=None,selective=False,priority=True)
def preferences():
    return DEFAULTS | (read(ROOT/'routes.json') or {})

def domains(value):
    items=[]
    for item in re.split(r'[,\s]+',value.strip()):
        if not item:
            continue
        try:
            item=item.lower().removeprefix('*.').strip('.').encode('idna').decode()
        except UnicodeError:
            raise Problem('Проверьте доменное имя.') from None
        if not re.fullmatch(r'[a-z0-9-]+(?:\.[a-z0-9-]+)*',item) or len(item)>253:
            raise Problem('Укажите домены без протокола и пути, через пробел или запятую.')
        if item not in items:
            items.append(item)
    return items

def autostart():
    return CONFIG/'autostart/relay-ai.desktop'

def configure(req,settings):
    path=autostart()
    if path.is_symlink() or path.exists() and not path.read_text().startswith(MARK):
        raise Problem('Ярлык автозапуска уже занят.')
    old=preferences()
    new=dict(priority=req.get('priority',True),selective=req.get('selective',True),bypass=bool(req['bypass']),direct=', '.join(domains(req['direct'])),force=', '.join(domains(req['force'])))
    profile=old['profile']
    if req.get('profile')=='remove':
        profile=None
    elif req.get('profile'):
        profile=routing.validate(routing.decode(req['profile']),DATA,req.get('folder',''))
    new['profile']=profile
    if new!=old:
        write(ROOT/'routes.json',json.dumps(new))
        if settings and not settings.get('paused'):
            stop()
            try:
                ensure(settings)
            except Exception:
                write(ROOT/'routes.json',json.dumps(old))
                ensure(settings)
                raise
    if req['auto']:
        write(path,MARK+f'[Desktop Entry]\nType=Application\nName=Relay\nExec=/usr/bin/python3 "{HERE}/tray.py" boot\nTerminal=false\n')
    else:
        path.unlink(missing_ok=True)


def expand_relay_link(value):
    """Expand compact relay://v1/ link (4-byte IPv4 + 2-byte BE port + 32-byte key + 32-byte SHA-256 pin)."""
    if not value.startswith(RELAY_LINK_PREFIX):
        return value
    raw = value[len(RELAY_LINK_PREFIX):]
    if len(raw) != 94:
        raise Problem('Проверьте формат ссылки relay://v1/.')
    try:
        packed = base64.urlsafe_b64decode(raw + '==')
    except ValueError:
        raise Problem('Проверьте формат ссылки relay://v1/.') from None
    if len(packed) != 70 or base64.urlsafe_b64encode(packed).decode('ascii').rstrip('=') != raw:
        raise Problem('Проверьте формат ссылки relay://v1/.')
    host = socket.inet_ntoa(packed[:4])
    port = int.from_bytes(packed[4:6], 'big')
    if port == 0:
        raise Problem('Проверьте формат ссылки relay://v1/.')
    key = base64.urlsafe_b64encode(packed[6:38]).decode('ascii').rstrip('=')
    pin = base64.urlsafe_b64encode(packed[38:70]).decode('ascii').rstrip('=')
    return f'https://relay:{key}@{host}:{port}#pin={pin}'

def proxy_label(proxy):
    if not proxy:
        return ''
    endpoint = f"{proxy['scheme']}://{proxy['server'].lower()}:{proxy['server_port']}"
    digest = base64.urlsafe_b64encode(hashlib.sha256(endpoint.encode('utf-8')).digest()).decode('ascii').rstrip('=')
    return 'RelayProxy' if digest in LABEL_DIGESTS else ''

def vps_link(proxy, compact=False):
    pin_raw = None
    cert = ''
    if proxy.get('cert'):
        der=ssl.PEM_cert_to_DER_cert(proxy['cert'])
        pin_raw=hashlib.sha256(der).digest()
        cert=base64.urlsafe_b64encode(pin_raw).decode('ascii').rstrip('=')
    if compact and pin_raw and proxy.get('scheme')=='https' and proxy.get('username')=='relay':
        try:
            ip_bytes=socket.inet_aton(proxy['server'])
            pw=proxy['password']
            if re.fullmatch(r'[A-Za-z0-9_-]{43}',pw):
                key_bytes=base64.urlsafe_b64decode(pw+'=')
                if len(key_bytes)==32 and base64.urlsafe_b64encode(key_bytes).decode('ascii').rstrip('=')==pw:
                    packed=ip_bytes+int(proxy['server_port']).to_bytes(2,'big')+key_bytes+pin_raw
                    return RELAY_LINK_PREFIX+base64.urlsafe_b64encode(packed).decode('ascii').rstrip('=')
        except OSError:
            pass
    auth=(quote(proxy['username'],safe='')+':'+quote(proxy['password'],safe='')+'@') if proxy.get('username') else ''
    host=f"[{proxy['server']}]" if ':' in proxy['server'] else proxy['server']
    return f"{proxy['scheme']}://{auth}{host}:{proxy['server_port']}"+(f"#pin={cert}" if cert else "")

def _split_tls_chunks(hello, split_mode, cover_sni=None):
    if split_mode == 'none' or len(hello) <= 10 or hello[0] != 0x16:
        return [hello]
    if split_mode in ('rec5', 'multi'):
        rlen = int.from_bytes(hello[3:5], 'big')
        if rlen > 9 and 5 + rlen <= len(hello):
            hdr = hello[:3]
            payload = hello[5:5 + rlen]
            tail = hello[5 + rlen:]
            cuts = (5,)
            if split_mode == 'multi':
                sni_mid = -1
                if cover_sni:
                    needle = cover_sni.encode('ascii', 'ignore')
                    idx = payload.find(needle)
                    if idx > 10 and idx + len(needle) < len(payload):
                        sni_mid = idx + len(needle) // 2
                if sni_mid > 5:
                    cuts = (5, sni_mid)
                elif rlen > 50:
                    cuts = (5, 45)
            chunks = []
            pos = 0
            for cut in cuts:
                seg = payload[pos:cut]
                chunks.append(hdr + len(seg).to_bytes(2, 'big') + seg)
                pos = cut
            rem = payload[pos:]
            chunks.append(hdr + len(rem).to_bytes(2, 'big') + rem + tail)
            return chunks
    if split_mode == 'tcp3' and cover_sni:
        needle = cover_sni.encode('ascii', 'ignore')
        idx = hello.find(needle)
        if idx > 10 and idx + len(needle) < len(hello):
            mid = idx + len(needle) // 2
            return [hello[:1], hello[1:mid], hello[mid:]]
    return [hello[:2], hello[2:]]


def fetch_pinned_cert(host, port, timeout=6):
    """Fetch leaf certificate with staggered 8-tier carrier-proof TLS racing."""
    try:
        ipaddress.ip_address(host)
        is_ip = True
    except ValueError:
        is_ip = False
    if is_ip:
        modes = [
            ('rec5', None, 0.09, 'sprinthost.ru', True),
            ('rec5', None, 0.18, 'sprinthost.ru', True),
            ('none', None, 0.0, 'sprinthost.ru', False),
            ('rec5', ssl.TLSVersion.TLSv1_2, 0.12, 'beget.com', True),
            ('multi', None, 0.10, 'sprinthost.ru', True),
            ('multi', ssl.TLSVersion.TLSv1_2, 0.12, 'timeweb.ru', True),
            ('tcp3', ssl.TLSVersion.TLSv1_2, 0.10, 'fota-cloud-dn.ospserver.net', True),
            ('rec5', None, 0.12, None, False),
        ]
    else:
        modes = [
            ('rec5', None, 0.015, host, False),
            ('none', None, 0.0, host, False),
            ('tcp2', ssl.TLSVersion.TLSv1_2, 0.02, host, False),
        ]

    done = threading.Event()
    lock = threading.Lock()
    result = {'pem': None, 'err': None}
    active_socks = []

    def try_mode(idx, spec):
        split_mode, max_ver, delay, sni, use_alpn = spec
        if idx > 0 and done.wait(idx * 0.30):
            return
        if done.is_set():
            return
        sock = None
        try:
            sock = socket.create_connection((host, port), timeout=timeout)
            with lock:
                if done.is_set():
                    sock.close()
                    return
                active_socks.append(sock)
            sock.setsockopt(socket.IPPROTO_TCP, socket.TCP_NODELAY, 1)
            sock.settimeout(timeout)
            in_bio = ssl.MemoryBIO()
            out_bio = ssl.MemoryBIO()
            ctx = ssl.SSLContext(ssl.PROTOCOL_TLS_CLIENT)
            ctx.check_hostname = False
            ctx.verify_mode = ssl.CERT_NONE
            if max_ver is not None:
                ctx.maximum_version = max_ver
            if use_alpn:
                try:
                    ctx.set_alpn_protocols(['http/1.1'])
                except (AttributeError, NotImplementedError):
                    pass
            obj = ctx.wrap_bio(in_bio, out_bio, server_hostname=sni)
            try:
                obj.do_handshake()
            except ssl.SSLWantReadError:
                pass
            hello = out_bio.read()
            if hello:
                chunks = _split_tls_chunks(hello, split_mode, sni if use_alpn else None)
                for i, part in enumerate(chunks):
                    sock.sendall(part)
                    if delay > 0 and i + 1 < len(chunks):
                        time.sleep(delay)
            while True:
                try:
                    obj.do_handshake()
                    break
                except ssl.SSLWantReadError:
                    pending = out_bio.read()
                    if pending:
                        sock.sendall(pending)
                    chunk = sock.recv(4096)
                    if not chunk:
                        raise OSError('EOF during TLS handshake')
                    in_bio.write(chunk)
            der = obj.getpeercert(True)
            if not der:
                raise OSError('No peer certificate')
            pem = ssl.DER_cert_to_PEM_cert(der)
            with lock:
                if result['pem'] is None:
                    result['pem'] = pem
                    done.set()
        except OSError as exc:
            with lock:
                if not done.is_set():
                    result['err'] = exc
        finally:
            if sock is not None:
                try:
                    sock.close()
                except OSError:
                    pass

    threads = [threading.Thread(target=try_mode, args=(i, m), daemon=True) for i, m in enumerate(modes)]
    for t in threads:
        t.start()
    done.wait(timeout=14.0)
    done.set()
    with lock:
        for s in active_socks:
            try:
                s.close()
            except OSError:
                pass
    for t in threads:
        t.join(timeout=0.3)
    if result['pem']:
        return result['pem']
    raise result['err'] or OSError('TLS handshake failed')


def parse(value, default='http'):
    value = expand_relay_link(value.strip())
    if not value or len(value) > 2048 or re.search(r'[\x00-\x1f\x7f]', value):
        raise Problem('Вставьте адрес и порт прокси.')
    scheme, sep, body = value.partition('://')
    scheme, body = (scheme.lower(), body) if sep else (default, value)
    if scheme == 'socks5h':
        scheme = 'socks5'
    if scheme not in ('http', 'https', 'socks5'):
        raise Problem('Поддерживаются HTTP, HTTPS и SOCKS5.')
    try:
        cert=None
        pin=None
        if '#pin=' in body:
            body,encoded=body.rsplit('#pin=',1)
            if scheme!='https' or not re.fullmatch(r'[A-Za-z0-9_-]{43}',encoded):
                raise ValueError
            pin=base64.urlsafe_b64decode(encoded+'=')
        if '#relay-cert=' in body:
            body,encoded=body.rsplit('#relay-cert=',1)
            if scheme!='https' or not re.fullmatch(r'[A-Za-z0-9_-]+',encoded):
                raise ValueError
            der=base64.urlsafe_b64decode(encoded+'='*(-len(encoded)%4))
            ssl.SSLContext(ssl.PROTOCOL_TLS_CLIENT).load_verify_locations(cadata=der)
            cert=ssl.DER_cert_to_PEM_cert(der)
        # Provider exports also use host:port:user:password.
        parts = body.split(':', 3)
        if len(parts) == 4 and parts[1].isdigit() and not body.startswith('[') and '@' not in parts[2]:
            body = ':'.join(parts[:2])
            user, password = parts[2:]
        else:
            auth, sep, body = body.rpartition('@')
            user, _, password = auth.partition(':')
            user, password = unquote(user, errors='strict'), unquote(password, errors='strict')
        url = urlsplit('//' + body)
        host = (url.hostname or '').encode('idna').decode()
        if not host or not url.port or url.path not in ('', '/') or url.query or url.fragment or '@' in body:
            raise ValueError
        if ':' in host:
            host = str(ipaddress.IPv6Address(host))
        elif not re.fullmatch(r'[a-z0-9._-]{1,253}', host):
            raise ValueError
        if password and not user or re.search(r'[\x00-\x1f\x7f]', user+password):
            raise ValueError
        if scheme == 'socks5' and max(len(user.encode()), len(password.encode())) > 255:
            raise ValueError
        result=dict(scheme=scheme, server=host, server_port=url.port, username=user, password=password)
        if pin:
            # Fetch only the public leaf certificate before sending any credentials.
            try:
                cert=fetch_pinned_cert(host,url.port,timeout=7)
            except OSError:
                raise Problem('Не удалось получить сертификат прокси.') from None
            if not hmac.compare_digest(hashlib.sha256(ssl.PEM_cert_to_DER_cert(cert)).digest(),pin):
                raise Problem('Отпечаток сертификата прокси не совпал.')
        if cert:
            result['cert']=cert
        return result
    except (ValueError, UnicodeError, ssl.SSLError):
        raise Problem('Проверьте адрес, порт (1–65535) и данные входа.') from None

def write(path, data, exclusive=False):
    path.parent.mkdir(parents=True, exist_ok=True)
    with tempfile.NamedTemporaryFile(dir=path.parent, delete=False) as tmp:
        tmp.write(data.encode())
    try:
        if exclusive:
            os.link(tmp.name, path)
        else:
            os.replace(tmp.name, path)
    finally:
        Path(tmp.name).unlink(missing_ok=True)

def read(path):
    if not path.exists():
        return None
    try:
        return json.loads(path.read_text())
    except ValueError:
        raise Problem('Не удалось прочитать ' + path.name) from None

def free_port():
    with socket.socket() as sock:
        sock.bind((LOCAL, 0))
        return sock.getsockname()[1]

def config(proxy,port):
    pref=preferences()
    profile=pref['profile']
    force=domains(pref['force'])
    direct=domains(pref['direct'])
    bypass=DIRECT if pref['bypass'] else []
    rules=[dict(suffix=force,action='proxy'),dict(suffix=direct,action='direct')]
    if profile:
        cached=read(Path(profile['file']))
        if not cached:
            raise Problem('Кэш профиля удалён. Повторите импорт HAPP.')
        if pref['priority']:
            priority=[v for v in SERVICES if v not in ('github.com','githubusercontent.com','githubassets.com','doubleclick.net','googleadservices.com')]
            rules.append(dict(suffix=priority,action='proxy'))
        rules.extend(cached['rules'])
    rules.append(dict(suffix=bypass,action='direct'))
    selective=pref['selective'] and not profile
    # Keep the optional PAC endpoint for older clients. Current clients route locally.
    pac="""function FindProxyForURL(url,host) {
      host=host.toLowerCase();
      function has(a) {
        for(var i=0;i<a.length;i++) if(host===a[i] || dnsDomainIs(host,"."+a[i]))return true;
        return false;
      }
      var via="PROXY 127.0.0.1:PORT";
      if(has(FORCED))return via;
      if(has(BYPASS))return "DIRECT";
      return has(SITES)?via:"DIRECT";
    }""".replace('PORT',str(port)).replace('FORCED',json.dumps(force+['api.ipify.org','checkip.amazonaws.com'])).replace('BYPASS',json.dumps(direct+bypass)).replace('SITES',json.dumps(SERVICES))
    if selective:
        rules.append(dict(suffix=SERVICES,action='proxy'))
        rules.append(dict(ip=['0.0.0.0/0','::/0'],action='proxy'))
    return dict(port=port,proxy=proxy,rules=rules,pac=pac,
                strategy=profile['strategy'] if profile else 'AsIs',
                final=profile['final'] if profile else 'direct' if selective else 'proxy')

def local(port):
    return f'http://{LOCAL}:{port}'

def process(pid):
    path=Path('/proc')/str(pid)
    return dict(pid=pid,start=(path/'stat').read_text().split()[21],exe=str((path/'exe').readlink()))

def matches(entry):
    try:
        return entry['exe'] in (str(HERE/'relay-net'),) and process(entry['pid'])==entry
    except OSError:
        return False

def live():
    record=read(PID)
    if record and record.get('children') and all(map(matches,record['children'])):
        return record

def stop():
    for entry in (read(PID) or {}).get('children',[]):
        if not matches(entry):
            continue
        try:
            os.kill(entry['pid'],signal.SIGTERM)
            for _ in range(60):
                if not matches(entry):
                    break
                time.sleep(.025)
            else:
                raise Problem('Локальный прокси занят. Повторите через несколько секунд.')
        except ProcessLookupError:
            pass
    PID.unlink(missing_ok=True)
    STATUS.unlink(missing_ok=True)
    if (ROOT/'browser.dconf').exists():
        try:
            browser_environment(None)
        except Exception:
            pass
    apply_system_proxy(None)

def start(proxy, port):
    if proxy['server'] in ('localhost', LOCAL) and proxy['server_port'] == port:
        raise Problem('Адрес совпадает с локальным портом Relay.')
    args=[HERE/'relay-net']
    payload=config(proxy,port)
    log_file = None
    try:
        ROOT.mkdir(parents=True, exist_ok=True)
        log_file = open(ROOT / 'relay-net.log', 'wb')
        proc = sp.Popen(args,
                        stdin=sp.PIPE, stdout=sp.DEVNULL, stderr=log_file, start_new_session=True)
    except FileNotFoundError:
        raise Problem('Сетевой модуль не установлен.')
    finally:
        if log_file is not None:
            try:
                log_file.close()
            except OSError:
                pass
    try:
        proc.stdin.write(json.dumps(payload).encode())
        proc.stdin.close()
        for _ in range(100):
            time.sleep(.025)
            if proc.poll() is not None:
                break
            try:
                with socket.create_connection((LOCAL, port), timeout=.1):
                    pass
            except OSError:
                continue
            if proc.poll() is None:
                return proc
        raise Problem('Не удалось запустить прокси. Проверьте конфигурацию и локальный порт.')
    except BaseException:
        proc.terminate()
        proc.wait()
        raise

def ensure(settings):
    if not settings:
        raise Problem('Сначала добавьте прокси.')
    if settings.get('paused'):
        raise Problem('Прокси отключён. Нажмите «Подключиться» в Relay.')
    port = settings['port']
    current = live()
    if not current or current['port'] != port:
        stop()
        children=[start(settings['proxy'],port)]
        try:
            write(PID,json.dumps(dict(port=port,children=[process(proc.pid) for proc in children])))
        except Exception:
            for proc in children:
                proc.terminate()
            raise
        if (ROOT/'browser.dconf').exists():
            try:
                browser_environment(port)
            except Exception:
                stop()
                raise
        apply_system_proxy(port)
    return port

def probe(port):
    urls = [PROBE, 'http://checkip.amazonaws.com/'] if PROBE in ('http://api.ipify.org/', 'https://api.ipify.org') else [PROBE]
    for url in urls:
        result = probe_url(port, url)
        if result:
            write(STATUS, json.dumps(dict(ip=result['ip'], ms=result['ms'], port=port)))
            return result
    raise Problem('Прокси не ответил. Проверьте адрес, протокол и пароль.')

def probe_url(port, url):
    begin = time.monotonic()
    res = sp.run(['/usr/bin/curl', '-q', '--fail', '--silent', '--connect-timeout', '8', '--max-time', '22',
                  '--max-filesize', '128', '--noproxy', '', '--proxy', local(port),
                  '-w', '\n%{time_connect} %{time_starttransfer}', url],
                 stdout=sp.PIPE, stderr=sp.DEVNULL)
    if not res.returncode:
        try:
            lines = res.stdout.decode().strip().splitlines()
            if not lines:
                return None
            ip = str(ipaddress.ip_address(lines[0].strip()))
            ms = round((time.monotonic() - begin) * 1000)
            if len(lines) >= 2:
                parts = lines[-1].split()
                if len(parts) == 2:
                    t_conn, t_first = float(parts[0]), float(parts[1])
                    if t_first > t_conn > 0:
                        ms = max(1, round((t_first - t_conn) * 1000))
            return dict(ip=ip, ms=ms)
        except ValueError:
            pass
    return None

def save(proxy, old):
    port = free_port()
    trial = [start(proxy, port)]
    try:
        result = probe(port)
    finally:
        for proc in trial:
            proc.terminate()
            proc.wait()
    new = dict(proxy=proxy, port=old['port'] if old else port)
    stop()
    try:
        ensure(new)
        write(SETTINGS, json.dumps(new))
    except Exception:
        stop()
        if old and not old.get('paused'):
            ensure(old)
        elif (ROOT/'browser.dconf').exists():
            browser_environment(None)
        raise
    return result

def binary(key):
    name = APPS[key][1] if key in APPS else key if key in CLI else 'firefox'
    found=shutil.which(name,path=str(HOME/'.local/bin')+':'+os.environ.get('PATH',''))
    if key=='claude-desktop' and not found:
        for path in (Path('/opt/Claude/claude-desktop'),Path('/opt/claude-desktop/claude-desktop'),HOME/'.local/bin/claude-desktop'):
            if path.is_file() and os.access(path,os.X_OK):
                return str(path)
    return found

def hook(key):
    if key in CLI:
        return CONFIG / 'fish/functions' / (key+'.fish')
    if key in APPS:
        return DATA / 'applications' / ('org.telegram.desktop.desktop' if key=='telegram' else APPS[key][1]+'.desktop')
    raise Problem('Неизвестная программа.')

def enabled(key):
    path = hook(key)
    return path.is_file() and not path.is_symlink() and path.read_bytes().startswith(MARK.encode())

def toggle(key, on):
    path = hook(key)
    if enabled(key) == on:
        return
    if not on:
        path.unlink()
        return
    if path.exists() or path.is_symlink():
        raise Problem('Уже есть пользовательский файл '+path.name+'. Используйте кнопку открытия.')
    if not binary(key):
        raise Problem('Приложение не установлено.')
    script = str(HERE/'relay.py')
    if key in CLI:
        escaped = script.replace("'", "\\'")
        text = f"function {key} --wraps {key}\n    /usr/bin/python3 '{escaped}' run {key} $argv\nend\n"
    else:
        name, exe = APPS[key]
        source = Path('/usr/share/applications') / path.name
        text = source.read_text() if source.exists() else f'[Desktop Entry]\nType=Application\nName={name}\nIcon={exe}\nExec={exe} %U\n'
        command = f'/usr/bin/python3 "{script}" run {key}'
        text = re.sub(r'^Exec=(?:/usr/bin/|/usr/lib/firefox/)?'+re.escape(exe)+r'(?=\s|$)', lambda _: 'Exec='+command, text, flags=re.M)
        if 'Exec='+command not in text:
            raise Problem('Нестандартный ярлык. Используйте кнопку открытия.')
        text = text.replace('DBusActivatable=true', 'DBusActivatable=false')
    write(path, MARK+text, exclusive=True)

def ensure_firefox_system_proxy():
    """Keep user's existing Firefox profile(s) on system proxy (type=5) without creating a new profile."""
    roots = [
        HOME / '.mozilla/firefox',
        HOME / '.var/app/org.mozilla.firefox/.mozilla/firefox',
    ]
    ff_running = running('firefox')
    for base in roots:
        if not base.is_dir():
            continue
        for prof in base.iterdir():
            prefs = prof / 'prefs.js'
            if not prefs.is_file():
                continue
            try:
                text = prefs.read_text(errors='ignore')
                if not re.search(r'user_pref\("network\.proxy\.type",\s*[04]\);', text):
                    continue
                user_js = prof / 'user.js'
                existing = user_js.read_text(errors='ignore') if user_js.is_file() else ''
                if MARK.strip() not in existing:
                    sep = '\n' if existing and not existing.endswith('\n') else ''
                    user_js.write_text(existing + sep + MARK + 'user_pref("network.proxy.type", 5);\n')
                if not ff_running:
                    updated = re.sub(r'user_pref\("network\.proxy\.type",\s*[04]\);',
                                     'user_pref("network.proxy.type", 5);', text)
                    prefs.write_text(updated)
            except OSError:
                pass


def apply_system_proxy(port):
    """Sync GNOME/KDE desktop proxy + systemd user env (HTTP/HTTPS/WSS) so Firefox, Codex & apps work natively."""
    env_file = CONFIG / 'environment.d/90-relay-proxy.conf'
    env_keys = ('HTTP_PROXY', 'HTTPS_PROXY', 'WSS_PROXY', 'WS_PROXY', 'NO_PROXY',
                'http_proxy', 'https_proxy', 'wss_proxy', 'ws_proxy', 'no_proxy')
    try:
        if port:
            url = local(port)
            no_proxy = 'localhost,127.0.0.1,::1,.local'
            lines = [MARK.rstrip('\n')]
            for k in env_keys:
                lines.append(f"{k}={no_proxy if k.lower() == 'no_proxy' else url}")
            write(env_file, '\n'.join(lines) + '\n')
            if shutil.which('systemctl'):
                assigns = [f"{k}={no_proxy if k.lower() == 'no_proxy' else url}" for k in env_keys]
                sp.run(['systemctl', '--user', 'set-environment', *assigns],
                       stdout=sp.DEVNULL, stderr=sp.DEVNULL, timeout=3)
            ensure_firefox_system_proxy()
        else:
            if env_file.is_file() and env_file.read_text(errors='ignore').startswith(MARK):
                env_file.unlink(missing_ok=True)
                if shutil.which('systemctl'):
                    sp.run(['systemctl', '--user', 'unset-environment', *env_keys],
                           stdout=sp.DEVNULL, stderr=sp.DEVNULL, timeout=3)
    except (OSError, sp.SubprocessError):
        pass

    # Standard GNOME/GTK dconf proxy so user's existing Firefox & browsers pick it up automatically.
    try:
        if shutil.which('dconf'):
            marker = ROOT / 'sys-dconf.owned'
            if port:
                contents = ("[/]\nmode='manual'\nuse-same-proxy=true\n"
                            "ignore-hosts=['localhost', '127.0.0.1', '::1']\n"
                            f"[http]\nhost='127.0.0.1'\nport={port}\n"
                            f"[https]\nhost='127.0.0.1'\nport={port}\n")
                r = sp.run(['dconf', 'load', '/system/proxy/'], input=contents.encode(),
                           stdout=sp.DEVNULL, stderr=sp.DEVNULL, timeout=3)
                if r.returncode == 0:
                    write(marker, str(port))
            elif marker.exists():
                sp.run(['dconf', 'load', '/system/proxy/'], input=b"[/]\nmode='none'\n",
                       stdout=sp.DEVNULL, stderr=sp.DEVNULL, timeout=3)
                marker.unlink(missing_ok=True)
    except (OSError, sp.SubprocessError):
        pass

    # KDE Plasma kioslaverc proxy sync (only when kwriteconfig6/5 is available).
    try:
        kwrite = shutil.which('kwriteconfig6') or shutil.which('kwriteconfig5')
        if kwrite and (CONFIG / 'kioslaverc').exists():
            kmarker = ROOT / 'sys-kde.owned'
            if port:
                url = local(port)
                sp.run([kwrite, '--file', 'kioslaverc', '--group', 'Proxy Settings', '--key', 'ProxyType', '1'],
                       stdout=sp.DEVNULL, stderr=sp.DEVNULL, timeout=3)
                sp.run([kwrite, '--file', 'kioslaverc', '--group', 'Proxy Settings', '--key', 'httpProxy', url],
                       stdout=sp.DEVNULL, stderr=sp.DEVNULL, timeout=3)
                sp.run([kwrite, '--file', 'kioslaverc', '--group', 'Proxy Settings', '--key', 'httpsProxy', url],
                       stdout=sp.DEVNULL, stderr=sp.DEVNULL, timeout=3)
                sp.run([kwrite, '--file', 'kioslaverc', '--group', 'Proxy Settings', '--key', 'NoProxyFor', 'localhost,127.0.0.1,::1'],
                       stdout=sp.DEVNULL, stderr=sp.DEVNULL, timeout=3)
                write(kmarker, str(port))
            elif kmarker.exists():
                sp.run([kwrite, '--file', 'kioslaverc', '--group', 'Proxy Settings', '--key', 'ProxyType', '0'],
                       stdout=sp.DEVNULL, stderr=sp.DEVNULL, timeout=3)
                kmarker.unlink(missing_ok=True)
    except (OSError, sp.SubprocessError):
        pass


def browser_environment(port):
    """Firefox uses a process-specific GNOME proxy source, not a second Firefox profile."""
    if not shutil.which('dconf'):
        raise Problem('Установите dconf для управления прокси браузера.')
    private=ROOT/'browser.dconf'
    if not private.exists():
        write(private,'user-db:relay_ai_browser\n')
    if private.is_symlink() or private.read_text()!='user-db:relay_ai_browser\n':
        raise Problem('Не удалось применить сетевые настройки Firefox. Проверьте dconf.')
    env=dict(os.environ,DCONF_PROFILE=str(private),GSETTINGS_BACKEND='dconf')
    for key in ('http_proxy','https_proxy','all_proxy','no_proxy'):
        env.pop(key,None)
        env.pop(key.upper(),None)
    contents="[/]\nmode='none'\n"
    if port:
        contents=("[/]\nmode='manual'\nuse-same-proxy=true\n"
                  "ignore-hosts=['localhost', '127.0.0.1', '::1']\n"
                  f"[http]\nhost='127.0.0.1'\nport={port}\n"
                  f"[https]\nhost='127.0.0.1'\nport={port}\n")
    result=sp.run(['dconf','load','/system/proxy/'],env=env,input=contents.encode(),
                  stderr=sp.PIPE,stdout=sp.DEVNULL,timeout=5)
    if result.returncode:
        raise Problem('Не удалось применить сетевые настройки Firefox. Проверьте dconf.')
    return env

def browser_command(key,port,args):
    exe=binary('firefox')
    if not exe:raise Problem('Приложение не установлено.')
    target=args if key=='firefox' else ['-new-tab','https://'+WEB[key][1]+'/']
    if not target and running('firefox'):target=['-new-tab','about:newtab']
    return [exe,*target],browser_environment(port)

def session_browser():
    for path in Path('/proc').glob('[0-9]*/exe'):
        try:
            if path.readlink().name not in ('firefox','firefox-bin'):continue
            if b'-contentproc' in (path.parent/'cmdline').read_bytes():continue
            if path.parent.stat().st_uid!=os.getuid():continue
            if b'DCONF_PROFILE='+os.fsencode(ROOT/'browser.dconf') in (path.parent/'environ').read_bytes().split(b'\0'):
                return 'managed'
        except OSError:pass
    return 'external' if running('firefox') else 'closed'

def command(key, port, args):
    if key in WEB or key=='firefox':
        return browser_command(key,port,args)
    exe = binary(key)
    if not exe:
        raise Problem('Приложение не найдено.')
    url = local(port)
    env = os.environ.copy()
    for name in ('HTTP_PROXY','HTTPS_PROXY','WSS_PROXY','WS_PROXY','ALL_PROXY','NO_PROXY'):
        env[name] = env[name.lower()] = 'localhost,127.0.0.1,::1,.local' if name == 'NO_PROXY' else url
    env['NODE_USE_ENV_PROXY'] = '1'
    if key=='telegram':
        if args and args!=['--']:
            return [exe,*args],env
        return [exe,'--',f'tg://socks?server={LOCAL}&port={port}'],env
    if key in CLI:
        return [exe, *args], env
    if key not in APPS:
        raise Problem('Неизвестная программа.')
    flags = ['--proxy-server='+url] if key=='discord' else ['--proxy-server='+url,'--disable-quic','--force-webrtc-ip-handling-policy=disable_non_proxied_udp']
    return [exe, *flags, *args], env

def running(key):
    if key not in APPS or key=='telegram':
        return False
    names = {APPS[key][1].lower(), APPS[key][0].lower()}
    for path in Path('/proc').glob('[0-9]*/exe'):
        try:
            if path.readlink().name.lower() in names and b'--type=' not in (path.parent/'cmdline').read_bytes():
                return True
        except OSError:
            continue
    return False

def launch(key, settings):
    if key not in APPS | CLI | WEB:
        raise Problem('Неизвестная программа.')
    if key!='firefox' and running(key):
        raise Problem('Приложение уже запущено. Полностью закройте его, включая трей, и откройте снова.')
    external=(key in WEB or key=='firefox') and session_browser()=='external'
    port = ensure(settings)
    cmd, env = command(key, port, [])
    if key in CLI:
        term = next((t for t in ('foot','kitty','ghostty','alacritty','konsole') if shutil.which(t)), None)
        if not term:
            raise Problem('Не найден терминал. Включите переключатель и запустите команду в Fish.')
        cmd = [term, *([] if term in ('foot','kitty') else ['-e']), *cmd]
    child = sp.Popen(cmd, env=env, cwd=HOME, start_new_session=True, stdin=sp.DEVNULL,
                     stdout=sp.DEVNULL, stderr=sp.DEVNULL)
    time.sleep(.35)
    if child.poll() not in (None, 0):
        raise Problem('Программа завершилась с ошибкой. Проверьте её установку.')
    return bool(external)

def state():
    settings = read(SETTINGS)
    p = settings['proxy'] if settings else None
    items = []
    for group, catalog in [('apps',APPS),('web',WEB),('cli',CLI)]:
        for key in catalog:
            found = bool(binary(key))
            on = key not in WEB and enabled(key)
            if key in ('cursor','dictator','codex-desktop') and not (found or on):
                continue
            label = CLI[key] if key in CLI else catalog[key][0]
            items.append(dict(key=key, name=label, group=group, found=found, on=on,
                              sub=WEB[key][1] if key in WEB else key if key in CLI else ''))
    pref=preferences()
    if pref['profile']:
        pref['profile']={k:pref['profile'][k] for k in ('name','counts','final')}
    is_running = bool(live())
    is_paused = bool(settings and settings.get('paused'))
    if not is_running:
        apply_system_proxy(None)
        if (ROOT/'browser.dconf').exists():
            try:
                browser_environment(None)
            except Exception:
                pass
    saved_status = read(STATUS) if (is_running and not is_paused) else None
    last_ip = saved_status.get('ip', '') if (saved_status and saved_status.get('port') == (settings or {}).get('port')) else ''
    last_ms = saved_status.get('ms', 0) if last_ip else 0
    return dict(items=items, paused=is_paused, running=is_running, prefs=pref | dict(auto=autostart().is_file()),
                backup=(ROOT/'vps.json').is_file(), port=settings['port'] if settings else None,
                name=proxy_label(p), lastIp=last_ip, lastMs=last_ms,
                proxy={k:p[k] for k in ('server','server_port','scheme')} if p else None)

def handle(req):
    settings = read(SETTINGS)
    action = req['action']
    key = req.get('key')
    result = {}
    if action in ('stop','disconnect'):
        if settings:
            write(SETTINGS,json.dumps(settings | {'paused':True}))
        stop()
        if (ROOT/'browser.dconf').exists():browser_environment(None)
        return state()
    if action=='connect':
        if not settings:
            raise Problem('Сначала добавьте прокси.')
        active=settings | {'paused':False}
        try:
            result=probe(ensure(active))
            write(SETTINGS,json.dumps(active))
        except Exception:
            if settings.get('paused'):
                stop()
                if (ROOT/'browser.dconf').exists():browser_environment(None)
            raise
        return state() | result
    if action=='scan':
        return vps.scan(vps.server(req))
    if action=='retry':
        backup=read(ROOT/'vps.json')
        if not backup: raise Problem('Нет сохранённого сервера.')
        result=save(backup,settings)
        return state() | result
    if action=='vps':
        proxy=vps.setup(vps.server(req),req,ROOT)
        result=save(proxy,settings)
    elif action=='preferences':
        configure(req,settings)
    elif action == 'save':
        result = save(parse(req['value'], req['scheme']), settings)
    elif action == 'check':
        try:
            result = probe(ensure(settings))
        except Exception:
            stop()
            if settings:
                write(SETTINGS, json.dumps(settings | {'paused': True}))
            raise
    elif action == 'toggle':
        if req['on']:
            ensure(settings)
        toggle(key, req['on'])
    elif action == 'open':
        result['externalBrowser']=launch(key, settings)
    elif action == 'forget':
        for k in APPS | CLI:
            toggle(k, False)
        stop()
        if (ROOT/'browser.dconf').exists():browser_environment(None)
        SETTINGS.unlink(missing_ok=True)
        (ROOT/'vps.json').unlink(missing_ok=True)
    elif action != 'state':
        raise Problem('Неизвестное действие.')
    return state() | result

def main():
    ROOT.mkdir(mode=0o700, parents=True, exist_ok=True)
    rpc = sys.argv[1:] == ['rpc']
    try:
        with (ROOT/'lock').open('a') as lock:
            fcntl.flock(lock, fcntl.LOCK_EX)
            if sys.argv[1:2]==['copy-vps']:
                compact = len(sys.argv) > 2 and sys.argv[2] == 'compact'
                backup=read(ROOT/'vps.json')
                current=(read(SETTINGS) or {}).get('proxy')
                target=current or backup
                if not target:raise Problem('Нет сохранённого сервера.')
                print(vps_link(target, compact=compact))
                return
            if sys.argv[1:]==['boot']:
                settings=read(SETTINGS)
                if settings:
                    active = settings | {'paused': False}
                    for delay in (0, 3, 6, 10, 15):
                        try:
                            if delay:
                                time.sleep(delay)
                            probe(ensure(active))
                            write(SETTINGS, json.dumps(active))
                            return
                        except Problem:
                            stop()
                            if delay == 15:
                                return
                return
            if rpc:
                print(json.dumps(handle(json.load(sys.stdin))))
                return
            if sys.argv[1:2] != ['run'] or len(sys.argv)<3 or sys.argv[2] not in APPS | CLI | WEB:
                raise Problem('Использование: relay.py run <программа>')
            key = sys.argv[2]
            settings=read(SETTINGS)
            if settings and settings.get('paused') and key in APPS | CLI:
                # A normal launcher must not wake Relay after a manual disconnect.
                exe=binary(key)
                if not exe:raise Problem('Приложение не найдено.')
                if key=='firefox':
                    cmd,env=browser_command(key,None,sys.argv[3:])
                else:
                    cmd,env=[exe,*sys.argv[3:]],os.environ.copy()
            else:
                cmd,env=command(key,ensure(settings),sys.argv[3:])
        os.execvpe(cmd[0], cmd, env)
    except (Problem, OSError, KeyError, ValueError, TypeError, sp.SubprocessError) as exc:
        msg = str(exc) if isinstance(exc, Problem) else 'Ошибка запуска или доступа к файлу. Проверьте зависимости и права.'
        if rpc:
            print(json.dumps(dict(error=msg)))
        else:
            print(msg, file=sys.stderr)
            if sys.argv[2:3] and sys.argv[2] in APPS and shutil.which('notify-send'):
                sp.run(['notify-send','Relay',msg])
            sys.exit(1)

if __name__ == '__main__':
    main()
