const $ = s=>document.querySelector(s)
// Local SVG assets from SVGL and Lucide. See icons/SOURCES.md.
const brands={
  "chatgpt": "openai_dark",
  "openai": "openai_dark",
  "anthropic": "claude-ai-icon",
  "claude": "claude-code",
  "codex": "codex_dark",
  "discord": "discord",
  "webdiscord": "discord",
  "telegram": "telegram",
  "webtelegram": "telegram",
  "youtube": "youtube",
  "instagram": "instagram-icon",
  "x": "x_dark",
  "reddit": "reddit",
  "gemini": "gemini",
  "perplexity": "perplexity",
  "deepseek": "deepseek",
  "grok": "grok-dark",
  "antigravity": "antigravity",
  "firefox": "firefox",
  "cursor": "cursor_dark",
  "claude-desktop": "claude-ai-icon",
  "codex-desktop": "codex_dark",
  "antigravity-ide": "antigravity"
}
const symbols={
  "key": "<path d=\"M2.586 17.414A2 2 0 0 0 2 18.828V21a1 1 0 0 0 1 1h3a1 1 0 0 0 1-1v-1a1 1 0 0 1 1-1h1a1 1 0 0 0 1-1v-1a1 1 0 0 1 1-1h.172a2 2 0 0 0 1.414-.586l.814-.814a6.5 6.5 0 1 0-4-4z\" /><circle cx=\"16.5\" cy=\"7.5\" r=\".5\" fill=\"currentColor\" />",
  "lock": "<circle cx=\"12\" cy=\"16\" r=\"1\" /><rect x=\"3\" y=\"10\" width=\"18\" height=\"12\" rx=\"2\" /><path d=\"M7 10V7a5 5 0 0 1 10 0v3\" />",
  "folder": "<path d=\"m6 14 1.5-2.9A2 2 0 0 1 9.24 10H20a2 2 0 0 1 1.94 2.5l-1.54 6a2 2 0 0 1-1.95 1.5H4a2 2 0 0 1-2-2V5a2 2 0 0 1 2-2h3.9a2 2 0 0 1 1.69.9l.81 1.2a2 2 0 0 0 1.67.9H18a2 2 0 0 1 2 2v2\" />",
  "layers": "<path d=\"M12.83 2.18a2 2 0 0 0-1.66 0L2.6 6.08a1 1 0 0 0 0 1.83l8.58 3.91a2 2 0 0 0 1.66 0l8.58-3.9a1 1 0 0 0 0-1.83z\" /><path d=\"M2 12a1 1 0 0 0 .58.91l8.6 3.91a2 2 0 0 0 1.65 0l8.58-3.9A1 1 0 0 0 22 12\" /><path d=\"M2 17a1 1 0 0 0 .58.91l8.6 3.91a2 2 0 0 0 1.65 0l8.58-3.9A1 1 0 0 0 22 17\" />",
  "prefs": "<path d=\"M10 5H3\" /><path d=\"M12 19H3\" /><path d=\"M14 3v4\" /><path d=\"M16 17v4\" /><path d=\"M21 12h-9\" /><path d=\"M21 19h-5\" /><path d=\"M21 5h-7\" /><path d=\"M8 10v4\" /><path d=\"M8 12H3\" />",
  "route": "<rect x=\"16\" y=\"16\" width=\"6\" height=\"6\" rx=\"1\" /><rect x=\"2\" y=\"16\" width=\"6\" height=\"6\" rx=\"1\" /><rect x=\"9\" y=\"2\" width=\"6\" height=\"6\" rx=\"1\" /><path d=\"M5 16v-3a1 1 0 0 1 1-1h12a1 1 0 0 1 1 1v3\" /><path d=\"M12 12V8\" />",
  "server": "<rect width=\"20\" height=\"8\" x=\"2\" y=\"2\" rx=\"2\" ry=\"2\" /><rect width=\"20\" height=\"8\" x=\"2\" y=\"14\" rx=\"2\" ry=\"2\" /><line x1=\"6\" x2=\"6.01\" y1=\"6\" y2=\"6\" /><line x1=\"6\" x2=\"6.01\" y1=\"18\" y2=\"18\" />",
  "grid": "<rect width=\"7\" height=\"7\" x=\"3\" y=\"3\" rx=\"1\" /><rect width=\"7\" height=\"7\" x=\"14\" y=\"3\" rx=\"1\" /><rect width=\"7\" height=\"7\" x=\"14\" y=\"14\" rx=\"1\" /><rect width=\"7\" height=\"7\" x=\"3\" y=\"14\" rx=\"1\" />",
  "globe": "<circle cx=\"12\" cy=\"12\" r=\"10\" /><path d=\"M12 2a14.5 14.5 0 0 0 0 20 14.5 14.5 0 0 0 0-20\" /><path d=\"M2 12h20\" />",
  "terminal": "<path d=\"M12 19h8\" /><path d=\"m4 17 6-6-6-6\" />",
  "minus": "<path d=\"M5 12h14\" />",
  "plus": "<path d=\"M5 12h14\" /><path d=\"M12 5v14\" />",
  "close": "<path d=\"M18 6 6 18\" /><path d=\"m6 6 12 12\" />",
  "help": "<circle cx=\"12\" cy=\"12\" r=\"10\" /><path d=\"M9 9.5a3 2.5 0 0 1 6 0c0 2-2 2-3 3.5\" /><path d=\"M12 17h.01\" />",
  "info": "<circle cx=\"12\" cy=\"12\" r=\"10\" /><path d=\"M12 16v-4\" /><path d=\"M12 8h.01\" />",
  "arrow": "<path d=\"M7 7h10v10\" /><path d=\"M7 17 17 7\" />",
  "eye": "<path d=\"M2.062 12.348a1 1 0 0 1 0-.696 10.75 10.75 0 0 1 19.876 0 1 1 0 0 1 0 .696 10.75 10.75 0 0 1-19.876 0\" /><circle cx=\"12\" cy=\"12\" r=\"3\" />",
  "refresh": "<path d=\"M3 12a9 9 0 0 1 9-9 9.75 9.75 0 0 1 6.74 2.74L21 8\" /><path d=\"M21 3v5h-5\" /><path d=\"M21 12a9 9 0 0 1-9 9 9.75 9.75 0 0 1-6.74-2.74L3 16\" /><path d=\"M8 16H3v5\" />",
  "edit": "<path d=\"M21.174 6.812a1 1 0 0 0-3.986-3.987L3.842 16.174a2 2 0 0 0-.5.83l-1.321 4.352a.5.5 0 0 0 .623.622l4.353-1.32a2 2 0 0 0 .83-.497z\" /><path d=\"m15 5 4 4\" />",
  "check": "<path d=\"M20 6 9 17l-5-5\" />",
  "hide": "<path d=\"M10.733 5.076a10.744 10.744 0 0 1 11.205 6.575 1 1 0 0 1 0 .696 10.8 10.8 0 0 1-1.444 2.49\" /><path d=\"M14.084 14.158a3 3 0 0 1-4.242-4.242\" /><path d=\"M17.479 17.499a10.75 10.75 0 0 1-15.417-5.151 1 1 0 0 1 0-.696 10.75 10.75 0 0 1 4.446-5.143\" /><path d=\"m2 2 20 20\" />"
}
function icon(id){
 const svg=document.createElementNS('http://www.w3.org/2000/svg','svg')
 svg.setAttribute('viewBox','0 0 24 24')
 svg.setAttribute('aria-hidden','true')
 svg.innerHTML='<g fill="none" stroke="currentColor" stroke-width="1.85" stroke-linecap="round" stroke-linejoin="round">'+symbols[id]+'</g>'
 return svg
}
document.querySelectorAll('[data-icon]').forEach(el=>el.prepend(icon(el.dataset.icon)))
const editor=$('#editor'), field=$('#address'), panel=$('#panel'), items=$('#items')
let data={items:[]}, tab='apps', busy=false, timer, pending, status='idle', details=''
function toast(message){
 clearTimeout(timer)
 $('#toast').textContent=message
 $('#toast').hidden=false
 timer=setTimeout(()=>$('#toast').hidden=true,4000)
}
function update(){
 const p=data.proxy
 const pref=data.prefs
 if(pref)$('#route span').textContent=pref.profile?'HAPP · '+pref.profile.name:pref.selective?t('Только выбранные сервисы'):t('Все сайты, кроме исключений')
 const state=p&&!data.paused?status:'idle'
 panel.className=state
 panel.classList.toggle('configured',!!p)
 const connection=$('#connection')
 connection.hidden=!p
 connection.disabled=busy
 connection.textContent=data.paused?t('Подключиться'):t('Отключиться')
 connection.classList.toggle('primary',!!data.paused)
 $('#status strong').textContent={idle:p&&!data.paused?t('Сохранён'):t('Нет подключения'),busy:t('Проверяем соединение'),bad:t('Ошибка проверки'),ok:t('Прокси работает')}[state]
 $('h1').textContent=p?(p.server.includes(':')?'['+p.server+']':p.server)+':'+p.server_port:t('Прокси не настроен')
 $('h1').title=$('h1').textContent
 $('h1').classList.toggle('long',!!p&&$('h1').textContent.length>18)
 $('#subtitle').textContent=p?p.scheme.toUpperCase()+(data.paused?' · '+t('Отключено'):details?' · '+details:''):t('HTTP, HTTPS или SOCKS5')
 $('#check').hidden=!p||data.paused
 $('#check').disabled=status==='busy'||busy
 $('#edit').replaceChildren(icon(p?'edit':'plus'),p?t('Изменить'):t('Добавить прокси'))
 $('#edit').title=$('#edit').textContent
 $('#edit').setAttribute('aria-label',$('#edit').title)
 $('#edit').classList.toggle('primary',!p)
}
const panes={apps:document.createElement('div'),web:document.createElement('div'),cli:document.createElement('div')}
items.append(...Object.values(panes))
function showTab(){
 const web=tab==='web', cli=tab==='cli'
 $('#auto').hidden=web
 $('#category').textContent=web?t('Сервисы в Firefox'):cli?t('Команды Fish'):t('Приложения')
 $('#hint').textContent=web?t('Сайты открываются в новых вкладках вашего Firefox.'):cli?t('Автопрокси действует в новых окнах Fish.'):t('Автопрокси работает при запуске из меню приложений.')
 for(const [section,pane] of Object.entries(panes))pane.hidden=section!==tab
}
function render(){
 for(const pane of Object.values(panes))pane.replaceChildren()
 for(const app of data.items){
   const web=app.group==='web'
   const row=document.createElement('div')
   row.className='row'
   const brand=brands[app.key]
   const logo=brand||app.icon?document.createElement('img'):icon('grid')
   logo.classList.add('appicon')
   if(brand||app.icon){
     logo.src=brand?'icons/'+brand+'.svg':app.icon
     logo.alt=''
     logo.dataset.brand=app.key
   }
   const name=document.createElement('div')
   name.className='name'
   name.textContent=app.name
   const sub=document.createElement('small')
   sub.textContent=!app.found?(web?t('Нужен Firefox'):t('Не установлено')):app.sub
   if(sub.textContent)name.append(sub)
   const go=document.createElement('button')
   go.className='go'
   const install=!app.found
   go.append(install?t('Установить'):t('Открыть'),icon('arrow'))
   go.setAttribute('aria-label',app.name+' — '+go.textContent)
   go.classList.toggle('install',install)
   go.onclick=async()=>{
     if(!install)return run({action:'open',key:app.key})
     try{
       if(!await window.relay.install(web?'firefox':app.key))throw Error()
     }catch{toast(t('Не удалось открыть страницу загрузки'))}
   }
   row.append(logo,name,go)
   if(!web&&(app.found||app.on)){
     const sw=document.createElement('button')
     sw.className='switch'
     sw.dataset.key=app.key
     sw.setAttribute('role','switch')
     sw.setAttribute('aria-checked',app.on)
     sw.title=t('Автопрокси для ')+app.name
     sw.setAttribute('aria-label',sw.title)
     sw.disabled=!app.found&&!app.on
     sw.onclick=()=>run({action:'toggle',key:app.key,on:sw.getAttribute('aria-checked')!=='true'},sw)
     row.append(sw)
   }
   panes[app.group].append(row)
 }
 showTab()
}
function edit(req){
 $('#eye').setAttribute('aria-label',t('Показать адрес'))
 pending=req
 $('#error').hidden=true
 $('#forget').hidden=!data.proxy
 $('#editTitle').textContent=data.proxy?t('Заменить прокси'):t('Добавить прокси')
 $('form').reset()
 field.type='password'
 $('#eye').setAttribute('aria-pressed',false)
 $('#eye').replaceChildren(icon('eye'))
 if(data.proxy)$('form').elements.scheme.value=data.proxy.scheme
 editor.showModal()
 field.focus()
}
let revision=0
async function check(changed){
 if(status==='busy'||!data.proxy||data.paused)return
 const id=++revision
 status='busy';details=t('Запрос к ipify…');update()
 try{
   const res=await window.relay.request({action:'check'})
   if(id!==revision)return
   if(res.error)throw Error(message(res.error))
   status='ok';details='IP '+res.ip+' · '+res.ms+t(' мс')
   if(changed)toast(t('Правила применены · IP ')+res.ip)
 }catch(err){
   if(id!==revision)return
   status='bad';details=t('Связь не подтверждена')
   toast(err.message)
 }
 update()
}
async function run(req,sw){
 if(busy){toast(t('Дождитесь завершения проверки'));return}
 const action=req.action
 if(data.paused&&(action==='open'||req.on))return toast(t('Прокси отключён. Нажмите «Подключиться» в Relay.'))
 if(!data.proxy&&(action==='open'||req.on))return edit(req)
 busy=true
 if(action==='save')$('#save').textContent=t('Проверяем…')
 if(['save','forget','disconnect','connect'].includes(action)){revision++;status='idle'}
 if(action==='connect'||action==='disconnect'){
   $('#connection').disabled=true
   $('#connection').textContent=action==='connect'?t('Подключение…'):t('Отключение…')
 }
 $('#error').hidden=true
 $('#save').disabled=$('#check').disabled=$('#edit').disabled=busy
 let next
 try{
   const res=await window.relay.request(req)
   if(res.error)throw Error(message(res.error))
   data=res
   if(action==='disconnect'){
     status='idle';details=''
     toast(t('Прокси отключён. В Telegram отключите SOCKS5 в настройках сети.'))
   }
   if(action==='forget'){
     status='idle';details='';editor.close();$('#confirm').close();toast(t('Прокси удалён'))
   }
   if(res.ip){
     status='ok';details='IP '+res.ip+'   ·   '+res.ms+t(' мс')
     if(action==='save'){toast(t('Прокси подключён · ')+res.ip);next=pending;editor.close()}
   }
   if(action==='toggle'){
     const changed=sw||items.querySelector('[data-key="'+req.key+'"]')
     if(changed)changed.setAttribute('aria-checked',req.on)
     toast((req.on?t('Автопрокси включён. '):t('Автопрокси выключен. '))+(['claude','codex'].includes(req.key)?t('Откройте новый терминал Fish.'):t('Перезапустите приложение из меню.')))
   }
   if(action==='open'&&res.externalBrowser)toast(t('Открыто в текущем Firefox. Чтобы применить прокси, один раз закройте Firefox полностью и запустите через Relay.'))
   else if(action==='open')toast(req.key==='telegram'?t('Подтвердите SOCKS5 в Telegram. Для отключения откройте настройки Telegram.'):t('Команда запуска отправлена'))
   if(action==='state'||action==='forget')render()
   if(action==='state'&&data.proxy&&!data.paused)check(false)
 }catch(err){
   if($('#confirm').open)$('#confirm').close()
   if(editor.open){$('#error').textContent=err.message;$('#error').hidden=false}
   else toast(err.message)
 }finally{
   busy=false
   $('#save').disabled=$('#check').disabled=$('#edit').disabled=false
   $('#save').textContent=t('Проверить и сохранить')
   update()
 }
 if(next)run(next)
 else if(refreshPending)refreshApps()
}
$('nav').onclick=e=>{
 const b=e.target.closest('button')
 if(!b||tab===b.dataset.tab)return
 tab=b.dataset.tab
 document.querySelectorAll('nav button').forEach(t=>t.setAttribute('aria-pressed',t===b))
 showTab()
}
$('#edit').onclick=()=>edit()
$('#connection').onclick=()=>run({action:data.paused?'connect':'disconnect'})
$('#check').onclick=()=>check(false)
$('#help').onclick=()=>$('#guide').showModal()
$('#close').onclick=()=>{if(!busy)window.relay.window('close');else toast(t('Операция ещё выполняется'))}
$('#min').onclick=()=>window.relay.window('min')
document.querySelectorAll('.dismiss').forEach(b=>b.onclick=()=>{if(!busy||b.closest('dialog').id==='guide')b.closest('dialog').close()})
editor.oncancel=e=>{if(busy)e.preventDefault()}
editor.onclose=()=>{field.value='';pending=null}
$('#eye').onclick=()=>{
 const hidden=field.type==='password'
 field.type=hidden?'text':'password'
 $('#eye').setAttribute('aria-pressed',hidden)
 $('#eye').replaceChildren(icon(hidden?'hide':'eye'))
 $('#eye').setAttribute('aria-label',hidden?t('Скрыть адрес'):t('Показать адрес'))
}
field.oninput=()=>{
 const prefix=field.value.trim().match(/^(https?|socks5)h?:\/\//i)
 if(prefix)$('form').elements.scheme.value=prefix[1].toLowerCase()
}
$('form').onchange=e=>{
 if(e.target.name==='scheme')field.value=field.value.replace(/^\s*(https?|socks5h?):\/\//i,e.target.value+'://')
}
$('form').onsubmit=e=>{
 e.preventDefault()
 run({action:'save',value:field.value,scheme:e.target.elements.scheme.value})
}
$('#forget').onclick=()=>{if(!busy)$('#confirm').showModal()}
$('#remove').onclick=()=>run({action:'forget'})
let refreshPending=false
async function refreshApps(){
 if(busy){refreshPending=true;return}
 refreshPending=false
 try{
   const res=await window.relay.request({action:'state'})
   if(!res.items||busy)return
   if(res.paused!==data.paused||res.running!==data.running){
     revision++
     data.paused=res.paused;data.running=res.running
     data.proxy=res.proxy;status='idle';details=''
     update()
     if(res.running&&!res.paused)check(false)
   }
   if(JSON.stringify(res.items)===JSON.stringify(data.items))return
   data.items=res.items
   render()
 }catch{}
}
window.relay.onRefresh(refreshApps)
run({action:'state'})

// Keep the decorative motion off while the window is hidden.
function syncMotion(){
 document.body.classList.toggle('paused',document.hidden)
}
document.addEventListener('visibilitychange',syncMotion)
syncMotion()
const settings=$('#settings'),vps=$('#vps'),feedback=$('#feedback'),mode=$('#mode'),raw=$('#raw')
let folder=''
function notice(text,error=false){
  feedback.hidden=!text
  feedback.classList.toggle('error',error)
  $('#feedback span').textContent=text
  $('#feedback progress').hidden=true
}
window.relay.onProgress(({progress,done,total})=>{
  const mb=x=>(x/1048576).toFixed(2)
  notice(message(progress)+(total?'  ·  '+Math.floor(100*done/total)+'%  ·  '+mb(done)+' / '+mb(total)+t(' МБ'):done?'  ·  '+mb(done)+t(' МБ'):''))
  const bar=$('#feedback progress')
  bar.hidden=false
  if(total){bar.max=total;bar.value=done}else bar.removeAttribute('value')
  feedback.scrollIntoView({block:'nearest'})
})
async function task(dialog,req){
 if(busy)return
 busy=true
 dialog.append(feedback)
 const controls=dialog.querySelectorAll('button,input,textarea,select')
 controls.forEach(c=>c.disabled=true)
 try{
   notice(t('Проверяем…'))
   const res=await window.relay.request(req)
   if(res.error)throw Error(message(res.error))
   notice('')
   if(req.action==='scan'){
     $('#fingerprint').textContent=res.fingerprint
     $('#trust').hidden=false
     $('#install').textContent=t('Установить и подключить')
     $('#accept').focus()
     return
   }
   data=res
   dialog.close()
   if(res.ip){
     status='ok';details='IP '+res.ip+' · '+res.ms+t(' мс')
     toast(t('HTTPS-прокси подключён · ')+res.ip)
   }else{
     toast(res.prefs.profile?t('Правила ')+res.prefs.profile.name+t(' применены'):t('Настройки сохранены'))
   }
   update()
 }catch(err){
   notice(err.message,true)
   if(req.action==='vps'){const state=await window.relay.request({action:'state'});$('#retry').hidden=!state.backup}
   feedback.scrollIntoView({block:'nearest'})
 }finally{
   busy=false
   controls.forEach(c=>c.disabled=false)
 }
 if(refreshPending)refreshApps()
 if(!dialog.open&&req.action==='preferences'&&data.proxy)check(true)
}
for(const dlg of [settings,vps]){
 dlg.oncancel=e=>{if(busy)e.preventDefault()}
 dlg.onclose=()=>{notice('');$('#sshPassword').value='';raw.value=''}
}
function openSettings(){
 if(busy||!data.prefs)return toast(t('Дождитесь завершения проверки'))
 const p=data.prefs
 settings.append(feedback)
 $('#priority').checked=p.priority
 $('#bypass').checked=p.bypass
 $('#autoStart').checked=p.auto
 $('#direct').value=p.direct
 $('#force').value=p.force
 mode.value=p.profile?'profile':p.selective?'selected':'all'
 $('#profileInfo').textContent=p.profile?p.profile.name+t('  ·  напрямую ')+p.profile.counts.direct+t('  ·  прокси ')+p.profile.counts.proxy+t('  ·  блок ')+p.profile.counts.block:''
 $('#copyVps').hidden=!data.backup
 $('#localPort').textContent=data.port?'HTTP / SOCKS5 · 127.0.0.1:'+data.port:''
 folder='';$('#folderLabel').textContent=''
 mode.onchange()
 settings.showModal()
 settings.scrollTop=0
}
$('#prefs').onclick=$('#route').onclick=openSettings
mode.onchange=()=>{
 $('#importBox').hidden=mode.value!=='profile'
 $('#modeHint').textContent={profile:t('Импорт списков Direct, Proxy и Block из HAPP.'),selected:t('ИИ, Telegram, Discord, YouTube, Instagram и другие сервисы через прокси. Остальные домены напрямую.'),all:t('Прокси для всех адресов в запущенных через Relay приложениях, с учётом исключений.')}[mode.value]
}
$('#builtin').onclick=()=>{raw.value='RoscomVPN';$('#profileInfo').textContent=t('RoscomVPN · 14 напрямую · 5 через прокси · 3 блокировки')}
$('#jsonFile').onclick=async()=>{const v=await window.relay.choose('profile');if(v){raw.value=v;$('#profileInfo').textContent=t('Профиль выбран')}}
$('#geoFolder').onclick=async()=>{folder=await window.relay.choose('folder');$('#folderLabel').textContent=folder}
raw.oninput=()=>$('#profileInfo').textContent=raw.value?t('Профиль будет проверен перед применением'):''
$('#apply').onclick=()=>{
 const profile=mode.value==='profile'?raw.value.trim():'remove'
 if(!profile&&!data.prefs.profile)return notice(t('Вставьте ссылку или выберите RoscomVPN.'),true)
 task(settings,{action:'preferences',auto:$('#autoStart').checked,priority:$('#priority').checked,bypass:$('#bypass').checked,selective:mode.value==='selected',
               direct:$('#direct').value,force:$('#force').value,profile,folder})
}
function resetTrust(){
 $('#trust').hidden=true;$('#accept').checked=false;$('#install').textContent=t('Проверить SSH');notice('')
}
$('#server').onclick=()=>{
 if(busy)return toast(t('Дождитесь завершения проверки'))
 vps.append(feedback)
 resetTrust()
 $('#auth').onchange()
 $('#retry').hidden=!data.backup
 vps.showModal()
}
$('#auth').onchange=()=>{
 const auth=$('#auth').value
 $('#keyRow').hidden=auth!=='key';$('#sshPassword').hidden=auth!=='pass'
 $('#authHint').textContent=auth==='pass'?t('Пароль SSH не сохраняется.'):auth==='key'?t('Relay ограничит доступ к выбранному закрытому ключу до 0600, если он открыт другим пользователям. Для ключа с паролем выберите SSH-агент.'):t('Используем ssh-agent или ключ OpenSSH по умолчанию.')
 resetTrust()
}
vps.querySelectorAll('input:not(#accept)').forEach(el=>el.oninput=resetTrust)
$('#chooseKey').onclick=async()=>{const path=await window.relay.choose('key');if(path){$('#identity').value=path;resetTrust()}}
$('#retry').onclick=()=>task(vps,{action:'retry'})
$('#install').onclick=()=>{
 const auth=$('#auth').value
 const info={host:$('#host').value,login:$('#login').value,port:$('#sshPort').value,proxyPort:$('#proxyPort').value}
 if($('#trust').hidden)return task(vps,{...info,action:'scan'})
 if(!$('#accept').checked)return notice(t('Сначала подтвердите отпечаток ключа SSH.'),true)
 if(auth==='key'&&!$('#identity').value.trim())return notice(t('Выберите файл ключа.'),true)
 if(auth==='pass'&&!$('#sshPassword').value)return notice(t('Введите пароль SSH.'),true)
 task(vps,{...info,action:'vps',install:true,fingerprint:$('#fingerprint').textContent,
  identity:auth==='key'?$('#identity').value:'',password:auth==='pass'?$('#sshPassword').value:''})
}

$('#copyVps').onclick=async()=>{
 if(busy)return
 try{
   if(!await window.relay.copyVps())throw Error()
   notice(t('Ссылка скопирована. Она содержит пароль. Храните её в секрете.'))
 }catch{notice(t('Нет сохранённого сервера.'),true)}
}
