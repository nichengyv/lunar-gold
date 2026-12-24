import http from './http';

/** M3 第三阶段：未完成的文件写入写前日志（WAL） */
export interface FileWalEntry {
  id: string;
  changeSetId: string;
  projectId: number;
  workspacePath: string;
  sessionId?: number | null;
  turnId?: string | null;
  filePath: string;
  action: string;
  source: string;
  oldHash?: string | null;
  newHash?: string | null;
  existedBefore: boolean;
  status: string;
  createdAt: number;
  resolution?: string | null;
}

export interface FileWalResolveResult {
  ok: boolean;
  action: string;
  id: string;
  filePath?: string | null;
  status?: string | null;
  message: string;
}

export type FileWalResolveAction = 'ROLLBACK' | 'CONTINUE' | 'IGNORE';

/** 当前用户所有项目工作区里未完成的 WAL */
export function fetchPendingFileWal(): Promise<FileWalEntry[]> {
  return http.get('/api/file-wal/pending') as unknown as Promise<FileWalEntry[]>;
}

/** 对单条未完成 WAL 执行回滚 / 继续 / 忽略 */
export function resolveFileWal(
  id: string,
  projectId: number,
  action: FileWalResolveAction
): Promise<FileWalResolveResult> {
  return http.post(`/api/file-wal/${encodeURIComponent(id)}/resolve`, null, {
    params: { projectId, action }
  }) as unknown as Promise<FileWalResolveResult>;
}
