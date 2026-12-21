"""Deploy a standalone HTTPS forward proxy over a pinned, short-lived SSH session."""
import base64
import hashlib
import os
from pathlib import Path
import re
import subprocess as sp
import tempfile

class Problem(Exception):
    pass

def server(req):
    host = req.get('host','').strip().lower()
    login = req.get('login','').strip()
    port = str(req.get('port',''))
    if not re.fullmatch(r'[a-z0-9][a-z0-9.-]{0,252}',host) or not re.fullmatch(r'[a-zA-Z_][\w.-]{0,63}',login):
        raise Problem('Укажите IPv4 или имя сервера и логин SSH.')
    if not re.fullmatch('[0-9]{1,5}',port) or not 1 <= int(port) <= 65535:
        raise Problem('Укажите порт SSH от 1 до 65535.')
    return dict(scheme='ssh', server=host, server_port=int(port), login=login)

def scan(info):
    host, port = info['server'], info['server_port']
    try:
        res = sp.run(['ssh-keyscan','-T','5','-p',str(port),'-t','ed25519,ecdsa,rsa',host],
                     timeout=8,stdout=sp.PIPE,stderr=sp.DEVNULL,text=True)
    except sp.TimeoutExpired:
        raise Problem('Сервер SSH не ответил вовремя.')
    keys = {}
    for line in res.stdout.splitlines():
        parts = line.split()
        if len(parts)==3:
            keys[parts[1]]=parts[2]
    for kind in ('ssh-ed25519','ecdsa-sha2-nistp256','ssh-rsa'):
        if kind in keys:
            blob = keys[kind]
            digest = hashlib.sha256(base64.b64decode(blob)).digest()
            return dict(fingerprint='SHA256:'+base64.b64encode(digest).decode().rstrip('='),
                        hostkey=kind+' '+blob)
    raise Problem('Не получен ключ SSH. Проверьте адрес и порт.')

def options(info, hosts):
    host, port = info['server'], info['server_port']
    target = host if port==22 else f'[{host}]:{port}'
    hosts.write_text(target+' '+info['hostkey']+'\n')
    return ['ssh','-F','/dev/null','-p',str(port),'-l',info['login'],
            '-o','ConnectTimeout=7','-o','StrictHostKeyChecking=yes',
            '-o','GlobalKnownHostsFile=/dev/null','-o','UserKnownHostsFile='+str(hosts),
            '-o','UpdateHostKeys=no','-o','ForwardAgent=no','-o','NumberOfPasswordPrompts=1']

def ssh(info,req,command,payload=b'',timeout=25):
    password=req.get('password','')
    identity=req.get('identity','').strip()
    rd=None
    with tempfile.TemporaryDirectory() as tmp:
        args=options(info,Path(tmp)/'hosts')
        if password:
            if '\n' in password or '\r' in password or len(password)>2048:
                raise Problem('Недопустимый пароль.')
            rd,wr=os.pipe()
            os.write(wr,(password+'\n').encode())
            os.close(wr)
            args=['sshpass','-d',str(rd),*args,'-o','PreferredAuthentications=password,keyboard-interactive']
        else:
            args+=['-o','BatchMode=yes']
            if identity:
                key=Path(identity).expanduser()
                if not key.is_absolute() or not key.is_file():
                    raise Problem('Выберите файл закрытого ключа.')
                args+=['-i',str(key),'-o','IdentitiesOnly=yes']
        try:
            proc=sp.run([*args,info['server'],command],input=payload,stdout=sp.PIPE,stderr=sp.DEVNULL,
                        pass_fds=(rd,) if rd is not None else (),timeout=timeout)
        finally:
            if rd is not None:os.close(rd)
    if proc.returncode==72:
        raise Problem('Relay уже установлен на сервере. Используйте сохранённое подключение.')
    if proc.returncode:
        raise Problem('Ошибка SSH. Проверьте вход, доступность systemd и OpenSSL. Для защищённого ключа используйте ssh-agent.')
    return proc.stdout

INSTALL=r"""
set -eu
umask 077
if [ "$(id -u)" = 0 ]; then
 dir=/opt/relay-ai
 units=/etc/systemd/system
 ctl() { systemctl "$@"; }
else
 dir="$HOME/.local/share/relay-vps"
 units="$HOME/.config/systemd/user"
 ctl() { systemctl --user "$@"; }
fi
case "$dir" in *[!A-Za-z0-9_./-]*) exit 1;; esac
unit="$units/relay-ai-proxy.service"
[ ! -e "$unit" ] && [ ! -e "$dir" ] || exit 72
command -v openssl >/dev/null
ctl show-environment >/dev/null
mkdir -p "$units" "$(dirname "$dir")"
mkdir "$dir"
cd "$dir"
rollback() {
 ctl disable --now relay-ai-proxy.service >/dev/null 2>&1 || true
 rm -f "$unit" relay-net config.json server.crt server.key
 rmdir "$dir" || true
 ctl daemon-reload || true
}
trap rollback EXIT
tar -xf - relay-net config.json
chmod 700 relay-net
chmod 600 config.json
openssl req -new -x509 -nodes -days 730 -newkey ec -pkeyopt ec_paramgen_curve:prime256v1 -subj /CN=Relay -addext "subjectAltName=ALT_VALUE" -keyout server.key -out server.crt 2>/dev/null
cat > "$unit" <<EOF
[Unit]
Description=Relay HTTPS forward proxy
After=network.target
[Service]
WorkingDirectory=$dir
ExecStart=$dir/relay-net serve
StandardInput=file:$dir/config.json
Restart=on-failure
RestartSec=5
NoNewPrivileges=yes
[Install]
WantedBy=default.target
EOF
if [ "$(id -u)" = 0 ]; then
 chmod 755 "$dir" relay-net
 chmod 644 server.crt
 sed -i '/^StandardInput=/d' "$unit"
 sed -i "/^\[Service\]/a DynamicUser=yes\\nPrivateTmp=yes\\nProtectSystem=strict\\nProtectHome=yes\\nLoadCredential=server.key:$dir/server.key\\nLoadCredential=config.json:$dir/config.json" "$unit"
fi
ctl daemon-reload
ctl enable --now relay-ai-proxy.service >/dev/null
sleep 1
ctl is-active --quiet relay-ai-proxy.service
cat server.crt
trap - EXIT
"""

def setup(info,req,root):
    import io,ipaddress,json,tarfile,secrets,ssl
    from routing import progress
    if not req.get('install'):
        raise Problem('Подтвердите установку HTTPS-прокси на VPS.')
    port=str(req.get('proxyPort',''))
    if not port.isdecimal() or not 1024<=int(port)<=65535 or int(port)==info['server_port']:
        raise Problem('Выберите свободный порт от 1024 до 65535, отличный от SSH.')
    key=scan(info)
    if req.get('fingerprint')!=key['fingerprint']:
        raise Problem('Ключ сервера изменился. Повторно сверьте отпечаток с данными VPS.')
    info['hostkey']=key['hostkey']
    progress('Проверка SSH и архитектуры сервера')
    arch=ssh(info,req,'uname -sm').strip()
    if arch not in (b'Linux x86_64',b'Linux aarch64'):
        raise Problem('Поддерживается Linux x86-64 или ARM64 с systemd.')
    binary=Path(__file__).with_name('relay-net-arm64' if arch.endswith(b'aarch64') else 'relay-net')
    host=info['server']
    proxy=dict(scheme='https',server=host,server_port=int(port),username='relay',password=secrets.token_urlsafe(32))
    try:
        alt='IP:'+str(ipaddress.IPv4Address(host))
    except ValueError:
        alt='DNS:'+host
    data=io.BytesIO()
    with tarfile.open(fileobj=data,mode='w') as archive:
        archive.add(binary,arcname='relay-net',recursive=False)
        config=json.dumps(dict(port=int(port),remote=True,proxy=proxy)).encode()
        item=tarfile.TarInfo('config.json')
        item.size=len(config)
        archive.addfile(item,io.BytesIO(config))
    progress('Установка службы HTTPS на VPS')
    cert=ssh(info,req,INSTALL.replace('ALT_VALUE',alt),data.getvalue(),100).decode()
    proxy['cert']=cert[cert.index('-----BEGIN CERTIFICATE-----'):]
    ssl.PEM_cert_to_DER_cert(proxy['cert'])
    from relay import write
    write(root/'vps.json',json.dumps(proxy))
    progress('SSH отключён. Проверяем HTTPS-прокси')
    return proxy
