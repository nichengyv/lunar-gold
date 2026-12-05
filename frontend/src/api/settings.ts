import http, { unwrap } from './http';
import type { ApiResponse } from '../types/api';
import type { ReasoningEffort } from '../types/chat';

// ========== 设置中心相关接口 ==========

export interface ChatDefaults {
  model: string;
  /** 默认模型所属 provider；为空时后端按已配置 Key 自动回落 */
  provider?: string;
  reasoningEffort: ReasoningEffort;
  permission: 'MANUAL' | 'AUTO' | 'FULL' | 'READ_ONLY';
}

/** 全局默认对话参数（新会话启动时用） */
export function getDefaults(): Promise<ChatDefaults> {
  return http.get<never, ApiResponse<ChatDefaults>>('/api/settings/defaults').then(unwrap);
}

export function updateDefaults(body: ChatDefaults): Promise<ChatDefaults> {
  return http.put<never, ApiResponse<ChatDefaults>>('/api/settings/defaults', body).then(unwrap);
}

export interface ModelInfo {
  id: string;
  name: string;
  provider: string;
  /** 是否当前可用（有配置好的 API Key） */
  available: boolean;
  /** 是否原生支持推理强度参数；未知模型后端一律返回 false */
  supportsReasoningEffort?: boolean;
  /** 可选推理强度档位；不支持时只有 AUTO */
  reasoningEfforts?: ReasoningEffort[];
}

/** 可切换的模型列表：后端优先用已存 Key 实时拉取 provider 实际可用模型，失败回退静态目录 */
export function listModels(): Promise<ModelInfo[]> {
  return http.get<never, ApiResponse<ModelInfo[]>>('/api/settings/models').then(unwrap);
}

/** 内置 provider 清单：Key 页据此给出 provider 建议与 base-url 提示 */
export interface ProviderInfo {
  provider: string;
  /** 内置聊天地址（含版本段）；null 表示该服务不支持 OpenAI 兼容聊天 */
  chatBaseUrl: string | null;
  modelsUrl: string | null;
  chatCompatible: boolean;
}

export function listProviders(): Promise<ProviderInfo[]> {
  return http.get<never, ApiResponse<ProviderInfo[]>>('/api/settings/providers').then(unwrap);
}

export interface HealthInfo {
  status: 'UP' | 'DOWN';
  version: string;
  uptimeMs: number;
}

/** 联网搜索状态：开关、是否已配置 Tavily Key、是否真正可用 */
export interface WebSearchState {
  enabled: boolean;
  keyConfigured: boolean;
  ready: boolean;
}

export function getWebSearch(): Promise<WebSearchState> {
  return http.get<never, ApiResponse<WebSearchState>>('/api/settings/web-search').then(unwrap);
}

export function updateWebSearch(enabled: boolean): Promise<WebSearchState> {
  return http.put<never, ApiResponse<WebSearchState>>('/api/settings/web-search', { enabled }).then(unwrap);
}

/** 后端健康检查 + 版本信息 */
export function getHealth(): Promise<HealthInfo> {
  return http.get<never, ApiResponse<HealthInfo>>('/api/health').then(unwrap);
}

// ========== 命令执行规则（docs/COMMAND_SHELL_MODE_PLAN.md P1-4） ==========

export interface CommandSettings {
  /** 服务端执行模式：shell / restricted（只读，不提供 UI 切换） */
  mode: string;
  /** Windows 下使用的 shell：cmd / powershell */
  shellType: string;
  /** 当前是否 shell 执行 */
  shellMode: boolean;
  /** 用户配置的允许规则原文；为空表示使用内置默认列表 */
  allow: string;
  /** 用户追加的拒绝规则原文 */
  deny: string;
  /** 内置默认允许规则（只读） */
  defaultAllow: string[];
  /** 内置拒绝规则（只读，不可删除） */
  builtinDeny: string[];
}

export function getCommandSettings(): Promise<CommandSettings> {
  return http.get<never, ApiResponse<CommandSettings>>('/api/settings/command').then(unwrap);
}

export function updateCommandSettings(body: { allow: string; deny: string }): Promise<CommandSettings> {
  return http.put<never, ApiResponse<CommandSettings>>('/api/settings/command', body).then(unwrap);
}
