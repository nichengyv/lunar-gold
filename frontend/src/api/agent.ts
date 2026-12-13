import http, { unwrap } from './http';
import type { AgentExperienceMetrics, ApiResponse, HistoryMessage, MessageSearchHit, SessionInfo, SessionStats } from '../types/api';
import type { ApprovalBatchResult, ApprovalHistoryItem } from '../types/chat';

export function listSessions(projectId?: number): Promise<SessionInfo[]> {
  return http
    .get<never, ApiResponse<SessionInfo[]>>('/api/agent/sessions', {
      params: projectId ? { projectId } : undefined
    })
    .then(unwrap);
}

export function getSessionMessages(sessionId: number): Promise<HistoryMessage[]> {
  return http.get<never, ApiResponse<HistoryMessage[]>>(`/api/agent/sessions/${sessionId}/messages`).then(unwrap);
}

/** P5-10：运行中落库的离散事件（工具调用、正文检查点等） */
export interface RunEventItem {
  seq: number;
  type: string;
  /** 后端存的是原始 JSON 字符串，需要自己 parse */
  payload: string | null;
  createTime?: string;
}

export interface RunEventsResult {
  runId: number;
  /** QUEUED / RUNNING / WAITING_APPROVAL / SUCCEEDED / FAILED / CANCELLED */
  state: string;
  errorCode?: string | null;
  errorMessage?: string | null;
  promptTokens?: number;
  completionTokens?: number;
  totalTokens?: number;
  /** R7b：该 Run 是否可从断点显式续跑 */
  resumable?: boolean;
  events: RunEventItem[];
}

export interface ResumableRunResult {
  resumable: boolean;
  runId?: number;
  round?: number;
  errorCode?: string | null;
}

/** R7b：当前会话最近一条 Run 若被进程重启中断且留有断点，返回续跑入口 */
export function getResumableRun(sessionId: number): Promise<ResumableRunResult> {
  return http
    .get<never, ApiResponse<ResumableRunResult>>(`/api/agent/sessions/${sessionId}/resumable-run`)
    .then(unwrap);
}

/** P5-10：断线续传 / 刷新恢复入口；sinceSeq 为空表示从头取 */
export function getRunEvents(runId: number, sinceSeq?: number): Promise<RunEventsResult> {
  return http
    .get<never, ApiResponse<RunEventsResult>>(`/api/agent/runs/${runId}/events`, {
      params: sinceSeq != null ? { sinceSeq } : undefined
    })
    .then(unwrap);
}

export interface RunningRunItem {
  runId: number;
  sessionId: number | null;
  state: string;
  createTime?: string;
}

/** P5-10：刷新后恢复——当前用户仍在运行（含等待审批）的轮次 */
export function listRunningRuns(): Promise<RunningRunItem[]> {
  return http.get<never, ApiResponse<RunningRunItem[]>>('/api/agent/runs/running').then(unwrap);
}

/** 消息全文搜索：按会话归并返回正文命中片段 */
export function searchMessages(keyword: string): Promise<MessageSearchHit[]> {
  return http
    .get<never, ApiResponse<MessageSearchHit[]>>('/api/agent/messages/search', { params: { keyword } })
    .then(unwrap);
}

/** 删除会话 */
export function deleteSession(sessionId: number): Promise<void> {
  return http.delete<never, ApiResponse<void>>(`/api/agent/sessions/${sessionId}`).then(unwrap);
}

/** R8d：上一任务仍未完成时的目标快照；没有未完成任务时返回 null */
export interface TaskStateInfo {
  objective: string;
  status: string;
  unfinished: boolean;
  steps: { title: string; status: string }[];
}

export function getTaskState(sessionId: number): Promise<TaskStateInfo | null> {
  return http
    .get<never, ApiResponse<TaskStateInfo | null>>(`/api/agent/sessions/${sessionId}/task-state`)
    .then(unwrap);
}

/** R8d：清除上一任务的任务态跟踪（不删除历史计划与事件） */
export function clearTaskState(sessionId: number): Promise<void> {
  return http.delete<never, ApiResponse<void>>(`/api/agent/sessions/${sessionId}/task-state`).then(unwrap);
}

/** 通知后端停止生成：让 ReAct 循环和运行中的终端命令及时中止 */
export function stopGeneration(sessionId: number): Promise<void> {
  return http
    .post<never, ApiResponse<void>>('/api/agent/chat/stop', null, { params: { sessionId } })
    .then(unwrap);
}

export function renameSession(sessionId: number, title: string): Promise<void> {
  return http.patch<never, ApiResponse<void>>(`/api/agent/sessions/${sessionId}`, { title }).then(unwrap);
}

/** 修改当前会话的工作权限：立即落库，切走再切回不会丢 */
export function updateSessionPermission(sessionId: number, permission: string): Promise<void> {
  return http
    .patch<never, ApiResponse<void>>(`/api/agent/sessions/${sessionId}/permission`, { permission })
    .then(unwrap);
}

/** 修改当前会话的模型：立即落库，切走再切回不会被旧模型覆盖 */
export function updateSessionModel(sessionId: number, model: string, provider?: string): Promise<void> {
  return http
    .patch<never, ApiResponse<void>>(`/api/agent/sessions/${sessionId}/model`, { model, provider })
    .then(unwrap);
}

/** 聊天附件上传（multipart，让浏览器自动设置 Content-Type） */
export function uploadChatAttachment(formData: FormData): Promise<{ id: number; fileName: string }> {
  return http.post<never, ApiResponse<{ id: number; fileName: string }>>('/api/agent/chat/attachment', formData).then(unwrap);
}

/** 第五十四批：前端侧边栏"会话追踪"面板的聚合统计接口 */
export function getSessionStats(sessionId: number): Promise<SessionStats> {
  return http.get<never, ApiResponse<SessionStats>>(`/api/agent/sessions/${sessionId}/stats`).then(unwrap);
}

/** D3 可观测性：全局累计的 Agent 工具调用统计（MeterRegistry Timer 聚合） */
export function getMetrics(): Promise<any> {
  return http.get<never, ApiResponse<any>>('/api/agent/metrics').then(unwrap);
}

/** P5-11-2：当前用户既有 Run、审批和工具审计数据的只读体验聚合。 */
export function getExperienceMetrics(): Promise<AgentExperienceMetrics> {
  return http.get<never, ApiResponse<AgentExperienceMetrics>>('/api/agent/metrics/experience').then(unwrap);
}

/** 第六十八批 A2：提交危险工具调用的审批结果 */
export function respondApproval(
  approvalId: string,
  decision: 'APPROVE' | 'REJECT',
  remember: 'NONE' | 'SESSION' = 'NONE'
): Promise<void> {
  return http
    .post<never, ApiResponse<void>>(`/api/agent/approvals/${approvalId}`, { decision, remember })
    .then(unwrap);
}

/** P7-06：回答 agent 执行中提出的决策询问（ask_user_question） */
export function answerUserQuestion(
  runId: number,
  questionId: string,
  selected: string[] = [],
  custom?: string
): Promise<{ runId: number; questionId: string; state: string }> {
  return http
    .post<never, ApiResponse<{ runId: number; questionId: string; state: string }>>(
      `/api/agent/runs/${runId}/answer`,
      { questionId, selected, custom }
    )
    .then(unwrap);
}

/** P5-10-2：批量允许当前会话的低风险写入审批，只返回实际完成的审批 */
export function approveBatch(sessionId: number, approvalIds: string[]): Promise<ApprovalBatchResult> {
  return http
    .post<never, ApiResponse<ApprovalBatchResult>>('/api/agent/approvals/batch', { sessionId, approvalIds })
    .then(unwrap);
}

/** P5-10-2：会话内已处理审批历史 */
export function getSessionApprovals(sessionId: number): Promise<ApprovalHistoryItem[]> {
  return http
    .get<never, ApiResponse<ApprovalHistoryItem[]>>(`/api/agent/sessions/${sessionId}/approvals`)
    .then(unwrap);
}

// ========== 第六十五批：Agent Rules 指令库 ==========

export interface AgentRulePayload {
  id?: number;
  name: string;
  description?: string;
  content: string;
  scope: 'GLOBAL' | 'PROJECT' | 'SESSION';
  userId?: number;
  projectId?: number;
  sessionId?: number;
  enabled?: boolean;
  builtin?: boolean;
}

export interface AgentRuleParams {
  userId?: number;
  projectId?: number;
  sessionId?: number;
}

export interface AgentRule {
  id: number;
  name: string;
  description?: string;
  content: string;
  scope: 'GLOBAL' | 'PROJECT' | 'SESSION';
  userId?: number;
  projectId?: number;
  sessionId?: number;
  enabled: boolean;
  builtin: boolean;
  createdAt?: string;
  updatedAt?: string;
}

/** 按 scope 参数拉规则列表；三个参数三选一 */
export function getRules(params: AgentRuleParams): Promise<AgentRule[]> {
  return http.get<never, ApiResponse<AgentRule[]>>('/api/agent/rules', { params }).then(unwrap);
}

/** 新建规则：scope 由 body 显式传，或由 userId/projectId/sessionId 哪个非空自动推断 */
export function createRule(body: AgentRulePayload): Promise<AgentRule> {
  return http.post<never, ApiResponse<AgentRule>>('/api/agent/rules', body).then(unwrap);
}

/** 修改规则：builtin 规则只允许改 enabled 字段 */
export function updateRule(id: number, body: Partial<AgentRulePayload>): Promise<AgentRule> {
  return http.put<never, ApiResponse<AgentRule>>(`/api/agent/rules/${id}`, body).then(unwrap);
}

/** 切换开关：PATCH /{id}/toggle */
export function toggleRule(id: number, enabled: boolean): Promise<AgentRule> {
  return http.patch<never, ApiResponse<AgentRule>>(`/api/agent/rules/${id}/toggle`, { enabled }).then(unwrap);
}

/** 删除规则：builtin 规则返回 403 */
export function deleteRule(id: number): Promise<void> {
  return http.delete<never, ApiResponse<void>>(`/api/agent/rules/${id}`).then(unwrap);
}

// ========== Agent 指令文件化（docs/agent-rules-files.md） ==========

/** 一份规则文件（全局或项目）：name 用于列表展示，path 供复制与「打开」按钮 */
export interface RuleFile {
  name: string;
  /** 文件绝对路径，供展示、复制与「打开」按钮 */
  path: string;
  content: string;
  chars: number;
}

/** 列出 rules/ 下全部 md 文件；首次使用后端自动创建 global.md 模板 */
export function getGlobalRuleFiles(): Promise<RuleFile[]> {
  return http.get<never, ApiResponse<RuleFile[]>>('/api/agent/rules/global-files').then(unwrap);
}

/** 新建或保存单份全局规则文件：后端临时文件 + 原子改名，下一轮对话注入生效 */
export function saveGlobalRuleFile(name: string, content: string): Promise<RuleFile> {
  return http
    .put<never, ApiResponse<RuleFile>>('/api/agent/rules/global-files', { name, content })
    .then(unwrap);
}

/** 删除单份全局规则文件；删光后全局规则不再注入 */
export function deleteGlobalRuleFile(name: string): Promise<void> {
  return http
    .delete<never, ApiResponse<void>>('/api/agent/rules/global-files', { params: { name } })
    .then(unwrap);
}

/** 项目规则状态：files 为工作区里全部可识别的规则文件（Cursor / AGENTS / Copilot / 自有目录），name 为相对路径 */
export interface ProjectRulesState {
  workspacePath: string;
  files: RuleFile[];
}

export function getProjectRuleFiles(projectId: number): Promise<ProjectRulesState> {
  return http
    .get<never, ApiResponse<ProjectRulesState>>('/api/agent/rules/project-files', { params: { projectId } })
    .then(unwrap);
}

/** 新建或保存单份项目规则文件（path 为工作区相对路径） */
export function saveProjectRuleFile(projectId: number, path: string, content: string): Promise<RuleFile> {
  return http
    .put<never, ApiResponse<RuleFile>>('/api/agent/rules/project-files', { projectId, path, content })
    .then(unwrap);
}

/** 删除单份项目规则文件 */
export function deleteProjectRuleFile(projectId: number, path: string): Promise<void> {
  return http
    .delete<never, ApiResponse<void>>('/api/agent/rules/project-files', { params: { projectId, path } })
    .then(unwrap);
}
