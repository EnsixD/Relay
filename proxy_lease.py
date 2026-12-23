"""Safe system proxy lease for Linux (GNOME/dconf, KDE kioslaverc, systemd user env).

Mirrors windows/native/ProxyLease.cs:
- Snapshots existing proxy values before applying Relay's local proxy.
- Preserves arbitrary user/other-VPN proxy settings across restarts.
- On release, restores ONLY values that still match what Relay applied.
"""
import json
import os
from pathlib import Path
import re
import shutil
import subprocess as sp
import tempfile

MARK = '# Managed by Relay AI\n'
DCONF_KEYS = (
    'mode',
    'use-same-proxy',
    'ignore-hosts',
    'http/host',
    'http/port',
    'https/host',
    'https/port',
    'socks/host',
    'socks/port',
    'autoconfig-url',
)
KDE_KEYS = ('ProxyType', 'httpProxy', 'httpsProxy', 'NoProxyFor')
ENV_KEYS = (
    'HTTP_PROXY', 'HTTPS_PROXY', 'WSS_PROXY', 'WS_PROXY', 'NO_PROXY',
    'http_proxy', 'https_proxy', 'wss_proxy', 'ws_proxy', 'no_proxy',
)
NO_PROXY_VALUE = 'localhost,127.0.0.1,::1,.local'


def _write_private(path: Path, data: str):
    path.parent.mkdir(parents=True, exist_ok=True)
    fd, tmp_name = tempfile.mkstemp(dir=path.parent)
    try:
        os.fchmod(fd, 0o600)
        with os.fdopen(fd, 'wb') as f:
            f.write(data.encode('utf-8'))
        os.replace(tmp_name, path)
    finally:
        Path(tmp_name).unlink(missing_ok=True)


def _load_lease(path: Path):
    if not path.is_file() or path.is_symlink():
        return None
    try:
        data = json.loads(path.read_text(encoding='utf-8'))
        return data if isinstance(data, dict) else None
    except (OSError, ValueError):
        return None


def _save_lease(path: Path, lease: dict):
    _write_private(path, json.dumps(lease, indent=2))


def _dconf_read(key: str):
    r = sp.run(['dconf', 'read', '/system/proxy/' + key],
               stdout=sp.PIPE, stderr=sp.DEVNULL, timeout=3)
    if r.returncode != 0:
        return None
    val = r.stdout.decode('utf-8', errors='replace').strip()
    return val if val else None


def _snapshot_dconf():
    if not shutil.which('dconf'):
        return None
    try:
        return {k: _dconf_read(k) for k in DCONF_KEYS}
    except (OSError, sp.SubprocessError):
        return None


def _owns_dconf(current: dict, port: int) -> bool:
    if not current or not port:
        return False
    return (
        current.get('mode') == "'manual'"
        and current.get('http/host') == "'127.0.0.1'"
        and current.get('http/port') == str(port)
    )


def _apply_dconf(port: int) -> bool:
    if not shutil.which('dconf'):
        return False
    contents = (
        "[/]\n"
        "mode='manual'\n"
        "use-same-proxy=true\n"
        "ignore-hosts=['localhost', '127.0.0.1', '::1', '*.local']\n"
        "[http]\n"
        "host='127.0.0.1'\n"
        f"port={port}\n"
        "[https]\n"
        "host='127.0.0.1'\n"
        f"port={port}\n"
    )
    try:
        r = sp.run(['dconf', 'load', '/system/proxy/'],
                   input=contents.encode('utf-8'),
                   stdout=sp.DEVNULL, stderr=sp.DEVNULL, timeout=3)
        return r.returncode == 0
    except (OSError, sp.SubprocessError):
        return False


def _restore_dconf(previous: dict, applied: dict, current: dict):
    if not shutil.which('dconf'):
        return
    for key in DCONF_KEYS:
        if key not in previous:
            continue
        if key in applied and current.get(key) != applied[key]:
            continue
        prev_val = previous[key]
        try:
            if prev_val is None:
                sp.run(['dconf', 'reset', '/system/proxy/' + key],
                       stdout=sp.DEVNULL, stderr=sp.DEVNULL, timeout=3)
            else:
                sp.run(['dconf', 'write', '/system/proxy/' + key, prev_val],
                       stdout=sp.DEVNULL, stderr=sp.DEVNULL, timeout=3)
        except (OSError, sp.SubprocessError):
            pass


def _kde_tools():
    return (
        shutil.which('kreadconfig6') or shutil.which('kreadconfig5'),
        shutil.which('kwriteconfig6') or shutil.which('kwriteconfig5'),
    )


def _snapshot_kde(config_dir: Path):
    kread, kwrite = _kde_tools()
    if not (kread and kwrite and (config_dir / 'kioslaverc').exists()):
        return None
    result = {}
    try:
        for key in KDE_KEYS:
            r = sp.run([kread, '--file', 'kioslaverc', '--group', 'Proxy Settings', '--key', key],
                       stdout=sp.PIPE, stderr=sp.DEVNULL, timeout=3)
            val = r.stdout.decode('utf-8', errors='replace').strip() if r.returncode == 0 else ''
            result[key] = val if val != '' else None
        return result
    except (OSError, sp.SubprocessError):
        return None


def _owns_kde(current: dict, port: int) -> bool:
    if not current or not port:
        return False
    return current.get('ProxyType') == '1' and current.get('httpProxy') == f'http://127.0.0.1:{port}'


def _apply_kde(port: int) -> bool:
    _, kwrite = _kde_tools()
    if not kwrite:
        return False
    url = f'http://127.0.0.1:{port}'
    values = {
        'ProxyType': '1',
        'httpProxy': url,
        'httpsProxy': url,
        'NoProxyFor': 'localhost,127.0.0.1,::1',
    }
    try:
        for key, val in values.items():
            sp.run([kwrite, '--file', 'kioslaverc', '--group', 'Proxy Settings', '--key', key, val],
                   stdout=sp.DEVNULL, stderr=sp.DEVNULL, timeout=3)
        return True
    except (OSError, sp.SubprocessError):
        return False


def _restore_kde(previous: dict, applied: dict, current: dict):
    _, kwrite = _kde_tools()
    if not kwrite:
        return
    for key in KDE_KEYS:
        if key not in previous:
            continue
        if key in applied and current.get(key) != applied[key]:
            continue
        prev_val = previous[key]
        try:
            if prev_val is None:
                sp.run([kwrite, '--file', 'kioslaverc', '--group', 'Proxy Settings', '--key', key, '--delete'],
                       stdout=sp.DEVNULL, stderr=sp.DEVNULL, timeout=3)
            else:
                sp.run([kwrite, '--file', 'kioslaverc', '--group', 'Proxy Settings', '--key', key, prev_val],
                       stdout=sp.DEVNULL, stderr=sp.DEVNULL, timeout=3)
        except (OSError, sp.SubprocessError):
            pass


def _snapshot_systemd_env():
    if not shutil.which('systemctl'):
        return None
    try:
        r = sp.run(['systemctl', '--user', 'show-environment'],
                   stdout=sp.PIPE, stderr=sp.DEVNULL, timeout=3)
        if r.returncode != 0:
            return None
        parsed = {}
        for line in r.stdout.decode('utf-8', errors='replace').splitlines():
            if '=' in line:
                k, v = line.split('=', 1)
                parsed[k] = v
        return {k: parsed.get(k) for k in ENV_KEYS}
    except (OSError, sp.SubprocessError):
        return None


def _apply_fish_conf(config_dir: Path, port: int):
    fish_dir = config_dir / 'fish'
    if not (fish_dir.is_dir() or shutil.which('fish')):
        return False
    conf_file = fish_dir / 'conf.d/90-relay-proxy.fish'
    url = f'http://127.0.0.1:{port}'
    try:
        if conf_file.is_symlink() or (conf_file.exists() and not conf_file.read_text(errors='ignore').startswith(MARK)):
            return False
        lines = [
            MARK.rstrip('\n'),
            '# Ephemeral terminal proxy exported while Relay is connected.',
        ]
        for k in ENV_KEYS:
            val = NO_PROXY_VALUE if k.lower() == 'no_proxy' else url
            lines.append(f"set -gx {k} '{val}'")
        lines.append("set -gx NODE_USE_ENV_PROXY '1'")
        _write_private(conf_file, '\n'.join(lines) + '\n')
        return True
    except OSError:
        return False


def _remove_fish_conf(config_dir: Path):
    conf_file = config_dir / 'fish/conf.d/90-relay-proxy.fish'
    try:
        if conf_file.is_file() and not conf_file.is_symlink() and conf_file.read_text(errors='ignore').startswith(MARK):
            conf_file.unlink(missing_ok=True)
    except OSError:
        pass


def _write_shell_env(root: Path, port: int):
    url = f'http://127.0.0.1:{port}'
    lines = [MARK.rstrip('\n')]
    for k in ENV_KEYS:
        val = NO_PROXY_VALUE if k.lower() == 'no_proxy' else url
        lines.append(f"export {k}='{val}'")
    lines.append("export NODE_USE_ENV_PROXY='1'")
    try:
        _write_private(root / 'proxy.env', '\n'.join(lines) + '\n')
    except OSError:
        pass


def _apply_env(config_dir: Path, port: int):
    env_file = config_dir / 'environment.d/90-relay-proxy.conf'
    url = f'http://127.0.0.1:{port}'
    desired = {k: (NO_PROXY_VALUE if k.lower() == 'no_proxy' else url) for k in ENV_KEYS}
    wrote_file = False
    try:
        if not env_file.is_symlink() and (
            not env_file.exists() or env_file.read_text(errors='ignore').startswith(MARK)
        ):
            lines = [MARK.rstrip('\n')] + [f'{k}={v}' for k, v in desired.items()]
            _write_private(env_file, '\n'.join(lines) + '\n')
            wrote_file = True
    except OSError:
        pass
    if shutil.which('systemctl'):
        try:
            assigns = [f'{k}={v}' for k, v in desired.items()]
            sp.run(['systemctl', '--user', 'set-environment', *assigns],
                   stdout=sp.DEVNULL, stderr=sp.DEVNULL, timeout=3)
        except (OSError, sp.SubprocessError):
            pass
    if shutil.which('dbus-update-activation-environment'):
        try:
            assigns = [f'{k}={v}' for k, v in desired.items()]
            sp.run(['dbus-update-activation-environment', '--systemd', *assigns],
                   stdout=sp.DEVNULL, stderr=sp.DEVNULL, timeout=3)
        except (OSError, sp.SubprocessError):
            pass
    _apply_fish_conf(config_dir, port)
    return desired, wrote_file


def _restore_env(config_dir: Path, previous: dict, applied: dict, current: dict):
    env_file = config_dir / 'environment.d/90-relay-proxy.conf'
    try:
        if env_file.is_file() and not env_file.is_symlink() and env_file.read_text(errors='ignore').startswith(MARK):
            env_file.unlink(missing_ok=True)
    except OSError:
        pass
    _remove_fish_conf(config_dir)
    if not (shutil.which('systemctl') and current is not None):
        return
    to_set = []
    to_unset = []
    for k in ENV_KEYS:
        if k not in applied:
            continue
        if current.get(k) != applied[k]:
            continue
        prev_val = previous.get(k)
        if prev_val is None:
            to_unset.append(k)
        else:
            to_set.append(f'{k}={prev_val}')
    try:
        if to_set:
            sp.run(['systemctl', '--user', 'set-environment', *to_set],
                   stdout=sp.DEVNULL, stderr=sp.DEVNULL, timeout=3)
        if to_unset:
            sp.run(['systemctl', '--user', 'unset-environment', *to_unset],
                   stdout=sp.DEVNULL, stderr=sp.DEVNULL, timeout=3)
    except (OSError, sp.SubprocessError):
        pass


def ensure_firefox_system_proxy(home: Path, firefox_running: bool = False):
    """Keep user's existing Firefox profile(s) on system proxy (type=5) without creating a second profile."""
    roots = (
        home / '.mozilla/firefox',
        home / '.var/app/org.mozilla.firefox/.mozilla/firefox',
    )
    for base in roots:
        if not base.is_dir():
            continue
        for prof in base.iterdir():
            prefs = prof / 'prefs.js'
            if not prefs.is_file() or prefs.is_symlink():
                continue
            try:
                text = prefs.read_text(errors='ignore')
                if not re.search(r'user_pref\("network\.proxy\.type",\s*[04]\);', text):
                    continue
                user_js = prof / 'user.js'
                if user_js.is_symlink():
                    continue
                existing = user_js.read_text(errors='ignore') if user_js.is_file() else ''
                if '// Managed by Relay' not in existing:
                    sep = '\n' if existing and not existing.endswith('\n') else ''
                    user_js.write_text(existing + sep + '// Managed by Relay\nuser_pref("network.proxy.type", 5);\n')
                if not firefox_running:
                    updated = re.sub(
                        r'user_pref\("network\.proxy\.type",\s*[04]\);',
                        'user_pref("network.proxy.type", 5);',
                        text,
                    )
                    prefs.write_text(updated)
            except OSError:
                pass


def _merge_previous(prev_group: dict, applied_group: dict, current_group: dict, owned: bool):
    merged = dict(prev_group)
    for key, val in current_group.items():
        if key not in applied_group or applied_group[key] != val or not owned:
            merged[key] = val
    return merged


def apply(root: Path, config_dir: Path, home: Path, port: int, firefox_running: bool = False):
    """Apply Relay's local proxy to desktop/systemd while recording previous values in a lease."""
    lease_path = root / 'proxy-lease.json'
    lease = _load_lease(lease_path) or {'port': 0, 'previous': {}, 'applied': {}}
    prev_port = int(lease.get('port') or 0)
    previous = lease.get('previous') or {}
    applied = lease.get('applied') or {}

    # 1. GNOME / GTK dconf
    cur_dconf = _snapshot_dconf()
    if cur_dconf is not None:
        owned_dconf = _owns_dconf(cur_dconf, prev_port)
        previous['dconf'] = _merge_previous(
            previous.get('dconf') or {},
            applied.get('dconf') or {},
            cur_dconf,
            owned_dconf,
        )

    # 2. KDE kioslaverc
    cur_kde = _snapshot_kde(config_dir)
    if cur_kde is not None:
        owned_kde = _owns_kde(cur_kde, prev_port)
        previous['kde'] = _merge_previous(
            previous.get('kde') or {},
            applied.get('kde') or {},
            cur_kde,
            owned_kde,
        )

    # 3. systemd user env
    cur_env = _snapshot_systemd_env()
    if cur_env is not None:
        prev_env = dict(previous.get('env') or {})
        app_env = applied.get('env') or {}
        for k, v in cur_env.items():
            if k not in app_env or app_env[k] != v:
                prev_env[k] = v
        previous['env'] = prev_env

    lease = {'port': port, 'previous': previous, 'applied': {}}
    _save_lease(lease_path, lease)

    new_applied = {}
    if cur_dconf is not None and _apply_dconf(port):
        snap = _snapshot_dconf()
        if snap is not None:
            new_applied['dconf'] = snap
    if cur_kde is not None and _apply_kde(port):
        snap = _snapshot_kde(config_dir)
        if snap is not None:
            new_applied['kde'] = snap
    desired_env, _ = _apply_env(config_dir, port)
    _write_shell_env(root, port)
    if cur_env is not None:
        new_applied['env'] = desired_env

    lease['applied'] = new_applied
    _save_lease(lease_path, lease)
    ensure_firefox_system_proxy(home, firefox_running=firefox_running)


def release(root: Path, config_dir: Path) -> bool:
    """Restore previous system proxy settings ONLY for subsystems still owned by Relay."""
    lease_path = root / 'proxy-lease.json'
    lease = _load_lease(lease_path)
    # Also clean up legacy v1.1.0 markers and ephemeral shell env if present.
    for legacy in ('sys-dconf.owned', 'sys-kde.owned', 'browser.dconf', 'proxy.env'):
        (root / legacy).unlink(missing_ok=True)
    if lease is None:
        _remove_fish_conf(config_dir)
        return False

    port = int(lease.get('port') or 0)
    previous = lease.get('previous') or {}
    applied = lease.get('applied') or {}
    restored = False

    if 'dconf' in previous and 'dconf' in applied:
        cur_dconf = _snapshot_dconf()
        if cur_dconf is not None and _owns_dconf(cur_dconf, port):
            _restore_dconf(previous['dconf'], applied['dconf'], cur_dconf)
            restored = True

    if 'kde' in previous and 'kde' in applied:
        cur_kde = _snapshot_kde(config_dir)
        if cur_kde is not None and _owns_kde(cur_kde, port):
            _restore_kde(previous['kde'], applied['kde'], cur_kde)
            restored = True

    if 'env' in applied:
        cur_env = _snapshot_systemd_env()
        _restore_env(config_dir, previous.get('env') or {}, applied['env'], cur_env)
        restored = True
    else:
        _remove_fish_conf(config_dir)
        env_file = config_dir / 'environment.d/90-relay-proxy.conf'
        try:
            if env_file.is_file() and not env_file.is_symlink() and env_file.read_text(errors='ignore').startswith(MARK):
                env_file.unlink(missing_ok=True)
        except OSError:
            pass

    lease_path.unlink(missing_ok=True)
    return restored
