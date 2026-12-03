const { contextBridge, ipcRenderer } = require('electron');

contextBridge.exposeInMainWorld('series', {
  library: () => ipcRenderer.invoke('library'),
  downloaded: () => ipcRenderer.invoke('downloaded'),
  download: (episode) => ipcRenderer.invoke('download', episode),
  remove: (episode) => ipcRenderer.invoke('remove', episode),
  playable: (episode) => ipcRenderer.invoke('playable', episode),
  settings: () => ipcRenderer.invoke('settings:get'),
  saveSettings: (settings) => ipcRenderer.invoke('settings:set', settings),
  syncPull: () => ipcRenderer.invoke('sync:pull'),
  syncPush: () => ipcRenderer.invoke('sync:push'),
  openExternal: (url) => ipcRenderer.invoke('open-external', url),
  mpv: (episode) => ipcRenderer.invoke('mpv', episode),
  onProgress: (handler) => ipcRenderer.on('download-progress', (_event, payload) => handler(payload)),
  platform: process.platform
});
