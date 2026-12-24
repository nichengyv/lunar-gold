import http, { unwrap } from './http';
import type { ApiResponse } from '../types/api';

// ========== 语言服务（LSP）管理 ==========

export type LspJobState = 'RUNNING' | 'SUCCEEDED' | 'FAILED' | 'CANCELLED';

export interface LspJobView {
  jobId: string;
  serverId: string;
  state: LspJobState;
  progress: number;
  message: string;
  error: string | null;
  startedAt: number;
  finishedAt: number;
}

export interface LspOverrideView {
  command: string;
  args: string[];
  extensions: string[];
}

export type LspServerState = 'INSTALLED' | 'DETECTED' | 'MISSING' | 'DISABLED' | 'ERROR';

export interface LspServerStatus {
  id: string;
  displayName: string;
  languages: string[];
  extensions: string[];
  status: LspServerState;
  statusLabel: string;
  source: string;
  sourceLabel: string;
  version: string | null;
  path: string | null;
  command: string[];
  error: string | null;
  enabled: boolean;
  installed: boolean;
  installedVersion: string | null;
  targetVersion: string | null;
  updateAvailable: boolean;
  installSupported: boolean;
  runtimeNote: string;
  runtimeAvailable: boolean;
  officialSource: string;
  installHint: string;
  override: LspOverrideView;
  job: LspJobView | null;
}

export interface LspNodeStatus {
  available: boolean;
  path: string | null;
  version: string | null;
  source: string;
  error: string | null;
}

export interface LspStatus {
  dataDir: string;
  node: LspNodeStatus;
  servers: LspServerStatus[];
}

export function getLspStatus(): Promise<LspStatus> {
  return http.get<never, ApiResponse<LspStatus>>('/api/settings/lsp').then(unwrap);
}

export function refreshLsp(): Promise<LspStatus> {
  return http.post<never, ApiResponse<LspStatus>>('/api/settings/lsp/refresh').then(unwrap);
}

export function setLspEnabled(id: string, enabled: boolean): Promise<LspStatus> {
  return http.put<never, ApiResponse<LspStatus>>(
    `/api/settings/lsp/${encodeURIComponent(id)}/enabled`,
    { enabled }
  ).then(unwrap);
}

export interface LspOverrideInput {
  command: string;
  args: string[];
  extensions: string[];
}

export function saveLspOverride(id: string, body: LspOverrideInput): Promise<LspStatus> {
  return http.put<never, ApiResponse<LspStatus>>(
    `/api/settings/lsp/${encodeURIComponent(id)}/override`,
    body
  ).then(unwrap);
}

export function clearLspOverride(id: string): Promise<LspStatus> {
  return http.delete<never, ApiResponse<LspStatus>>(
    `/api/settings/lsp/${encodeURIComponent(id)}/override`
  ).then(unwrap);
}

export function installLspServer(id: string): Promise<LspJobView> {
  return http.post<never, ApiResponse<LspJobView>>(
    `/api/settings/lsp/${encodeURIComponent(id)}/install`
  ).then(unwrap);
}

export function cancelLspJob(jobId: string): Promise<LspJobView> {
  return http.post<never, ApiResponse<LspJobView>>(
    `/api/settings/lsp/jobs/${encodeURIComponent(jobId)}/cancel`
  ).then(unwrap);
}

export function uninstallLspServer(id: string): Promise<LspStatus> {
  return http.delete<never, ApiResponse<LspStatus>>(
    `/api/settings/lsp/${encodeURIComponent(id)}`
  ).then(unwrap);
}
