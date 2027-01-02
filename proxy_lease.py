"""Safe, fully reversible system proxy lease for Linux.

Mirrors windows/native/ProxyLease.cs with Linux desktop guarantees:
- Dynamically configures GNOME/GTK (`dconf /system/proxy/`) and KDE (`kioslaverc`)
  so GUI apps (Firefox, Electron, Chromium, Codex Desktop, etc.) follow connect/disconnect
  live without freezing dead proxy ports into process environments.
- Only fills unset systemd user proxy variables for new apps until disconnect.
- Provides a self-cleaning Fish terminal hook (`conf.d/90-relay-proxy.fish` + `proxy.env`)
  that updates live terminals while connected and automatically unsets/restores proxy vars
  even inside already-open Fish shells the moment Relay disconnects or exits.
- Tracks and reverts any Firefox `user.js` override on release.
- On release, restores ONLY settings still owned by Relay and scrubs any legacy/stale
  Relay-owned `environment.d` or `systemctl --user` proxy variables.
"""
import json
import os
from pathlib import Path
import re
import shutil
import subprocess as sp
import tempfile

MARK = '# Managed by Relay AI\n'
FF_START = '// Managed by Relay start\n'
FF_END = '// Managed by Relay end\n'
DCONF_KEYS = (
    'mode',
    'use-same-proxy',
    'ignore-hosts',
    'http/host',
    'http/port',
    'http/use-authentication',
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


def _snapshot_dconf():
    if not shutil.which('dconf'):
        return None
    try:
        # A single snapshot avoids twelve child processes and mixing values
        # from different revisions while another desktop client is switching.
        result = sp.run(['dconf', 'dump', '/system/proxy/'],
                        stdout=sp.PIPE, stderr=sp.DEVNULL, timeout=3, check=True)
        values = dict.fromkeys(DCONF_KEYS)
        section = None
        for line in result.stdout.decode('utf-8').splitlines():
            if not line.strip() or line.startswith(('#', ';')):
                continue
            if line.startswith('[') and line.endswith(']'):
                section = line[1:-1].strip('/')
                continue
            name, sep, value = line.partition('=')
            if not sep or section is None:
                return None
            key = f'{section}/{name}' if section else name
            if key in values:
                values[key] = value.strip() or None
        return values
    except (OSError, UnicodeError, sp.SubprocessError):
        return None


def _owns_dconf(current: dict, port: int) -> bool:
    if not current or not port:
        return False
    return (
        current.get('mode') == "'manual'"
        and current.get('http/host') == "'127.0.0.1'"
        and current.get('http/port') == str(port)
    )


def _dconf_values(port):
    values = {'mode': "'manual'", 'use-same-proxy': 'true',
              'ignore-hosts': "['localhost', '127.0.0.1', '::1', '*.local']",
              'http/use-authentication': 'false'}
    for protocol in ('http', 'https', 'socks'):
        values[protocol + '/host'] = "'127.0.0.1'"
        values[protocol + '/port'] = str(port)
    return values


def _apply_dconf(port: int) -> bool:
    groups = {}
    for key, value in _dconf_values(port).items():
        group, _, name = key.rpartition('/')
        groups.setdefault(group or '/', []).append(f'{name}={value}\n')
    contents = ''.join(f'[{group}]\n' + ''.join(lines) for group, lines in groups.items())
    try:
        r = sp.run(['dconf', 'load', '/system/proxy/'],
                   input=contents.encode('utf-8'),
                   stdout=sp.DEVNULL, stderr=sp.DEVNULL, timeout=3)
        return r.returncode == 0
    except (OSError, sp.SubprocessError):
        return False


def _restore_dconf(previous: dict, applied: dict, current: dict):
    if not shutil.which('dconf'):
        return False
    done = True
    for key in DCONF_KEYS:
        if key not in previous:
            continue
        if key not in applied or current.get(key) != applied[key] or current.get(key) == previous[key]:
            continue
        prev_val = previous[key]
        try:
            path = '/system/proxy/' + key
            cmd = ['dconf', 'reset', path] if prev_val is None else ['dconf', 'write', path, prev_val]
            sp.run(cmd, stdout=sp.DEVNULL, stderr=sp.DEVNULL, timeout=3, check=True)
        except (OSError, sp.SubprocessError):
            done = False
    return done


def _kde_tools():
    return (
        shutil.which('kreadconfig6') or shutil.which('kreadconfig5'),
        shutil.which('kwriteconfig6') or shutil.which('kwriteconfig5'),
    )


def _snapshot_kde(config_dir: Path):
    kread, kwrite = _kde_tools()
    desktop = os.environ.get('XDG_CURRENT_DESKTOP', '').upper().split(':')
    if not (kread and kwrite and ('KDE' in desktop or (config_dir / 'kioslaverc').exists())):
        return None
    result = {}
    try:
        for key in KDE_KEYS:
            r = sp.run([kread, '--file', 'kioslaverc', '--group', 'Proxy Settings', '--key', key],
                       stdout=sp.PIPE, stderr=sp.DEVNULL, timeout=3)
            r.check_returncode()
            val = r.stdout.decode('utf-8', errors='replace').strip()
            result[key] = val if val != '' else None
        return result
    except (OSError, sp.SubprocessError):
        return None


def _owns_kde(current: dict, port: int) -> bool:
    if not current or not port:
        return False
    return current.get('ProxyType') == '1' and current.get('httpProxy') == f'http://127.0.0.1:{port}'


def _notify_kde():
    if shutil.which('dbus-send'):
        try:
            sp.run(['dbus-send', '--session', '--type=signal', '/KIO/Scheduler',
                    'org.kde.KIO.Scheduler.reparseSlaveConfiguration', 'string:'],
                   stdout=sp.DEVNULL, stderr=sp.DEVNULL, timeout=2)
        except (OSError, sp.SubprocessError):
            pass


def _kde_values(port):
    url = f'http://127.0.0.1:{port}'
    return {'httpProxy': url, 'httpsProxy': url, 'NoProxyFor': 'localhost,127.0.0.1,::1', 'ProxyType': '1'}


def _apply_kde(port: int) -> bool:
    _, kwrite = _kde_tools()
    if not kwrite:
        return False
    values = _kde_values(port)
    try:
        for key, val in values.items():
            sp.run([kwrite, '--file', 'kioslaverc', '--group', 'Proxy Settings', '--key', key, val],
                   stdout=sp.DEVNULL, stderr=sp.DEVNULL, timeout=3, check=True)
        _notify_kde()
        return True
    except (OSError, sp.SubprocessError):
        return False


def _restore_kde(previous: dict, applied: dict, current: dict):
    _, kwrite = _kde_tools()
    if not kwrite:
        return False
    done = True
    for key in KDE_KEYS:
        if key not in previous:
            continue
        if key not in applied or current.get(key) != applied[key] or current.get(key) == previous[key]:
            continue
        prev_val = previous[key]
        try:
            sp.run([kwrite, '--file', 'kioslaverc', '--group', 'Proxy Settings', '--key', key,
                    '--delete' if prev_val is None else prev_val],
                   stdout=sp.DEVNULL, stderr=sp.DEVNULL, timeout=3, check=True)
        except (OSError, sp.SubprocessError):
            done = False
    _notify_kde()
    return done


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
        return {k: parsed.get(k) for k in (*ENV_KEYS, 'ALL_PROXY', 'all_proxy')}
    except (OSError, sp.SubprocessError):
        return None


def _cleanup_legacy_systemd_env(config_dir: Path, ports: set[int], owned=None):
    """Remove any legacy environment.d/90-relay-proxy.conf and any stale Relay-owned systemd user env."""
    env_file = config_dir / 'environment.d/90-relay-proxy.conf'
    file_vals = {}
    try:
        if env_file.is_file() and not env_file.is_symlink():
            text = env_file.read_text(errors='ignore')
            if text.startswith(MARK):
                for line in text.splitlines():
                    if '=' in line:
                        k, v = line.split('=', 1)
                        file_vals[k] = v
                env_file.unlink(missing_ok=True)
    except OSError:
        pass

    urls = {f'http://127.0.0.1:{p}' for p in ports if p}
    if not urls and not file_vals:
        return
    cur = _snapshot_systemd_env()
    if cur is None:
        return not owned
    to_unset = []
    proxy_matched = False
    for k in ENV_KEYS:
        val = cur.get(k)
        if val is None:
            continue
        if k.lower() == 'no_proxy':
            continue
        if (val in urls and (owned is None or k in owned)) or file_vals.get(k) == val:
            to_unset.append(k)
            proxy_matched = True
    if proxy_matched:
        for nk in ('NO_PROXY', 'no_proxy'):
            val = cur.get(nk)
            if nk in file_vals and file_vals[nk] == val:
                to_unset.append(nk)
    if to_unset:
        try:
            sp.run(['systemctl', '--user', 'unset-environment', *to_unset],
                   stdout=sp.DEVNULL, stderr=sp.DEVNULL, timeout=3, check=True)
        except (OSError, sp.SubprocessError):
            return False
    return True


def _fish_hook_script(env_path: Path) -> str:
    escaped = str(env_path).replace('\\', '\\\\').replace("'", "\\'")
    keys = ' '.join(ENV_KEYS)
    return (
        MARK
        + '# Dynamic self-cleaning terminal proxy hook for Relay.\n'
        + f"set -g __relay_env_file '{escaped}'\n"
        + f"set -g __relay_proxy_keys {keys}\n"
        + "function __relay_sync_proxy --on-event fish_prompt --on-event fish_preexec\n"
        + "    if test -f \"$__relay_env_file\"\n"
        + "        set -l _port ''\n"
        + "        for line in (cat \"$__relay_env_file\" 2>/dev/null)\n"
        + "            if string match -qr '^RELAY_PORT=[0-9]+$' -- $line\n"
        + "                set _port (string replace 'RELAY_PORT=' '' -- $line)\n"
        + "                break\n"
        + "            end\n"
        + "        end\n"
        + "        if test -n \"$_port\"\n"
        + "            set -l _url \"http://127.0.0.1:$_port\"\n"
        + "            if not set -q __relay_active\n"
        + "                set -g __relay_active 1\n"
        + "                for k in $__relay_proxy_keys NODE_USE_ENV_PROXY\n"
        + "                    if set -q $k; and test \"$$k\" != \"$_url\"\n"
        + "                        set -g \"__relay_prev_$k\" $$k\n"
        + "                        set -g \"__relay_had_$k\" 1\n"
        + "                    else\n"
        + "                        set -e \"__relay_prev_$k\" \"__relay_had_$k\"\n"
        + "                    end\n"
        + "                end\n"
        + "            end\n"
        + "            for k in $__relay_proxy_keys\n"
        + "                if test (string lower -- $k) = no_proxy\n"
        + f"                    set -gx $k '{NO_PROXY_VALUE}'\n"
        + "                else\n"
        + "                    set -gx $k $_url\n"
        + "                end\n"
        + "            end\n"
        + "            set -gx NODE_USE_ENV_PROXY 1\n"
        + "            set -g __relay_applied_url $_url\n"
        + "            return\n"
        + "        end\n"
        + "    end\n"
        + "    if set -q __relay_active\n"
        + "        for k in $__relay_proxy_keys\n"
        + "            set -l cur ''\n"
        + "            if set -q $k\n"
        + "                set cur $$k\n"
        + "            end\n"
        + "            set -l expected $__relay_applied_url\n"
        + "            if test (string lower -- $k) = no_proxy\n"
        + f"                set expected '{NO_PROXY_VALUE}'\n"
        + "            end\n"
        + "            if test \"$cur\" = \"$expected\"\n"
        + "                if set -q \"__relay_had_$k\"\n"
        + "                    set -l prev_name \"__relay_prev_$k\"\n"
        + "                    set -gx $k $$prev_name\n"
        + "                else\n"
        + "                    set -e $k\n"
        + "                end\n"
        + "            end\n"
        + "            set -e \"__relay_prev_$k\" \"__relay_had_$k\"\n"
        + "        end\n"
        + "        if test \"$NODE_USE_ENV_PROXY\" = '1'\n"
        + "            if set -q __relay_had_NODE_USE_ENV_PROXY\n"
        + "                set -gx NODE_USE_ENV_PROXY $__relay_prev_NODE_USE_ENV_PROXY\n"
        + "            else\n"
        + "                set -e NODE_USE_ENV_PROXY\n"
        + "            end\n"
        + "        end\n"
        + "        set -e __relay_prev_NODE_USE_ENV_PROXY __relay_had_NODE_USE_ENV_PROXY __relay_active __relay_applied_url\n"
        + "    end\n"
        + "end\n"
        + "__relay_sync_proxy\n"
    )


def _apply_fish_conf(root: Path, config_dir: Path, port: int) -> bool:
    fish_dir = config_dir / 'fish'
    if not (fish_dir.is_dir() or shutil.which('fish')):
        return False
    conf_file = fish_dir / 'conf.d/90-relay-proxy.fish'
    try:
        if conf_file.is_symlink() or (conf_file.exists() and not conf_file.read_text(errors='ignore').startswith(MARK)):
            return False
        _write_private(conf_file, _fish_hook_script(root / 'proxy.env'))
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
    lines = [MARK.rstrip('\n'), f'RELAY_PORT={port}']
    for k in ENV_KEYS:
        val = NO_PROXY_VALUE if k.lower() == 'no_proxy' else url
        lines.append(f"export {k}='{val}'")
    lines.append("export NODE_USE_ENV_PROXY='1'")
    try:
        _write_private(root / 'proxy.env', '\n'.join(lines) + '\n')
    except OSError:
        pass


def _strip_relay_firefox_block(text: str) -> str:
    text = re.sub(
        re.escape(FF_START) + r'.*?' + re.escape(FF_END),
        '',
        text,
        flags=re.S,
    )
    text = re.sub(
        r'// Managed by Relay\nuser_pref\("network\.proxy\.type",\s*5\);\n?',
        '',
        text,
    )
    return text


def ensure_firefox_system_proxy(home: Path, firefox_running: bool = False):
    """Temporarily ensure existing Firefox profiles use system proxy (type=5) while Relay is active.

    Returns list of profile paths modified so release() can cleanly revert user.js.
    """
    modified = []
    if firefox_running:
        return modified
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
                m = re.search(r'user_pref\("network\.proxy\.type",\s*([04])\);', text)
                if not m:
                    continue
                prev_type = int(m.group(1))
                user_js = prof / 'user.js'
                if user_js.is_symlink():
                    continue
                had_user_js = user_js.is_file()
                existing = user_js.read_text(errors='ignore') if had_user_js else ''
                cleaned = _strip_relay_firefox_block(existing)
                sep = '\n' if cleaned and not cleaned.endswith('\n') else ''
                block = FF_START + 'user_pref("network.proxy.type", 5);\n' + FF_END
                user_js.write_text(cleaned + sep + block, encoding='utf-8')
                if not firefox_running:
                    updated = re.sub(
                        r'user_pref\("network\.proxy\.type",\s*[04]\);',
                        'user_pref("network.proxy.type", 5);',
                        text,
                    )
                    prefs.write_text(updated, encoding='utf-8')
                modified.append({'profile': str(prof), 'had_user_js': had_user_js, 'prev_type': prev_type})
            except OSError:
                pass
    return modified


def _restore_firefox_profiles(entries: list, firefox_running: bool = False):
    for item in entries or []:
        prof = Path(item['profile']) if isinstance(item, dict) else Path(str(item))
        had_user_js = item.get('had_user_js', True) if isinstance(item, dict) else True
        prev_type = item.get('prev_type') if isinstance(item, dict) else None
        user_js = prof / 'user.js'
        try:
            if user_js.is_file() and not user_js.is_symlink():
                original = user_js.read_text(errors='ignore')
                cleaned = _strip_relay_firefox_block(original)
                if not cleaned.strip() and not had_user_js:
                    user_js.unlink(missing_ok=True)
                elif cleaned != original:
                    user_js.write_text(cleaned, encoding='utf-8')
        except OSError:
            pass
        if not firefox_running and prev_type in (0, 4):
            prefs = prof / 'prefs.js'
            try:
                if prefs.is_file() and not prefs.is_symlink():
                    text = prefs.read_text(errors='ignore')
                    updated = re.sub(
                        r'user_pref\("network\.proxy\.type",\s*5\);',
                        f'user_pref("network.proxy.type", {prev_type});',
                        text,
                    )
                    if updated != text:
                        prefs.write_text(updated, encoding='utf-8')
            except OSError:
                pass


def _merge_previous(prev_group: dict, applied_group: dict, current_group: dict, owned: bool):
    merged = dict(prev_group)
    for key, val in current_group.items():
        if key not in applied_group or applied_group[key] != val or not owned:
            merged[key] = val
    return merged


def apply(root: Path, config_dir: Path, home: Path, port: int, firefox_running: bool = False,
          desktop_only: bool = False):
    """Apply Relay's local proxy cleanly while recording previous desktop settings in a lease."""
    lease_path = root / 'proxy-lease.json'
    lease = _load_lease(lease_path)
    if lease and (lease.get('pending') or lease.get('port') != port or desktop_only):
        release(root, config_dir, firefox_running=firefox_running)
        lease = _load_lease(lease_path)
        if lease and lease.get('pending'):
            raise OSError('Could not restore the previous system proxy')
    lease = lease or {'port': 0, 'previous': {}, 'applied': {}}
    prev_port = int(lease.get('port') or 0)
    previous = lease.get('previous') or {}
    applied = lease.get('applied') or {}

    # Scrub any legacy static systemd/environment.d proxy left by older versions.
    if _cleanup_legacy_systemd_env(config_dir, {prev_port} - {0}, applied.get('systemd')) is False:
        raise OSError('Could not restore the systemd user environment')

    # 1. GNOME / GTK dconf (live-watched by Firefox, Chromium, Electron, Codex Desktop, etc.)
    cur_dconf = _snapshot_dconf()
    if cur_dconf is None and 'dconf' in applied:
        raise OSError('Cannot read the previous GNOME proxy settings')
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
    if cur_kde is None and 'kde' in applied:
        raise OSError('Cannot read the previous KDE proxy settings')
    if cur_kde is not None:
        owned_kde = _owns_kde(cur_kde, prev_port)
        previous['kde'] = _merge_previous(
            previous.get('kde') or {},
            applied.get('kde') or {},
            cur_kde,
            owned_kde,
        )

    # Preserve existing Firefox rollback entries across port updates.
    ff_entries = list(previous.get('firefox') or [])

    # Record intended changes before writes, so a crash cannot lose the rollback.
    new_applied = {}
    if cur_dconf is not None:
        new_applied['dconf'] = _dconf_values(port)
    if cur_kde is not None:
        new_applied['kde'] = _kde_values(port)
    env = None if desktop_only else _snapshot_systemd_env()
    new_applied['systemd'] = [name for name in ENV_KEYS if env is not None and
                              name.lower() != 'no_proxy' and env.get(name.lower()) is None
                              and env.get(name.upper()) is None]
    lease = {'port': port, 'previous': previous, 'applied': new_applied}
    _save_lease(lease_path, lease)
    if cur_dconf is not None:
        _apply_dconf(port)
    if cur_kde is not None:
        _apply_kde(port)
    if desktop_only:
        return

    if new_applied['systemd']:
        values = [f'{name}=http://127.0.0.1:{port}' for name in new_applied['systemd']]
        try:
            sp.run(['systemctl', '--user', 'set-environment', *values],
                   stdout=sp.DEVNULL, stderr=sp.DEVNULL, timeout=3)
        except (OSError, sp.SubprocessError):
            pass

    # 3. Dynamic self-cleaning terminal proxy files (Fish conf.d + proxy.env)
    _write_shell_env(root, port)
    if _apply_fish_conf(root, config_dir, port):
        new_applied['fish'] = True

    # 4. Reversible Firefox system proxy compatibility
    newly_mod = ensure_firefox_system_proxy(home, firefox_running=firefox_running)
    seen_profs = {e['profile'] for e in ff_entries if isinstance(e, dict) and 'profile' in e}
    for entry in newly_mod:
        if entry['profile'] not in seen_profs:
            ff_entries.append(entry)
            seen_profs.add(entry['profile'])
    if ff_entries:
        previous['firefox'] = ff_entries
        new_applied['firefox'] = True

    lease['previous'] = previous
    lease['applied'] = new_applied
    _save_lease(lease_path, lease)


def release(root: Path, config_dir: Path, extra_port: int = 0, firefox_running: bool = False) -> bool:
    """Restore previous system proxy settings for all subsystems owned by Relay."""
    lease_path = root / 'proxy-lease.json'
    lease = _load_lease(lease_path)

    # Always remove ephemeral shell proxy files and legacy markers first so live terminals
    # drop Relay's proxy on their very next prompt/command.
    _remove_fish_conf(config_dir)
    for ephemeral in ('proxy.env', 'sys-dconf.owned', 'sys-kde.owned', 'browser.dconf'):
        (root / ephemeral).unlink(missing_ok=True)

    lease_port = int(lease.get('port') or 0) if lease else 0
    env_ok = _cleanup_legacy_systemd_env(config_dir, {p for p in (lease_port, extra_port) if p},
                                         (lease or {}).get('applied', {}).get('systemd'))

    if lease is None:
        return False

    previous = lease.get('previous') or {}
    applied = lease.get('applied') or {}
    restored = False

    pending = set()
    if env_ok is False:
        pending.add('systemd')
    if 'dconf' in previous and 'dconf' in applied:
        cur_dconf = _snapshot_dconf()
        if cur_dconf is None:
            pending.add('dconf')
        else:
            owned = _owns_dconf(cur_dconf, lease_port)
            # Treat a host and its port as a pair when another client takes over.
            keys = {}
            for key, val in applied['dconf'].items():
                protocol, _, field = key.partition('/')
                if not field:
                    if owned:
                        keys[key] = val
                elif (cur_dconf.get(protocol + '/host') == "'127.0.0.1'" and
                      cur_dconf.get(protocol + '/port') == str(lease_port)):
                    keys[key] = val
            # A failed write can leave just the port or host behind. Retry only
            # while the rest of that pair still matches the last restore attempt.
            for key, guard in lease.get('retry_dconf', {}).items():
                if all(cur_dconf.get(k) == v for k, v in guard.items()):
                    keys[key] = applied['dconf'][key]
            if keys and _restore_dconf(previous['dconf'], keys, cur_dconf) is False:
                pending.add('dconf')
                retry = lease['retry_dconf'] = {}
                for key in keys:
                    protocol, _, field = key.partition('/')
                    siblings = [protocol + '/host', protocol + '/port'] if field else ['http/host', 'http/port']
                    retry[key] = {k: previous['dconf'].get(k) for k in siblings if k != key}
            restored = True

    if 'kde' in previous and 'kde' in applied:
        cur_kde = _snapshot_kde(config_dir)
        if cur_kde is None:
            pending.add('kde')
        else:
            # A failed ProxyType/NoProxyFor write may outlive both endpoints.
            retry = lease.get('retry_kde')
            keys = applied['kde'] if _owns_kde(cur_kde, lease_port) else {
                k: v for k, v in applied['kde'].items() if k in ('httpProxy', 'httpsProxy')}
            if retry and cur_kde.get('httpProxy') == previous['kde'].get('httpProxy'):
                keys.update({k: applied['kde'][k] for k in retry})
            if _restore_kde(previous['kde'], keys, cur_kde) is False:
                pending.add('kde')
                lease['retry_kde'] = list(keys)
            restored = True

    if previous.get('firefox'):
        _restore_firefox_profiles(previous['firefox'], firefox_running=firefox_running)
        if firefox_running:
            pending.add('firefox')
        restored = True

    if pending:
        for name in ('dconf', 'kde', 'firefox'):
            if name not in pending:
                applied.pop(name, None)
                previous.pop(name, None)
        if 'systemd' not in pending:
            applied['systemd'] = []
        lease['pending'] = sorted(pending - {'firefox'})
        _save_lease(lease_path, lease)
    else:
        lease_path.unlink(missing_ok=True)
    return restored and not (pending - {'firefox'})


def restored_direct(config_dir: Path, lease: dict, port: int) -> bool:
    """Only serve cached HTTP clients after restoring our own direct desktop."""
    if not port or not lease or lease.get('port') != port or lease.get('pending'):
        return False
    applied = lease.get('applied') or {}
    if 'dconf' in applied:
        current = _snapshot_dconf()
        if current is None or current.get('mode') not in (None, "'none'"):
            return False
    if 'kde' in applied:
        current = _snapshot_kde(config_dir)
        if current is None or current.get('ProxyType') not in (None, '', '0'):
            return False
    env = _snapshot_systemd_env()
    if env is None:
        return not applied.get('systemd')
    return not any(v for k, v in env.items() if k.lower() != 'no_proxy')


def restore_system(root: Path, config_dir: Path, **options):
    """Keep the listener alive if the desktop would still point to a dead port."""
    for _ in range(2):
        release(root, config_dir, **options)
        lease = _load_lease(root / 'proxy-lease.json')
        if not lease or not lease.get('pending'):
            return
    raise OSError('Could not restore the previous system proxy')
