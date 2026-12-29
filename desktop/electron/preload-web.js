/**
 * HiMate Electron 页面的 preload：把 Tauri 的 IPC 表面复刻到 window.__TAURI__。
 *
 * 为什么这样做：前端只有两处触碰桌面壳能力（MarkdownContent.tsx 的 open_external、
 * FilePreview.tsx 的 save_file_as），都以 window.__TAURI__.core.invoke 的形式调用。
 * 在这里提供同名同签名的对象，前端代码一行都不用改——迁移壳层不迁移业务。
 *
 * 安全边界：contextIsolation 开启，页面拿不到 require/Node；暴露面仅两个白名单方法，
 * 协议白名单与文件名清洗都留在主进程（页面传来的参数不信任）。
 */
'use strict'

const { contextBridge, ipcRenderer } = require('electron')

/** Tauri 命令名 → 主进程 channel。未登记的一律拒绝，不给页面留任意 IPC 通道。 */
const CHANNELS = {
  open_external: 'himate:open_external',
  save_file_as: 'himate:save_file_as',
}

const invoke = (cmd, args) => {
  const channel = CHANNELS[cmd]
  if (!channel) return Promise.reject(new Error(`不支持的桌面命令: ${cmd}`))
  if (cmd === 'open_external') return ipcRenderer.invoke(channel, args && args.url)
  if (cmd === 'save_file_as') {
    return ipcRenderer.invoke(channel, args && args.fileBase64, args && args.fileName)
  }
  return Promise.reject(new Error(`命令参数未实现: ${cmd}`))
}

contextBridge.exposeInMainWorld('__TAURI__', {
  core: { invoke },
})

// 标记：页面可据此判断「当前在桌面壳里」，与浏览器入口分流
contextBridge.exposeInMainWorld('himateDesktop', {
  shell: 'electron',
  version: process.versions.electron,
})
