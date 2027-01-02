const {app, BrowserWindow, ipcMain, nativeTheme, dialog, screen, shell, clipboard} = require('electron')
const {spawn, spawnSync} = require('node:child_process')
const path = require('node:path')
const {pathToFileURL} = require('node:url')
const fs = require('node:fs')

const PYTHON_BIN = '/usr/bin/python3'
const BACKEND = path.join(__dirname, 'relay.py')

app.setName('Relay')
app.setPath('userData', path.join(app.getPath('appData'), 'relay-ai', 'ui'))
app.setDesktopName('relay-ai.desktop')

const configDir = path.dirname(app.getPath('userData'))
const uiPidPath = path.join(configDir, 'ui.pid')
const trayPidPath = path.join(configDir, 'tray.pid')

function writeUiPid() {
  try {
    fs.mkdirSync(configDir, {recursive: true, mode: 0o700})
    const stat = fs.readFileSync('/proc/self/stat', 'utf8')
    const start = stat.slice(stat.lastIndexOf(')') + 1).trim().split(/\s+/)[19]
    fs.writeFileSync(uiPidPath, JSON.stringify({pid: process.pid, start}), {mode: 0o600})
  } catch {}
}

function removeUiPid() {
  try { fs.unlinkSync(uiPidPath) } catch {}
}

function isTrayAlive() {
  try {
    const pid = Number(fs.readFileSync(trayPidPath, 'utf8').trim())
    if (!Number.isInteger(pid) || pid <= 1) return false
    const cmdline = fs.readFileSync(`/proc/${pid}/cmdline`, 'utf8')
    return cmdline.includes('tray.py')
  } catch {
    return false
  }
}

function stopTrayIfAlive() {
  try {
    const pid = Number(fs.readFileSync(trayPidPath, 'utf8').trim())
    if (Number.isInteger(pid) && pid > 1) {
      const cmdline = fs.readFileSync(`/proc/${pid}/cmdline`, 'utf8')
      if (cmdline.includes('tray.py')) process.kill(pid, 'SIGTERM')
    }
  } catch {}
}

function cleanupRuntimeSync(persistPause) {
  removeUiPid()
  try {
    if (persistPause) {
      spawnSync(PYTHON_BIN, [BACKEND, 'rpc'], {
        input: JSON.stringify({action: 'disconnect'}),
        timeout: 5000
      })
    } else {
      spawnSync(PYTHON_BIN, [BACKEND, 'stop-runtime'], {timeout: 5000})
    }
  } catch {}
}

let win
let fullQuit = false
const quitUI = process.argv.includes('--relay-quit')

if (!app.requestSingleInstanceLock({quitUI}) || quitUI) {
  app.quit()
} else {
  writeUiPid()

  app.on('second-instance', (_event, _argv, _cwd, extra) => {
    if (extra?.quitUI) { app.quit(); return }
    win?.restore()
    win?.show()
    win?.focus()
  })

  for (const sig of ['SIGTERM', 'SIGINT']) {
    process.on(sig, () => {
      if (!isTrayAlive()) cleanupRuntimeSync(false)
      else removeUiPid()
      app.quit()
    })
  }

  app.on('will-quit', () => {
    if (fullQuit) {
      cleanupRuntimeSync(true)
      stopTrayIfAlive()
    } else if (!isTrayAlive()) {
      // No tray running -> closing the window completely closes Relay, so restore system state.
      cleanupRuntimeSync(false)
    } else {
      removeUiPid()
    }
  })

  app.whenReady().then(() => {
    nativeTheme.themeSource = 'dark'
    win = new BrowserWindow({
      // A dialog opens floating on Hyprland while retaining normal resize and drag controls.
      type: 'dialog',
      width: Math.min(884, screen.getPrimaryDisplay().workArea.width - 24),
      height: Math.min(684, screen.getPrimaryDisplay().workArea.height - 32),
      minWidth: 412,
      minHeight: 540,
      frame: false,
      show: false,
      maximizable: false,
      fullscreenable: false,
      title: 'Relay',
      backgroundColor: '#0e0f12',
      icon: path.join(__dirname, 'relay.svg'),
      webPreferences: {
        preload: path.join(__dirname, 'preload.js'),
        sandbox: true,
        contextIsolation: true,
        nodeIntegration: false
      }
    })

    win.webContents.setWindowOpenHandler(() => ({action: 'deny'}))
    win.webContents.on('will-navigate', e => e.preventDefault())
    win.webContents.session.setPermissionRequestHandler((_wc, _permission, done) => done(false))
    win.webContents.on('before-input-event', (event, input) => {
      if (input.type === 'keyDown' && (input.control || input.meta) && input.key.toLowerCase() === 'q') {
        event.preventDefault()
        fullQuit = true
        win.close()
      }
    })

    ipcMain.on('window-action', (_e, action) => {
      if (action === 'close') win.close()
      if (action === 'quit') { fullQuit = true; win.close() }
      if (action === 'min') win.minimize()
    })

    let russian = false
    ipcMain.on('language', (_, lang) => {
      russian = lang === 'ru'
      const file = path.join(configDir, 'language')
      fs.writeFile(file, russian ? 'ru' : 'en', () => {})
    })

    const downloads = new Map(Object.entries({
      'claude-desktop': 'https://claude.com/download',
      chatgpt: 'https://chatgpt.com/download/',
      antigravity: 'https://antigravity.google/download',
      agy: 'https://antigravity.google/download',
      telegram: 'https://desktop.telegram.org/',
      discord: 'https://discord.com/download',
      firefox: 'https://www.mozilla.org/firefox/new/',
      codex: 'https://developers.openai.com/codex/cli/',
      'codex-desktop': 'https://openai.com/codex/',
      claude: 'https://code.claude.com/docs/en/setup',
      'gemini-cli': 'https://github.com/google-gemini/gemini-cli',
      cursor: 'https://cursor.com/download'
    }))

    const iconCache = new Map()
    let pending
    const refresh = (appsChanged = false) => {
      if (appsChanged) iconCache.clear()
      clearTimeout(pending)
      pending = setTimeout(() => {
        if (win && !win.isDestroyed()) win.webContents.send('refresh')
      }, 350)
    }

    const home = app.getPath('home')
    const watchDirs = [
      '/usr/bin',
      '/usr/local/bin',
      '/opt',
      path.join(home, '.local/bin'),
      path.join(home, '.npm-global/bin'),
      path.join(home, '.bun/bin'),
      path.join(home, '.cargo/bin'),
      path.join(home, '.local/share/flatpak/app'),
      '/var/lib/flatpak/app'
    ]
    const watchers = []
    for (const dir of watchDirs) {
      if (!fs.existsSync(dir)) continue
      try {
        const watcher = fs.watch(dir, (_, file) => {
          if (!file || downloads.has(file) || /^(Telegram|telegram-desktop|antigravity-ide|agy|gemini|vesktop|claude|discord|firefox|cursor|codex|org\.telegram|com\.discordapp|dev\.vencord|org\.mozilla)/i.test(file)) {
            refresh(true)
          }
        })
        watcher.on('error', () => watcher.close())
        watchers.push(watcher)
      } catch {}
    }

    if (fs.existsSync(configDir)) {
      const watcher = fs.watch(configDir, (_, file) => {
        if (['process.json', 'proxy.json', 'routes.json', 'status.json'].includes(file)) refresh()
      })
      watcher.on('error', () => watcher.close())
      watchers.push(watcher)
    }

    win.on('focus', refresh)
    win.once('closed', () => {
      clearTimeout(pending)
      watchers.forEach(w => w.close())
    })

    const exportLink = compact => new Promise(resolve => {
      const args = [BACKEND, 'copy-vps']
      if (compact) args.push('compact')
      const child = spawn(PYTHON_BIN, args, {timeout: 5000})
      let link = ''
      child.stdout.setEncoding('utf8').on('data', part => { link += part })
      child.on('error', () => resolve(''))
      child.on('close', code => {
        const trimmed = link.trim()
        if (code !== 0 || !(trimmed.startsWith('https://') || trimmed.startsWith('http://') || trimmed.startsWith('socks5://') || trimmed.startsWith('relay://v1/'))) {
          return resolve('')
        }
        resolve(trimmed)
      })
    })

    ipcMain.handle('install', async (_, key) => {
      const url = downloads.get(key)
      if (!url) return false
      await shell.openExternal(url)
      return true
    })

    ipcMain.handle('choose', async (_, mode) => {
      const result = await dialog.showOpenDialog(win, {
        title: mode === 'folder'
          ? (russian ? 'Папка с GeoIP и GeoSite' : 'GeoIP and GeoSite folder')
          : (russian ? 'Выберите файл' : 'Select a file'),
        properties: [mode === 'folder' ? 'openDirectory' : 'openFile', 'showHiddenFiles']
      })
      const file = result.filePaths[0]
      if (!file) return ''
      if (mode === 'profile') {
        const st = fs.statSync(file)
        return st.isFile() && st.size <= 1000000 ? fs.readFileSync(file, 'utf8') : ''
      }
      return file
    })

    ipcMain.handle('paste-proxy', event => {
      if (event.senderFrame !== win.webContents.mainFrame || !win.isFocused()) return ''
      const value = clipboard.readText().trim()
      return value.length <= 2048 ? value : ''
    })

    ipcMain.handle('copy-vps', async (_, compact) => {
      const link = await exportLink(compact)
      if (!link) return false
      clipboard.writeText(link)
      return true
    })

    ipcMain.handle('save-link', async (_, compact) => {
      const link = await exportLink(compact)
      if (!link) return false
      const result = await dialog.showSaveDialog(win, {
        title: russian ? 'Сохранить ссылку Relay' : 'Save Relay link',
        defaultPath: 'relay-proxy.txt',
        filters: [{name: 'Text', extensions: ['txt']}]
      })
      if (result.canceled || !result.filePath) return false
      fs.writeFileSync(result.filePath, link + '\n', {encoding: 'utf8', mode: 0o600})
      return true
    })

    const iconAliases = {
      telegram: ['org.telegram.desktop', 'telegram-desktop'],
      discord: ['com.discordapp.Discord', 'vesktop'],
      'claude-desktop': ['claude'], 'codex-desktop': ['codex']
    }
    const iconRoots = [path.join(home,'.local/share'), '/usr/local/share', '/usr/share',
      path.join(home,'.local/share/flatpak/exports/share'), '/var/lib/flatpak/exports/share']
    function appIcon(key) {
      if (iconCache.has(key)) return iconCache.get(key)
      const names = [key,...(iconAliases[key] || [])]
      for (const root of iconRoots) {
        for (const size of ['64x64','128x128','scalable','48x48','256x256','pixmaps']) {
          for (const name of names) {
            const file = size === 'pixmaps' ? path.join(root,'pixmaps',name+'.png') :
              path.join(root,'icons/hicolor',size,'apps',name+(size==='scalable'?'.svg':'.png'))
            if (fs.existsSync(file)) {
              const url = pathToFileURL(file).href
              iconCache.set(key,url)
              return url
            }
          }
        }
      }
      iconCache.set(key,null)
      return null
    }

    ipcMain.handle('relay', (_, request) => new Promise(resolve => {
      const fail = () => resolve({error: 'Не удалось запустить Relay. Проверьте Python и relay-net.'})
      const child = spawn(PYTHON_BIN, [BACKEND, 'rpc'], {timeout: 180000})
      child.stdin.on('error', fail)
      child.on('error', fail)
      let data = ''
      child.stdout.setEncoding('utf8').on('data', s => {
        data += s
        while (data.indexOf('\n') >= 0) {
          const end = data.indexOf('\n')
          try {
            const row = JSON.parse(data.slice(0, end))
            if (!row.progress) break
            if (win && !win.isDestroyed()) win.webContents.send('progress', row)
            data = data.slice(end + 1)
          } catch { break }
        }
      })
      child.on('close', () => {
        try {
          const result = JSON.parse(data)
          for (const item of result.items || []) {
            if (item.group === 'apps' && item.found) item.icon = appIcon(item.key)
          }
          resolve(result)
        } catch { fail() }
      })
      child.stdin.end(JSON.stringify(request))
    }))

    win.once('ready-to-show', () => win.show())
    win.loadFile(path.join(__dirname, 'index.html'))
  })

  app.on('window-all-closed', () => app.quit())
}
