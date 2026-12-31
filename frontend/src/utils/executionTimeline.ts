/**
 * 执行时间线的纯逻辑：把消息里的工具、子任务、验证与诊断按「计划步骤」分组。
 *
 * <p>UI 只负责渲染，分组、排序与文案都放在这里，便于单测覆盖。
 * 计划是快照而不是事件，作为分组骨架；没有计划或条目缺少 stepId 时归入「其他步骤」。
 */
import type { RunEventItem } from '../api/agent';
import type { ContextCompactionInfo, PendingApproval, ToolInvocation } from '../types/api';
import type {
  DiagnosticsInfo,
  PlanSnapshot,
  PlanStepStatus,
  SubtaskStatus,
  SubtaskUpdate,
  VerifyInfo
} from '../types/chat';

/** 一个过程条目：一次工具调用、一个子任务，或一组同类工具调用（如并行读取的多个文件） */
export interface ExecutionItem {
  kind: 'tool' | 'subtask' | 'tool-group';
  key: string;
  at: number;
  stepId?: string;
  tool?: ToolInvocation;
  subtask?: SubtaskUpdate;
  /** tool-group 时承载被合并的工具调用（目前只用于 read_file 并行读取） */
  tools?: ToolInvocation[];
}

/** 计划步骤分组：计划中的一步（没有计划时是一个无标题的兜底组） */
export interface ExecutionGroup {
  key: string;
  stepId?: string;
  /** 计划中的位置（从 1 开始）；兜底组没有 */
  index?: number;
  total?: number;
  title: string;
  status?: PlanStepStatus;
  items: ExecutionItem[];
}

/** 尾部节点：诊断与验证；失败输出在 UI 里默认展开 */
export type ExecutionTailNode =
  | { kind: 'diagnostics'; diagnostics: DiagnosticsInfo }
  | { kind: 'verify'; verify: VerifyInfo }
  | { kind: 'compaction'; compaction: ContextCompactionInfo }
  | { kind: 'compaction-group'; compactions: ContextCompactionInfo[] };

/** 组件与单测共同使用的最小输入，避免依赖完整的 UiMessage */
export interface ExecutionSource {
  thinking?: string;
  tools: ToolInvocation[];
  subtasks?: SubtaskUpdate[];
  plan?: PlanSnapshot | null;
  verify?: VerifyInfo;
  diagnostics?: DiagnosticsInfo;
  compactions?: ContextCompactionInfo[];
}

/** 思考链按空行切段；没有空行时整体算一段，避免把流式半句拆碎 */
export function splitThoughtParagraphs(text?: string): string[] {
  if (!text) return [];
  return text
    .split(/\n\s*\n/)
    .map((p) => p.trim())
    .filter(Boolean);
}

/**
 * 合成工具：计划与子任务已有独立展示，成功时不再占一行，避免重复；
 * 失败时保留，因为错误必须让用户看到。
 */
const SYNTHETIC_TOOLS = new Set(['update_plan', 'delegate_subtasks']);

function itemOfTool(tool: ToolInvocation, index: number): ExecutionItem {
  return { kind: 'tool', key: `tool-${index}`, at: tool.startedAt ?? 0, stepId: tool.stepId, tool };
}

function itemOfSubtask(task: SubtaskUpdate, index: number): ExecutionItem {
  return {
    kind: 'subtask',
    key: `subtask-${task.subtaskId || index}`,
    at: task.startedAt ?? 0,
    stepId: task.stepId,
    subtask: task
  };
}

/**
 * 按计划骨架分组：
 * 1. 计划里的每一步都保留一个分组（步骤顺序即展示顺序）；
 * 2. 工具与子任务按开始时间排序后挂到 stepId 对应的分组；
 * 3. 没有计划、或条目缺少 stepId 时归入末尾的「其他步骤」。
 */
export function buildExecutionGroups(source: ExecutionSource): ExecutionGroup[] {
  const steps = source.plan?.steps ?? [];
  const groups: ExecutionGroup[] = steps.map((step, i) => ({
    key: `step-${step.id ?? i}`,
    stepId: step.id,
    index: i + 1,
    total: steps.length,
    title: step.title,
    status: step.status,
    items: []
  }));
  const groupByStepId = new Map<string, ExecutionGroup>();
  steps.forEach((step, i) => {
    if (step.id) groupByStepId.set(step.id, groups[i]);
  });
  const other: ExecutionGroup = { key: 'other', title: steps.length ? '其他步骤' : '', items: [] };

  const timed: { at: number; order: number; item: ExecutionItem }[] = [];
  source.tools.forEach((tool, i) => {
    if (SYNTHETIC_TOOLS.has(tool.name) && tool.status !== 'error') return;
    timed.push({ at: tool.startedAt ?? 0, order: i, item: itemOfTool(tool, i) });
  });
  (source.subtasks ?? []).forEach((task, i) => {
    // 同一时间戳时工具优先，保持「先做工具、再看到子任务」的直觉
    timed.push({ at: task.startedAt ?? 0, order: 1000 + i, item: itemOfSubtask(task, i) });
  });
  timed.sort((a, b) => a.at - b.at || a.order - b.order);

  for (const entry of timed) {
    const group = (entry.item.stepId && groupByStepId.get(entry.item.stepId)) || other;
    group.items.push(entry.item);
  }
  if (other.items.length) groups.push(other);

  // 同组内的同类工具（read_file / search_files）合并，避免思考链被逐个调用撑爆。
  // 注意：必须在 other 加入 groups 之后再遍历，否则无计划场景不会合并。
  for (const group of groups) {
    group.items = mergeConsecutiveSimilarTools(group.items);
  }
  return groups;
}

/**
 * 把同组内的同类工具调用合并成一个 tool-group（不限连续）。
 * 目前支持 read_file（已读取 N 个文件）和 search_files（搜索 N 次）。
 * 合并后的 tool-group 放在该类工具首次出现的位置，其他工具保持原顺序。
 * 失败的调用不参与合并，单独保留以便展示错误。
 */
const GROUPABLE_TOOLS = new Set([
  'read_file', 'search_files', 'find_files', 'find_references', 'run_command'
]);

function mergeConsecutiveSimilarTools(items: ExecutionItem[]): ExecutionItem[] {
  const toolsByName = new Map<string, ToolInvocation[]>();
  const firstIndexByName = new Map<string, number>();
  const isGroupable = (item: ExecutionItem): item is ExecutionItem & { tool: ToolInvocation } =>
    item.kind === 'tool'
    && !!item.tool
    && GROUPABLE_TOOLS.has(item.tool.name)
    && item.tool.status !== 'error';

  items.forEach((item, index) => {
    if (!isGroupable(item)) return;
    const name = item.tool.name;
    if (!firstIndexByName.has(name)) firstIndexByName.set(name, index);
    if (!toolsByName.has(name)) toolsByName.set(name, []);
    toolsByName.get(name)!.push(item.tool);
  });

  const result: ExecutionItem[] = [];
  const emitted = new Set<string>();
  items.forEach((item, index) => {
    if (!isGroupable(item)) {
      result.push(item);
      return;
    }
    const name = item.tool.name;
    if (emitted.has(name) || firstIndexByName.get(name) !== index) return;
    emitted.add(name);
    const tools = toolsByName.get(name)!;
    const first = tools[0];
    // 即使只有一次调用也收成可展开的分组：读取 1 个文件 / 执行 1 条命令也应当可点开看详情与原因
    result.push({
      kind: 'tool-group',
      key: `tool-group-${first.name}-${first.startedAt ?? 0}-${result.length}`,
      at: first.startedAt ?? 0,
      stepId: first.stepId,
      tools
    });
  });
  return result;
}

/** 诊断与验证追加在过程末尾；没有内容的诊断不占位 */
export function buildTailNodes(source: ExecutionSource): ExecutionTailNode[] {
  const tail: { at: number; order: number; node: ExecutionTailNode }[] = [];
  if (source.diagnostics && diagnosticsSummary(source.diagnostics)) {
    tail.push({
      at: source.diagnostics.at ?? Number.MAX_SAFE_INTEGER,
      order: 0,
      node: { kind: 'diagnostics', diagnostics: source.diagnostics }
    });
  }
  if (source.verify) {
    tail.push({
      at: source.verify.at ?? Number.MAX_SAFE_INTEGER,
      order: 1,
      node: { kind: 'verify', verify: source.verify }
    });
  }
  // 压缩事件合并为一组：多次压缩只占一行，展开看每次明细
  const compactions = source.compactions ?? [];
  if (compactions.length === 1) {
    tail.push({
      at: Number.MAX_SAFE_INTEGER,
      order: 2,
      node: { kind: 'compaction', compaction: compactions[0] }
    });
  } else if (compactions.length > 1) {
    tail.push({
      at: Number.MAX_SAFE_INTEGER,
      order: 2,
      node: { kind: 'compaction-group', compactions }
    });
  }
  tail.sort((a, b) => a.at - b.at || a.order - b.order);
  return tail.map((entry) => entry.node);
}

/** A2-P2：压缩节点的一行文案，如「上下文压缩第 2 次：186k → 72k tokens」 */
export function compactionSummary(compaction: ContextCompactionInfo): string {
  const format = (n: number) => (n >= 1000 ? `${Math.round(n / 1000)}k` : String(n));
  let text = `上下文压缩第 ${compaction.count} 次：${format(compaction.beforeTokens)} → ${format(compaction.afterTokens)} tokens`;
  if (compaction.forced) text += '（超限后强制压缩）';
  return text;
}

/** 压缩分组收起时的文案：「上下文压缩 N 次」 */
export function compactionGroupSummary(compactions: ContextCompactionInfo[]): string {
  if (!compactions.length) return '';
  const n = compactions.length;
  const last = compactions[compactions.length - 1];
  const format = (num: number) => (num >= 1000 ? `${Math.round(num / 1000)}k` : String(num));
  return `上下文压缩 ${n} 次（最近：${format(last.beforeTokens)} → ${format(last.afterTokens)} tokens）`;
}

/** 编译错误数；诊断不可用或没有错误时返回 0 */
export function countCompileErrors(info?: DiagnosticsInfo): number {
  if (!info?.available) return 0;
  return info.diagnostics?.filter((d) => d.severity === 'ERROR').length ?? 0;
}

/** 毫秒转「n秒 / m分n秒」；硬计时按秒取整，不足 1 秒按 1 秒展示 */
export function formatDuration(ms?: number): string {
  if (!ms || ms < 0) return '';
  const total = Math.max(1, Math.round(ms / 1000));
  if (total < 60) return `${total}秒`;
  const minutes = Math.floor(total / 60);
  const seconds = total % 60;
  return seconds ? `${minutes}分${seconds}秒` : `${minutes}分`;
}

/** 子任务是否仍在进行（含等待审批 / 等待回答） */
export function isSubtaskActive(status?: SubtaskStatus): boolean {
  return (
    status === 'RUNNING'
    || status === 'RETRYING'
    || status === 'WAITING_APPROVAL'
    || status === 'WAITING_USER_INPUT'
  );
}

/** 子任务耗时：结束后用 finishedAt，进行中用 now 每秒推进 */
export function formatSubtaskDuration(task: SubtaskUpdate, now: number): string {
  if (!task.startedAt) return '';
  const end = task.finishedAt || (isSubtaskActive(task.status) ? now : 0);
  if (!end || end < task.startedAt) return '';
  const seconds = Math.max(0, Math.round((end - task.startedAt) / 1000));
  return seconds < 60 ? `${seconds}s` : `${Math.floor(seconds / 60)}m${seconds % 60}s`;
}

export const SUBTASK_STATUS_LABELS: Record<string, string> = {
  RUNNING: '执行中',
  RETRYING: '重试中',
  SUCCEEDED: '已通过',
  FAILED: '未通过',
  CANCELLED: '已取消',
  SKIPPED: '已跳过',
  WAITING_APPROVAL: '待审批',
  WAITING_USER_INPUT: '待回答'
};

export const SUBTASK_ROLE_LABELS: Record<string, string> = {
  Explore: '探查',
  Implement: '实现',
  Review: '审查'
};

export const PLAN_STEP_STATUS_LABELS: Record<string, string> = {
  pending: '待开始',
  in_progress: '进行中',
  completed: '已完成',
  aborted: '已中止'
};

export function subtaskStatusLabel(status?: SubtaskStatus): string {
  return SUBTASK_STATUS_LABELS[status ?? 'RUNNING'] ?? String(status ?? '');
}

export function subtaskRoleLabel(role?: string): string {
  if (!role) return '';
  return SUBTASK_ROLE_LABELS[role] ?? role;
}

export function planStepStatusLabel(status?: PlanStepStatus): string {
  return status ? PLAN_STEP_STATUS_LABELS[status] ?? status : '';
}

/** 子任务节点的色调，交给 CSS 决定颜色 */
export function subtaskTone(status?: SubtaskStatus): string {
  switch (status) {
    case 'SUCCEEDED': return 'is-completed';
    case 'FAILED': return 'is-failed';
    case 'CANCELLED':
    case 'SKIPPED': return 'is-skipped';
    case 'WAITING_APPROVAL':
    case 'WAITING_USER_INPUT': return 'is-waiting';
    default: return 'is-running';
  }
}

const VERIFY_STATUS_LABELS: Record<string, string> = {
  PASSED: '验证通过',
  FAILED: '验证失败',
  NOT_CONFIGURED: '未配置验证',
  UNAVAILABLE: '验证不可用'
};

export function verifySummary(info?: VerifyInfo): string {
  if (!info) return '';
  return VERIFY_STATUS_LABELS[info.status] ?? info.message ?? info.status;
}

export function diagnosticsSummary(info?: DiagnosticsInfo): string {
  if (!info) return '';
  if (!info.available) return '诊断不可用';
  const errors = countCompileErrors(info);
  if (errors > 0) return `${errors} 个编译错误`;
  return info.analyzedFiles > 0 ? '编译检查通过' : '';
}

/** 子任务内部的 child Run 事件 → 一行可读文案；正文与思考分片不进时间线 */
export function subtaskEventLine(event: RunEventItem): { seq: number; label: string; text: string } | null {
  let payload: Record<string, unknown>;
  try {
    payload = event.payload ? (JSON.parse(event.payload) as Record<string, unknown>) : {};
  } catch {
    return null;
  }
  const text = (value: unknown) => String(value ?? '');
  switch (event.type) {
    case 'TOOL_CALL':
      return { seq: event.seq, label: '工具调用', text: text(payload.tool) };
    case 'TOOL_RESULT':
      // 命令不可撤回的长提示不在每条工具结果/子事件里重复展示
      return payload.success
        ? { seq: event.seq, label: '工具完成', text: text(payload.tool) }
        : {
            seq: event.seq,
            label: '工具失败',
            text: `${text(payload.tool)}：${text(payload.error)}`
          };
    case 'PLAN_UPDATED': {
      const steps = Array.isArray(payload.steps) ? payload.steps.length : 0;
      return { seq: event.seq, label: '计划更新', text: `${steps} 步` };
    }
    case 'VERIFY':
      return {
        seq: event.seq,
        label: '验证',
        text: VERIFY_STATUS_LABELS[text(payload.status)] ?? text(payload.status)
      };
    case 'DIAGNOSTICS':
      return { seq: event.seq, label: '诊断', text: `${Number(payload.totalCount ?? 0)} 项` };
    default:
      return null;
  }
}

/**
 * 把工具调用聚合成一句可读摘要，例如「已读取 5 个文件，搜索 2 次，执行 2 条命令」。
 * 只统计文件、命令与联网类操作；失败调用不计入，避免把失败说成已完成。
 */
export function toolActionSummary(tools: ToolInvocation[] | undefined): string {
  if (!tools?.length) return '';
  const counts = { read: 0, edit: 0, search: 0, find: 0, refs: 0, map: 0, dir: 0, command: 0, web: 0, external: 0 };
  const readPaths = new Set<string>();
  let readCalls = 0;
  for (const tool of tools) {
    if (tool.status === 'error') continue;
    const name = tool.name;
    if (name === 'read_file') {
      readCalls++;
      const path = readFilePath(tool);
      if (path) readPaths.add(path);
    }
    else if (name === 'write_file' || name === 'edit_file' || name === 'delete_file') counts.edit++;
    else if (name === 'edit_files') {
      // 按涉及的文件数计入（同一文件多条编辑只算一个），避免一次调用只算成「1 个文件」
      try {
        const parsed = JSON.parse(tool.args || '{}');
        const paths = Array.isArray(parsed.edits)
          ? parsed.edits
            .map((edit: Record<string, unknown>) => edit?.path)
            .filter((p: unknown): p is string => typeof p === 'string' && p.length > 0)
          : [];
        counts.edit += paths.length ? new Set(paths).size : 1;
      } catch {
        counts.edit += 1;
      }
    }
    else if (name === 'search_files') counts.search++;
    else if (name === 'find_files') counts.find++;
    else if (name === 'find_references') counts.refs++;
    else if (name === 'repo_map') counts.map++;
    else if (name === 'list_dir') counts.dir++;
    else if (name === 'run_command') counts.command++;
    else if (name === 'web_search' || name === 'fetch_webpage') counts.web++;
    else if (name.startsWith('mcp_')) counts.external++;
  }
  if (readCalls) counts.read = readPaths.size || readCalls;
  const parts: string[] = [];
  if (counts.read) parts.push(`读取 ${counts.read} 个文件`);
  if (counts.edit) parts.push(`编辑 ${counts.edit} 个文件`);
  if (counts.search) parts.push(`搜索代码 ${counts.search} 次`);
  if (counts.find) parts.push(`按文件名查找 ${counts.find} 次`);
  if (counts.refs) parts.push(`查找引用 ${counts.refs} 次`);
  if (counts.map) parts.push(`查看结构 ${counts.map} 次`);
  if (counts.dir) parts.push(`查看 ${counts.dir} 次目录`);
  if (counts.command) parts.push(`执行 ${counts.command} 条命令`);
  if (counts.web) parts.push(`联网 ${counts.web} 次`);
  if (counts.external) parts.push(`调用 ${counts.external} 次外部工具`);
  return parts.length ? `已${parts.join('，')}` : '';
}

/** 解析工具调用参数；参数不是 JSON 时返回空对象 */
export function parseToolArgs(tool: ToolInvocation): Record<string, unknown> {
  try {
    const args = JSON.parse(tool.args || '{}');
    return args && typeof args === 'object' ? args as Record<string, unknown> : {};
  } catch {
    return {};
  }
}

function pickArg(args: Record<string, unknown>, key: string): string {
  const value = args[key];
  return typeof value === 'string' ? value.trim() : '';
}

/** 从 read_file 工具调用的参数里提取文件路径；解析失败返回空串。 */
function readFilePath(tool: ToolInvocation): string {
  return pickArg(parseToolArgs(tool), 'path');
}

/** 从 search_files 工具调用的参数里提取搜索模式；解析失败返回空串。 */
function searchPattern(tool: ToolInvocation): string {
  const args = parseToolArgs(tool);
  const pattern = pickArg(args, 'pattern');
  const glob = pickArg(args, 'glob');
  return glob ? `${pattern}  [glob: ${glob}]` : pattern;
}

/** tool-group 内的工具类型（read_file / search_files / find_files / find_references / run_command） */
export function toolGroupType(item: ExecutionItem): string {
  if (item.kind !== 'tool-group' || !item.tools?.length) return '';
  return item.tools[0].name;
}

/** read_file 调用的行范围文案，如「第 215-299 行」「前 20 行」「全文」 */
export function readRangeLabel(tool: ToolInvocation): string {
  const args = parseToolArgs(tool);
  const offset = Number(args.offset);
  const limit = Number(args.limit);
  const hasOffset = Number.isFinite(offset) && offset > 0;
  const hasLimit = Number.isFinite(limit) && limit > 0;
  if (hasOffset && hasLimit) return `第 ${offset}-${offset + limit - 1} 行`;
  if (hasOffset) return `从第 ${offset} 行起`;
  if (hasLimit) return `前 ${limit} 行`;
  return '全文';
}

/**
 * 命令为什么执行：优先模型在参数里写的 reason，其次计划步骤标题，
 * 最后按常见命令形态给出可读说明，保证每条命令都有解释。
 */
export function commandPurpose(tool: ToolInvocation, plan?: PlanSnapshot | null): string {
  const args = parseToolArgs(tool);
  const explicit = pickArg(args, 'reason') || pickArg(args, 'purpose') || pickArg(args, 'description');
  if (explicit) return explicit;
  if (tool.stepId) {
    const step = plan?.steps?.find((item) => item.id === tool.stepId);
    if (step?.title) return `为完成步骤「${step.title}」`;
  }
  const cmd = pickArg(args, 'command');
  if (!cmd) return '执行终端命令以推进当前任务';
  if (/(mvn|gradlew?|npm|pnpm|yarn)\b.*\b(test|verify)\b|\bpytest\b|\bvitest\b|\bjest\b/i.test(cmd)) {
    return '运行测试验证改动';
  }
  if (/\b(mvn|gradlew?|npm|pnpm|yarn)\b.*\b(compile|package|build|install)\b|\btsc\b/i.test(cmd)) {
    return '编译/构建项目';
  }
  if (/\bgit\b\s+(status|diff|log|show|branch)\b/i.test(cmd)) return '查看仓库状态与改动';
  if (/\b(node|python3?|java|mvn|go|rustc)\b\s+(-v|--version|-version)\b/i.test(cmd)) return '确认运行环境/工具链版本';
  if (/\b(python3?|node)\b\s+(-c|-e)\b/i.test(cmd)) return '运行内联脚本检查或处理内容';
  if (/\b(npm|pnpm|yarn|pip3?)\b\s+(install|add|ci)\b/i.test(cmd)) return '安装项目依赖';
  if (/\b(spring-boot:run|dev|serve|start)\b/i.test(cmd)) return '启动本地服务进行验证';
  if (/\b(dir|ls|tree|find|grep|rg|findstr|cat|type|head|tail|sed|awk)\b/i.test(cmd)) {
    return '查看文件或目录内容';
  }
  return '执行终端命令以推进当前任务';
}

/**
 * 思考链第一区域的「简要思考和决策独白」：
 * 优先使用模型真实思考（reasoning）；模型不返回思考时，基于计划与工具轨迹合成一段可读总结。
 */
export interface ThoughtSource extends ExecutionSource {
  reasoning?: string;
  streaming?: boolean;
}

export function buildThoughtMonologue(source: ThoughtSource): string {
  const reasoning = (source.reasoning ?? '').trim();
  if (reasoning) return reasoning;
  const parts: string[] = [];
  const prep = (source.thinking ?? '').trim();
  if (prep) parts.push(prep);
  const steps = source.plan?.steps ?? [];
  if (steps.length) {
    parts.push(`执行计划：${steps.map((step, index) => `${index + 1}. ${step.title}`).join('；')}。`);
  }
  const summary = toolActionSummary(source.tools);
  if (source.streaming) {
    parts.push(summary ? `本轮${summary}，正在继续分析下一步。` : '正在分析任务并决定下一步…');
  } else if (summary) {
    parts.push(`本轮${summary}，最后给出回答。`);
  } else {
    parts.push('本轮直接给出了回答，没有调用工具。');
  }
  return parts.join('\n');
}

/**
 * tool-group 的展示文案：
 * - 运行中只显示当前正在查询的那一个文件/模式/命令，不把全部内容列出；
 * - 结束后给出聚合计数：读取文件数按去重后的路径统计，搜索/查找/命令各自独立成组。
 */
export function toolGroupLabel(item: ExecutionItem, interrupted = false): string {
  if (item.kind !== 'tool-group' || !item.tools?.length) return '';
  const type = toolGroupType(item);
  const running = interrupted ? undefined : runningToolOf(item);
  if (running) {
    const args = parseToolArgs(running);
    if (type === 'search_files') {
      const pattern = searchPattern(running);
      return pattern ? `正在搜索 ${pattern}…` : '正在搜索代码…';
    }
    if (type === 'find_files') {
      const pattern = pickArg(args, 'pattern');
      return pattern ? `正在查找文件 ${pattern}…` : '正在查找文件…';
    }
    if (type === 'find_references') {
      const symbol = pickArg(args, 'symbol');
      return symbol ? `正在查找引用 ${symbol}…` : '正在查找引用…';
    }
    if (type === 'run_command') {
      const cmd = pickArg(args, 'command');
      const short = cmd.length > 40 ? cmd.slice(0, 40) + '…' : cmd;
      return short ? `正在执行 ${short}…` : '正在执行命令…';
    }
    const path = readFilePath(running);
    return path ? `正在读取 ${path}…` : '正在读取文件…';
  }
  const n = item.tools.length;
  if (type === 'search_files') return `搜索代码 ${n} 次`;
  if (type === 'find_files') return `按文件名查找 ${n} 次`;
  if (type === 'find_references') return `查找引用 ${n} 次`;
  if (type === 'run_command') return `执行 ${n} 条命令`;
  const paths = new Set(item.tools.map(readFilePath).filter(Boolean));
  const unique = paths.size || n;
  return n > unique ? `已读取 ${unique} 个文件（${n} 次）` : `已读取 ${unique} 个文件`;
}

/** 组内当前正在运行的调用；并行多个时取最近开始的那个，只展示「当前正在查询哪个文件」 */
function runningToolOf(item: ExecutionItem): ToolInvocation | undefined {
  const running = (item.tools ?? []).filter((t) => t.status === 'running');
  if (!running.length) return undefined;
  return running.reduce((latest, t) => ((t.startedAt ?? 0) >= (latest.startedAt ?? 0) ? t : latest));
}

/** 正在执行的工具 → 一句当前动作提示（放在三点动画后，避免看起来像卡死） */
function runningToolAction(tool: ToolInvocation): string {
  let args: Record<string, unknown> = {};
  try {
    args = JSON.parse(tool.args || '{}') || {};
  } catch {
    /* 参数不是 JSON 时按空处理 */
  }
  const pick = (key: string) => (typeof args[key] === 'string' ? (args[key] as string).trim() : '');
  const clip = (s: string, n = 60) => (s.length > n ? s.slice(0, n) + '…' : s);
  if (tool.name.startsWith('mcp_')) return '正在调用外部工具…';
  switch (tool.name) {
    case 'read_file': {
      const path = pick('path');
      return path ? `正在读取 ${clip(path)}…` : '正在读取文件…';
    }
    case 'search_files': {
      const pattern = pick('pattern');
      return pattern ? `正在搜索 ${clip(pattern)}…` : '正在搜索代码…';
    }
    case 'find_files': {
      const pattern = pick('pattern');
      return pattern ? `正在查找文件 ${clip(pattern)}…` : '正在查找文件…';
    }
    case 'find_references': {
      const symbol = pick('symbol');
      return symbol ? `正在查找引用 ${clip(symbol)}…` : '正在查找引用…';
    }
    case 'list_dir':
      return '正在查看目录结构…';
    case 'write_file': {
      const path = pick('path');
      return path ? `正在写入 ${clip(path)}…` : '正在写入文件…';
    }
    case 'edit_file': {
      const path = pick('path');
      return path ? `正在编辑 ${clip(path)}…` : '正在编辑文件…';
    }
    case 'edit_files':
      return '正在编辑文件…';
    case 'delete_file':
      return '正在删除文件…';
    case 'run_command':
      return '正在执行命令…';
    case 'repo_map':
      return '正在查看项目结构…';
    case 'web_search': {
      const query = pick('query');
      return query ? `正在搜索网络 ${clip(query)}…` : '正在联网搜索…';
    }
    case 'fetch_webpage':
      return '正在读取网页…';
    default:
      return '正在执行操作…';
  }
}

/** 待审批请求 → 等待确认文案 */
function pendingApprovalAction(approval: PendingApproval): string {
  const kind = approval.preview?.kind;
  if (kind === 'command' || approval.risk === 'EXECUTE') return '等待你确认命令…';
  if (kind === 'delete' || approval.risk === 'DESTRUCTIVE') return '等待你确认删除…';
  if (kind === 'write' || kind === 'edit') return '等待你确认文件改动…';
  return '等待你确认操作…';
}

/** 动作提示的输入（组件与单测共用最小字段，避免依赖完整 UiMessage） */
export interface CurrentActionSource {
  streaming?: boolean;
  content?: string;
  tools: ToolInvocation[];
  subtasks?: SubtaskUpdate[];
}

/**
 * 当前正在进行什么：运行中在三点动画后常驻显示，避免用户误以为智能体卡死。
 *
 * <p>优先级：等待审批（必须最先判断，因为此时工具已创建为 running 但尚未执行）
 * → 当前运行中的工具 → 活跃子任务 → 生成回答/分析结果。非运行且无待审批时返回空串。
 */
export function currentActionText(
  source: CurrentActionSource,
  pendingApprovals: PendingApproval[] = []
): string {
  const waiting = pendingApprovals.find((approval) => !approval.resolved);
  if (waiting) return pendingApprovalAction(waiting);
  if (!source.streaming) return '';
  const running = source.tools
    .filter((t) => t.status === 'running')
    .reduce<ToolInvocation | undefined>(
      (latest, t) => ((t.startedAt ?? 0) >= (latest?.startedAt ?? 0) ? t : latest),
      undefined
    );
  if (running) return runningToolAction(running);
  const activeSubtask = (source.subtasks ?? []).find((s) => isSubtaskActive(s.status));
  if (activeSubtask) return '正在执行子任务…';
  return source.content ? '正在生成回答…' : '正在分析结果…';
}

/** tool-group 的运行状态：只要有一个还在跑就是进行中，全部成功才算成功 */
export function toolGroupStatus(item: ExecutionItem): 'running' | 'success' | 'error' {
  if (item.kind !== 'tool-group' || !item.tools?.length) return 'success';
  if (item.tools.some((t) => t.status === 'running')) return 'running';
  if (item.tools.some((t) => t.status === 'error')) return 'error';
  return 'success';
}

/** Run 失败/停止/终态收尾：残留 running 工具统一标记为 error（已中断），避免时间线一直转圈 */
export function settleRunningTools(tools: ToolInvocation[] | undefined): void {
  for (const tool of tools ?? []) {
    if (tool.status === 'running') {
      tool.status = 'error';
      if (!tool.error) tool.error = '已中断';
    }
  }
}
