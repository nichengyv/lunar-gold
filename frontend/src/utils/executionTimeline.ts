/**
 * 执行时间线的纯逻辑：把消息里的工具、子任务、验证与诊断按「计划步骤」分组。
 *
 * <p>UI 只负责渲染，分组、排序与文案都放在这里，便于单测覆盖。
 * 计划是快照而不是事件，作为分组骨架；没有计划或条目缺少 stepId 时归入「其他步骤」。
 */
import type { RunEventItem } from '../api/agent';
import type { ToolInvocation } from '../types/api';
import type {
  DiagnosticsInfo,
  PlanSnapshot,
  PlanStepStatus,
  SubtaskStatus,
  SubtaskUpdate,
  VerifyInfo
} from '../types/chat';

/** 一个过程条目：一次工具调用或一个子任务 */
export interface ExecutionItem {
  kind: 'tool' | 'subtask';
  key: string;
  at: number;
  stepId?: string;
  tool?: ToolInvocation;
  subtask?: SubtaskUpdate;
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
  | { kind: 'verify'; verify: VerifyInfo };

/** 组件与单测共同使用的最小输入，避免依赖完整的 UiMessage */
export interface ExecutionSource {
  thinking?: string;
  tools: ToolInvocation[];
  subtasks?: SubtaskUpdate[];
  plan?: PlanSnapshot | null;
  verify?: VerifyInfo;
  diagnostics?: DiagnosticsInfo;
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
  return groups;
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
  tail.sort((a, b) => a.at - b.at || a.order - b.order);
  return tail.map((entry) => entry.node);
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
    case 'TOOL_RESULT': {
      const notice = text(payload.sideEffectNotice);
      const suffix = notice ? ` · ${notice}` : '';
      return payload.success
        ? { seq: event.seq, label: '工具完成', text: `${text(payload.tool)}${suffix}` }
        : {
            seq: event.seq,
            label: '工具失败',
            text: `${text(payload.tool)}：${text(payload.error)}${suffix}`
          };
    }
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
  const counts = { read: 0, edit: 0, search: 0, find: 0, dir: 0, command: 0, web: 0, external: 0 };
  for (const tool of tools) {
    if (tool.status === 'error') continue;
    const name = tool.name;
    if (name === 'read_file') counts.read++;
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
    else if (name === 'list_dir') counts.dir++;
    else if (name === 'run_command') counts.command++;
    else if (name === 'web_search' || name === 'fetch_webpage') counts.web++;
    else if (name.startsWith('mcp_')) counts.external++;
  }
  const parts: string[] = [];
  if (counts.read) parts.push(`读取 ${counts.read} 个文件`);
  if (counts.edit) parts.push(`编辑 ${counts.edit} 个文件`);
  if (counts.search) parts.push(`搜索 ${counts.search} 次`);
  if (counts.find) parts.push(`查找文件 ${counts.find} 次`);
  if (counts.dir) parts.push(`查看 ${counts.dir} 次目录`);
  if (counts.command) parts.push(`执行 ${counts.command} 条命令`);
  if (counts.web) parts.push(`联网 ${counts.web} 次`);
  if (counts.external) parts.push(`调用 ${counts.external} 次外部工具`);
  return parts.length ? `已${parts.join('，')}` : '';
}
