const {contextBridge, ipcRenderer} = require('electron')
contextBridge.exposeInMainWorld('relay',{
  install: key=>ipcRenderer.invoke('install',key),
  onRefresh: cb=>ipcRenderer.on('refresh',cb),
  choose: mode=>ipcRenderer.invoke('choose',mode),
  onProgress: cb=>ipcRenderer.on('progress',(_,row)=>cb(row)),
  request: data=>ipcRenderer.invoke('relay',data),
  window: action=>ipcRenderer.send('window-action',action)
})
