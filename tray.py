#!/usr/bin/python3
"""System tray controller for Relay on Linux (GTK3 + AyatanaAppIndicator3)."""
import atexit
import fcntl
import json
import os
from pathlib import Path
import shutil
import signal
import subprocess as sp
import sys

here = Path(__file__).resolve().parent
root = Path(os.environ.get('XDG_CONFIG_HOME') or Path.home() / '.config') / 'relay-ai'
root.mkdir(parents=True, exist_ok=True, mode=0o700)
lock = (root / 'tray.lock').open('a')
try:
    fcntl.flock(lock, fcntl.LOCK_EX | fcntl.LOCK_NB)
except BlockingIOError:
    sys.exit()

# Record PID so Electron Ctrl+Q / full-quit can cleanly signal the tray to exit.
try:
    (root / 'tray.pid').write_text(str(os.getpid()), encoding='utf-8')
except OSError:
    pass

import gi
gi.require_version('Gtk', '3.0')
gi.require_version('AyatanaAppIndicator3', '0.1')
from gi.repository import Gio, GLib, Gtk, AyatanaAppIndicator3 as Indicator


def electron_bin():
    return shutil.which('electron43') or shutil.which('electron') or '/usr/bin/electron43'


def launch(*args):
    sp.Popen(args, start_new_session=True, stdin=sp.DEVNULL, stdout=sp.DEVNULL, stderr=sp.DEVNULL)


def rpc(payload):
    result = sp.run(
        ['/usr/bin/python3', here / 'relay.py', 'rpc'],
        input=json.dumps(payload).encode('utf-8'),
        stdout=sp.PIPE,
        stderr=sp.DEVNULL,
    )
    lines = result.stdout.splitlines()
    if not lines:
        return None
    try:
        return json.loads(lines[-1])
    except ValueError:
        return None


def lang_is_ru():
    try:
        return (root / 'language').read_text(encoding='utf-8').strip() == 'ru'
    except OSError:
        return False


_cleaned_up = False


def cleanup_on_exit(persist_pause=False):
    global _cleaned_up
    if _cleaned_up:
        return
    _cleaned_up = True
    try:
        indicator.set_status(Indicator.IndicatorStatus.PASSIVE)
    except Exception:
        pass
    try:
        if persist_pause:
            rpc({'action': 'disconnect'})
        else:
            sp.run(['/usr/bin/python3', here / 'relay.py', 'stop-runtime'],
                   stdout=sp.DEVNULL, stderr=sp.DEVNULL, timeout=5)
    except Exception:
        pass
    try:
        (root / 'tray.pid').unlink(missing_ok=True)
    except OSError:
        pass


atexit.register(cleanup_on_exit)


def control(action, quit_ui=False):
    if quit_ui:
        cleanup_on_exit(persist_pause=True)
        launch(electron_bin(), here / 'main.js', '--relay-quit')
        Gtk.main_quit()
        return
    answer = rpc({'action': action})
    if not answer or 'error' in answer:
        if shutil.which('notify-send'):
            msg = 'Откройте Relay для проверки подключения.' if lang_is_ru() else 'Open Relay to check the connection.'
            launch('notify-send', 'Relay', msg)
        refresh_menu()
        return
    refresh_menu()


indicator = Indicator.Indicator.new(
    'relay-ai',
    str(here / 'relay.svg'),
    Indicator.IndicatorCategory.APPLICATION_STATUS,
)
indicator.set_status(Indicator.IndicatorStatus.ACTIVE)
indicator.set_title('Relay')

menu = Gtk.Menu()
status_item = Gtk.MenuItem(label='Relay')
status_item.set_sensitive(False)
menu.append(status_item)
menu.append(Gtk.SeparatorMenuItem())

open_item = Gtk.MenuItem(label='Open Relay')
open_item.connect('activate', lambda *_: launch(here / 'Relay'))
menu.append(open_item)

toggle_item = Gtk.MenuItem(label='Connect')
_is_connected = False


def on_toggle(*_):
    control('disconnect' if _is_connected else 'connect')


toggle_item.connect('activate', on_toggle)
menu.append(toggle_item)

quit_item = Gtk.MenuItem(label='Disconnect and quit')
quit_item.connect('activate', lambda *_: control('disconnect', True))
menu.append(quit_item)


def refresh_menu(*_):
    global _is_connected
    ru = lang_is_ru()
    st = rpc({'action': 'state'}) or {}
    has_proxy = bool(st.get('proxy'))
    running = bool(st.get('running') and not st.get('paused'))
    _is_connected = running

    if not has_proxy:
        status_line = 'Прокси не настроен' if ru else 'No proxy yet'
    elif running:
        name = st.get('name') or st['proxy'].get('server', '')
        ms = st.get('lastMs')
        status_line = f'{name} · {ms} {"мс" if ru else "ms"}' if ms else (f'{name} · {"Подключён" if ru else "Connected"}')
    else:
        status_line = 'Нет подключения' if ru else 'Disconnected'

    status_item.set_label(status_line)
    open_item.set_label('Открыть Relay' if ru else 'Open Relay')
    toggle_item.set_label(('Отключиться' if ru else 'Disconnect') if running else ('Подключиться' if ru else 'Connect'))
    toggle_item.set_sensitive(has_proxy)
    quit_item.set_label('Отключиться и выйти' if ru else 'Disconnect and quit')
    return False


_pending_refresh = 0


def schedule_refresh(*_):
    global _pending_refresh
    if _pending_refresh:
        GLib.source_remove(_pending_refresh)
    _pending_refresh = GLib.timeout_add(250, refresh_menu)


def on_exit_signal(*_):
    cleanup_on_exit(persist_pause=False)
    Gtk.main_quit()
    return GLib.SOURCE_REMOVE


for sig in (signal.SIGTERM, signal.SIGINT, signal.SIGHUP):
    try:
        GLib.unix_signal_add(GLib.PRIORITY_HIGH, sig, on_exit_signal)
    except Exception:
        signal.signal(sig, lambda *_: on_exit_signal())

monitors = []
for name in ('language', 'process.json', 'proxy.json', 'status.json'):
    m = Gio.File.new_for_path(str(root / name)).monitor_file(Gio.FileMonitorFlags.NONE, None)
    m.connect('changed', schedule_refresh)
    monitors.append(m)

refresh_menu()
menu.show_all()
indicator.set_menu(menu)
if sys.argv[1:] == ['boot']:
    launch('/usr/bin/python3', here / 'relay.py', 'boot')
Gtk.main()
