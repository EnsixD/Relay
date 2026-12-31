const $ = s => document.querySelector(s)
// Local SVG assets from SVGL and Lucide. See icons/SOURCES.md.
const brands = {
  'chatgpt': 'openai_dark',
  'openai': 'openai_dark',
  'anthropic': 'claude-ai-icon',
  'claude': 'claude-code',
  'codex': 'codex_dark',
  'discord': 'discord',
  'webdiscord': 'discord',
  'telegram': 'telegram',
  'webtelegram': 'telegram',
  'youtube': 'youtube',
  'facebook': 'facebook',
  'messenger': 'messenger',
  'instagram': 'instagram-icon',
  'x': 'x_dark',
  'reddit': 'reddit',
  'gemini': 'gemini',
  'perplexity': 'perplexity',
  'deepseek': 'deepseek',
  'grok': 'grok-dark',
  'antigravity': 'antigravity',
  'agy': 'antigravity',
  'gemini-cli': 'gemini',
  'codex-desktop': 'codex_dark',
  'firefox': 'firefox',
  'cursor': 'cursor_dark',
  'claude-desktop': 'claude-ai-icon'
}
const symbols = {
  'back': '<path d="M19 12H5" /><path d="m12 19-7-7 7-7" />',
  'arrowRight': '<path d="M5 12h14" /><path d="m12 5 7 7-7 7" />',
  'key': '<path d="M2.586 17.414A2 2 0 0 0 2 18.828V21a1 1 0 0 0 1 1h3a1 1 0 0 0 1-1v-1a1 1 0 0 1 1-1h1a1 1 0 0 0 1-1v-1a1 1 0 0 1 1-1h.172a2 2 0 0 0 1.414-.586l.814-.814a6.5 6.5 0 1 0-4-4z" /><circle cx="16.5" cy="7.5" r=".5" fill="currentColor" />',
  'lock': '<circle cx="12" cy="16" r="1" /><rect x="3" y="10" width="18" height="12" rx="2" /><path d="M7 10V7a5 5 0 0 1 10 0v3" />',
  'folder': '<path d="m6 14 1.5-2.9A2 2 0 0 1 9.24 10H20a2 2 0 0 1 1.94 2.5l-1.54 6a2 2 0 0 1-1.95 1.5H4a2 2 0 0 1-2-2V5a2 2 0 0 1 2-2h3.9a2 2 0 0 1 1.69.9l.81 1.2a2 2 0 0 0 1.67.9H18a2 2 0 0 1 2 2v2" />',
  'terminal': '<path d="M12 19h8" /><path d="m4 17 6-6-6-6" />',
  'minus': '<path d="M5 12h14" />',
  'close': '<path d="M18 6 6 18" /><path d="m6 6 12 12" />',
  'info': '<circle cx="12" cy="12" r="10" /><path d="M12 16v-4" /><path d="M12 8h.01" />',
  'eye': '<path d="M2.062 12.348a1 1 0 0 1 0-.696 10.75 10.75 0 0 1 19.876 0 1 1 0 0 1 0 .696 10.75 10.75 0 0 1-19.876 0" /><circle cx="12" cy="12" r="3" />',
  'hide': '<path d="M10.733 5.076a10.744 10.744 0 0 1 11.205 6.575 1 1 0 0 1 0 .696 10.8 10.8 0 0 1-1.444 2.49" /><path d="M14.084 14.158a3 3 0 0 1-4.242-4.242" /><path d="M17.479 17.499a10.75 10.75 0 0 1-15.417-5.151 1 1 0 0 1 0-.696 10.75 10.75 0 0 1 4.446-5.143" /><path d="m2 2 20 20" />',
  // Vadivam, see icons/Vadivam-LICENSE.txt
  arrow_left: '<path d="M21 12H5m6.563 7a13.53 13.53 0 0 0-4.668-5.681L5 12l1.895-1.319A13.53 13.53 0 0 0 11.563 5"/>',
  cable: '<path d="M5 2v4m6.5 0h-9M9 2v4M3.5 6c0 3 .5 5 3.5 5s3.5-2 3.5-5M7 11v3c0 3.5 2 6 5.5 6H16c2 0 3.5-1.5 3.5-3.5S18 13 16 13s-3.5 1.5-3.5 3.5c0 1.427.416 2.605 1.112 3.5c1.01 1.299 2.612 2 4.388 2h4"/>',
  check: '<path d="M21 6c-5.097 2.22-9.297 6.137-11.907 11.108L8.625 18l-.485-.862A9.35 9.35 0 0 0 3 12.858"/>',
  chevron_right: '<path d="M8.5 19a18 18 0 0 1 7-7a18 18 0 0 1-7-7"/>',
  circle_question_mark: '<path d="M2 12a10 10 0 0 1 20 0c0 2.626-1.072 5.214-2.929 7.071A10.1 10.1 0 0 1 12 22a10.1 10.1 0 0 1-7.071-2.929A10.1 10.1 0 0 1 2 12 M12 13.833c0-2.503 2.75-2.337 2.75-4.84c0-3.324-5.5-3.324-5.5 0M12 17.5v-.625"/>',
  clipboard: '<path d="M8 4c-1.4 0-2.1 0-2.635.272a2.5 2.5 0 0 0-1.093 1.093C4 5.9 4 6.6 4 8v8.4c0 1.96 0 2.94.381 3.689a3.5 3.5 0 0 0 1.53 1.53C6.66 22 7.64 22 9.6 22h4.8c1.96 0 2.94 0 3.689-.381a3.5 3.5 0 0 0 1.53-1.53C20 19.34 20 18.36 20 16.4V8c0-1.4 0-2.1-.273-2.635a2.5 2.5 0 0 0-1.092-1.093C18.1 4 17.4 4 16 4m-6-2h4c2.64 0 2.65 4 0 4h-4c-2.65 0-2.64-4 0-4"/>',
  globe: '<path d="M2 12a10 10 0 1 0 20 0a10 10 0 0 0-20 0 M7.876 8c.223-1.135.54-2.179.942-3.071C9.662 3.054 10.807 2 12 2c1.194 0 2.338 1.054 3.182 2.929c.402.892.72 1.936.942 3.071c.246 1.25.376 2.61.376 4s-.13 2.75-.375 4c-.223 1.135-.541 2.179-.943 3.071C14.338 20.946 13.194 22 12 22s-2.338-1.054-3.182-2.929c-.402-.892-.719-1.936-.943-3.071a21 21 0 0 1-.375-4a21 21 0 0 1 .376-4m13.289 0H2.835m18.33 8H2.835"/>',
  house: '<path d="M5.4 22C4.074 22 3 20.911 3 19.567v-9.78c0-.739.332-1.439.9-1.9l5.711-4.632c.852-.69 1.278-1.036 1.751-1.169a2.37 2.37 0 0 1 1.276 0c.473.133.9.478 1.75 1.169L20.1 7.887c.57.461.9 1.161.9 1.9v9.78C21 20.91 19.926 22 18.6 22Z M9 22v-6c0-.558 0-.836.046-1.068a2.4 2.4 0 0 1 1.886-1.886C11.164 13 11.442 13 12 13s.836 0 1.068.046a2.4 2.4 0 0 1 1.886 1.886c.046.232.046.51.046 1.068v6"/>',
  layout_grid: '<path d="M6 2c1.4 0 2.1 0 2.635.272a2.5 2.5 0 0 1 1.092 1.093C10 3.9 10 4.6 10 6s0 2.1-.273 2.635a2.5 2.5 0 0 1-1.092 1.092C8.1 10 7.4 10 6 10s-2.1 0-2.635-.273a2.5 2.5 0 0 1-1.093-1.092C2 8.1 2 7.4 2 6s0-2.1.272-2.635a2.5 2.5 0 0 1 1.093-1.093C3.9 2 4.6 2 6 2m12 0c1.4 0 2.1 0 2.635.272a2.5 2.5 0 0 1 1.092 1.093C22 3.9 22 4.6 22 6s0 2.1-.273 2.635a2.5 2.5 0 0 1-1.092 1.092C20.1 10 19.4 10 18 10s-2.1 0-2.635-.273a2.5 2.5 0 0 1-1.092-1.092C14 8.1 14 7.4 14 6s0-2.1.273-2.635a2.5 2.5 0 0 1 1.092-1.093C15.9 2 16.6 2 18 2M6 14c1.4 0 2.1 0 2.635.273a2.5 2.5 0 0 1 1.092 1.092C10 15.9 10 16.6 10 18s0 2.1-.273 2.635a2.5 2.5 0 0 1-1.092 1.092C8.1 22 7.4 22 6 22s-2.1 0-2.635-.273a2.5 2.5 0 0 1-1.093-1.092C2 20.1 2 19.4 2 18s0-2.1.272-2.635a2.5 2.5 0 0 1 1.093-1.092C3.9 14 4.6 14 6 14m12 0c1.4 0 2.1 0 2.635.273a2.5 2.5 0 0 1 1.092 1.092C22 15.9 22 16.6 22 18s0 2.1-.273 2.635a2.5 2.5 0 0 1-1.092 1.092C20.1 22 19.4 22 18 22s-2.1 0-2.635-.273a2.5 2.5 0 0 1-1.092-1.092C14 20.1 14 19.4 14 18s0-2.1.273-2.635a2.5 2.5 0 0 1 1.092-1.092C15.9 14 16.6 14 18 14"/>',
  palette: '<path d="M12 22c1.076 0 2.805-.5 1.993-1.907S11.5 17 14.75 16c3.215-.99 7.25-.85 7.25-5c0-5.305-4.994-9-10-9C6.553 2 2 6.553 2 12s4.553 10 10 10 M6 14c0 .5.5 1.5 1 1.802M12.783 6s-1.283 0-2.033.345M7.06 8C6.5 8.5 6 9.768 6 9.768m11.6-.143S17 8.5 16.167 8.143"/>',
  pencil: '<path d="M3.344 15.404a10.97 10.97 0 0 1 5.278 5.25a2.88 2.88 0 0 1-2.038.846H2.5v-4.058c0-.764.304-1.497.844-2.038l11.45-11.462c.553-.554.829-.83 1.111-1.006a2.89 2.89 0 0 1 3.05 0c.281.176.558.452 1.111 1.006c.552.552.828.828 1.003 1.11a2.89 2.89 0 0 1-.001 3.048c-.175.282-.452.558-1.005 1.11L8.622 20.655M19.15 10.122a10.98 10.98 0 0 0-5.267-5.268"/>',
  plus: '<path d="M19.5 12h-15m7.5 7.5v-15"/>',
  power: '<path d="M18.615 4.5a10 10 0 1 1-13.23 0M12 2v10"/>',
  refresh_cw: '<path d="M20.75 7.5C19.203 3.968 16.086 2 11.976 2C6.776 2 2.502 5.947 2 11m20-8a6.73 6.73 0 0 0 0 5a6.76 6.76 0 0 0-5.012 0M2.75 16.5c1.547 3.532 5.164 5.5 9.274 5.5c5.2 0 9.473-3.947 9.976-9M2 21a6.73 6.73 0 0 0 0-5a6.76 6.76 0 0 0 5.012 0"/>',
  route: '<path d="M2 19a3 3 0 1 1 6 0a3 3 0 0 1-6 0M16 5a3 3 0 1 1 6 0a3 3 0 0 1-6 0 M8 19h8.5a3.5 3.5 0 1 0 0-7h-9a3.5 3.5 0 1 1 0-7H16"/>',
  server: '<path d="M11.4 2h1.2c2.24 0 3.36 0 4.216.436a4 4 0 0 1 1.748 1.748C19 5.04 19 6.16 19 8.4v7.2c0 2.24 0 3.36-.436 4.216a4 4 0 0 1-1.748 1.748C15.96 22 14.84 22 12.6 22h-1.2c-2.24 0-3.36 0-4.216-.436a4 4 0 0 1-1.748-1.748C5 18.96 5 17.84 5 15.6V8.4c0-2.24 0-3.36.436-4.216a4 4 0 0 1 1.748-1.748C8.04 2 9.16 2 11.4 2M9 6h6m-6 4h6m-3 7h.01"/>',
  settings: '<path d="M14.75 12a2.75 2.75 0 1 0-5.5 0a2.75 2.75 0 0 0 5.5 0 M9.75 4.1c0 1.595-2.027 2.816-3.458 1.991c-2.555-1.359-4.496 2.384-2.239 3.885c1.377.793 1.378 3.2 0 3.994c-2.433 1.457-.212 5.178 2.239 3.873c1.551-.893 3.46.57 3.46 2.174c0 2.678 4.477 2.61 4.477 0c0-1.635 1.879-3.084 3.458-2.174c2.52 1.341 4.69-2.569 2.239-3.873c-1.38-.794-1.378-3.211 0-4.004c2.433-1.457.214-5.178-2.239-3.875c-1.398.807-3.457-.403-3.458-1.99c0-2.845-4.478-2.756-4.478 0"/>',
}

function icon(id) {
  const svg = document.createElementNS('http://www.w3.org/2000/svg', 'svg')
  svg.setAttribute('viewBox', '0 0 24 24')
  svg.setAttribute('aria-hidden', 'true')
  svg.innerHTML = '<g fill="none" stroke="currentColor" stroke-width="1.85" stroke-linecap="round" stroke-linejoin="round">' + symbols[id] + '</g>'
  return svg
}
document.querySelectorAll('[data-icon]').forEach(el => el.prepend(icon(el.dataset.icon)))

const editor = $('#editor'), field = $('#address'), items = $('#items')
const settingsPage = $('#settings'), vps = $('#vps')
const feedback = $('#feedback')
let data = {items: []}, tab = 'apps', stab = '', page = 'home', compactLink = true
let busy = false, timer, pending, status = 'idle', details = '', revision = 0, refreshPending = false
let syncingWhere = false

function toast(msg) {
  clearTimeout(timer)
  $('#toast').textContent = msg
  $('#toast').hidden = false
  timer = setTimeout(() => { $('#toast').hidden = true }, 3800)
}

function refreshTitle() {
  $('#subTitle').textContent = stab ? $('.stabs [data-stab="'+stab+'"] b').textContent : t('Настройки')
}

function openPage(target, section = '') {
  if (editor.open && target !== 'editor') editor.close()
  page = target
  stab = section
  for (const id of ['homePage','catalog','settings','favorites']) {
    const active = {home:'homePage',apps:'catalog',web:'catalog'}[page] || page
    const node = $('#'+id)
    node.hidden = id !== active
    if (!node.hidden) node.scrollTop = 0
  }
  const mainPage = ['favorites','editor'].includes(page) ? 'home' : page
  document.querySelectorAll('nav button').forEach((btn,i) => {
    if (btn.dataset.page === mainPage) {
      btn.setAttribute('aria-current','page')
      $('nav').style.setProperty('--index', i)
    } else btn.removeAttribute('aria-current')
  })
  if (target === 'apps' || target === 'web') {
    tab = target
    showTab()
  }
  if (target === 'settings') {
    $('.stabs').hidden = !!stab
    $('#backBtn').hidden = !stab
    document.querySelectorAll('.spane').forEach(el => { el.hidden = el.dataset.spane !== stab })
    $('#settingsFooter').hidden = stab !== 'routes'
    refreshTitle()
    populateSettings()
  }
}

let connectedAt = 0
function clock() {
  $('#uptime').hidden = !connectedAt
  if (!connectedAt) return
  const sec = Math.floor((Date.now()-connectedAt)/1000)
  $('#uptime').textContent = t('Время работы') + '  ' +
    [Math.floor(sec/3600), Math.floor(sec/60)%60, sec%60].map(n=>String(n).padStart(2,'0')).join(':')
}
setInterval(clock,1000)

function update() {
  const p = data.proxy
  const active = p && !data.paused
  const st = active ? status : 'idle'
  if (st === 'ok' && !connectedAt) connectedAt = Date.now()
  if (!active || st === 'bad') connectedAt = 0
  clock()
  if (st === 'ok' && data.lastMs) details = data.lastMs + t(' мс')
  if (!busy) $('#save').textContent = t('Проверить и сохранить')
  $('#status').className = st
  $('#status strong').textContent = t({idle:'Отключено',busy:'Проверяем…',bad:'Ошибка проверки',ok:'Подключено'}[st])
  const title = $('#panel h1')
  title.title = title.textContent = p ? data.name || p.server : t('Добавьте прокси')
  $('#subtitle').textContent = !p ? 'Relay   ·   HTTP   ·   HTTPS   ·   SOCKS5' :
    [p.scheme.toUpperCase(), active && details, data.port && '127.0.0.1:'+data.port].filter(Boolean).join('   ·   ')
  $('#editTitleBtn').hidden = $('#connection').hidden = !p
  $('#edit').hidden = $('#paste').hidden = !!p
  $('#check').hidden = !active
  $('#check').disabled = st === 'busy' || busy
  $('#connection').disabled = busy
  $('#connection').replaceChildren(icon('power'),t(data.paused ? 'Подключиться' : 'Отключиться'))
  $('#connection').classList.toggle('primary',!!data.paused)
  if (page === 'settings' && stab === 'connection') populateSettings()
  if (editor.open) updateShareCard()
}

const defaults = ['ChatGPT','Claude','Telegram','Discord','YouTube']
let favorites = defaults
try {
  const saved = JSON.parse(localStorage.getItem('shortcuts'))
  if (Array.isArray(saved)) favorites = [...new Set(saved.filter(s=>typeof s==='string'))].slice(0,5)
} catch {}

function serviceIcon(app) {
  const plate = document.createElement('span')
  plate.className = 'plate'
  const brand = brands[app.key]
  if (brand || app.icon) {
    const logo = new Image()
    logo.src = app.icon || 'icons/'+brand+'.svg'
    logo.alt = ''
    if (app.icon && brand) logo.onerror = () => {
      logo.onerror = null
      logo.src = 'icons/'+brand+'.svg'
    }
    if (!app.icon && brand === 'openai_dark') logo.classList.add('openai')
    if (!app.icon && /[-_]dark$/.test(brand)) logo.classList.add('mono')
    plate.append(logo)
  } else plate.append(icon('grid'))
  return plate
}

async function launch(app) {
  if (app.found) return run({action:'open',key:app.key})
  try { if (!await window.relay.install(app.group==='web'?'firefox':app.key)) throw Error() }
  catch { toast(t('Не удалось открыть страницу загрузки')) }
}

function shortcuts() {
  const all = new Map()
  for (const app of data.items) {
    const current = all.get(app.name)
    if (!current || (app.found && app.group==='apps') || (!current.found && app.group==='web')) all.set(app.name,app)
  }
  const tiles = $('#tiles'), choices = $('#choices')
  tiles.replaceChildren()
  choices.replaceChildren()
  for (const name of favorites) {
    const app = all.get(name)
    if (!app) continue
    const tile = document.createElement('button')
    const label = document.createElement('span')
    label.textContent = name
    tile.append(serviceIcon(app),label)
    tile.onclick = () => launch(app)
    tiles.append(tile)
  }
  if (!tiles.childElementCount) {
    const add = document.createElement('button')
    add.append(icon('plus'))
    add.setAttribute('aria-label', t('Изменить'))
    add.onclick = () => openPage('favorites')
    tiles.append(add)
  }
  for (const [name,app] of all) {
    const row = document.createElement('button')
    const rank = document.createElement('strong')
    row.className = 'row'
    const i = favorites.indexOf(name)
    rank.textContent = i<0 ? '+' : i+1
    row.disabled = i<0 && favorites.length>=5
    row.setAttribute('aria-pressed',i>=0)
    row.append(serviceIcon(app),name,rank)
    row.onclick = () => {
      if (i<0) favorites.push(name)
      else favorites.splice(i,1)
      localStorage.setItem('shortcuts',JSON.stringify(favorites))
      shortcuts()
      choices.children[[...all.keys()].indexOf(name)]?.focus({preventScroll:true})
    }
    choices.append(row)
  }
}

function populateSettings() {
  const p = data.prefs
  if (!p) return
  syncingWhere = true
  $('#sysProxy').checked = p.system !== false
  $('#tcpRedirect').checked = !!p.transparent
  $('#tcpRedirect').disabled = !p.system || (!p.redirectAvailable && !p.transparent)
  $('#tcpSub').textContent = !p.redirectAvailable
    ? t('Установите пакет Relay для Arch, nftables и polkit.')
    : !p.system ? t('Сначала включите системный прокси.')
    : t('Новые соединения открытых приложений. Требуются права администратора.')
  $('#tgProxy').checked = p.telegram !== false
  $('#discordVoice').checked = !!(p.discordVoiceActive || p.discordVoice)
  $('#discordVoiceSub').textContent = p.discordVoiceAvailable
    ? t('Обход RTC для голосовых каналов (UDP)')
    : t('Требуется zapret (nfqws) и nftables')
  $('#autoStart').checked = !!p.auto
  syncingWhere = false
  $('#direct').value = p.direct
  $('#localPort').textContent = data.port ? t('Локальный адрес') + ' · 127.0.0.1:' + data.port : ''
  updateShareCard()
}

function updateShareCard() {
  const p = data.proxy
  $('#shareCard').hidden = !p
  if (!p) return
  $('#shareName').textContent = data.name || (p.server.includes(':') ? '[' + p.server + ']' : p.server) + ':' + p.server_port
  $('#shareAddr').textContent = p.scheme.toUpperCase() + ' · ' + p.server + ':' + p.server_port
  $('#shareDot').classList.toggle('live', data.running && !data.paused)
  $('#fmtRelay').setAttribute('aria-pressed', compactLink)
  $('#fmtUrl').setAttribute('aria-pressed', !compactLink)
  $('#shareHint').textContent = compactLink
    ? t('Для новой Relay. В ссылке есть пароль.')
    : t('Для старых версий. В ссылке есть пароль.')
}

const panes = {apps: document.createElement('div'), web: document.createElement('div'), cli: document.createElement('div')}
items.append(panes.apps, panes.web)
$('#cliItems').append(panes.cli)

function showTab() {
  const web = tab === 'web'
  $('#webUrlBar').hidden = !web
  $('#cliSection').hidden = web || panes.cli.childElementCount === 0
  $('#category').textContent = web ? t('Сайты') : t('Приложения Linux')
  $('#hint').textContent = web
    ? t('Сайты открываются в Firefox или системном браузере через локальный прокси.')
    : t('При включённом системном прокси браузер, терминал и совместимые приложения работают через Relay.')
  panes.apps.hidden = web
  panes.web.hidden = !web
}

function render() {
  for (const pane of Object.values(panes)) pane.replaceChildren()
  for (const app of data.items) {
    const web = app.group === 'web'
    const row = document.createElement('div')
    row.className = 'row'
    const logo = serviceIcon(app)
    const name = document.createElement('div')
    name.className = 'name'
    name.textContent = app.name
    const sub = document.createElement('small')
    sub.textContent = !app.found ? (web ? t('Нужен Firefox') : t('Не установлено')) : app.sub
    if (sub.textContent) name.append(sub)
    const go = document.createElement('button')
    go.className = 'go'
    const install = !app.found
    go.append(install ? t('Установить') : t('Открыть'))
    go.setAttribute('aria-label', app.name + ' — ' + go.textContent)
    go.classList.toggle('install', install)
    go.onclick = () => launch(app)
    row.append(logo, name, go)
    panes[app.group].append(row)
  }
  shortcuts()
  showTab()
}

function edit(req) {
  if (busy) return
  openPage('editor')
  updateShareCard()
  $('#eye').setAttribute('aria-label', t('Показать адрес'))
  pending = req
  $('#error').hidden = true
  $('#forget').hidden = !data.proxy
  $('#editTitle').textContent = data.proxy ? t('Заменить прокси') : t('Добавить прокси')
  $('form').reset()
  field.type = 'password'
  $('#eye').setAttribute('aria-pressed', false)
  $('#eye').replaceChildren(icon('eye'))
  if (data.proxy) $('form').elements.scheme.value = data.proxy.scheme
  editor.show()
  field.focus()
}

async function check(changed) {
  if (status === 'busy' || !data.proxy || data.paused) return
  const id = ++revision
  status = 'busy'
  details = t('Запрос к ipify…')
  update()
  try {
    const res = await window.relay.request({action: 'check'})
    if (id !== revision) return
    if (res.error) throw Error(message(res.error))
    if (res.items) data = res
    if (res.ms) data.lastMs = res.ms
    status = 'ok'
    details = res.ms + t(' мс')
    if (changed) toast(t('Правила применены · IP ') + res.ip)
  } catch (err) {
    if (id !== revision) return
    status = 'bad'
    details = t('Связь не подтверждена')
    toast(err.message)
  }
  update()
}

async function run(req) {
  if (busy) { toast(t('Дождитесь завершения проверки')); return }
  const action = req.action
  if (data.paused && (action === 'open' || action === 'open_url')) {
    return toast(t('Прокси отключён. Нажмите «Подключиться» в Relay.'))
  }
  if (!data.proxy && (action === 'open' || action === 'open_url')) return edit(req)
  busy = true
  if (action === 'save') $('#save').textContent = t('Проверяем…')
  const previousStatus = status
  if (['save', 'forget', 'disconnect', 'connect'].includes(action)) { revision++; status = 'idle' }
  if (action === 'connect' || action === 'disconnect') {
    $('#connection').disabled = true
    $('#connection').textContent = action === 'connect' ? t('Подключение…') : t('Отключение…')
  }
  $('#error').hidden = true
  $('#save').disabled = $('#check').disabled = $('#edit').disabled = busy
  let next
  try {
    const res = await window.relay.request(req)
    if (res.error) throw Error(message(res.error))
    data = res
    if (action === 'disconnect') {
      status = 'idle'
      details = ''
      toast(t('Прокси отключён. В Telegram отключите SOCKS5 в настройках сети.'))
    }
    if (action === 'forget') {
      status = 'idle'
      details = ''
      editor.close()
      $('#confirm').close()
      toast(t('Прокси удалён'))
    }
    if (res.ip) {
      status = 'ok'
      details = res.ms + t(' мс')
      if (action === 'save') { connectedAt = Date.now(); toast(t('Прокси подключён · ') + res.ip); next = pending; editor.close() }
    }
    if (action === 'open') {
      if (res.telegramPrompt) {
        toast(t('Подтвердите SOCKS5 в Telegram. Для отключения откройте настройки Telegram.'))
      } else if (res.alreadyRunning) {
        toast(t('Приложение уже запущено. При выключенном системном прокси перезапустите его через Relay.'))
      } else {
        toast(t('Команда запуска отправлена'))
      }
    }
    if (action === 'open_url') {
      $('#webUrl').value = ''
      toast(t('Команда запуска отправлена'))
    }
    if (action === 'state' || action === 'forget') render()
    if (action === 'state') {
      if (data.running && !data.paused && data.lastIp) {
        status = 'ok'
        details = data.lastMs ? data.lastMs + t(' мс') : data.lastIp
      } else if (data.proxy && !data.paused) {
        check(false)
      }
    }
  } catch (err) {
    if (['save','forget','disconnect','connect'].includes(action)) status = previousStatus==='busy' ? 'idle' : previousStatus
    if ($('#confirm').open) $('#confirm').close()
    if (editor.open) { $('#error').textContent = err.message; $('#error').hidden = false }
    else toast(err.message)
  } finally {
    busy = false
    $('#save').disabled = $('#check').disabled = $('#edit').disabled = false
    $('#save').textContent = t('Проверить и сохранить')
    update()
  }
  if (next) run(next)
  else if (refreshPending) refreshApps()
}

async function applyWhere(patch, inputEl) {
  if (syncingWhere) return
  if (busy) {
    inputEl.checked = !inputEl.checked
    toast(t('Дождитесь завершения проверки'))
    return
  }
  busy = true
  inputEl.disabled = true
  try {
    const res = await window.relay.request({action: 'where', ...patch})
    if (res.error) throw Error(message(res.error))
    data = res
    toast(t('Настройки сохранены'))
  } catch (err) {
    inputEl.checked = !inputEl.checked
    toast(err.message)
  } finally {
    busy = false
    inputEl.disabled = false
    update()
  }
}

$('#sysProxy').onchange = () => applyWhere({system: $('#sysProxy').checked}, $('#sysProxy'))
$('#tcpRedirect').onchange = () => applyWhere({transparent: $('#tcpRedirect').checked}, $('#tcpRedirect'))
$('#tgProxy').onchange = () => applyWhere({telegram: $('#tgProxy').checked}, $('#tgProxy'))
$('#discordVoice').onchange = () => applyWhere({discordVoice: $('#discordVoice').checked}, $('#discordVoice'))
$('#autoStart').onchange = () => applyWhere({auto: $('#autoStart').checked}, $('#autoStart'))

function openCustomUrl() {
  const val = $('#webUrl').value.trim()
  if (!val) return toast(t('Введите корректный адрес сайта (https://…).'))
  run({action: 'open_url', url: val})
}
$('#openUrl').onclick = openCustomUrl
$('#webUrl').onkeydown = e => { if (e.key === 'Enter') { e.preventDefault(); openCustomUrl() } }

document.querySelectorAll('[data-page],[data-stab]').forEach(button => {
  button.onclick = () => {
    if (busy && editor.open) return
    if (button.dataset.stab) openPage('settings',button.dataset.stab)
    else openPage(button.dataset.page)
  }
})
async function pasteProxy() {
  if (busy) return
  if (!editor.open) edit()
  const value = await window.relay.paste().catch(()=>'')
  if (!editor.open) return
  if (!value) return toast(t('В буфере нет ссылки на прокси'))
  field.value = value
  field.oninput()
  field.focus()
}
$('#paste').onclick = $('#insert').onclick = pasteProxy
document.addEventListener('keydown',e => {
  if (e.key!=='Escape' || vps.open || $('#confirm').open || busy) return
  openPage(stab ? 'settings' : 'home')
})
$('#edit').onclick = $('#editTitleBtn').onclick = () => edit()
$('#connection').onclick = () => run({action: data.paused ? 'connect' : 'disconnect'})
$('#check').onclick = () => check(false)
$('#close').onclick = () => { if (!busy) window.relay.window('close'); else toast(t('Операция ещё выполняется')) }
$('#min').onclick = () => window.relay.window('min')
document.querySelectorAll('.dismiss').forEach(b => { b.onclick = () => b.closest('dialog').close() })
editor.onclose = () => {
  field.value = ''
  pending = null
  if (page === 'editor') openPage('home')
}
$('#eye').onclick = () => {
  const hidden = field.type === 'password'
  field.type = hidden ? 'text' : 'password'
  $('#eye').setAttribute('aria-pressed', hidden)
  $('#eye').replaceChildren(icon(hidden ? 'hide' : 'eye'))
  $('#eye').setAttribute('aria-label', hidden ? t('Скрыть адрес') : t('Показать адрес'))
}
field.oninput = () => {
  const val = field.value.trim()
  if (val.toLowerCase().startsWith('relay://v1/')) { $('form').elements.scheme.value = 'https'; return }
  const prefix = val.match(/^(https?|socks5)h?:\/\//i)
  if (prefix) $('form').elements.scheme.value = prefix[1].toLowerCase()
}
$('form').onchange = e => {
  if (e.target.name === 'scheme') field.value = field.value.replace(/^\s*(https?|socks5h?):\/\//i, e.target.value + '://')
}
$('form').onsubmit = e => {
  e.preventDefault()
  run({action: 'save', value: field.value, scheme: e.target.elements.scheme.value})
}
$('#forget').onclick = () => { if (!busy) $('#confirm').showModal() }
$('#remove').onclick = () => run({action: 'forget'})

$('#fmtRelay').onclick = () => { compactLink = true; updateShareCard() }
$('#fmtUrl').onclick = () => { compactLink = false; updateShareCard() }
$('#copyVps').onclick = async () => {
  if (busy) return
  try {
    if (!await window.relay.copyVps(compactLink)) throw Error()
    toast(t('Ссылка скопирована. Она содержит пароль. Храните её в секрете.'))
  } catch { toast(t('Нет сохранённого сервера.')) }
}
$('#saveLink').onclick = async () => {
  if (busy) return
  try {
    if (await window.relay.saveLink(compactLink)) toast(t('Ссылка сохранена в файл.'))
  } catch { toast(t('Нет сохранённого сервера.')) }
}

function notice(text, error = false) {
  feedback.hidden = !text
  feedback.classList.toggle('error', error)
  $('#feedback span').textContent = text
  $('#feedback progress').hidden = true
}
window.relay.onProgress(({progress, done, total}) => {
  const mb = x => (x / 1048576).toFixed(2)
  notice(
    message(progress) +
    (total ? '  ·  ' + Math.floor(100 * done / total) + '%  ·  ' + mb(done) + ' / ' + mb(total) + t(' МБ') : done ? '  ·  ' + mb(done) + t(' МБ') : '')
  )
  const bar = $('#feedback progress')
  bar.hidden = false
  if (total) { bar.max = total; bar.value = done } else bar.removeAttribute('value')
  feedback.scrollIntoView({block: 'nearest'})
})

async function task(host, req) {
  if (busy) return
  busy = true
  host.append(feedback)
  const controls = host.querySelectorAll('button,input,textarea,select')
  controls.forEach(c => { c.disabled = true })
  try {
    notice(t('Проверяем…'))
    const res = await window.relay.request(req)
    if (res.error) throw Error(message(res.error))
    notice('')
    if (req.action === 'scan') {
      $('#fingerprint').textContent = res.fingerprint
      $('#trust').hidden = false
      $('#install').textContent = t('Установить и подключить')
      $('#accept').focus()
      return
    }
    data = res
    if (host === vps) vps.close()
    openPage('home')
    if (res.ip) {
      status = 'ok'
      details = res.ms + t(' мс')
      toast(t('HTTPS-прокси подключён · ') + res.ip)
    } else {
      toast(t('Настройки сохранены'))
    }
    update()
  } catch (err) {
    notice(err.message, true)
    if (req.action === 'vps') {
      const st = await window.relay.request({action: 'state'})
      $('#retry').hidden = !st.backup
    }
    feedback.scrollIntoView({block: 'nearest'})
  } finally {
    busy = false
    controls.forEach(c => { c.disabled = false })
  }
  if (refreshPending) refreshApps()
  if (req.action === 'preferences' && data.proxy && page === 'home') check(true)
}

vps.oncancel = e => { if (busy) e.preventDefault() }
vps.onclose = () => { notice(''); $('#sshPassword').value = '' }
$('#apply').onclick = () => {
  task(settingsPage, {action: 'preferences', direct: $('#direct').value})
}

function resetTrust() {
  $('#trust').hidden = true
  $('#accept').checked = false
  $('#install').textContent = t('Проверить SSH')
  notice('')
}
function openVpsDialog() {
  if (busy) return toast(t('Дождитесь завершения проверки'))
  vps.append(feedback)
  resetTrust()
  $('#auth').onchange()
  $('#retry').hidden = !data.backup
  vps.showModal()
}
$('#server').onclick = $('#openVpsFromSettings').onclick = openVpsDialog
$('#auth').onchange = () => {
  const auth = $('#auth').value
  $('#keyRow').hidden = auth !== 'key'
  $('#sshPassword').hidden = auth !== 'pass'
  $('#authHint').textContent = auth === 'pass'
    ? t('Пароль SSH не сохраняется.')
    : auth === 'key'
      ? t('Relay ограничит доступ к выбранному закрытому ключу до 0600, если он открыт другим пользователям. Для ключа с паролем выберите SSH-агент.')
      : t('Используем ssh-agent или ключ OpenSSH по умолчанию.')
  resetTrust()
}
vps.querySelectorAll('input:not(#accept)').forEach(el => { el.oninput = resetTrust })
$('#chooseKey').onclick = async () => {
  const p = await window.relay.choose('key')
  if (p) { $('#identity').value = p; resetTrust() }
}
$('#retry').onclick = () => task(vps, {action: 'retry'})
$('#install').onclick = () => {
  const auth = $('#auth').value
  const info = {
    host: $('#host').value,
    login: $('#login').value,
    port: $('#sshPort').value,
    proxyPort: $('#proxyPort').value
  }
  if ($('#trust').hidden) return task(vps, {...info, action: 'scan'})
  if (!$('#accept').checked) return notice(t('Сначала подтвердите отпечаток ключа SSH.'), true)
  if (auth === 'key' && !$('#identity').value.trim()) return notice(t('Выберите файл ключа.'), true)
  if (auth === 'pass' && !$('#sshPassword').value) return notice(t('Введите пароль SSH.'), true)
  task(vps, {
    ...info,
    action: 'vps',
    install: true,
    fingerprint: $('#fingerprint').textContent,
    identity: auth === 'key' ? $('#identity').value : '',
    password: auth === 'pass' ? $('#sshPassword').value : ''
  })
}

async function refreshApps() {
  if (busy) { refreshPending = true; return }
  refreshPending = false
  try {
    const res = await window.relay.request({action: 'state'})
    if (!res.items || busy) return
    data.port = res.port
    // System packages and proxy preferences can change while the window is hidden.
    data.prefs = res.prefs
    if (res.paused !== data.paused || res.running !== data.running) {
      revision++
      data.paused = res.paused
      data.running = res.running
      data.proxy = res.proxy
      data.name = res.name || ''
      if (res.running && !res.paused && res.lastIp) {
        status = 'ok'
        details = res.lastMs ? res.lastMs + t(' мс') : res.lastIp
      } else {
        status = 'idle'
        details = ''
        if (res.running && !res.paused) check(false)
      }
      update()
    } else if (page === 'settings' && stab === 'connection') {
      populateSettings()
    }
    if (JSON.stringify(res.items) === JSON.stringify(data.items)) return
    data.items = res.items
    render()
  } catch {}
}
window.relay.onRefresh(refreshApps)
run({action: 'state'})
