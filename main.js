const {app, BrowserWindow, ipcMain, nativeTheme, dialog, screen, shell, clipboard} = require('electron')
const {spawn} = require('node:child_process')
const path = require('node:path')
const fs = require('node:fs')
const IS_WIN = process.platform === 'win32'
const PYTHON_BIN = IS_WIN ? 'python' : '/usr/bin/python3'
const BACKEND = IS_WIN ? path.join(__dirname, 'windows', 'relay_win.py') : path.join(__dirname, 'relay.py')
app.setName('Relay')
app.setPath('userData',path.join(app.getPath('appData'),'relay-ai','ui'))
if(!IS_WIN) app.setDesktopName('relay-ai.desktop')
let win
const quitUI=process.argv.includes('--relay-quit')
if (!app.requestSingleInstanceLock({quitUI})||quitUI) app.quit()
else {
  app.on('second-instance',(_event,_argv,_cwd,extra)=>{
    if(extra?.quitUI){app.quit();return}
    win?.restore();win?.show();win?.focus()
  })
  app.whenReady().then(()=>{
    nativeTheme.themeSource='dark'
    win = new BrowserWindow({
      // A dialog opens floating on Hyprland, retaining normal resize and drag controls.
      ...(IS_WIN ? {} : {type:'dialog'}),width:452,height:Math.min(784,screen.getPrimaryDisplay().workArea.height-32),
      minWidth:416,minHeight:540,frame:false,show:false,maximizable:false,fullscreenable:false,
      title:'Relay',backgroundColor:'#0d0f13',icon:path.join(__dirname,'relay.svg'),
      webPreferences:{preload:path.join(__dirname,'preload.js'),sandbox:true,contextIsolation:true,nodeIntegration:false}
    })
    win.webContents.setWindowOpenHandler(()=>({action:'deny'}))
    win.webContents.on('will-navigate',e=>e.preventDefault())
    win.webContents.session.setPermissionRequestHandler((wc,permission,done)=>done(false))
    ipcMain.on('window-action',(e,action)=>{
      if(action==='close') win.close()
      if(action==='min') win.minimize()
    })
    let russian=false
    ipcMain.on('language',(_,lang)=>{
      russian=lang==='ru'
      const file=path.join(app.getPath('userData'),'..','language')
      fs.writeFile(file,russian?'ru':'en',()=>{})
    })
    const downloads=new Map(Object.entries({
      'claude-desktop':'https://claude.com/download',chatgpt:'https://chatgpt.com/download/',
      antigravity:'https://antigravity.google/download','antigravity-ide':'https://antigravity.google/download',
      telegram:'https://desktop.telegram.org/',discord:'https://discord.com/download',
      firefox:'https://www.mozilla.org/firefox/new/',codex:'https://developers.openai.com/codex/cli/',
      claude:'https://code.claude.com/docs/en/setup',cursor:'https://cursor.com/download',
      'codex-desktop':'https://openai.com/codex/'
    }))
    let pending
    const refresh=()=>{
      clearTimeout(pending)
      pending=setTimeout(()=>{if(!win.isDestroyed())win.webContents.send('refresh')},350)
    }
    const watchers=[]
    if(!IS_WIN) for(const dir of ['/usr/bin','/usr/local/bin',path.join(app.getPath('home'),'.local/bin'),'/opt']){
      if(!fs.existsSync(dir))continue
      try{
        const watcher=fs.watch(dir,(_,file)=>{if(downloads.has(file)||file==='Telegram'||/claude/i.test(file||''))refresh()})
        watcher.on('error',()=>watcher.close())
        watchers.push(watcher)
      }catch{}
    }
    const config=path.dirname(app.getPath('userData'))
    if(fs.existsSync(config)){
      const watcher=fs.watch(config,(_,file)=>{if(['process.json','proxy.json'].includes(file))refresh()})
      watcher.on('error',()=>watcher.close())
      watchers.push(watcher)
    }
    win.on('focus',refresh)
    win.once('closed',()=>{clearTimeout(pending);watchers.forEach(w=>w.close())})
    ipcMain.handle('install',async(_,key)=>{
      const url=downloads.get(key)
      if(!url)return false
      await shell.openExternal(url)
      return true
    })
    ipcMain.handle('choose',async(_,mode)=>{
      const result=await dialog.showOpenDialog(win,{title:mode==='folder'?(russian?'Папка с GeoIP и GeoSite':'GeoIP and GeoSite folder'):(russian?'Выберите файл':'Select a file'),
        properties:[mode==='folder'?'openDirectory':'openFile','showHiddenFiles']})
      const file=result.filePaths[0]
      if(!file)return ''
      if(mode==='profile')return fs.statSync(file).isFile()&&fs.statSync(file).size<=1000000?fs.readFileSync(file,'utf8'):''
      return file
    })
    ipcMain.handle('copy-vps',(_,compact)=>new Promise(resolve=>{
      if(IS_WIN)return resolve(false)
      const args=[BACKEND,'copy-vps']
      if(compact)args.push('compact')
      const child=spawn(PYTHON_BIN,args,{timeout:5000})
      let link=''
      child.stdout.setEncoding('utf8').on('data',part=>link+=part)
      child.on('error',()=>resolve(false))
      child.on('close',code=>{
        const trimmed=link.trim()
        if(code!==0||!(trimmed.startsWith('https://')||trimmed.startsWith('http://')||trimmed.startsWith('socks5://')||trimmed.startsWith('relay://v1/')))return resolve(false)
        clipboard.writeText(trimmed)
        resolve(true)
      })
    }))
    ipcMain.handle('relay',(_,request)=>new Promise(resolve=>{
      const fail=()=>resolve({error:'Не удалось запустить Relay. Проверьте Python и relay-net.'})
      const child=spawn(PYTHON_BIN,IS_WIN?[BACKEND]:[BACKEND,'rpc'],{timeout:180000,windowsHide:true})
      child.stdin.on('error',fail)
      child.on('error',fail)
      let data=''
      child.stdout.setEncoding('utf8').on('data',s=>{
        data+=s
        while(data.indexOf('\n')>=0){
          const end=data.indexOf('\n')
          try{
            const row=JSON.parse(data.slice(0,end))
            if(!row.progress)break
            if(!win.isDestroyed())win.webContents.send('progress',row)
            data=data.slice(end+1)
          }catch{break}
        }
      })
      child.on('close',()=>{
        try {
          const result=JSON.parse(data)
          const optional=result.items?.find(row=>row.key==='dictator')
          if(optional&&fs.existsSync('/usr/share/pixmaps/dictator.png'))optional.icon='file:///usr/share/pixmaps/dictator.png'
          resolve(result)
        }catch{fail()}
      })
      child.stdin.end(JSON.stringify(request))
    }))
    win.once('ready-to-show',()=>win.show())
    win.loadFile(path.join(__dirname,'index.html'))
  })
  app.on('window-all-closed',()=>app.quit())
}
