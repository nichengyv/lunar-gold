/** 本轮任务的完成状态：执行结束不代表任务已经验证或完成 */
export type CompletionStatus = 'COMPLETED' | 'UNVERIFIED' | 'INCOMPLETE';

/** 后端 completion 事件下发的任务收尾信息 */
export interface CompletionInfo {
  status: CompletionStatus;
  reason?: string;
  message?: string;
  filesChanged?: boolean;
}

/** P5-05：一条编译/语言服务诊断 */
export interface DiagnosticItem {
  file: string;
  line: number;
  column: number;
  severity: 'ERROR' | 'WARNING' | 'INFO';
  message: string;
}

/** P5-05：变更文件诊断结果（diagnostics 事件 / 消息 trace） */
export interface DiagnosticsInfo {
  provider: string;
  available: boolean;
  analyzedFiles: number;
  totalCount: number;
  truncated: boolean;
  diagnostics: DiagnosticItem[];
  runId?: number;
  turnId?: string;
  fileVersion?: string;
  at?: number;
}

/** P5-06：验证状态；未配置/不可用不能被展示为通过 */
export type VerifyStatus = 'PASSED' | 'FAILED' | 'NOT_CONFIGURED' | 'UNAVAILABLE';

/** P5-06：单条验证命令结果 */
export interface VerifyCommandOutcome {
  name: string;
  command: string;
  cwd?: string;
  required: boolean;
  exitCode: number;
  timedOut: boolean;
  durationMs: number;
  skipped: boolean;
  outputTail?: string;
}

/** P5-06：项目验证结果（verify 事件 / 消息 trace） */
export interface VerifyInfo {
  runId?: number;
  turnId?: string;
  status: VerifyStatus;
  configured: boolean;
  attempt: number;
  maxAttempts: number;
  configPath?: string;
  authorization?: string;
  message?: string;
  failureFingerprint?: string;
  commands: VerifyCommandOutcome[];
  at?: number;
}

/** 命中的资料来源（后端 sources 事件下发）；content 为命中的片段原文 */
export interface SourceRef {
  id: number;
  name: string;
  score: number;
  content?: string;
  /** P5-07：命中的切片编号与序号（chunkIndex 从 0 开始） */
  chunkId?: number;
  chunkIndex?: number;
}

/** 工作区文件变更（与 UI 模型共用一份定义） */
export type { FileChange } from './api';

/** 审批卡片用的可读预览：后端已把工具入参整理成"做什么 + 哪个文件 + 改了多少行" */
export interface ApprovalPreview {
  kind: 'write' | 'edit' | 'delete' | 'command' | 'other';
  /** 相对工作区路径（文件类工具） */
  path?: string;
  /** 命令原文（run_command） */
  command?: string;
  /** 截断后的逐行 diff / 内容预览 */
  diff?: string;
  additions?: number;
  deletions?: number;
  newFile?: boolean;
  note?: string;
}

/** 第六十八批 A2：危险工具执行前的审批请求（SSE approval_required 事件） */
export interface ApprovalRequest {
  approvalId: string;
  tool: string;
  /** 可读摘要；旧后端可能仍传 args，因此两者都保留可选 */
  preview?: ApprovalPreview;
  args?: string;
  /** 风险等级：WRITE 写入文件 / EXECUTE 执行命令 / DESTRUCTIVE 递归删除目录 */
  risk: 'WRITE' | 'EXECUTE' | 'DESTRUCTIVE';
  /** 自动拒绝的时间戳（毫秒） */
  expiresAt: number;
  /** R7c：子任务审批时指向 child Run；顶层审批为空 */
  runId?: number;
  subtaskId?: string;
}

/** P7-06：agent 执行中提出的决策询问（SSE user_question 事件） */
export interface UserQuestionOption {
  label: string;
  description?: string;
  /** 模型推荐项：未选择时点提交默认采用它 */
  recommended?: boolean;
}
export interface UserQuestion {
  /** 稳定 id，用户回答时回传用于关联 */
  questionId: string;
  /** 要问用户的问题文本 */
  question: string;
  /** 可选小标题 */
  header?: string;
  /** 可选选项列表；不提供时用户自由输入 */
  options?: UserQuestionOption[];
  /** 是否允许多选 */
  multiSelect: boolean;
  /** 后端 runId（前端据此调 /answer 端点） */
  runId?: number;
}

/** P7-06：用户回答 ask_user_question 的请求体 */
export interface UserQuestionAnswer {
  questionId: string;
  selected?: string[];
  custom?: string;
}

/** R7c：子智能体状态（SSE subtask 事件）；父 Run 只转发这一种轻量状态 */
export type SubtaskStatus =
  | 'RUNNING'
  | 'RETRYING'
  | 'SUCCEEDED'
  | 'FAILED'
  | 'CANCELLED'
  | 'SKIPPED'
  | 'WAITING_APPROVAL'
  | 'WAITING_USER_INPUT';

export interface SubtaskUpdate {
  type: 'status' | 'approval' | 'approval_resolved' | 'question';
  parentRunId?: number;
  /** 子 Run id：审批 / 询问 / 事件流都以它为准 */
  childRunId?: number;
  subtaskId: string;
  status?: SubtaskStatus;
  message?: string;
  approvalId?: string;
  tool?: string;
  questionId?: string;
  question?: string;
  header?: string;
  options?: UserQuestionOption[];
  multiSelect?: boolean;
  preview?: ApprovalPreview;
  risk?: ApprovalRequest['risk'];
  expiresAt?: number;
  decision?: 'APPROVE' | 'REJECT';
  source?: ApprovalDecisionSource;
  batchId?: string;
  /** SA-02：子任务角色 / 目标与起止时间（毫秒）；旧后端与审批类子事件可能缺省 */
  role?: string;
  objective?: string;
  startedAt?: number;
  finishedAt?: number;
  /** 关联的计划步骤 id；用于把子任务挂到计划骨架的对应步骤下 */
  stepId?: string;
  /** SA-02：前端聚合的 child 事件游标与计数，用于展开面板增量刷新；后端不下发 */
  eventSeq?: number;
  eventCount?: number;
}

/** SA-02：子任务内部事件引用（SSE subtask_event）；只带游标，正文仍从 child Run 事件拉取 */
export interface SubtaskEventRef {
  childRunId: number;
  subtaskId: string;
  seq: number;
  eventType: string;
  at: number;
}

/** P5-10-2：审批决策来源；旧记录为 null，展示为来源未知。P6-05：CLIENT 表示 CLI / 扩展入口 */
export type ApprovalDecisionSource = 'USER' | 'BATCH' | 'CLIENT' | 'TIMEOUT' | 'SESSION_STOP' | 'SYSTEM';

/** P5-10-2：会话内已处理审批历史项（不包含原始参数） */
export interface ApprovalHistoryItem {
  approvalId: string;
  tool: string;
  risk: 'WRITE' | 'EXECUTE' | 'DESTRUCTIVE';
  state: 'APPROVED' | 'REJECTED';
  decisionSource?: ApprovalDecisionSource | null;
  /** P6-05：审批入口的客户端 id；Web 审批与旧记录为空 */
  clientId?: string | null;
  decisionTime?: string | null;
  createTime?: string | null;
  rememberSession: boolean;
}

/** P5-10-2：批量允许结果，只包含实际完成的审批 */
export interface ApprovalBatchResult {
  batchId: string;
  resolvedIds: string[];
}

/** 计划步骤状态：待开始 / 进行中 / 已完成 */
export type PlanStepStatus = 'pending' | 'in_progress' | 'completed' | 'aborted';

/** 计划中的一个步骤 */
export interface PlanStep {
  title: string;
  status: PlanStepStatus;
  /** R7c：步骤稳定 id；旧后端/旧计划没有 id，工具与子任务将归入「其他步骤」 */
  id?: string;
}

/** 本轮 Agent 提交的任务计划快照（SSE plan 事件 / 消息 trace） */
export interface PlanSnapshot {
  steps: PlanStep[];
  /** 最后一次更新时间（毫秒时间戳） */
  updatedAt: number;
}

/** P5-10-3：本轮预算进度（usage SSE）；旧后端可能只给 token 三项 */
export interface RunUsage {
  promptTokens: number;
  completionTokens: number;
  totalTokens: number;
  /** A1-09：缓存命中的输入 token；provider 不返回时缺省 */
  cacheReadTokens?: number;
  /** 最近一次单次 LLM 请求的输入 token；上下文水位只能用它计算，禁止用累计 promptTokens */
  lastPromptTokens?: number;
  /** 已完成的模型轮次，恢复后可能缺省 */
  round?: number;
  /** 当前推理档位的轮次上限 */
  maxRounds?: number;
  /** token 上限，0 表示不限 */
  maxTokens?: number;
  /** 服务端已用时间 */
  elapsedMs?: number;
  /** 时间上限，0 表示不限 */
  maxElapsedMs?: number;
}

/** P5-10-3：长任务的五个执行阶段 */
export type TaskStageKey = 'understand' | 'read' | 'modify' | 'verify' | 'summarize';
export type TaskStageStatus = 'pending' | 'active' | 'done' | 'skipped';

export interface TaskStageItem {
  key: TaskStageKey;
  label: string;
  status: TaskStageStatus;
  startedAt?: number;
  durationMs?: number;
}

/** P5-10-3：失败分级；不同类别给不同动作 */
export type FailureClass = 'retryable' | 'config' | 'approval' | 'manual';

export interface FailureInfo {
  class: FailureClass;
  label: string;
  hint: string;
  primaryAction: 'retry' | 'settings' | 'reload';
}

/**
 * 推理强度：用户唯一可见的推理控件，映射到模型原生参数（不决定工具轮次）。
 * AUTO 表示交给模型默认行为；其余三档只在模型原生支持时才允许选择。
 */
export type ReasoningEffort = 'AUTO' | 'LOW' | 'MEDIUM' | 'HIGH';

/**
 * 推理强度选项。文案只承诺「请求模型使用相应强度」，
 * 不承诺高档必然得到更好结果。
 */
export const REASONING_EFFORT_OPTIONS: { value: ReasoningEffort; label: string; hint: string }[] = [
  { value: 'AUTO', label: '自动', hint: '由模型自行决定推理深度' },
  { value: 'LOW', label: '低', hint: '请求模型使用较低推理强度，响应更快' },
  { value: 'MEDIUM', label: '中', hint: '请求模型使用中等推理强度' },
  { value: 'HIGH', label: '高', hint: '请求模型使用较高推理强度，复杂任务更稳但更慢' }
];

/** 工作权限：只读（不能改文件）/ 可写（可改文件）/ 可执行（可跑命令） */
export type PermissionLevel = 'MANUAL' | 'AUTO' | 'FULL' | 'READ_ONLY';

/** 发给后端的流式聊天请求体 */
export interface StreamPayload {
  prompt: string;
  sessionId: number | null;
  /** 当前项目：后端按项目隔离资料检索与会话 */
  projectId?: number | null;
  useRag: boolean;
  attachmentIds: number[];
  /** 对话模型：后端按白名单校验，非法值回落默认模型 */
  model?: string;
  /** 模型所属 provider：与 model 一起决定请求打到哪家服务 */
  provider?: string;
  reasoningEffort?: ReasoningEffort;
  permission?: PermissionLevel;
  /** 每次发送生成一次；网络重试必须复用，后端据此阻止重复执行 */
  clientRequestId?: string;
}
