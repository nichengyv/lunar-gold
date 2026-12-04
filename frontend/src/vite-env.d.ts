/// <reference types="vite/client" />

interface ImportMetaEnv {
  readonly VITE_API_BASE_URL?: string;
}

interface ImportMeta {
  readonly env: ImportMetaEnv;
}

/** 桌面壳 preload 暴露的文件桥（desktop/preload.js）；网页模式不存在 */
interface LunarFilesBridge {
  /** 在系统文件管理器中显示路径（文件则选中，目录则打开）；不存在或失败返回 false */
  revealPath: (path: string) => Promise<boolean>;
}

interface Window {
  lunarFiles?: LunarFilesBridge;
}
