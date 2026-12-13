'use strict';

/**
 * 桌面壳 preload：只暴露最少窗口控制 API 给渲染层。
 * titleBarStyle: 'hidden' 下原生控制按钮由 titleBarOverlay 自绘，
 * 前端只需查询窗口状态（是否最大化）来更新 UI。
 */
const { contextBridge, ipcRenderer } = require('electron');

contextBridge.exposeInMainWorld('lunarWin', {
  /** 窗口是否处于最大化 */
  isMaximized: () => ipcRenderer.invoke('win:is-maximized'),
  /** 监听最大化状态变化：callback(true/false) */
  onMaximizeChange: (callback) => {
    const handler = (_e, maximized) => callback(maximized);
    ipcRenderer.on('win:maximize-changed', handler);
    return () => ipcRenderer.removeListener('win:maximize-changed', handler);
  },
  /** 同步右上角系统窗口按钮区的底色与图标色，使其与当前主题顶栏同色 */
  setTitleBarOverlay: (options) => ipcRenderer.invoke('win:set-titlebar-overlay', options)
});

/**
 * 文件桥：在系统文件管理器中显示指定路径（文件则在所在目录中选中，目录则直接打开）。
 * 主进程只校验路径真实存在；路径不存在或失败返回 false。
 */
contextBridge.exposeInMainWorld('lunarFiles', {
  revealPath: (path) => ipcRenderer.invoke('files:reveal', path)
});
