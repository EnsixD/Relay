"""Import HAPP domain and IP routing lists without loading any VPN core."""
import base64
import binascii
import ipaddress
import json
import os
from pathlib import Path
import re
import subprocess as sp
from vps import Problem

def decode(raw):
    value=raw.strip().strip('\\').replace('\\:',':')
    if len(value)>1000000:
        raise Problem('Слишком большой профиль. Максимум 1 МБ.')
    if value=='RoscomVPN':
        value=Path(__file__).with_name('RoscomVPN.json').read_text()
    try:
        if value.startswith('happ://routing/onadd/'):
            value=base64.b64decode(value.split('/',4)[4].strip()+'===',altchars=b'-_').decode()
        profile=json.loads(value)
    except (ValueError,UnicodeError,binascii.Error,RecursionError):
        raise Problem('Проверьте ссылку happ://routing/onadd/ или JSON профиля.') from None
    if not isinstance(profile,dict):
        raise Problem('Ожидался JSON-объект HAPP.')
    name=profile.get('Name','HAPP')
    order=str(profile.get('RouteOrder','block-proxy-direct')).lower().split('-')
    if sorted(order)!=['block','direct','proxy'] or not isinstance(name,str):
        raise Problem('Проверьте имя и порядок маршрутов HAPP.')
    strategy=profile.get('DomainStrategy','AsIs')
    if strategy not in ('AsIs','IPIfNonMatch','IPOnDemand'):
        raise Problem('Неизвестная стратегия DNS в профиле.')
    final=str(profile.get('GlobalProxy','true')).lower()
    if final not in ['true','false']:
        raise Problem('Проверьте параметр GlobalProxy.')
    rules=[]
    counts={}
    for tag in order:
        counts[tag]=0
        for kind,field in [('Sites','domain'),('Ip','ip')]:
            values=profile.get(tag.title()+kind) or []
            if not isinstance(values,list):
                raise Problem('Правила HAPP должны быть списками.')
            for entry in values:
                if not isinstance(entry,str) or not entry.strip() or len(entry)>2000:
                    raise Problem('Некорректная запись в профиле.')
                if field=='ip':
                    if re.fullmatch(r'geoip:!?[\w.-]+',entry):
                        continue
                    try:
                        ipaddress.ip_network(entry,strict=False)
                    except ValueError:
                        raise Problem('Проверьте IP и подсети профиля.') from None
                elif ':' in entry and not entry.startswith(('geosite:','domain:','full:','keyword:','regexp:')):
                    raise Problem('Неизвестный тип доменного правила. Внешние файлы недоступны.')
            if values:
                rules.append(dict(type='field',outboundTag=tag,**{field:values}))
                counts[tag]+=len(values)
    if not rules:
        raise Problem('В профиле нет правил Direct, Proxy или Block.')
    return dict(urls={k.lower():v for k,v in profile.items() if k.lower() in ('geoipurl','geositeurl') and isinstance(v,str)},name=name[:80],counts=counts,rules=rules,strategy=strategy,
                final='proxy' if final=='true' else 'direct')

import hashlib
import socket
import tempfile
from urllib.parse import urlsplit, urljoin

def number(data,p):
    x=0
    for n in range(10):
        b=data[p+n]
        x|=(b&127)<<(n*7)
        if b<128:
            return x,p+n+1
    raise ValueError

def fields(data):
    # The V2Ray GeoSite and GeoIP protobuf schemas only need varint and bytes.
    p=0
    while p<len(data):
        tag,p=number(data,p)
        v,p=number(data,p)
        if tag&7==0:
            yield tag>>3,v
        elif tag&7==2 and v<=len(data)-p:
            yield tag>>3,data[p:p+v]
            p+=v
        else:
            raise ValueError

def groups(file,needed,kind):
    if file.stat().st_size>100_000_000:
        raise Problem('Слишком большая база Geo.')
    result={}
    for tag,group in fields(memoryview(file.read_bytes())):
        if tag!=1:continue
        code=next(bytes(v).decode().lower() for k,v in fields(group) if k==1 and isinstance(v,memoryview))
        if code not in needed:continue
        entries=[]
        for k,entry in fields(group):
            if k!=2:continue
            val=dict(fields(entry))
            if kind=='geoip':
                addr=ipaddress.ip_address(bytes(val[1]))
                entries.append(('ip',str(ipaddress.ip_network((addr,val.get(2,0)),strict=False))))
            else:
                mode=['keyword','regex','suffix','full'][val.get(1,0)]
                entries.append((mode,bytes(val[2]).decode()))
        result[code]=entries
    return result

def progress(label,done=0,total=0):
    print(json.dumps(dict(progress=label,done=done,total=total)),flush=True)

def download(url,dest,label):
    import requests
    try:
        for _ in range(5):
            u=urlsplit(url)
            if u.scheme!='https' or not u.hostname or u.username or u.port not in (443,None):
                raise Problem('База должна быть доступна по HTTPS.')
            if any(not ipaddress.ip_address(a[4][0]).is_global for a in socket.getaddrinfo(u.hostname,443)):
                raise Problem('Локальные адреса в ссылках на базы не поддерживаются.')
            progress('Загрузка '+label+' · '+u.hostname)
            with requests.get(url,stream=True,allow_redirects=False,timeout=(8,20),headers={'Accept-Encoding':'identity'}) as response:
                if response.is_redirect:
                    url=urljoin(url,response.headers['location'])
                    continue
                response.raise_for_status()
                size=int(response.headers.get('Content-Length',0))
                done=0
                progress(label,0,size)
                with tempfile.NamedTemporaryFile(dir=dest.parent,delete=False) as out:
                    try:
                        for chunk in response.iter_content(65536):
                            done+=len(chunk)
                            if done>100_000_000:raise Problem('База больше 100 МБ.')
                            out.write(chunk)
                            progress(label,done,size)
                        if not done or size and size!=done:raise Problem('База загружена не полностью.')
                        out.flush()
                        os.replace(out.name,dest)
                    finally:
                        Path(out.name).unlink(missing_ok=True)
                return
    except (OSError,ValueError,requests.RequestException):
        pass
    raise Problem('Не удалось скачать '+label+'. Проверьте сеть или выберите папку с базами.')

def validate(profile,data,folder=''):
    cache=data/'relay-ai/geo'
    cache.mkdir(parents=True,exist_ok=True)
    root=data/'Happ/routing'
    paths=[Path(folder).expanduser()] if folder else [p for p in root.glob('*/*') if p.name==profile['name']]
    allgroups={}
    for kind in ('geosite','geoip'):
        need={v.split(':',1)[1].lower() for rule in profile['rules'] for v in rule.get('domain',rule.get('ip',[])) if v.startswith(kind+':')}
        if not need:continue
        label=kind+'.dat'
        url=profile['urls'].get(kind+'url','')
        dest=cache/(hashlib.sha256(url.encode()).hexdigest()+'-'+label)
        candidates=[p/label for p in paths]+[dest]
        if not url and not folder:candidates.append(Path('/opt/happ/bin/core')/label)
        progress('Проверка '+label)
        for file in candidates+[None]:
            if file is None:
                if not url or folder:
                    raise Problem('Нет подходящей базы '+label+'. Выберите папку с файлами Geo.')
                download(url,dest,label)
                file=dest
            if not file.is_file():continue
            try:
                result=groups(file,need,kind)
            except (ValueError,IndexError,TypeError,KeyError,StopIteration,OverflowError):
                if file==dest:dest.unlink(missing_ok=True)
                continue
            if need<=result.keys():
                allgroups.update({kind+':'+k:v for k,v in result.items()})
                break
        else:
            raise Problem('Ошибка '+label+'. Не все группы найдены в базе.')
    rules=[]
    for rule in profile['rules']:
        row={'action':rule['outboundTag']}
        for val in rule.get('domain',rule.get('ip',[])):
            if val.lower() in allgroups:
                entries=allgroups[val.lower()]
            elif 'ip' in rule:
                entries=[('ip',str(ipaddress.ip_network(val,strict=False)))]
            else:
                typ,sep,name=val.partition(':')
                mode={'domain':'suffix','regexp':'regex','full':'full','keyword':'keyword'}.get(typ,'keyword') if sep else 'keyword'
                entries=[(mode,name if sep else val)]
            for mode,name in entries:
                row.setdefault(mode,[]).append(name)
        rules.append(row)
    payload=json.dumps(dict(rules=rules)).encode()
    test=sp.run([Path(__file__).with_name('relay-net'),'test'],input=payload,timeout=20)
    if test.returncode:
        raise Problem('Неподдерживаемое регулярное выражение или IP.')
    out=cache/(hashlib.sha256(payload).hexdigest()+'.json')
    with tempfile.NamedTemporaryFile(dir=cache,delete=False) as f:
        f.write(payload)
    os.replace(f.name,out)
    return dict(name=profile['name'],counts=profile['counts'],strategy=profile['strategy'],final=profile['final'],file=str(out))
