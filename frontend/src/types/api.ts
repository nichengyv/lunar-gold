import type { ApprovalDecisionSource, ApprovalRequest, CompletionInfo, DiagnosticsInfo, PlanSnapshot, SubtaskUpdate, VerifyInfo } from './chat';

/** 待审批项：SSE 事件 + 归属会话，用于切会话时不串卡片；resolved 存在表示已被处理（用户/超时/停止） */
export interface PendingApproval extends ApprovalRequest {
  sessionId: number | null;
  /** 已被处理：APPROVE = 用户批准，REJECT = 用户拒绝 / 超时 / 停止生成。undefined = 还在等决策 */
  resolved?: 'APPROVE' | 'REJECT';
  /** P5-10-2：决策来源，SSE 事件到达后以服务端为准 */
  resolvedSource?: ApprovalDecisionSource;
  /** P5-10-2：批量允许时的批次 id */
  batchId?: string;
}

/** 后端统一响应信封 */
export interface ApiResponse<T = unknown> {
  code: number;
  message: string;
  data: T;
}

/** 部署模式：与后端 DeploymentMode 一致 */
export type DeploymentMode = 'CLOUD' | 'DESKTOP';

/** 能力声明：与后端 Capability 一致，前端只按能力渲染，不判断模式 */
export type Capability =
  | 'CHAT'
  | 'LOCAL_WORKSPACE'
  | 'COMMAND_EXEC'
  | 'GIT'
  | 'MCP_READ'
  | 'MCP_WRITE'
  | 'LSP'
  | 'APPROVAL'
  | 'DOWNLOAD';

/** GET /api/meta 的公开契约（裸对象，不套 ApiResponse 信封） */
export interface MetaInfo {
  mode: DeploymentMode;
  version: string;
  authMode: 'MULTI_USER' | 'LOCAL_SINGLE_USER';
  capabilities: Capability[];
  download: {
    enabled: boolean;
    latestVersion: string | null;
  };
}

export interface SessionInfo {
  id: number;
  title?: string;
  projectId?: number;
  updateTime?: string;
  /** 会话已存的运行参数：模型 / provider / 推理强度 / 工作权限 */
  model?: string;
  provider?: string;
  reasoningEffort?: string;
  permission?: string;
  /** P5-12-2：该会话最近一轮的状态（RUNNING / WAITING_APPROVAL / SUCCEEDED / FAILED / CANCELLED），无记录时为空 */
  lastRunState?: string;
}

/** 项目（工作区）：资料与对话的归属容器 */
export interface ProjectInfo {
  id: number;
  name: string;
  description?: string;
  defaultFlag?: boolean;
  instruction?: string;
  workspacePath?: string;
  /** 项目默认工作权限：READ_ONLY / WRITE / EXECUTE，缺省表示未设置 */
  defaultPermission?: string;
  createTime?: string;
}

/** 工作区文件节点 */
export interface FileNode {
  name: string;
  isDirectory: boolean;
  size: number;
  modifiedTime: number;
  relativePath: string;
}

/** B6b：工作区只读 Git 摘要（标题栏分支微标） */
export interface WorkspaceGitSummary {
  isGitRepo: boolean;
  branch: string | null;
  dirtyCount: number;
}

/** 助手消息的执行轨迹（后端 trace JSON 解析后的结构） */
export interface MessageTrace {
  thinking?: string;
  /** 模型真实推理内容（reasoning_content），与合成思考提示分开存 */
  reasoning?: string;
  tools?: ToolInvocation[];
  sources?: { id: number; name: string; score: number; content?: string; chunkId?: number; chunkIndex?: number }[];
  changes?: FileChange[];
  /** 本轮 Agent 提交的任务计划快照（切回会话时还原计划面板） */
  plan?: PlanSnapshot;
  /** 第六十八批 A3：本轮执行 id，用于按轮次撤回文件改动 */
  turnId?: string;
  /** 本轮从开始到完成回答的耗时（毫秒），用于「已完成，用时…」 */
  durationMs?: number;
  /** 本轮 token 用量；与 usage 事件同形，刷新后仍能还原 */
  usage?: { promptTokens: number; completionTokens: number; totalTokens: number; cacheReadTokens?: number };
  /** 本轮任务的验证与完成状态 */
  completion?: CompletionInfo;
  /** P5-05：最近一批变更文件诊断，用于展示编译检查结果 */
  diagnostics?: DiagnosticsInfo;
  /** P5-06：最近一次项目验证结果 */
  verify?: VerifyInfo;
  /** SA-02：本轮子任务状态快照（按 subtaskId 去重），用于完成后回看时间线 */
  subtasks?: SubtaskUpdate[];
  /** A2-P2：本轮上下文压缩事件（顺序保留），运行详情与历史回看共用 */
  compactions?: ContextCompactionInfo[];
}

/** A2-P2：一次上下文压缩的可见记录（tokens 为本地估算口径） */
export interface ContextCompactionInfo {
  /** 本轮累计压缩次数（含本次） */
  count: number;
  beforeTokens: number;
  afterTokens: number;
  /** 实际生效的压缩层级，如 L1、L0+L2+L3 */
  levels?: string;
  /** provider 报上下文超长后触发的强制压缩 */
  forced?: boolean;
  /** 累计压缩达到阈值时的拆分建议（本轮只出现一次） */
  hint?: boolean;
  hintMessage?: string;
}

/** 会话历史消息（后端返回） */
export interface HistoryMessage {
  /** 后端 chat_message.id，用于搜索后定位到具体消息 */
  id?: number;
  role: 'USER' | 'ASSISTANT';
  content: string;
  /** 助手消息的执行轨迹 JSON 字符串；普通消息为空 */
  trace?: string;
  createTime?: string;
}

/** 消息全文搜索命中（同一会话只返回最新一条命中消息） */
export interface MessageSearchHit {
  messageId: number;
  sessionId: number;
  projectId: number;
  sessionTitle?: string;
  role?: string;
  snippet: string;
  createTime?: string;
}

export interface KeyInfo {
  id: number;
  provider: string;
  alias?: string;
  /** 自定义 OpenAI 兼容 base-url；为空表示使用内置厂商地址 */
  baseUrl?: string;
  /** 用户手填的自定义模型 ID（逗号拼接）；缺省/null 表示未配置 */
  customModels?: string | null;
  createTime?: string;
}

export interface UserInfo {
  id?: number;
  username?: string;
  email?: string;
}

/** 工具调用展示状态 */
export interface ToolInvocation {
  name: string;
  args: string;
  status: 'running' | 'success' | 'error';
  result?: string;
  error?: string;
  costMs?: number;
  /** 命令等工具产生的外部副作用撤回边界 */
  sideEffectNotice?: string;
  /** P5-09：前端记录的开始时间，仅用于运行中实时展示已耗时 */
  startedAt?: number;
  /** 关联的计划步骤 id；没有计划或旧后端时缺省 */
  stepId?: string;
}

/** 一次生成中工作区文件的变更（后端 file_change 事件） */
export interface FileChange {
  /** 相对工作区根目录的路径 */
  path: string;
  /** create 新建 / modify 修改 / delete 删除 / command 由终端命令产生 */
  action: 'create' | 'modify' | 'delete' | 'command';
  /** 产生变更的工具：write_file / edit_file / run_command */
  source: string;
  additions: number;
  deletions: number;
  /** 逐行 diff 文本（"+ " / "- " / "@@" 前缀），无 diff 时为空串 */
  diff: string;
}

/** 文件变更审查流实体（来自后端 PendingFileChange JPA） */
export interface PendingFileChange {
  id: number;
  projectId: number;
  sessionId?: number | null;
  /** 第六十八批 A3：所属轮次 id */
  turnId?: string | null;
  userId: number;
  filePath: string;
  action: string; // create / modify / delete
  source: string;
  oldContent: string | null;
  newContent: string;
  diffText: string | null;
  additions: number;
  deletions: number;
  status: 'PENDING' | 'REVERTED' | 'ACCEPTED';
  createTime: string;
  /** 非空表示不支持撤回（如单文件超过 256MB 熔断） */
  revertUnsupportedReason?: string | null;
}

/** P5-14：任务级 ChangeSet 状态 */
export type ChangeSetStatus =
  | 'EMPTY'
  | 'RUNNING'
  | 'WAITING_APPROVAL'
  | 'STOPPED'
  | 'FAILED'
  | 'INCOMPLETE'
  | 'UNVERIFIED'
  | 'VERIFIED'
  | 'ACCEPTED'
  | 'COMPLETED';

export interface ChangeSetCommand {
  name?: string | null;
  command?: string | null;
  exitCode?: number | null;
  timedOut?: boolean | null;
  required?: boolean | null;
  outputTail?: string | null;
}

export interface ChangeSetVerification {
  status: string;
  label: string;
  message?: string | null;
  runId?: number | null;
  turnId?: string | null;
  failureFingerprint?: string | null;
  commands: ChangeSetCommand[];
}

export interface ChangeSetApprovalItem {
  approvalId: string;
  tool?: string | null;
  decision?: string | null;
  runId?: number | null;
  turnId?: string | null;
}

export interface ChangeSetApprovalSummary {
  requested: number;
  resolved: number;
  items: ChangeSetApprovalItem[];
}

export interface ChangeSetCompletion {
  status?: string | null;
  reason?: string | null;
  message?: string | null;
  filesChanged?: boolean | null;
}

export interface ChangeSetDiagnostics {
  provider?: string | null;
  available?: boolean | null;
  analyzedFiles?: number | null;
  totalCount?: number | null;
  turnId?: string | null;
  diagnostics: Array<Record<string, unknown>>;
}

export interface ChangeSetRun {
  runId: number;
  turnId?: string | null;
  state: string;
  prompt?: string | null;
  createTime?: string | null;
  endTime?: string | null;
  completion?: ChangeSetCompletion | null;
  verification: ChangeSetVerification;
  diagnostics?: ChangeSetDiagnostics | null;
  approvals: ChangeSetApprovalItem[];
  files: number;
  additions: number;
  deletions: number;
}

export interface ChangeSetChange {
  id: number;
  runId?: number | null;
  turnId?: string | null;
  filePath: string;
  action: string;
  source: string;
  additions?: number | null;
  deletions?: number | null;
  diffText?: string | null;
  status: 'PENDING' | 'REVERTED' | 'ACCEPTED';
  createTime?: string | null;
  /** 非空表示不支持撤回（如单文件超过 256MB 熔断），UI 需提示并禁用撤回 */
  revertUnsupportedReason?: string | null;
}

export interface ChangeSetTotals {
  files: number;
  additions: number;
  deletions: number;
  pending: number;
  accepted: number;
  reverted: number;
}

export interface ChangeSetView {
  sessionId: number;
  projectId?: number | null;
  runFilter?: number | null;
  status: ChangeSetStatus;
  statusLabel: string;
  accepted: boolean;
  verification: ChangeSetVerification;
  approvals: ChangeSetApprovalSummary;
  totals: ChangeSetTotals;
  runs: ChangeSetRun[];
  changes: ChangeSetChange[];
  continuePrompt: string;
}

export interface ChangeSetConflict {
  id: number;
  filePath?: string | null;
  reason: string;
}

export interface RevertResult {
  ok: boolean;
  count: number;
  failed: number;
  skippedAccepted: number;
  conflicts: ChangeSetConflict[];
}

/** 聊天界面消息（前端 UI 模型）；hint 为附件提示条 */
export interface UiMessage {
  id: number;
  /** 后端消息 id（仅历史消息有，搜索定位用） */
  sourceId?: number;
  role: 'user' | 'assistant' | 'hint';
  content: string;
  thinking?: string;
  /** 模型真实推理内容；展开思考链后才展示 */
  reasoning?: string;
  tools: ToolInvocation[];
  attachmentCount?: number;
  streaming?: boolean;
  failed?: boolean;
  /** 失败原因（网络中断 / 后端报错），与已生成内容分开存，避免半截答案被覆盖 */
  errorText?: string;
  /** 用户主动停止生成（保留已生成内容，不算失败） */
  stopped?: boolean;
  /** 本次回答参考了哪些资料 */
  sources?: { id: number; name: string; score: number; content?: string; chunkId?: number; chunkIndex?: number }[];
  /** 本次回答改动了哪些工作区文件 */
  changes?: FileChange[];
  /** 本轮 Agent 提交的任务计划（实时更新；为空表示没有计划） */
  plan?: PlanSnapshot;
  /** 第六十八批 A3：本轮执行 id，用于「撤回本轮」 */
  turnId?: string;
  /** 本轮耗时（毫秒）：生成中用开始时间计时，完成后固定，历史消息从 trace 还原 */
  durationMs?: number;
  /** 本轮 token 用量（来自 usage 事件；历史消息从 trace 回填） */
  usage?: {
    promptTokens: number;
    completionTokens: number;
    totalTokens: number;
    cacheReadTokens?: number;
    /** 最近一次单次 LLM 请求的输入 token；仅此值可用来计算上下文水位 */
    lastPromptTokens?: number;
  };
  /** 本轮任务的验证与完成状态 */
  completion?: CompletionInfo;
  /** P5-05：最近一批变更文件诊断 */
  diagnostics?: DiagnosticsInfo;
  /** P5-06：最近一次项目验证结果 */
  verify?: VerifyInfo;
  /** R7c：本轮串行子智能体的最新状态（按 subtaskId 去重） */
  subtasks?: SubtaskUpdate[];
  /** A2-P2：本轮上下文压缩事件（顺序保留），时间线收尾展示 */
  compactions?: ContextCompactionInfo[];
  /** R7b：进程重启中断后保留的断点 Run，可在气泡上点「继续执行」 */
  resumableRunId?: number;
}

/**
 * 第五十四批：会话追踪面板的聚合统计类型。
 * 后端从 ChatMessage.trace 按需 parse + 聚合，不新建表。
 */
export interface SessionStats {
  overview: {
    totalRounds: number;
    totalToolCalls: number;
    toolSuccessRate: number;
    uniqueTools: number;
    uniqueFilesChanged: number;
    totalDurationMs: number;
    reasoningPolicy: string;
    /** 本轮请求的推理强度：AUTO / LOW / MEDIUM / HIGH */
    reasoningEffort?: string;
    /** 实际发给供应商的原生参数名；自动档或模型不支持时为空（确实没发参数） */
    reasoningWireParameter?: string | null;
    /** 实际发送的参数值；未发参数时为空 */
    reasoningWireValue?: string | null;
    permission: string;
    startedAt: string | null;
    lastActiveAt: string | null;
  };
  /** 第五十六批：耗时口径拆分（后端有 segments 的新会话才有） */
  timeBreakdown?: {
    setupMs: number;
    toolsMs: number;
    answerMs: number;
    roundsWithSegments: number;
  };
  tools: {
    name: string;
    source: 'builtin' | 'mcp';
    calls: number;
    success: number;
    failure: number;
    successRate: number;
    avgCostMs: number;
    p95CostMs: number;
    maxCostMs: number;
  }[];
  files: {
    path: string;
    action: string;
    source: string;
    additions: number;
    deletions: number;
  }[];
  timeline: {
    offsetMs: number;
    name: string;
    source: 'builtin' | 'mcp';
    status: string;
    costMs: number;
    argsSummary: string;
    /** P5-12-3：该次调用改动的文件与增删行数（仅文件类工具有值） */
    path?: string | null;
    additions?: number | null;
    deletions?: number | null;
  }[];
  /** P4-07：会话 token 用量，来自后端 agent_run 汇总；无运行时为空 */
  usage?: {
    promptTokens: number;
    completionTokens: number;
    totalTokens: number;
    /** A1-09：缓存命中的输入 token；provider 不返回时为 0 */
    cacheReadTokens?: number;
  };
}

/** P5-11-2：当前用户的 Agent 体验审计聚合；null 表示没有样本。 */
export interface AgentExperienceMetrics {
  generatedAt: string;
  windowRuns: number;
  firstToken: {
    p95Ms: number | null;
    sampleCount: number;
  };
  tool: {
    failureRate: number | null;
    totalCount: number;
    failedCount: number;
    scope: string;
  };
  approval: {
    averageWaitMs: number | null;
    sampleCount: number;
    byEntry: AgentApprovalEntryMetrics[];
  };
  tokens: {
    averageTotalTokens: number | null;
    totalTokens: number;
    sampleCount: number;
  };
}

/** P6-05b：审批指标按入口拆分；entry 为 WEB / CLIENT / AUTO / UNKNOWN。 */
export interface AgentApprovalEntryMetrics {
  entry: string;
  clientId: string | null;
  totalCount: number;
  approvedCount: number;
  rejectedCount: number;
  approvalRate: number | null;
  averageDecisionMs: number | null;
}
