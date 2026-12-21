#!/usr/bin/python3
import fcntl,json,sys,subprocess as sp
from pathlib import Path
import os

here=Path(__file__).resolve().parent
root=Path(os.environ.get('XDG_CONFIG_HOME') or Path.home()/'.config')/'relay-ai'
root.mkdir(parents=True,exist_ok=True,mode=0o700)
lock=(root/'tray.lock').open('a')
try:
    fcntl.flock(lock,fcntl.LOCK_EX|fcntl.LOCK_NB)
except BlockingIOError:
    sys.exit()

import gi
gi.require_version('Gtk','3.0')
gi.require_version('AyatanaAppIndicator3','0.1')
from gi.repository import Gio,Gtk,AyatanaAppIndicator3 as Indicator

def launch(*args):
    sp.Popen(args,start_new_session=True,stdin=sp.DEVNULL,stdout=sp.DEVNULL,stderr=sp.DEVNULL)

def control(action,quit_ui=False):
    request=json.dumps({'action':action}).encode()
    result=sp.run(['/usr/bin/python3',here/'relay.py','rpc'],input=request,stdout=sp.PIPE)
    try:
        answer=json.loads(result.stdout.splitlines()[-1])
        if 'error' in answer:raise ValueError()
    except (ValueError,IndexError):
        launch('notify-send','Relay','Open Relay to check the connection.')
        return
    if quit_ui:
        indicator.set_status(Indicator.IndicatorStatus.PASSIVE)
        launch('/usr/bin/electron43',here/'main.js','--relay-quit')
        Gtk.main_quit()

indicator=Indicator.Indicator.new('relay-ai',str(here/'relay.svg'),Indicator.IndicatorCategory.APPLICATION_STATUS)
indicator.set_status(Indicator.IndicatorStatus.ACTIVE)
indicator.set_title('Relay')
menu=Gtk.Menu()
buttons=[]
for label,callback in [
    ('Открыть Relay',lambda *_:launch(here/'Relay')),
    ('Подключиться',lambda *_:control('connect')),
    ('Отключиться',lambda *_:control('disconnect')),
    ('Отключиться и выйти',lambda *_:control('disconnect',True))]:
    button=Gtk.MenuItem(label=label)
    button.connect('activate',callback)
    menu.append(button)
    buttons.append((button,label))
def translate(*args):
    try:
        lang=(root/'language').read_text()
    except OSError:
        lang='en'
    for (button,label),english in zip(buttons,['Open Relay','Connect','Disconnect','Disconnect and quit']):
        button.set_label(label if lang=='ru' else english)
monitor=Gio.File.new_for_path(str(root/'language')).monitor_file(Gio.FileMonitorFlags.NONE,None)
monitor.connect('changed',translate)
translate()
menu.show_all()
indicator.set_menu(menu)
if sys.argv[1:]==['boot']:
    launch('/usr/bin/python3',here/'relay.py','boot')
Gtk.main()
