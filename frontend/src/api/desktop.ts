import http, { unwrap } from './http';
import type { ApiResponse } from '../types/api';

/**
 * 桌面端本地令牌引导：仅 desktop 模式存在该接口，
 * 服务端只接受回环地址 + CORS 白名单来源。
 */
export function getDesktopToken(): Promise<string> {
  return http
    .get<never, ApiResponse<{ token: string }>>('/api/desktop/token')
    .then((resp) => unwrap(resp).token);
}

/**
 * 在系统文件管理器中显示指定路径（仅桌面壳可用；桌面壳 preload 暴露 lunarFiles.revealPath）。
 * 壳侧只校验路径真实存在：文件在所在目录中选中，目录直接打开；不存在返回 false。
 */
export function revealPath(path: string): Promise<boolean> {
  const bridge = window.lunarFiles;
  if (!bridge?.revealPath) return Promise.resolve(false);
  return bridge.revealPath(path);
}
