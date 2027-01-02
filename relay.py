#!/usr/bin/python3
"""Linux backend for Relay: supervised Go core, safe system proxy lease, app/site launcher."""
import base64
from collections import deque
import fcntl
import hashlib
import ipaddress
import json
import os
from pathlib import Path
import re
import select
import shutil
import signal
import socket
import ssl
import subprocess as sp
import sys
import tempfile
import time
from urllib.parse import quote, unquote, urlsplit

import proxy_lease
import vps
from vps import Problem

HERE = Path(__file__).resolve().parent
HOME = Path.home()
CONFIG = Path(os.getenv('XDG_CONFIG_HOME') or HOME / '.config')
DATA = Path(os.getenv('XDG_DATA_HOME') or HOME / '.local/share')
ROOT = CONFIG / 'relay-ai'
SETTINGS = ROOT / 'proxy.json'
STATUS = ROOT / 'status.json'
PID = ROOT / 'process.json'
REDIRECT_HELPER = Path('/usr/lib/relay-ai/tcp_redirect.py')
RELAY_LINK_PREFIX = 'relay://v1/'
LABEL_DIGESTS = {
    'JBEhA-ZvP8PFxwTymu8XfiGwd3TwTfprb0v2Ehk-VUQ',
    '5LYLZDgxxuTMRZlWlu7fcb8LEFjc7Q18qT2SNyWSPQw',
}
LOCAL = '127.0.0.1'
MARK = '# Managed by Relay AI\n'

# Desktop apps and auto-detected terminal CLI tools.
APPS = {
    'chatgpt': ('ChatGPT', ('chatgpt',)),
    'claude-desktop': ('Claude', ('claude-desktop',)),
    'antigravity': ('Antigravity', ('antigravity-ide', 'antigravity')),
    'telegram': ('Telegram', ('Telegram', 'telegram-desktop')),
    'discord': ('Discord', ('discord', 'discord-canary', 'discord-ptb', 'vesktop')),
    'firefox': ('Firefox', ('firefox', 'firefox-developer-edition')),
    'cursor': ('Cursor', ('cursor',)),
    'codex-desktop': ('Codex', ('codex-desktop',)),
    'dictator': ('Dictator', ('dictator',)),
}
CLI_APPS = {
    'codex': ('Codex CLI', ('codex',)),
    'claude': ('Claude Code', ('claude',)),
    'agy': ('Antigravity CLI', ('agy',)),
    'gemini-cli': ('Gemini CLI', ('gemini',)),
}
CLI_KEYS = set(CLI_APPS)
OPTIONAL_APPS = {'codex-desktop', 'dictator'}
OPTIONAL_CLI = {'agy', 'gemini-cli'}
FLATPAK_IDS = {
    'telegram': ('org.telegram.desktop',),
    'discord': ('com.discordapp.Discord', 'dev.vencord.Vesktop'),
    'firefox': ('org.mozilla.firefox',),
}
OPT_CANDIDATES = {
    'claude-desktop': (
        Path('/opt/Claude/claude-desktop'),
        Path('/opt/claude-desktop/claude-desktop'),
    ),
    'antigravity': (
        Path('/opt/antigravity-ide/antigravity-ide'),
        Path('/opt/Antigravity/antigravity'),
    ),
    'cursor': (
        Path('/opt/cursor/cursor'),
        Path('/opt/Cursor/cursor'),
    ),
    'telegram': (
        Path('/opt/Telegram/Telegram'),
        Path('/opt/telegram/Telegram'),
    ),
}

WEB = {
    'openai': ('ChatGPT', 'chatgpt.com'),
    'anthropic': ('Claude', 'claude.ai'),
    'gemini': ('Gemini', 'gemini.google.com'),
    'webtelegram': ('Telegram', 'web.telegram.org'),
    'webdiscord': ('Discord', 'discord.com/app'),
    'youtube': ('YouTube', 'www.youtube.com'),
    'facebook': ('Facebook', 'www.facebook.com'),
    'messenger': ('Messenger', 'www.messenger.com'),
    'instagram': ('Instagram', 'www.instagram.com'),
    'perplexity': ('Perplexity', 'www.perplexity.ai'),
    'grok': ('Grok', 'grok.com'),
    'deepseek': ('DeepSeek', 'chat.deepseek.com'),
    'x': ('X', 'x.com'),
    'reddit': ('Reddit', 'www.reddit.com'),
}

PROBE = 'http://api.ipify.org/'

DIRECT = json.loads((HERE / 'direct-domains.json').read_text(encoding='utf-8'))
LOCAL_HOSTS = (HERE / 'local-hosts.txt').read_text(encoding='ascii').strip()
META_DOMAINS = (
    'facebook.com',
    'messenger.com',
    'fbcdn.net',
    'fbsbx.com',
    'fb.com',
    'fb.me',
    'facebook.net',
    'meta.com',
    'm.me',
    'tfbnw.net',
    'workplace.com',
    'accountkit.com',
)
_META_DOMAIN_SET = frozenset(META_DOMAINS)


def _is_meta_domain(name):
    host = (name or '').strip().lower().strip('.')
    while host:
        if host in _META_DOMAIN_SET:
            return True
        if '.' not in host:
            break
        host = host.split('.', 1)[1]
    return False

DEFAULTS = dict(
    system=True,
    transparent=False,
    telegram=True,
    discordVoice=False,
    direct='',
)


def preferences():
    saved = read(ROOT / 'routes.json') or {}
    return {key: saved.get(key, default) for key, default in DEFAULTS.items()}


def domains(value):
    items = []
    for item in re.split(r'[,;\s]+', (value or '').strip()):
        if not item:
            continue
        try:
            item = item.lower().removeprefix('*.').strip('.').encode('idna').decode()
            if 'xn--' in item:
                item.encode('ascii').decode('idna')
        except UnicodeError:
            raise Problem('Проверьте доменное имя.') from None
        if not re.fullmatch(r'[a-z0-9-]+(?:\.[a-z0-9-]+)*', item) or len(item) > 253:
            raise Problem('Укажите домены без протокола и пути, через пробел или запятую.')
        if item not in items:
            items.append(item)
    return items


def autostart():
    return CONFIG / 'autostart/relay-ai.desktop'


def set_autostart(enabled):
    path = autostart()
    if path.is_symlink() or (path.exists() and not path.read_text(errors='ignore').startswith(MARK)):
        raise Problem('Ярлык автозапуска уже занят.')
    if enabled:
        write(
            path,
            MARK + f'[Desktop Entry]\nType=Application\nName=Relay\nExec=/usr/bin/python3 "{HERE}/tray.py" boot\nTerminal=false\n',
        )
    else:
        path.unlink(missing_ok=True)


def _discord_voice_script():
    for candidate in (HERE / 'discord-voice-zapret.sh', HERE / 'packaging/discord-voice-zapret.sh'):
        if candidate.is_file():
            return candidate
    return None


def discord_voice_available():
    return bool((shutil.which('nfqws') or shutil.which('nfqws2')) and _discord_voice_script())


def discord_voice_active():
    pidfile = Path('/run/relay-discord-voice.pid')
    if not pidfile.is_file():
        return False
    try:
        pid = int(pidfile.read_text().strip())
        exe = (Path('/proc') / str(pid) / 'exe').readlink().name
        return exe in ('nfqws', 'nfqws2')
    except (OSError, ValueError):
        return False


def set_discord_voice(enabled):
    script = _discord_voice_script()
    if enabled and not (shutil.which('nfqws') or shutil.which('nfqws2')):
        raise Problem('Для Discord Voice установите zapret (nfqws) и nftables.')
    if not script:
        raise Problem('Скрипт Discord Voice не найден.')
    if not enabled and not discord_voice_active():
        return
    if os.geteuid() == 0:
        cmd = [str(script), 'start' if enabled else 'stop']
    else:
        pkexec = shutil.which('pkexec')
        if not pkexec:
            raise Problem('Нужен polkit (pkexec) для управления Discord Voice.')
        cmd = [pkexec, str(script), 'start' if enabled else 'stop']
    res = sp.run(cmd, stdout=sp.PIPE, stderr=sp.PIPE, timeout=30)
    if res.returncode != 0:
        raise Problem('Не удалось переключить Discord Voice. Проверьте права и nfqws.')


def cleanup_legacy_hooks():
    """Remove any leftover v1.1.0 '# Managed by Relay AI' desktop/Fish wrappers without touching user files."""
    removed = 0
    for folder, suffix in ((DATA / 'applications', '.desktop'), (CONFIG / 'fish/functions', '.fish')):
        if not folder.is_dir():
            continue
        for entry in folder.iterdir():
            if entry.suffix != suffix or entry.is_symlink() or not entry.is_file():
                continue
            try:
                if entry.read_bytes().startswith(MARK.encode()):
                    entry.unlink(missing_ok=True)
                    removed += 1
            except OSError:
                pass
    for legacy in (ROOT / 'browser.dconf', CONFIG / 'dconf/relay_ai_browser'):
        try:
            if legacy.exists() and not legacy.is_symlink():
                legacy.unlink(missing_ok=True)
        except OSError:
            pass
    if removed and shutil.which('update-desktop-database'):
        try:
            sp.run(['update-desktop-database', str(DATA / 'applications')],
                   stdout=sp.DEVNULL, stderr=sp.DEVNULL, timeout=5)
        except (OSError, sp.SubprocessError):
            pass


def configure_where(req, settings):
    old = preferences()
    new = dict(old)
    if 'auto' in req:
        set_autostart(bool(req['auto']))
    if 'system' in req:
        new['system'] = bool(req['system'])
    if 'transparent' in req:
        new['transparent'] = bool(req['transparent'])
        if new['transparent'] and not redirect_available():
            raise Problem('Установите пакет Relay для Arch, nftables и polkit.')
    if 'telegram' in req:
        new['telegram'] = bool(req['telegram'])
    if 'discordVoice' in req:
        want_dv = bool(req['discordVoice'])
        set_discord_voice(want_dv)
        new['discordVoice'] = want_dv
    save_routes(old, new, settings)


def configure(req, settings):
    if 'auto' in req:
        set_autostart(bool(req['auto']))
    old = preferences()
    new = dict(old, direct=', '.join(domains(req['direct'])))
    if 'system' in req:
        new['system'] = bool(req['system'])
    if 'telegram' in req:
        new['telegram'] = bool(req['telegram'])
    save_routes(old, new, settings)


def redirect_available():
    return REDIRECT_HELPER.is_file() and all(shutil.which(x) for x in ('pkexec', 'nft', 'systemd-run'))


def redirect_enabled(pref):
    return pref['system'] and pref['transparent']


def save_routes(old, new, settings):
    if new == old:
        return
    path = ROOT / 'routes.json'
    write(path, json.dumps(new))
    current = live()
    if not current or not settings or settings.get('paused'):
        return
    try:
        if redirect_enabled(old) != redirect_enabled(new):
            stop()
            ensure(settings)
        else:
            if old['direct'] != new['direct']:
                with socket.socket(socket.AF_UNIX) as control:
                    control.settimeout(4)
                    control.connect(str(ROOT / 'routes.sock'))
                    if control.recv(1) != b'1':
                        raise Problem('Не удалось обновить правила.')
            if old['system'] != new['system']:
                apply_system_proxy(current['port'] if new['system'] else None)
    except Exception:
        write(path, json.dumps(old))
        stop()
        ensure(settings)
        raise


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
        der = ssl.PEM_cert_to_DER_cert(proxy['cert'])
        pin_raw = hashlib.sha256(der).digest()
        cert = base64.urlsafe_b64encode(pin_raw).decode('ascii').rstrip('=')
    elif proxy.get('pin'):
        cert = proxy['pin']
        try:
            pin_raw = base64.urlsafe_b64decode(cert + '=' * (-len(cert) % 4))
            if len(pin_raw) != 32:
                pin_raw = None
        except ValueError:
            pin_raw = None
    if compact and pin_raw and proxy.get('scheme') == 'https' and proxy.get('username') == 'relay':
        try:
            ip_bytes = socket.inet_aton(proxy['server'])
            pw = proxy['password']
            if re.fullmatch(r'[A-Za-z0-9_-]{43}', pw):
                key_bytes = base64.urlsafe_b64decode(pw + '=')
                if len(key_bytes) == 32 and base64.urlsafe_b64encode(key_bytes).decode('ascii').rstrip('=') == pw:
                    packed = ip_bytes + int(proxy['server_port']).to_bytes(2, 'big') + key_bytes + pin_raw
                    return RELAY_LINK_PREFIX + base64.urlsafe_b64encode(packed).decode('ascii').rstrip('=')
        except OSError:
            pass
    auth = (quote(proxy['username'], safe='') + ':' + quote(proxy['password'], safe='') + '@') if proxy.get('username') else ''
    host = f"[{proxy['server']}]" if ':' in proxy['server'] else proxy['server']
    return f"{proxy['scheme']}://{auth}{host}:{proxy['server_port']}" + (f'#pin={cert}' if cert else '')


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
        cert = None
        pin = None
        if '#pin=' in body:
            body, encoded = body.rsplit('#pin=', 1)
            if scheme != 'https' or not re.fullmatch(r'[A-Za-z0-9_-]{43}', encoded):
                raise ValueError
            pin = base64.urlsafe_b64decode(encoded + '=')
            if base64.urlsafe_b64encode(pin).decode().rstrip('=') != encoded:
                raise ValueError
        if '#relay-cert=' in body:
            body, encoded = body.rsplit('#relay-cert=', 1)
            if pin is not None or scheme != 'https' or not re.fullmatch(r'[A-Za-z0-9_-]+', encoded):
                raise ValueError
            der = base64.urlsafe_b64decode(encoded + '=' * (-len(encoded) % 4))
            ssl.SSLContext(ssl.PROTOCOL_TLS_CLIENT).load_verify_locations(cadata=der)
            cert = ssl.DER_cert_to_PEM_cert(der)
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
        if password and not user or re.search(r'[\x00-\x1f\x7f]', user + password):
            raise ValueError
        if scheme == 'socks5' and max(len(user.encode()), len(password.encode())) > 255:
            raise ValueError
        result = dict(scheme=scheme, server=host, server_port=url.port, username=user, password=password)
        if pin:
            result['pin'] = base64.urlsafe_b64encode(pin).decode('ascii').rstrip('=')
        if cert:
            result['cert'] = cert
        return result
    except (ValueError, UnicodeError, ssl.SSLError):
        raise Problem('Проверьте адрес, порт (1–65535) и данные входа.') from None


def write(path, data, exclusive=False):
    path.parent.mkdir(parents=True, exist_ok=True)
    fd, tmp_name = tempfile.mkstemp(dir=path.parent)
    try:
        os.fchmod(fd, 0o600)
        with os.fdopen(fd, 'wb') as tmp:
            tmp.write(data.encode('utf-8'))
        if exclusive:
            os.link(tmp_name, path)
        else:
            os.replace(tmp_name, path)
    finally:
        Path(tmp_name).unlink(missing_ok=True)


def read(path):
    if not path.exists():
        return None
    try:
        return json.loads(path.read_text(encoding='utf-8'))
    except ValueError:
        raise Problem('Не удалось прочитать ' + path.name) from None


def free_port():
    with socket.socket() as sock:
        sock.bind((LOCAL, 0))
        return sock.getsockname()[1]


def config(proxy, port, pref=None):
    pref = pref or preferences()
    bypass = [name for name in (DIRECT + domains(pref['direct'])) if not _is_meta_domain(name)]
    bypass += [name.encode('ascii').decode('idna') for name in bypass if 'xn--' in name]
    rules = [dict(suffix=bypass, regex=[LOCAL_HOSTS], action='direct')]
    pac = (
        'var meta=' + json.dumps(dict.fromkeys(META_DOMAINS, 1), separators=(',', ':')) + ';'
        'var direct=' + json.dumps(dict.fromkeys(bypass, 1), separators=(',', ':')) + ';'
        'function FindProxyForURL(url,host) {'
        r'host=host.toLowerCase().replace(/[\u3002\uff0e\uff61]/g,".").replace(/^\[|\]$|[.]$/g,"");'
        'if(/' + LOCAL_HOSTS + '/.test(host))return "DIRECT";'
        'var cur=host;while(cur){if(Object.prototype.hasOwnProperty.call(meta,cur))return "PROXY 127.0.0.1:' + str(port) + '";'
        'var mp=cur.indexOf(".");if(mp<0)break;cur=cur.substring(mp+1);}'
        '/*relay-geo*/while(host){if(Object.prototype.hasOwnProperty.call(direct,host))return "DIRECT";'
        'var pos=host.indexOf(".");if(pos<0)break;host=host.substring(pos+1);}'
        'return "PROXY 127.0.0.1:' + str(port) + '";}'
    )
    return dict(port=port, proxy=proxy, rules=rules, pac=pac, gameBypass=True, geoProfile=True, strategy='AsIs', final='proxy')


def local(port):
    return f'http://{LOCAL}:{port}'


def process(pid):
    path = Path('/proc') / str(pid)
    return dict(
        pid=pid,
        start=(path / 'stat').read_text().rsplit(')', 1)[1].split()[19],
        exe=str((path / 'exe').readlink()),
    )


def _matches_entry(entry, allowed_exes=None):
    try:
        if not (isinstance(entry, dict) and isinstance(entry.get('pid'), int) and entry['pid'] > 1):
            return False
        if allowed_exes and entry.get('exe') not in allowed_exes:
            return False
        return process(entry['pid']) == entry
    except OSError:
        return False


def matches(entry):
    return _matches_entry(entry, {str(HERE / 'relay-net')})


def live():
    record = read(PID)
    if not record or record.get('cached_http'):
        return None
    sup = record.get('supervisor')
    if sup and _matches_entry(sup):
        return record
    children = record.get('children')
    if children and all(map(matches, children)):
        return record
    return None


def _kill_entry(entry, allowed_exes=None, wait_sec=2.0):
    if not _matches_entry(entry, allowed_exes):
        return
    pid = entry['pid']
    try:
        os.kill(pid, signal.SIGTERM)
        deadline = time.monotonic() + wait_sec
        while time.monotonic() < deadline:
            if not _matches_entry(entry, allowed_exes):
                return
            time.sleep(0.025)
        os.kill(pid, signal.SIGKILL)
        for _ in range(40):
            if not _matches_entry(entry, allowed_exes):
                return
            time.sleep(0.025)
    except ProcessLookupError:
        pass


def apply_system_proxy(port, extra_port=0):
    if port:
        proxy_lease.apply(ROOT, CONFIG, HOME, port, firefox_running=running('firefox'),
                          desktop_only=redirect_enabled(preferences()))
    else:
        saved = read(SETTINGS) or {}
        target_port = extra_port or int(saved.get('port') or 0)
        try:
            proxy_lease.restore_system(ROOT, CONFIG, extra_port=target_port, firefox_running=running('firefox'))
        except OSError as exc:
            raise Problem('Не удалось восстановить системный прокси. Повторите отключение.') from exc


def stop(keep_http=False):
    record = read(PID) or {}
    if keep_http and record.get('cached_http'):
        return
    rec_port = int(record.get('port') or 0)
    lease = read(ROOT / 'proxy-lease.json') if keep_http and live() and _any_owner_alive(ROOT) else None
    apply_system_proxy(None, extra_port=rec_port)
    sup = record.get('supervisor')
    if sup:
        _kill_entry(sup)
    for entry in record.get('children', []):
        _kill_entry(entry, {str(HERE / 'relay-net')}, wait_sec=1.5)
    PID.unlink(missing_ok=True)
    STATUS.unlink(missing_ok=True)
    if lease and proxy_lease.restored_direct(CONFIG, lease, rec_port):
        try:
            start(None, rec_port, watch_owners=True, cached_http=True)
        except (Problem, OSError):
            # Desktop restoration already succeeded. Never re-enable the upstream.
            pass


def _is_tray_alive(root):
    lock_path = root / 'tray.lock'
    if not lock_path.is_file():
        return False
    try:
        with lock_path.open('r+') as f:
            try:
                fcntl.flock(f, fcntl.LOCK_EX | fcntl.LOCK_NB)
                fcntl.flock(f, fcntl.LOCK_UN)
                return False
            except BlockingIOError:
                return True
    except OSError:
        return False


def _is_ui_alive(root):
    ui_path = root / 'ui.pid'
    if not ui_path.is_file():
        return False
    try:
        entry = json.loads(ui_path.read_text(encoding='utf-8'))
        if not (isinstance(entry, dict) and isinstance(entry.get('pid'), int) and entry['pid'] > 1):
            return False
        cur = process(entry['pid'])
        return cur['start'] == str(entry.get('start'))
    except (OSError, ValueError):
        return False


def _any_owner_alive(root):
    return _is_tray_alive(root) or _is_ui_alive(root)


def _spawn_managed_core(core_bin, payload, log_path, scoped=False, cached_http=False):
    """Keep stdin open as a lease and wait for a verified port."""
    log_path.parent.mkdir(parents=True, exist_ok=True)
    log_file = os.fdopen(
        os.open(log_path, os.O_WRONLY | os.O_CREAT | os.O_TRUNC | os.O_NOFOLLOW, 0o600),
        'wb',
    )
    try:
        cmd = [str(core_bin), 'cached-http' if cached_http else 'managed']
        if scoped:
            cmd = ['systemd-run', '--user', '--scope', '--quiet', '--slice=relayai.slice', *cmd]
        proc = sp.Popen(
            cmd,
            stdin=sp.PIPE,
            stdout=sp.PIPE,
            stderr=log_file,
            start_new_session=True,
        )
    except FileNotFoundError:
        raise Problem('Сетевой модуль не установлен.') from None
    finally:
        try:
            log_file.close()
        except OSError:
            pass
    try:
        proc.stdin.write((json.dumps(payload) + '\n').encode('utf-8'))
        proc.stdin.flush()
        port = payload['port']
        expected = f'READY {port}'.encode('ascii')
        deadline = time.monotonic() + 4.5
        buf = b''
        fd = proc.stdout.fileno()
        while time.monotonic() < deadline:
            if proc.poll() is not None:
                break
            rem = max(0.02, deadline - time.monotonic())
            ready, _, _ = select.select([fd], [], [], min(0.15, rem))
            if not ready:
                continue
            chunk = os.read(fd, 256)
            if not chunk:
                break
            buf += chunk
            if b'\n' in buf:
                line = buf.split(b'\n', 1)[0].strip()
                if line == expected and proc.poll() is None:
                    return proc
                break
        raise Problem('Не удалось запустить прокси. Проверьте конфигурацию и локальный порт.')
    except BaseException:
        proc.stdout.close()
        try:
            if proc.stdin:
                proc.stdin.close()
        except OSError:
            pass
        proc.terminate()
        try:
            proc.wait(timeout=1.5)
        except sp.TimeoutExpired:
            proc.kill()
            proc.wait()
        raise


def _close_managed_core(proc):
    if proc is None:
        return
    proc.stdout.close()
    try:
        if proc.stdin:
            proc.stdin.close()
    except OSError:
        pass
    try:
        proc.wait(timeout=1.5)
    except sp.TimeoutExpired:
        try:
            proc.terminate()
            proc.wait(timeout=1.0)
        except sp.TimeoutExpired:
            proc.kill()
            proc.wait()


def _redirect(port):
    if not redirect_available():
        raise Problem('Установите пакет Relay для Arch, nftables и polkit.')
    helper = sp.Popen(['/usr/bin/pkexec', str(REDIRECT_HELPER), str(port)],
                      stdin=sp.PIPE, stdout=sp.PIPE, stderr=sp.DEVNULL)
    with helper.stdout:
        if select.select([helper.stdout], [], [], 90)[0] and helper.stdout.readline() == b'READY\n':
            return helper
    helper.stdin.close()
    raise Problem('Не удалось включить перенаправление TCP. Проверьте разрешение и nftables.')


def _reload_routes(core, payload):
    updated = config(None, payload['port'])
    data = b'routes ' + json.dumps(updated).encode() + b'\n'
    if len(data) >= 4 << 20:
        return False
    core.stdin.write(data)
    core.stdin.flush()
    if not select.select([core.stdout], [], [], 3)[0] or core.stdout.readline() != b'ROUTES OK\n':
        return False
    updated.pop('proxy')
    payload.update(updated)
    return True


def _run_supervisor():
    """Long-lived daemon supervisor that owns `relay-net managed`, restarts on crash, and cleans up on exit."""
    spec = json.loads(sys.stdin.read())
    # Double-fork so the caller can wait() immediately with zero zombie processes or ResourceWarnings.
    if os.fork() > 0:
        os._exit(0)
    os.setsid()
    if os.fork() > 0:
        os._exit(0)

    payload = spec['payload']
    cached_http = bool(spec.get('cached_http'))
    root = Path(spec['root'])
    config_dir = Path(spec['config'])
    pid_path = Path(spec['pid_file'])
    status_path = Path(spec['status_file'])
    core_bin = Path(spec['core_bin'])
    watch_owners = bool(spec.get('watch_owners', False))
    owner_grace = float(spec.get('owner_grace', 1.2))
    log_path = root / 'relay-net.log'
    port = int(payload['port'])

    shutting_down = False
    network_refresh = False

    def on_term(_sig, _frame):
        nonlocal shutting_down
        shutting_down = True

    def on_usr1(_sig, _frame):
        nonlocal network_refresh
        network_refresh = True

    signal.signal(signal.SIGTERM, on_term)
    signal.signal(signal.SIGINT, on_term)
    signal.signal(signal.SIGUSR1, on_usr1)

    core = redirect = None
    control = socket.socket(socket.AF_UNIX)
    control_path = root / 'routes.sock'
    try:
        control_path.unlink(missing_ok=True)
        control.bind(str(control_path))
        control.listen(1)
        core = _spawn_managed_core(core_bin, payload, log_path, cached_http=cached_http)
        if payload.get('transparent'):
            redirect = _redirect(port)
        write(
            pid_path,
            json.dumps(dict(port=port, supervisor=process(os.getpid()), children=[process(core.pid)],
                            cached_http=cached_http)),
        )
        sys.stdout.write(f'READY {port}\n')
        sys.stdout.flush()
    except BaseException as exc:
        if redirect:
            redirect.stdin.close()
        _close_managed_core(core)
        control_path.unlink(missing_ok=True)
        sys.stdout.write(f'ERR {exc}\n')
        sys.stdout.flush()
        sys.exit(1)

    # Detach stdio from parent so RPC call finishes cleanly.
    try:
        devnull = os.open(os.devnull, os.O_RDWR)
        os.dup2(devnull, 0)
        os.dup2(devnull, 1)
        os.dup2(devnull, 2)
        os.close(devnull)
    except OSError:
        pass

    restart_times = deque()
    owner_lost_at = None
    try:
        while not shutting_down:
            if redirect and redirect.poll() is not None:
                break
            if watch_owners:
                if _any_owner_alive(root):
                    owner_lost_at = None
                else:
                    now = time.monotonic()
                    if owner_lost_at is None:
                        owner_lost_at = now
                    elif now - owner_lost_at >= owner_grace:
                        break
            if network_refresh and not cached_http:
                network_refresh = False
                if core and core.poll() is None and core.stdin:
                    try:
                        core.stdin.write(b'network\n')
                        core.stdin.flush()
                    except OSError:
                        pass
            if core.poll() is not None:
                if shutting_down or cached_http:
                    break
                now = time.monotonic()
                while restart_times and now - restart_times[0] > 60.0:
                    restart_times.popleft()
                if len(restart_times) >= 5:
                    break
                restart_times.append(now)
                time.sleep(0.35)
                if shutting_down:
                    break
                try:
                    core = _spawn_managed_core(core_bin, payload, log_path)
                    write(
                        pid_path,
                        json.dumps(dict(port=port, supervisor=process(os.getpid()), children=[process(core.pid)])),
                    )
                except BaseException:
                    break
            if select.select([control], [], [], 0.1)[0]:
                conn, _ = control.accept()
                with conn:
                    try:
                        conn.sendall(b'1' if not cached_http and _reload_routes(core, payload) else b'0')
                    except (OSError, ValueError, Problem):
                        pass
    finally:
        control.close()
        if redirect:
            redirect.stdin.close()
            try:
                redirect.wait(timeout=1)
            except sp.TimeoutExpired:
                pass
        _close_managed_core(core)
        try:
            current = read(pid_path)
            if current and (current.get('supervisor') or {}).get('pid') == os.getpid():
                control_path.unlink(missing_ok=True)
                pid_path.unlink(missing_ok=True)
                status_path.unlink(missing_ok=True)
                if not cached_http:
                    proxy_lease.restore_system(root, config_dir, extra_port=port, firefox_running=running('firefox'))
        except Exception:
            pass


def start(proxy, port, watch_owners=None, owner_grace=1.2, *, cached_http=False):
    """Start supervised `relay-net managed` and wait for verified `READY <port>`."""
    if not cached_http and proxy['server'] in ('localhost', LOCAL) and proxy['server_port'] == port:
        raise Problem('Адрес совпадает с локальным портом Relay.')
    core_bin = HERE / 'relay-net'
    if not core_bin.is_file():
        raise Problem('Сетевой модуль не установлен.')
    if watch_owners is None:
        watch_owners = _any_owner_alive(ROOT)
    spec = dict(
        payload=dict(port=port) if cached_http else config(proxy, port),
        cached_http=cached_http,
        root=str(ROOT),
        config=str(CONFIG),
        pid_file=str(PID),
        status_file=str(STATUS),
        core_bin=str(core_bin),
        watch_owners=bool(watch_owners),
        owner_grace=float(owner_grace),
    )
    cmd = [sys.executable, str(HERE / 'relay.py'), 'supervise']
    capture = not cached_http and redirect_enabled(preferences())
    if capture:
        if not redirect_available():
            raise Problem('Установите пакет Relay для Arch, nftables и polkit.')
        spec['payload']['transparent'] = True
        cmd = ['systemd-run', '--user', '--scope', '--quiet', '--slice=relayai.slice', *cmd]
    proc = sp.Popen(
        cmd,
        stdin=sp.PIPE,
        stdout=sp.PIPE,
        stderr=sp.DEVNULL,
        start_new_session=True,
    )
    try:
        proc.stdin.write(json.dumps(spec).encode('utf-8'))
        proc.stdin.close()
        expected = f'READY {port}'.encode('ascii')
        deadline = time.monotonic() + (100 if capture else 6)
        buf = b''
        fd = proc.stdout.fileno()
        while time.monotonic() < deadline:
            rem = max(0.02, deadline - time.monotonic())
            ready, _, _ = select.select([fd], [], [], min(0.15, rem))
            if not ready:
                continue
            chunk = os.read(fd, 512)
            if not chunk:
                break
            buf += chunk
            if b'\n' in buf:
                line = buf.split(b'\n', 1)[0].strip()
                if capture and line.startswith(b'ERR '):
                    raise Problem('Не удалось включить перенаправление TCP. Проверьте разрешение и nftables.')
                if line == expected:
                    proc.stdout.close()
                    try:
                        proc.wait(timeout=2.0)
                    except sp.TimeoutExpired:
                        pass
                    return proc
                break
        raise Problem('Не удалось запустить прокси. Проверьте конфигурацию и локальный порт.')
    except BaseException:
        try:
            if proc.stdout:
                proc.stdout.close()
        except OSError:
            pass
        try:
            proc.terminate()
            proc.wait(timeout=2.0)
        except Exception:
            try:
                proc.kill()
            except OSError:
                pass
        raise


def notify_network():
    record = live()
    sup = record.get('supervisor') if record else None
    if sup and _matches_entry(sup):
        try:
            os.kill(sup['pid'], signal.SIGUSR1)
        except OSError:
            pass


def write_diag_log(stage, proxy, port, error=None, ok=None):
    try:
        pref = preferences()
        lines = [
            f'TimeLocal: {time.strftime("%Y-%m-%d %H:%M:%S")}',
            f'Stage: {stage}',
            f'Status: {"OK" if error is None else "FAILED"}',
        ]
        if proxy:
            lines.append(
                f'Upstream: scheme={proxy.get("scheme")} port={proxy.get("server_port")} '
                f'hasCert={bool(proxy.get("cert"))} hasPin={bool(proxy.get("pin"))}'
            )
        lines.append(
            f'LocalPort: {port} '
            f'SysProxy={pref["system"]} Telegram={pref["telegram"]} DiscordVoice={pref["discordVoice"]}'
        )
        if ok:
            lines.append(f'Result: ms={ok.get("ms")}')
        if error is not None:
            lines.append(f'Error: {type(error).__name__}: {error}')
        net_log = ROOT / 'relay-net.log'
        if net_log.is_file():
            tail = net_log.read_text(errors='replace').splitlines()[-30:]
            if tail:
                lines.append('--- relay-net stderr ---')
                lines.extend(tail)
        write(ROOT / 'last-connect.log', '\n'.join(lines) + '\n')
    except Exception:
        pass


def ensure(settings):
    if not settings:
        raise Problem('Сначала добавьте прокси.')
    if settings.get('paused'):
        raise Problem('Прокси отключён. Нажмите «Подключиться» в Relay.')
    port = settings['port']
    current = live()
    if not current or current['port'] != port:
        stop()
        start(settings['proxy'], port)
        try:
            if preferences()['system']:
                apply_system_proxy(port)
        except Exception:
            stop()
            raise
    return port


def probe(port):
    urls = [PROBE, 'http://checkip.amazonaws.com/'] if PROBE in ('http://api.ipify.org/', 'https://api.ipify.org') else [PROBE]
    for url in urls:
        result = probe_url(port, url)
        if result:
            return result
    raise Problem('Прокси не ответил. Проверьте адрес, протокол и пароль.')


def probe_url(port, url):
    begin = time.monotonic()
    res = sp.run(
        ['/usr/bin/curl', '-q', '--fail', '--silent', '--connect-timeout', '8', '--max-time', '10',
         '--max-filesize', '128', '--noproxy', '', '--proxy', local(port), '--proxy-header', 'X-Relay-Probe: 1',
         '-w', '\n%{time_connect} %{time_starttransfer}', url],
        stdout=sp.PIPE,
        stderr=sp.DEVNULL,
    )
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
    if proxy['server'] in ('localhost', LOCAL) and proxy['server_port'] == port:
        raise Problem('Адрес совпадает с локальным портом Relay.')
    trial = _spawn_managed_core(HERE / 'relay-net', config(proxy, port), ROOT / 'relay-net.log',
                                scoped=bool(live() and redirect_enabled(preferences())))
    try:
        result = probe(port)
    except Exception as exc:
        write_diag_log('save', proxy, port, error=exc)
        raise
    finally:
        _close_managed_core(trial)
    new = dict(proxy=proxy, port=old['port'] if old else port)
    stop()
    try:
        ensure(new)
        write(SETTINGS, json.dumps(new))
        write(STATUS, json.dumps(result | {'port': new['port']}))
        write_diag_log('save', proxy, new['port'], ok=result)
    except Exception as exc:
        write_diag_log('save-apply', proxy, new['port'], error=exc)
        stop()
        if old and not old.get('paused'):
            ensure(old)
        raise
    return result


def _extra_bin_dirs():
    dirs = [
        HOME / '.local/bin',
        HOME / '.npm-global/bin',
        HOME / '.bun/bin',
        HOME / '.cargo/bin',
        HOME / '.pnpm',
        HOME / '.gemini/antigravity-cli/bin',
    ]
    nvm_versions = HOME / '.nvm/versions/node'
    if nvm_versions.is_dir():
        try:
            for ver in sorted(nvm_versions.iterdir(), reverse=True):
                bin_dir = ver / 'bin'
                if bin_dir.is_dir():
                    dirs.append(bin_dir)
                    break
        except OSError:
            pass
    existing = [str(d) for d in dirs if d.is_dir()]
    base = os.environ.get('PATH', '')
    return ':'.join(existing + ([base] if base else ['/usr/local/bin', '/usr/bin']))


def _flatpak_app(key):
    app_ids = FLATPAK_IDS.get(key)
    if not app_ids or not shutil.which('flatpak'):
        return None
    for app_id in app_ids:
        for base in (DATA / 'flatpak/app' / app_id, Path('/var/lib/flatpak/app') / app_id):
            if base.is_dir():
                return f'flatpak:{app_id}'
    return None


def binary(key):
    if key in WEB:
        return binary('firefox') or shutil.which('xdg-open')
    if key in APPS:
        names = APPS[key][1]
    elif key in CLI_APPS:
        names = CLI_APPS[key][1]
    else:
        names = (key,)
    search_path = _extra_bin_dirs()
    for name in names:
        found = shutil.which(name, path=search_path)
        if found:
            return found
    for path in OPT_CANDIDATES.get(key, ()):
        if path.is_file() and os.access(path, os.X_OK):
            return str(path)
    if key == 'claude-desktop':
        local_bin = HOME / '.local/bin/claude-desktop'
        if local_bin.is_file() and os.access(local_bin, os.X_OK):
            return str(local_bin)
    return _flatpak_app(key)


def normalize_web_url(raw):
    text = (raw or '').strip()
    if not text or len(text) > 2048 or re.search(r'[\x00-\x1f\x7f\s]', text):
        raise Problem('Введите корректный адрес сайта (https://…).')
    if '://' not in text:
        if re.match(r'^[a-zA-Z][a-zA-Z0-9+.-]*:', text) and not re.match(r'^[a-zA-Z0-9.-]+:[0-9]{1,5}(?:/|$)', text):
            raise Problem('Поддерживаются только адреса http:// и https://.')
        text = 'https://' + text
    parsed = urlsplit(text)
    if parsed.scheme.lower() not in ('http', 'https') or not parsed.hostname:
        raise Problem('Поддерживаются только адреса http:// и https://.')
    return text


def _proxy_env(port):
    env = os.environ.copy()
    if not port:
        return env
    url = local(port)
    for name in ('HTTP_PROXY', 'HTTPS_PROXY', 'WSS_PROXY', 'WS_PROXY', 'ALL_PROXY', 'NO_PROXY'):
        env[name] = env[name.lower()] = proxy_lease.NO_PROXY_VALUE if name == 'NO_PROXY' else url
    env['NODE_USE_ENV_PROXY'] = '1'
    return env


def desktop_env(port):
    env = os.environ.copy()
    if not port:
        return env
    # An Electron or tray parent started during a lease keeps its original
    # environment even after systemd has been restored.
    for key in (*proxy_lease.ENV_KEYS, 'ALL_PROXY', 'all_proxy'):
        if env.get(key) == local(port):
            del env[key]
    return env


def _exe_argv(exe):
    if exe.startswith('flatpak:'):
        return ['flatpak', 'run', exe.split(':', 1)[1]]
    return [exe]


def browser_open_command(url, port):
    ff = binary('firefox')
    pref = preferences()
    # When system proxy is enabled, let Firefox follow dconf dynamically instead of freezing env vars.
    env = desktop_env(port) if pref['system'] else _proxy_env(port)
    if ff:
        return [*_exe_argv(ff), '-new-tab', url], env
    opener = shutil.which('xdg-open')
    if not opener:
        raise Problem('Браузер не найден. Установите Firefox.')
    return [opener, url], env


def command(key, port, args):
    if key in WEB:
        return browser_open_command('https://' + WEB[key][1], port)
    exe = binary(key)
    if not exe:
        raise Problem('Приложение не найдено.')
    pref = preferences()
    argv = _exe_argv(exe)
    if key == 'firefox':
        env = desktop_env(port) if pref['system'] else _proxy_env(port)
        target = args if args else (['-new-tab', 'about:newtab'] if running('firefox') else [])
        return [*argv, *target], env
    if key == 'telegram':
        env = desktop_env(port)
        if args and args != ['--']:
            return [*argv, *args], env
        if port and pref['telegram']:
            return [*argv, '--', f'tg://socks?server={LOCAL}&port={port}'], env
        return argv, env
    if key in CLI_KEYS:
        return [*argv, *args], desktop_env(port) if redirect_enabled(pref) else _proxy_env(port)
    if key not in APPS:
        raise Problem('Неизвестная программа.')
    if not port or pref['system']:
        # With system proxy active, avoid freezing ephemeral port env vars into long-lived GUI daemons
        # (like Codex Desktop / Electron) so they immediately switch back when Relay disconnects.
        return [*argv, *args], desktop_env(port)
    env = _proxy_env(port)
    url = local(port)
    flags = (
        ['--proxy-server=' + url]
        if key == 'discord'
        else ['--proxy-server=' + url, '--disable-quic', '--force-webrtc-ip-handling-policy=disable_non_proxied_udp']
    )
    return [*argv, *flags, *args], env


def running(key):
    if key not in APPS or key == 'telegram':
        return False
    names = {n.lower() for n in APPS[key][1]} | {APPS[key][0].lower()}
    if key == 'firefox':
        names.add('firefox-bin')
    for path in Path('/proc').glob('[0-9]*/exe'):
        try:
            if path.readlink().name.lower() in names and b'--type=' not in (path.parent / 'cmdline').read_bytes():
                return True
        except OSError:
            continue
    return False


def _spawn_detached(cmd, env):
    child = sp.Popen(
        cmd,
        env=env,
        cwd=HOME,
        start_new_session=True,
        stdin=sp.DEVNULL,
        stdout=sp.DEVNULL,
        stderr=sp.DEVNULL,
    )
    time.sleep(0.25)
    if child.poll() not in (None, 0):
        raise Problem('Программа завершилась с ошибкой. Проверьте её установку.')


def launch(key, settings):
    if key not in APPS and key not in CLI_APPS and key not in WEB:
        raise Problem('Неизвестная программа.')
    port = ensure(settings)
    pref = preferences()
    was_running = (
        key not in WEB
        and key not in ('firefox', 'telegram', *CLI_KEYS)
        and not pref['system']
        and running(key)
    )
    cmd, env = command(key, port, [])
    if key in CLI_KEYS:
        term = next((t for t in ('foot', 'kitty', 'ghostty', 'alacritty', 'konsole', 'wezterm', 'gnome-terminal', 'xterm') if shutil.which(t)), None)
        if not term:
            raise Problem('Терминал не найден.')
        if term in ('foot', 'kitty'):
            cmd = [term, *cmd]
        elif term == 'gnome-terminal':
            cmd = [term, '--', *cmd]
        else:
            cmd = [term, '-e', *cmd]
    _spawn_detached(cmd, env)
    return dict(
        telegramPrompt=(key == 'telegram' and pref['telegram']),
        alreadyRunning=was_running,
    )


def launch_url(raw_url, settings):
    url = normalize_web_url(raw_url)
    port = ensure(settings)
    cmd, env = browser_open_command(url, port)
    _spawn_detached(cmd, env)
    return dict(opened=url)


def state():
    settings = read(SETTINGS)
    p = settings['proxy'] if settings else None
    items = []
    for key, (label, _) in APPS.items():
        found = bool(binary(key))
        if key in OPTIONAL_APPS and not found:
            continue
        items.append(dict(key=key, name=label, group='apps', found=found, sub=''))
    for key, (label, cmds) in CLI_APPS.items():
        found = bool(binary(key))
        if key in OPTIONAL_CLI and not found:
            continue
        items.append(dict(key=key, name=label, group='cli', found=found, sub=cmds[0]))
    browser_found = bool(binary('firefox') or shutil.which('xdg-open'))
    for key, (label, domain) in WEB.items():
        items.append(dict(key=key, name=label, group='web', found=browser_found, sub=domain))
    pref = preferences()
    is_running = bool(live())
    is_paused = bool(settings and settings.get('paused'))
    if not is_running and not is_paused and settings and PID.exists():
        try:
            ensure(settings)
            is_running = True
        except (Problem, OSError):
            pass
    if not is_running:
        apply_system_proxy(None)
    saved_status = read(STATUS) if (is_running and not is_paused) else None
    last_ip = saved_status.get('ip', '') if (saved_status and saved_status.get('port') == (settings or {}).get('port')) else ''
    last_ms = saved_status.get('ms', 0) if last_ip else 0
    return dict(
        items=items,
        paused=is_paused,
        running=is_running,
        prefs=pref | dict(
            auto=autostart().is_file(),
            redirectAvailable=bool(redirect_available()),
            discordVoiceAvailable=discord_voice_available(),
            discordVoiceActive=discord_voice_active(),
        ),
        backup=(ROOT / 'vps.json').is_file(),
        port=settings['port'] if settings else None,
        name=proxy_label(p),
        lastIp=last_ip,
        lastMs=last_ms,
        proxy={k: p[k] for k in ('server', 'server_port', 'scheme')} if p else None,
    )


def check_current(port, lock=None):
    # Release the RPC lock while waiting for the network. A disconnect or a
    # newer connection must win over the result of this check.
    before = live()
    if lock:
        fcntl.flock(lock, fcntl.LOCK_UN)
    try:
        result = probe(port)
    finally:
        if lock:
            fcntl.flock(lock, fcntl.LOCK_EX)
    if not before or before != live():
        raise Problem('Подключение изменилось во время проверки.')
    write(STATUS, json.dumps(result | {'port': port}))
    return result


def handle(req, lock=None):
    settings = read(SETTINGS)
    action = req['action']
    key = req.get('key')
    result = {}
    if action == 'stop-runtime':
        stop()
        return state()
    if action in ('stop', 'disconnect'):
        stop(keep_http=True)
        if settings:
            write(SETTINGS, json.dumps(settings | {'paused': True}))
        return state()
    if action == 'connect':
        if not settings:
            raise Problem('Сначала добавьте прокси.')
        active = settings | {'paused': False}
        existing = live()
        attempt = None
        try:
            port = ensure(active)
            attempt = live()
            result = check_current(port, lock)
            write(SETTINGS, json.dumps(active))
            write_diag_log('connect', active['proxy'], port, ok=result)
        except Exception as exc:
            write_diag_log('connect', active['proxy'], active.get('port', 0), error=exc)
            if not existing and attempt and live() == attempt:
                stop()
            raise
        return state() | result
    if action == 'scan':
        return vps.scan(vps.server(req))
    if action == 'retry':
        backup = read(ROOT / 'vps.json')
        if not backup:
            raise Problem('Нет сохранённого сервера.')
        result = save(backup, settings)
        return state() | result
    if action == 'vps':
        proxy = vps.setup(vps.server(req), req, ROOT)
        result = save(proxy, settings)
    elif action == 'where':
        configure_where(req, settings)
    elif action == 'preferences':
        configure(req, settings)
    elif action == 'save':
        result = save(parse(req['value'], req['scheme']), settings)
    elif action == 'check':
        # A failed IP query must not disconnect unrelated sessions or persist a user pause.
        result = check_current(ensure(settings), lock)
    elif action == 'open':
        result.update(launch(key, settings))
    elif action == 'open_url':
        result.update(launch_url(req.get('url', ''), settings))
    elif action == 'network':
        notify_network()
    elif action == 'forget':
        cleanup_legacy_hooks()
        stop()
        SETTINGS.unlink(missing_ok=True)
        (ROOT / 'vps.json').unlink(missing_ok=True)
    elif action != 'state':
        raise Problem('Неизвестное действие.')
    return state() | result


def main():
    if sys.argv[1:] == ['supervise']:
        _run_supervisor()
        return
    ROOT.mkdir(mode=0o700, parents=True, exist_ok=True)
    rpc = sys.argv[1:] == ['rpc']
    try:
        with (ROOT / 'lock').open('a') as lock:
            fcntl.flock(lock, fcntl.LOCK_EX)
            if sys.argv[1:2] == ['copy-vps']:
                compact = len(sys.argv) > 2 and sys.argv[2] == 'compact'
                backup = read(ROOT / 'vps.json')
                current = (read(SETTINGS) or {}).get('proxy')
                target = current or backup
                if not target:
                    raise Problem('Нет сохранённого сервера.')
                print(vps_link(target, compact=compact))
                return
            if sys.argv[1:] == ['boot']:
                cleanup_legacy_hooks()
                settings = read(SETTINGS)
                if settings and not settings.get('paused'):
                    active = settings | {'paused': False}
                    for delay in (0, 3, 6, 10, 15):
                        attempt = None
                        try:
                            if delay:
                                fcntl.flock(lock, fcntl.LOCK_UN)
                                time.sleep(delay)
                                fcntl.flock(lock, fcntl.LOCK_EX)
                                if read(SETTINGS) != settings or live():
                                    return
                            port = ensure(active)
                            attempt = live()
                            check_current(port, lock)
                            write(SETTINGS, json.dumps(active))
                            return
                        except Problem:
                            if read(SETTINGS) != settings or attempt != live():
                                return
                            stop()
                            if delay == 15 or redirect_enabled(preferences()):
                                return
                return
            if sys.argv[1:] == ['stop-runtime']:
                stop()
                return
            if sys.argv[1:] == ['cleanup-legacy']:
                cleanup_legacy_hooks()
                return
            if rpc:
                print(json.dumps(handle(json.load(sys.stdin), lock)))
                return
            raise Problem('Использование: relay.py rpc | boot | stop-runtime | copy-vps')
    except (Problem, OSError, KeyError, ValueError, TypeError, sp.SubprocessError) as exc:
        msg = str(exc) if isinstance(exc, Problem) else 'Ошибка запуска или доступа к файлу. Проверьте зависимости и права.'
        if rpc:
            print(json.dumps(dict(error=msg)))
        else:
            print(msg, file=sys.stderr)
            sys.exit(1)


if __name__ == '__main__':
    main()
