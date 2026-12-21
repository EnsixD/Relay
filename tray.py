#!/usr/bin/python3
import fcntl,sys,subprocess as sp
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
from gi.repository import Gtk,AyatanaAppIndicator3 as Indicator

def launch(*args):
    sp.Popen(args,start_new_session=True,stdin=sp.DEVNULL,stdout=sp.DEVNULL,stderr=sp.DEVNULL)

def quit_app(*_):
    sp.run(['/usr/bin/python3',here/'relay.py','rpc'],input=b'{"action":"stop"}',stdout=sp.DEVNULL)
    Gtk.main_quit()

indicator=Indicator.Indicator.new('relay-ai',str(here/'relay.svg'),Indicator.IndicatorCategory.APPLICATION_STATUS)
indicator.set_status(Indicator.IndicatorStatus.ACTIVE)
indicator.set_title('Relay')
menu=Gtk.Menu()
for label,callback in [
    ('Открыть Relay',lambda *_:launch(here/'Relay')),
    ('Запустить прокси',lambda *_:launch('/usr/bin/python3',here/'relay.py','boot')),
    ('Остановить прокси и выйти',quit_app)]:
    button=Gtk.MenuItem(label=label)
    button.connect('activate',callback)
    menu.append(button)
menu.show_all()
indicator.set_menu(menu)
if sys.argv[1:]==['boot']:
    launch('/usr/bin/python3',here/'relay.py','boot')
Gtk.main()
