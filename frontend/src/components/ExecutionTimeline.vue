<template>
  <div v-if="hasAnything" class="progress execution-timeline">
    <!-- 一行摘要：只保留状态与总耗时，细节全部在展开层 -->
    <button class="progress-toggle" :aria-expanded="open" @click="toggleOpen">
      <span v-if="isActive" class="steps-spinner"></span>
      <Icon v-else name="sparkles" :size="13" />
      <span class="progress-text" :title="summaryText">{{ summaryText }}</span>
      <span v-if="actionSummary" class="progress-actions" :title="actionSummary">{{ actionSummary }}</span>
      <span class="steps-chevron">{{ open ? '收起' : '查看执行过程' }}</span>
    </button>

    <div v-if="open" class="progress-body exec-body">
      <!-- 模型真实思考：运行中只露末尾，完成后默认折叠 -->
      <div v-if="msg.reasoning" class="exec-reasoning">
        <div class="exec-thought-head">
          <Icon name="sparkles" :size="12" />
          <span>思考过程</span>
          <button class="exec-link" @click="reasoningOpen = !reasoningOpen">
            {{ reasoningOpen ? '收起' : '展开全部' }}
          </button>
        </div>
        <div v-if="reasoningOpen" class="thinking-content progress-thinking exec-reasoning-text">
          {{ msg.reasoning }}
        </div>
        <div v-else-if="isActive" class="thinking-content progress-thinking is-live">
          {{ reasoningTail }}
        </div>
      </div>

      <!-- 准备阶段提示（截图转写、引用历史会话等），不是模型推理 -->
      <div v-if="thinkingParagraphs.length" class="exec-prep">
        <div v-for="(p, i) in thinkingParagraphs" :key="i" class="exec-prep-line">{{ p }}</div>
      </div>

      <div class="timeline">
        <!-- 计划是骨架：每一步一个分组，工具与子任务挂在对应步骤下 -->
        <div v-for="group in groups" :key="group.key" class="exec-group" :class="'is-' + (group.status ?? 'other')">
          <div v-if="group.title" class="exec-group-head">
            <span class="exec-plan-mark">
              <Icon v-if="group.status === 'completed'" name="check" :size="10" />
              <Icon v-else-if="group.status === 'aborted'" name="x" :size="10" />
              <span v-else-if="group.status === 'in_progress'" class="plan-dot"></span>
              <span v-else-if="group.status === 'pending'" class="plan-pending"></span>
              <Icon v-else name="chevron-right" :size="10" />
            </span>
            <span v-if="group.index" class="exec-group-step">第 {{ group.index }}/{{ group.total }} 步</span>
            <span class="exec-group-title" :title="group.title">{{ group.title }}</span>
            <span v-if="group.status" class="exec-group-status">{{ planStepStatusLabel(group.status) }}</span>
          </div>

          <div v-if="group.items.length" class="exec-group-items">
            <template v-for="item in group.items" :key="item.key">
              <!-- 工具：默认一行，点开看参数与结果；失败原因常驻 -->
              <div v-if="item.kind === 'tool' && item.tool" class="step-item">
                <button
                  class="step-row exec-row"
                  :aria-expanded="toolOpen[item.key] ? 'true' : 'false'"
                  @click="toggleTool(item.key)"
                >
                  <Icon :name="stepIcon(item.tool.name)" :size="14" class="step-icon" />
                  <span class="step-label" :title="stepLabel(item.tool)">{{ stepLabel(item.tool) }}</span>
                  <span v-if="item.tool.status !== 'success'" class="step-state" :class="item.tool.status">{{ stepState(item.tool) }}</span>
                  <Icon
                    v-if="hasToolDetail(item.tool)"
                    :name="toolOpen[item.key] ? 'chevron-down' : 'chevron-right'"
                    :size="12"
                  />
                </button>
                <div v-if="toolOpen[item.key] && hasToolDetail(item.tool)" class="step-detail">
                  <div v-if="stepParams(item.tool)" class="step-detail-row">
                    <span class="step-detail-label">参数</span>
                    <span class="step-detail-text">{{ stepParams(item.tool) }}</span>
                  </div>
                  <div v-if="stepOutput(item.tool)" class="step-detail-row">
                    <span class="step-detail-label">结果</span>
                    <span class="step-detail-text">{{ stepOutput(item.tool) }}</span>
                  </div>
                </div>
                <div v-if="item.tool.sideEffectNotice" class="step-side-effect">
                  <Icon name="alert" :size="12" />
                  <span>{{ item.tool.sideEffectNotice }}</span>
                </div>
                <div v-if="item.tool.status === 'error'" class="step-error">
                  {{ truncate(stepError(item.tool), 200) }}
                </div>
              </div>

              <!-- 子任务：父层一行状态，展开后在原地读 child Run 事件 -->
              <div
                v-else-if="item.kind === 'subtask' && item.subtask"
                class="exec-subtask"
                :class="subtaskTone(item.subtask.status)"
              >
                <button
                  class="exec-subtask-head"
                  :aria-expanded="panels[item.subtask.subtaskId]?.open ? 'true' : 'false'"
                  @click="toggleSubtask(item.subtask)"
                >
                  <span class="exec-subtask-mark">
                    <Icon v-if="item.subtask.status === 'SUCCEEDED'" name="check" :size="11" />
                    <Icon v-else-if="isSubtaskFailed(item.subtask.status)" name="x" :size="11" />
                    <span v-else class="plan-dot"></span>
                  </span>
                  <span v-if="item.subtask.role" class="subtask-role">{{ subtaskRoleLabel(item.subtask.role) }}</span>
                  <span class="exec-subtask-objective" :title="item.subtask.objective || item.subtask.subtaskId">
                    {{ item.subtask.objective || item.subtask.subtaskId }}
                  </span>
                  <span class="exec-subtask-meta">
                    {{ subtaskStatusLabel(item.subtask.status) }}<template v-if="subtaskCost(item.subtask)"> · {{ subtaskCost(item.subtask) }}</template>
                  </span>
                  <Icon
                    :name="panels[item.subtask.subtaskId]?.open ? 'chevron-down' : 'chevron-right'"
                    :size="12"
                  />
                </button>
                <div v-if="panels[item.subtask.subtaskId]?.open" class="subtask-events">
                  <div
                    v-if="panels[item.subtask.subtaskId]?.loading && !panels[item.subtask.subtaskId]?.events.length"
                    class="subtask-events-empty"
                  >正在读取子任务事件…</div>
                  <div v-else-if="panels[item.subtask.subtaskId]?.error" class="subtask-events-empty">
                    {{ panels[item.subtask.subtaskId]?.error }}
                  </div>
                  <div v-else-if="!panels[item.subtask.subtaskId]?.events.length" class="subtask-events-empty">
                    子任务还没有可展示的执行事件
                  </div>
                  <div
                    v-for="ev in panels[item.subtask.subtaskId]?.events"
                    :key="ev.seq"
                    class="subtask-event"
                  >
                    <span class="subtask-event-label">{{ ev.label }}</span>
                    <span class="subtask-event-text" :title="ev.text">{{ ev.text }}</span>
                  </div>
                </div>
              </div>
            </template>
          </div>
        </div>

        <!-- 诊断与验证作为过程收尾节点 -->
        <template v-for="node in tailNodes" :key="node.kind">
          <div
            v-if="node.kind === 'diagnostics'"
            class="exec-node"
            :class="diagnosticsTone(node.diagnostics)"
          >
            <Icon :name="node.diagnostics.available ? 'code' : 'alert'" :size="12" />
            <span>{{ diagnosticsSummary(node.diagnostics) }}</span>
            <span v-if="firstDiagnostic" class="exec-node-detail" :title="firstDiagnostic">{{ firstDiagnostic }}</span>
          </div>

          <template v-else>
            <div class="exec-node" :class="verifyTone(node.verify)">
              <Icon :name="node.verify.status === 'PASSED' ? 'check' : 'alert'" :size="12" />
              <span>{{ verifySummary(node.verify) }}</span>
              <span v-if="node.verify.message" class="exec-node-detail" :title="node.verify.message">
                {{ node.verify.message }}
              </span>
            </div>
            <div v-if="failedVerifyCommand?.outputTail" class="exec-node-output">
              {{ truncate(failedVerifyCommand.outputTail, 300) }}
            </div>
          </template>
        </template>
      </div>
    </div>
  </div>
</template>

<script setup lang="ts">
import { computed, onUnmounted, reactive, ref, watch } from 'vue';
import * as agentApi from '../api/agent';
import type { ToolInvocation, UiMessage } from '../types/api';
import type { DiagnosticsInfo, SubtaskStatus, SubtaskUpdate, VerifyInfo } from '../types/chat';
import {
  buildExecutionGroups,
  buildTailNodes,
  countCompileErrors,
  diagnosticsSummary,
  formatDuration,
  formatSubtaskDuration,
  isSubtaskActive,
  planStepStatusLabel,
  splitThoughtParagraphs,
  subtaskEventLine,
  subtaskRoleLabel,
  subtaskStatusLabel,
  subtaskTone,
  toolActionSummary,
  verifySummary
} from '../utils/executionTimeline';
import Icon from './Icon.vue';

const props = defineProps<{ msg: UiMessage }>();

const groups = computed(() => buildExecutionGroups(props.msg));
const tailNodes = computed(() => buildTailNodes(props.msg));
const thinkingParagraphs = computed(() => splitThoughtParagraphs(props.msg.thinking));
const hasAnything = computed(
  () =>
    groups.value.some((group) => group.items.length > 0 || !!group.title)
    || tailNodes.value.length > 0
    || !!props.msg.reasoning
    || thinkingParagraphs.value.length > 0
);

const runningTool = computed(() => props.msg.tools.find((t) => t.status === 'running'));
const activeSubtasks = computed(() =>
  (props.msg.subtasks ?? []).filter((s) => isSubtaskActive(s.status))
);
const isActive = computed(
  () => !!props.msg.streaming || !!runningTool.value || activeSubtasks.value.length > 0
);

// 运行中默认展开、完成后默认收起；用户手动点过之后不再被自动状态覆盖
const open = ref(isActive.value);
const userToggled = ref(false);
const reasoningOpen = ref(false);
watch(isActive, (active) => {
  if (!userToggled.value) open.value = active;
});
function toggleOpen() {
  userToggled.value = true;
  open.value = !open.value;
}

// 运行中每秒推进耗时；结束后停表，避免静止消息持续重渲染
const now = ref(Date.now());
let tickTimer: ReturnType<typeof setInterval> | undefined;
watch(
  isActive,
  (active) => {
    if (active && !tickTimer) {
      now.value = Date.now();
      tickTimer = setInterval(() => {
        now.value = Date.now();
      }, 1000);
    } else if (!active && tickTimer) {
      clearInterval(tickTimer);
      tickTimer = undefined;
    }
  },
  { immediate: true }
);
onUnmounted(() => {
  if (tickTimer) clearInterval(tickTimer);
});

const statusText = computed(() => {
  if (isActive.value) return '执行中';
  // 只分已完成 / 未完成：停止、失败、未验证与未完成都算未完成
  if (props.msg.stopped || props.msg.failed) return '未完成';
  if (props.msg.completion?.status === 'COMPLETED') return '已完成';
  if (props.msg.completion) return '未完成';
  return '已完成';
});

const durationText = computed(() => {
  if (isActive.value) {
    if (runningTool.value) return toolElapsed(runningTool.value);
    const active = activeSubtasks.value[0];
    return active ? formatSubtaskDuration(active, now.value) : '';
  }
  return formatDuration(props.msg.durationMs);
});

const summaryText = computed(() =>
  durationText.value ? `${statusText.value} · ${durationText.value}` : statusText.value
);

/** 文件/命令/联网操作的聚合摘要，不展开也能看到这一步做了什么 */
const actionSummary = computed(() => toolActionSummary(props.msg.tools));

/** 运行中只露推理末尾，避免外层摘要被长思考撑高 */
const reasoningTail = computed(() => {
  const text = props.msg.reasoning ?? '';
  return text.length > 400 ? `…${text.slice(-400)}` : text;
});

/** 工具行展开状态：按 item.key 记录，避免切会话后串台 */
const toolOpen = reactive<Record<string, boolean>>({});
function toggleTool(key: string) {
  toolOpen[key] = !toolOpen[key];
}
function hasToolDetail(tool: ToolInvocation): boolean {
  return !!(stepParams(tool) || stepOutput(tool));
}

const firstDiagnostic = computed(
  () => props.msg.diagnostics?.diagnostics?.find((d) => d.severity === 'ERROR')?.message || ''
);

const failedVerifyCommand = computed(() =>
  props.msg.verify?.commands?.find((c) => c.required && (c.timedOut || c.exitCode !== 0))
);

function diagnosticsTone(info: DiagnosticsInfo): string {
  if (!info.available) return 'is-muted';
  return countCompileErrors(info) ? 'is-error' : 'is-ok';
}

function verifyTone(info: VerifyInfo): string {
  if (info.status === 'PASSED') return 'is-ok';
  if (info.status === 'FAILED') return 'is-error';
  return 'is-muted';
}

function isSubtaskFailed(status?: SubtaskStatus): boolean {
  return status === 'FAILED' || status === 'CANCELLED' || status === 'SKIPPED';
}

// ——— 子任务二级明细：父事件只给游标，正文按 childRunId 增量拉 ———
interface SubtaskPanelState {
  open: boolean;
  loading: boolean;
  error: string;
  events: { seq: number; label: string; text: string }[];
  lastSeq: number;
}
const panels = reactive<Record<string, SubtaskPanelState>>({});

function toggleSubtask(task: SubtaskUpdate) {
  const panel = panels[task.subtaskId] ?? (panels[task.subtaskId] = {
    open: false,
    loading: false,
    error: '',
    events: [],
    lastSeq: 0
  });
  panel.open = !panel.open;
  if (panel.open) void loadSubtaskEvents(task.subtaskId);
}

async function loadSubtaskEvents(subtaskId: string) {
  const panel = panels[subtaskId];
  if (!panel || panel.loading) return;
  const task = props.msg.subtasks?.find((item) => item.subtaskId === subtaskId);
  if (!task?.childRunId) {
    panel.error = '子任务还没有分配运行实例';
    return;
  }
  panel.loading = true;
  panel.error = '';
  try {
    const result = await agentApi.getRunEvents(task.childRunId, panel.lastSeq || undefined);
    for (const event of result.events) {
      panel.lastSeq = Math.max(panel.lastSeq, event.seq);
      const line = subtaskEventLine(event);
      if (line) panel.events.push(line);
    }
  } catch {
    panel.error = '子任务事件读取失败';
  } finally {
    panel.loading = false;
    // 拉取期间又有新事件到达：补一次增量，避免面板停在倒数第二条
    const latest = props.msg.subtasks?.find((item) => item.subtaskId === subtaskId)?.eventSeq ?? 0;
    if (panel.open && latest > panel.lastSeq) void loadSubtaskEvents(subtaskId);
  }
}

// 已展开的面板随 child 事件游标增量刷新；父层不复制载荷
const subtaskSignature = computed(() =>
  (props.msg.subtasks ?? [])
    .map((task) => `${task.subtaskId}:${task.childRunId ?? 0}:${task.eventCount ?? 0}`)
    .join('|')
);
watch(subtaskSignature, () => {
  for (const task of props.msg.subtasks ?? []) {
    if (panels[task.subtaskId]?.open) void loadSubtaskEvents(task.subtaskId);
  }
});

// ——— 工具文案与明细；与旧执行摘要保持一致 ———
function truncate(s: string, n: number): string {
  return s.length <= n ? s : s.slice(0, n) + '…';
}

function toolElapsed(tool: ToolInvocation): string {
  if (tool.status === 'running') {
    return tool.startedAt ? formatDuration(now.value - tool.startedAt) : '';
  }
  return formatDuration(tool.costMs);
}

function stepIcon(name: string): string {
  const icons: Record<string, string> = {
    web_search: 'search',
    fetch_webpage: 'file-text',
    get_current_weather: 'cloud',
    get_current_time: 'clock',
    calculator: 'hash',
    list_dir: 'folder',
    read_file: 'book',
    write_file: 'save',
    edit_file: 'pencil',
    edit_files: 'pencil',
    delete_file: 'trash',
    search_files: 'search',
    run_command: 'terminal'
  };
  return icons[name] || 'search';
}

/** 把工具名 + 参数翻译成一句人话，例如「搜索网络「北京天气」」 */
function stepLabel(tool: ToolInvocation): string {
  let args: Record<string, unknown> = {};
  try {
    args = JSON.parse(tool.args) || {};
  } catch {
    /* 参数不是 JSON 时按空处理 */
  }
  const pick = (key: string) => (typeof args[key] === 'string' ? (args[key] as string) : '');
  const running = tool.status === 'running';
  const short = (s: string, n = 40) => (s.length > n ? s.slice(0, n) + '…' : s);

  // MCP 外部工具参数不固定，统一用中性文案，别把 mcp_xxx 工具名暴露给用户
  if (tool.name.startsWith('mcp_')) {
    return running ? '正在调用外部工具…' : '调用外部工具';
  }

  switch (tool.name) {
    case 'web_search': {
      const q = pick('query');
      return q ? `搜索网络 ${q}` : '搜索网络';
    }
    case 'fetch_webpage':
      return '打开网页查看内容';
    case 'get_current_weather': {
      const city = pick('city');
      return city ? `查询 ${city} 的天气` : '查询天气';
    }
    case 'get_current_time':
      return '查看当前时间';
    case 'calculator':
      return '进行计算';
    case 'list_dir': {
      const p = pick('path');
      return running ? '正在查看目录结构…' : p ? `查看目录 ${p}` : '查看目录结构';
    }
    case 'read_file': {
      const p = pick('path');
      return running ? `正在读取 ${p || '文件'}…` : p ? `读取 ${p}` : '读取文件';
    }
    case 'write_file': {
      const p = pick('path');
      return running ? `正在写入 ${p || '文件'}…` : p ? `写入 ${p}` : '写入文件';
    }
    case 'edit_file': {
      const p = pick('path');
      return running ? `正在修改 ${p || '文件'}…` : p ? `修改 ${p}` : '修改文件';
    }
    case 'edit_files': {
      const list = Array.isArray(args.edits) ? args.edits : [];
      const files = new Set(list
        .map((item) => (item && typeof item === 'object' ? (item as Record<string, unknown>).path : ''))
        .filter((p): p is string => typeof p === 'string' && p.length > 0));
      const n = files.size || list.length;
      if (running) return n ? `正在批量修改 ${n} 个文件…` : '正在批量修改文件…';
      return n ? `批量修改 ${n} 个文件` : '批量修改文件';
    }
    case 'search_files': {
      const q = pick('pattern');
      return running ? `正在搜索 ${q}…` : q ? `搜索代码 ${q}` : '搜索代码';
    }
    case 'find_files': {
      const q = pick('pattern');
      return running ? `正在查找文件 ${q}…` : q ? `查找文件 ${q}` : '查找文件';
    }
    case 'run_command': {
      const cmd = pick('command');
      const label = cmd ? short(cmd) : '终端命令';
      return running ? `正在运行 ${label}…` : `运行 ${label}`;
    }
    default:
      return '查找信息';
  }
}

function stepState(tool: ToolInvocation): string {
  if (tool.status === 'running') {
    const elapsed = toolElapsed(tool);
    return elapsed ? `进行中 · ${elapsed}` : '进行中';
  }
  return tool.status === 'success' ? '已完成' : '失败';
}

/** 参数摘要：按工具把关键字段翻成人话，未知结构退回压缩后的 JSON */
function stepParams(tool: ToolInvocation): string {
  let args: Record<string, unknown> = {};
  try {
    args = JSON.parse(tool.args) || {};
  } catch {
    return truncate(tool.args || '', 200);
  }
  const keys = Object.keys(args);
  if (!keys.length) return '';
  const parts: string[] = [];
  const add = (label: string, key: string, max = 120) => {
    const v = args[key];
    if (typeof v === 'string' && v.trim()) parts.push(`${label}：${truncate(v.trim(), max)}`);
    else if (typeof v === 'number') parts.push(`${label}：${v}`);
  };

  switch (tool.name) {
    case 'web_search':
      add('关键词', 'query');
      break;
    case 'fetch_webpage':
      add('网址', 'url');
      break;
    case 'get_current_weather':
      add('城市', 'city');
      break;
    case 'calculator':
      add('算式', 'expression');
      break;
    case 'list_dir':
      add('目录', 'path');
      break;
    case 'read_file':
      add('文件', 'path');
      break;
    case 'write_file':
      add('文件', 'path');
      if (typeof args.content === 'string') parts.push(`写入 ${args.content.length} 字`);
      break;
    case 'edit_file':
      add('文件', 'path');
      if (typeof args.oldText === 'string' && typeof args.newText === 'string') {
        parts.push(`替换 ${args.oldText.length} → ${args.newText.length} 字`);
      }
      break;
    case 'edit_files': {
      const list = Array.isArray(args.edits) ? args.edits : [];
      const paths = list
        .map((item) => (item && typeof item === 'object' && typeof (item as Record<string, unknown>).path === 'string'
          ? (item as Record<string, unknown>).path as string
          : ''))
        .filter(Boolean);
      if (paths.length) {
        const head = paths.slice(0, 3).join('、');
        parts.push(`文件 ${truncate(head, 80)}${paths.length > 3 ? ` 等 ${paths.length} 个` : ''}`);
      }
      break;
    }
    case 'search_files':
      add('搜索', 'pattern');
      add('范围', 'glob');
      break;
    case 'find_files':
      add('模式', 'pattern');
      add('范围', 'path');
      break;
    case 'run_command':
      add('命令', 'command', 200);
      add('目录', 'cwd');
      break;
  }
  if (parts.length) return parts.join(' · ');
  if (tool.name.startsWith('mcp_')) {
    add('路径', 'path');
    add('地址', 'uri');
    add('关键词', 'query');
    add('模式', 'pattern');
    if (parts.length) return parts.join(' · ');
  }
  return truncate(JSON.stringify(args).replace(/\s+/g, ' '), 200);
}

/** 结果摘要：成功时截取开头一段；失败原因已单独展示，这里不重复 */
function stepOutput(tool: ToolInvocation): string {
  if (tool.status === 'running' || tool.status === 'error') return '';
  const raw = (tool.result || '').replace(/\s+/g, ' ').trim();
  return raw ? truncate(raw, 300) : '';
}

/** 失败原因：优先 error，退回 result 的首行，保证永远有可读信息 */
function stepError(tool: ToolInvocation): string {
  const raw = tool.error || tool.result || '执行失败，没有返回原因';
  const firstLine = raw.split('\n').find((line) => line.trim()) || raw;
  return firstLine.trim();
}

function subtaskCost(task: SubtaskUpdate): string {
  return formatSubtaskDuration(task, now.value);
}
</script>

<style scoped>
.execution-timeline {
  margin-bottom: 10px;
}

.progress-toggle {
  flex-wrap: wrap;
  max-width: 100%;
}

.progress-text {
  min-width: 0;
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
}

/* 文件/命令操作的聚合摘要：和状态、耗时同一行，窄窗下可换行 */
.progress-actions {
  min-width: 0;
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
  color: var(--text-secondary);
  font-size: var(--fs-xs);
}

.progress-actions::before {
  content: '·';
  margin: 0 6px;
}

.exec-body {
  display: flex;
  flex-direction: column;
  gap: var(--density-gap);
}

/* 计划骨架：每一步一个分组，标题行与旧计划面板一致 */
.exec-group {
  display: flex;
  flex-direction: column;
  gap: 2px;
}

.exec-group-head {
  display: flex;
  align-items: center;
  gap: 6px;
  padding: 3px 4px;
  border-radius: 5px;
  color: var(--text);
  font-size: var(--fs-xs);
}

.exec-group.is-completed .exec-group-head {
  color: var(--text-secondary);
}

.exec-group.is-completed .exec-group-title {
  text-decoration: line-through;
}

.exec-group.is-aborted .exec-group-head {
  color: var(--text-tertiary);
}

.exec-group.is-aborted .exec-group-title {
  text-decoration: line-through;
}

.exec-group.is-in_progress .exec-group-head {
  background: var(--primary-light);
}

.exec-group-step {
  flex-shrink: 0;
  color: var(--text-tertiary);
  font-size: 11px;
  font-variant-numeric: tabular-nums;
}

.exec-group-title {
  min-width: 0;
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
}

.exec-group-status {
  margin-left: auto;
  flex-shrink: 0;
  color: var(--text-tertiary);
  font-size: 11px;
}

.exec-group.is-in_progress .exec-group-status {
  color: var(--primary);
}

.exec-group-items {
  margin: 2px 0 4px 8px;
  padding-left: 8px;
  border-left: 1px solid var(--border);
  display: flex;
  flex-direction: column;
  gap: var(--density-gap);
}

/* 工具行可点击展开参数与结果 */
.exec-row {
  width: 100%;
  padding: 0 4px;
  border: none;
  background: transparent;
  border-radius: 5px;
  font: inherit;
  color: inherit;
  text-align: left;
  cursor: pointer;
}

.exec-row:hover {
  background: var(--surface-hover);
}

.plan-dot {
  width: 6px;
  height: 6px;
  border-radius: 50%;
  background: var(--primary);
  animation: execPulse 1.2s ease-in-out infinite;
}

.plan-pending {
  width: 6px;
  height: 6px;
  border-radius: 50%;
  border: 1px solid var(--border);
}

.exec-plan-mark {
  flex-shrink: 0;
  width: 16px;
  height: 16px;
  display: inline-flex;
  align-items: center;
  justify-content: center;
  color: var(--text-secondary);
}

.exec-group.is-completed .exec-plan-mark {
  color: var(--success);
}

.exec-group.is-aborted .exec-plan-mark {
  color: var(--danger);
}

@keyframes execPulse {
  0%, 100% { opacity: 1; }
  50% { opacity: 0.35; }
}

/* 真实思考块 */
.exec-reasoning-text {
  white-space: pre-wrap;
  word-break: break-word;
  color: var(--text-secondary);
}

.exec-reasoning .is-live {
  max-height: 120px;
  overflow: hidden;
  white-space: pre-wrap;
  word-break: break-word;
  color: var(--text-tertiary);
}

.exec-thought-head {
  display: flex;
  align-items: center;
  gap: 6px;
  color: var(--text-secondary);
  font-size: var(--fs-xs);
}

.exec-link {
  padding: 0;
  border: none;
  background: transparent;
  color: var(--primary);
  font-size: 11px;
  cursor: pointer;
}

.exec-link:hover {
  text-decoration: underline;
}

/* 准备阶段提示 */
.exec-prep {
  display: flex;
  flex-direction: column;
  gap: 2px;
  color: var(--text-tertiary);
  font-size: 11px;
}

.exec-prep-line {
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
}

/* 子任务：一行状态 + 原地展开的 child 事件 */
.exec-subtask {
  border: 1px solid var(--border);
  border-radius: 8px;
  background: var(--surface-2);
  overflow: hidden;
}

.exec-subtask-head {
  display: flex;
  flex-wrap: wrap;
  align-items: center;
  gap: 7px;
  width: 100%;
  padding: 6px 8px;
  border: none;
  background: transparent;
  color: var(--text);
  font-size: var(--fs-xs);
  text-align: left;
  cursor: pointer;
}

.exec-subtask-head:hover {
  background: var(--surface-hover);
}

.exec-subtask-mark {
  flex-shrink: 0;
  width: 14px;
  display: inline-flex;
  align-items: center;
  justify-content: center;
  color: var(--text-secondary);
}

.exec-subtask.is-completed .exec-subtask-mark {
  color: var(--success);
}

.exec-subtask.is-failed .exec-subtask-mark {
  color: var(--danger);
}

.exec-subtask.is-waiting .exec-subtask-mark {
  color: var(--warning);
}

.exec-subtask.is-skipped {
  color: var(--text-tertiary);
}

.exec-subtask.is-skipped .exec-subtask-mark {
  color: var(--text-tertiary);
}

.subtask-role {
  flex-shrink: 0;
  padding: 0 5px;
  border-radius: 4px;
  background: var(--primary-light);
  color: var(--primary);
  font-size: 10px;
  line-height: 16px;
}

.exec-subtask-objective {
  flex: 1;
  min-width: 0;
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
}

.exec-subtask-meta {
  flex-shrink: 0;
  color: var(--text-secondary);
  font-size: 11px;
  font-variant-numeric: tabular-nums;
}

.subtask-events {
  margin: 0 8px 8px 24px;
  padding: 4px 8px;
  border-left: 1px solid var(--border);
  display: flex;
  flex-direction: column;
  gap: 2px;
}

.subtask-event {
  display: flex;
  gap: 6px;
  font-size: 11px;
  color: var(--text-secondary);
}

.subtask-event-label {
  flex-shrink: 0;
  color: var(--text-tertiary);
}

.subtask-event-text {
  min-width: 0;
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
}

.subtask-events-empty {
  font-size: 11px;
  color: var(--text-tertiary);
}

/* 诊断与验证 */
.exec-node {
  display: flex;
  align-items: center;
  gap: 6px;
  font-size: var(--fs-xs);
  color: var(--text-secondary);
}

.exec-node.is-ok {
  color: var(--success);
}

.exec-node.is-error {
  color: var(--danger);
}

.exec-node.is-muted {
  color: var(--text-tertiary);
}

.exec-node-detail {
  min-width: 0;
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
  opacity: 0.85;
}

.exec-node-output {
  margin-left: 18px;
  padding: 4px 8px;
  border-radius: 6px;
  background: var(--surface-2);
  color: var(--danger);
  font-size: 11px;
  line-height: 1.5;
  white-space: pre-wrap;
  word-break: break-word;
}

.step-side-effect {
  display: flex;
  align-items: flex-start;
  gap: 6px;
  margin: 2px 0 4px 28px;
  color: var(--warning);
  font-size: 11px;
  line-height: 1.5;
}

.step-side-effect svg {
  flex-shrink: 0;
  margin-top: 2px;
}

/* G6-04：窄窗优先保证文件路径可读——单个 21px 级的裁切会让路径尾巴消失 */
@media (max-width: 420px) {
  .exec-subtask-objective {
    flex-basis: 100%;
    display: -webkit-box;
    overflow: hidden;
    white-space: normal;
    word-break: break-all;
    -webkit-line-clamp: 2;
    -webkit-box-orient: vertical;
  }

  .exec-subtask-meta {
    margin-left: auto;
  }

  .step-label {
    min-width: 0;
    white-space: normal;
    word-break: break-all;
  }

  .step-detail-text {
    white-space: normal;
    word-break: break-all;
  }
}
</style>
