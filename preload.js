const {contextBridge, ipcRenderer} = require('electron')
contextBridge.exposeInMainWorld('relay',{
  paste: ()=>ipcRenderer.invoke('paste-proxy'),
  copyVps: compact=>ipcRenderer.invoke('copy-vps',!!compact),
  saveLink: compact=>ipcRenderer.invoke('save-link',!!compact),
  install: key=>ipcRenderer.invoke('install',key),
  onRefresh: cb=>ipcRenderer.on('refresh',cb),
  language: lang=>ipcRenderer.send('language',lang),
  choose: mode=>ipcRenderer.invoke('choose',mode),
  onProgress: cb=>ipcRenderer.on('progress',(_,row)=>cb(row)),
  request: data=>ipcRenderer.invoke('relay',data),
  window: action=>ipcRenderer.send('window-action',action)
})
