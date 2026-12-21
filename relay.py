#!/usr/bin/python3
"""Per-application proxy launcher for Linux. All secrets stay in the backend."""
import fcntl
import base64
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
import time
from urllib.parse import urlsplit, unquote, quote

HERE = Path(__file__).resolve().parent
HOME = Path.home()
CONFIG = Path(os.getenv('XDG_CONFIG_HOME') or HOME / '.config')
DATA = Path(os.getenv('XDG_DATA_HOME') or HOME / '.local/share')
ROOT = CONFIG / 'relay-ai'
SETTINGS = ROOT / 'proxy.json'
PID = ROOT / 'process.json'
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
PROBE = 'https://api.ipify.org'

DIRECT = ['ru', 'su', 'xn--p1ai', 'xn--p1acf', 'xn--80adxhks', 'moscow', 'spb.ru',
          'yandex.com', 'yandex.net', 'yastatic.net', 'yandexcloud.net', 'vk.com',
          'vk.me', 'vk-cdn.net', 'userapi.com', 'mycdn.me', 'okcdn.ru', '2gis.com',
          'avito.st', 'wildberries.com', 'wbbasket.net', 'ozonusercontent.com',
          'tbank.com', 'sberbank.com', 'mailru.com', 'rutube.video', 'ya.cc', 'dzeninfra.ru']
SERVICES = ['chatgpt.com', 'openai.com', 'oaistatic.com', 'oaiusercontent.com', 'openaiapi-site.azureedge.net', 'anthropic.com', 'claude.ai', 'claude.com', 'claudeusercontent.com', 'openrouter.ai', 'ollama.com', 'huggingface.co', 'hf.co', 'antigravity.google', 'googleapis.com', 'google.com', 'gstatic.com', 'googleusercontent.com', 'googlevideo.com', 'youtube.com', 'youtu.be', 'youtube-nocookie.com', 'ytimg.com', 'ggpht.com', 'googleadservices.com', 'doubleclick.net', 'telegram.org', 't.me', 'telegram.me', 'telegra.ph', 'telegram-cdn.org', 'discord.com', 'discordapp.com', 'discord.gg', 'discord.media', 'discordapp.net', 'discordcdn.com', 'discordstatus.com', 'instagram.com', 'cdninstagram.com', 'instagr.am', 'fbcdn.net', 'facebook.com', 'fbsbx.com', 'threads.net', 'whatsapp.com', 'whatsapp.net', 'grok.com', 'x.ai', 'x.com', 'twitter.com', 'twimg.com', 't.co', 'reddit.com', 'redd.it', 'redditmedia.com', 'redditstatic.com', 'perplexity.ai', 'deepseek.com', 'gemini.com', 'github.com', 'githubusercontent.com', 'githubassets.com']
DEFAULTS = dict(bypass=True,direct='',force='',profile=None,selective=True,priority=True)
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
        if settings:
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


def vps_link(proxy):
    der=ssl.PEM_cert_to_DER_cert(proxy['cert'])
    cert=base64.urlsafe_b64encode(der).decode('ascii').rstrip('=')
    auth=quote(proxy['username'],safe='')+':'+quote(proxy['password'],safe='')
    return f"https://{auth}@{proxy['server']}:{proxy['server_port']}#relay-cert={cert}"

def parse(value, default='http'):
    value = value.strip()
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
    # PAC handles the browser's early DIRECT decision. Geo groups run in the proxy.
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
    }""".replace('PORT',str(port)).replace('FORCED',json.dumps(force+['api.ipify.org'])).replace('BYPASS',json.dumps(direct+bypass)).replace('SITES',json.dumps(SERVICES))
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

def start(proxy, port):
    if proxy['server'] in ('localhost', LOCAL) and proxy['server_port'] == port:
        raise Problem('Адрес совпадает с локальным портом Relay.')
    args=[HERE/'relay-net']
    payload=config(proxy,port)
    try:
        proc = sp.Popen(args,
                        stdin=sp.PIPE, stdout=sp.DEVNULL, stderr=sp.DEVNULL, start_new_session=True)
    except FileNotFoundError:
        raise Problem('Сетевой модуль не установлен.')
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
    return port

def probe(port):
    begin = time.monotonic()
    res = sp.run(['/usr/bin/curl', '-q', '--fail', '--silent', '--max-time', '10',
                  '--max-filesize', '128', '--noproxy', '', '--proxy', local(port), PROBE],
                 stdout=sp.PIPE, stderr=sp.DEVNULL)
    if not res.returncode:
        try:
            return dict(ip=str(ipaddress.ip_address(res.stdout.decode().strip())),
                        ms=round((time.monotonic()-begin)*1000))
        except ValueError:
            pass
    raise Problem('Нет ответа от ipify. Проверьте тип прокси, адрес, логин и пароль.')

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
        if old:
            ensure(old)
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

def command(key, port, args):
    exe = binary(key)
    if not exe:
        raise Problem('Приложение не найдено.')
    url = local(port)
    env = os.environ.copy()
    for name in ('HTTP_PROXY','HTTPS_PROXY','ALL_PROXY','NO_PROXY'):
        env[name] = env[name.lower()] = 'localhost,127.0.0.1,::1,.local' if name == 'NO_PROXY' else url
    env['NODE_USE_ENV_PROXY'] = '1'
    if key=='telegram':
        if args and args!=['--']:
            return [exe,*args],env
        return [exe,'--',f'tg://socks?server={LOCAL}&port={port}'],env
    if key in WEB or key=='firefox':
        folder = DATA / 'relay-ai/firefox' / key
        prefs = {'network.proxy.type': 1, 'network.proxy.http': LOCAL, 'network.proxy.http_port': port,
                 'network.proxy.ssl': LOCAL, 'network.proxy.ssl_port': port,
                 'network.proxy.failover_direct': False, 'network.proxy.no_proxies_on': 'localhost, 127.0.0.1, ::1',
                 'network.trr.mode': 5, 'network.dns.disablePrefetch': True, 'network.prefetch-next': False,
                 'media.peerconnection.ice.proxy_only': True, 'browser.shell.checkDefaultBrowser': False,
                 'browser.aboutwelcome.enabled': False, 'browser.startup.page': 0}
        pref=preferences()
        if pref['selective'] and not pref['profile']:
            prefs.update({'network.proxy.type':2,'network.proxy.autoconfig_url':url+'/proxy.pac'})
        write(folder/'user.js', ''.join(f'user_pref("{k}", {json.dumps(v)});\n' for k,v in prefs.items()))
        target=args or ['about:blank'] if key=='firefox' else ['-new-window','https://'+WEB[key][1]+'/']
        return [exe, '-profile', str(folder), *target], env
    if key in CLI:
        return [exe, *args], env
    if key not in APPS:
        raise Problem('Неизвестная программа.')
    flags = ['--proxy-server='+url,'--disable-quic','--force-webrtc-ip-handling-policy=disable_non_proxied_udp']
    pref=preferences()
    if pref['selective'] and not pref['profile']:
        flags[0]='--proxy-pac-url='+url+'/proxy.pac'
    return [exe, *flags, *args], env

def running(key):
    if key not in APPS or key in ('telegram','firefox'):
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
    if running(key):
        raise Problem('Приложение уже запущено. Полностью закройте его, включая трей, и откройте снова.')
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
    return dict(items=items, prefs=pref | dict(auto=autostart().is_file()),
                backup=(ROOT/'vps.json').is_file(), port=settings['port'] if settings else None, proxy={k:p[k] for k in ('server','server_port','scheme')} if p else None)

def handle(req):
    settings = read(SETTINGS)
    action = req['action']
    key = req.get('key')
    result = {}
    if action=='stop':
        stop()
        return state()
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
        result = probe(ensure(settings))
    elif action == 'toggle':
        if req['on']:
            ensure(settings)
        toggle(key, req['on'])
    elif action == 'open':
        launch(key, settings)
    elif action == 'forget':
        for k in APPS | CLI:
            toggle(k, False)
        stop()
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
            if sys.argv[1:]==['copy-vps']:
                backup=read(ROOT/'vps.json')
                if not backup:raise Problem('Нет сохранённого сервера.')
                print(vps_link(backup))
                return
            if sys.argv[1:]==['boot']:
                settings=read(SETTINGS)
                if settings:
                    for delay in (0,3,7,15):
                        try:
                            time.sleep(delay)
                            ensure(settings)
                            return
                        except Problem:
                            if delay==15:
                                raise
                return
            if rpc:
                print(json.dumps(handle(json.load(sys.stdin))))
                return
            if sys.argv[1:2] != ['run'] or len(sys.argv)<3 or sys.argv[2] not in APPS | CLI | WEB:
                raise Problem('Использование: relay.py run <программа>')
            key = sys.argv[2]
            cmd, env = command(key, ensure(read(SETTINGS)), sys.argv[3:])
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
