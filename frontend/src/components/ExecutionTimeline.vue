<template>
  <div v-if="hasAnything" class="progress execution-timeline">
    <!-- 一行摘要：只保留状态与总耗时，细节全部在展开层 -->
    <button class="progress-toggle" :aria-expanded="open" @click="toggleOpen">
      <span v-if="isActive" class="steps-spinner"></span>
      <Icon v-else name="sparkles" :size="13" />
      <span class="progress-text" :title="summaryText">{{ summaryText }}</span>
      <span v-if="actionSummary" class="progress-actions" :title="actionSummary">{{ actionSummary }}</span>
      <span class="steps-chevron">{{ open ? '收起' : '查看思考链' }}</span>
    </button>

    <div v-if="open" class="progress-body exec-body">
      <!-- 区域一：简要思考与决策独白；模型返回真实思考时优先展示，否则按执行轨迹合成 -->
      <div class="exec-thought">
        <div class="exec-thought-head">
          <Icon name="sparkles" :size="12" />
          <span>思考过程</span>
          <span v-if="!hasModelReasoning" class="exec-thought-hint">基于执行轨迹的简要总结</span>
        </div>
        <!-- 准备阶段提示（截图转写、引用历史会话等），不是模型推理 -->
        <div v-if="thinkingParagraphs.length" class="exec-prep">
          <div v-for="(p, i) in thinkingParagraphs" :key="i" class="exec-prep-line">{{ p }}</div>
        </div>
        <div
          class="thinking-content progress-thinking exec-reasoning-text exec-monologue"
          :class="{ 'is-live': isActive && hasModelReasoning }"
        >{{ thoughtMonologue }}</div>
      </div>

      <!-- 区域二入口：无边框按钮，点击后才展示工作过程 -->
      <button
        class="work-details-toggle"
        :aria-expanded="workOpen ? 'true' : 'false'"
        @click="toggleWork"
      >
        <span>工作详情</span>
        <Icon :name="workOpen ? 'chevron-down' : 'chevron-right'" :size="12" />
      </button>

      <div v-if="workOpen" class="timeline work-details">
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
                  :class="'is-' + displayStatus(item.tool)"
                  :aria-expanded="toolOpen[item.key] ? 'true' : 'false'"
                  @click="toggleTool(item.key)"
                >
                  <Icon :name="stepIcon(item.tool.name)" :size="14" class="step-icon" />
                  <span class="step-label" :title="stepLabel(item.tool)">{{ stepLabel(item.tool) }}</span>
                  <span v-if="displayStatus(item.tool) !== 'success'" class="step-state" :class="displayStatus(item.tool)">{{ stepState(item.tool) }}</span>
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
                <div v-if="item.tool.status === 'error'" class="step-error">
                  {{ truncate(stepError(item.tool), 200) }}
                </div>
              </div>

              <!-- 工具分组：读取/搜索/查找/命令各一组，整组可展开查看详情；命令额外展示执行原因 -->
              <div
                v-else-if="item.kind === 'tool-group' && item.tools?.length"
                class="step-item tool-group"
              >
                <button
                  class="step-row exec-row tool-group-row"
                  :class="'is-' + displayGroupStatus(item)"
                  :aria-expanded="toolOpen[item.key] ? 'true' : 'false'"
                  @click="toggleTool(item.key)"
                >
                  <Icon :name="toolGroupIcon(item)" :size="14" class="step-icon" />
                  <span class="step-label" :title="toolGroupLabel(item, interrupted)">{{ toolGroupLabel(item, interrupted) }}</span>
                  <span v-if="displayGroupStatus(item) !== 'success'" class="step-state" :class="displayGroupStatus(item)">
                    {{ groupStatusText(item) }}
                  </span>
                  <Icon :name="toolOpen[item.key] ? 'chevron-down' : 'chevron-right'" :size="12" />
                </button>
                <div v-if="toolOpen[item.key]" class="step-detail tool-group-detail">
                  <div v-for="(t, idx) in item.tools" :key="idx" class="tool-group-call">
                    <button
                      class="tool-group-item"
                      :class="'is-' + displayStatus(t)"
                      :aria-expanded="toolOpen[groupItemKey(item.key, idx)] ? 'true' : 'false'"
                      @click="toggleTool(groupItemKey(item.key, idx))"
                    >
                      <span class="tool-group-item-main" :title="groupItemPrimary(t)">{{ groupItemPrimary(t) }}</span>
                      <span v-if="groupItemMeta(t)" class="tool-group-item-meta">{{ groupItemMeta(t) }}</span>
                      <span v-if="displayStatus(t) !== 'success'" class="step-state" :class="displayStatus(t)">{{ stepState(t) }}</span>
                      <Icon
                        v-if="hasToolDetail(t)"
                        :name="toolOpen[groupItemKey(item.key, idx)] ? 'chevron-down' : 'chevron-right'"
                        :size="11"
                      />
                    </button>
                    <div v-if="t.name === 'run_command'" class="tool-group-purpose">
                      <span class="tool-group-purpose-label">为什么执行</span>
                      <span class="tool-group-purpose-text">{{ commandPurpose(t, msg.plan) }}</span>
                    </div>
                    <div
                      v-if="toolOpen[groupItemKey(item.key, idx)] && hasToolDetail(t)"
                      class="step-detail is-nested"
                    >
                      <div v-if="stepParams(t)" class="step-detail-row">
                        <span class="step-detail-label">参数</span>
                        <span class="step-detail-text">{{ stepParams(t) }}</span>
                      </div>
                      <div v-if="stepOutput(t)" class="step-detail-row">
                        <span class="step-detail-label">结果</span>
                        <span class="step-detail-text">{{ stepOutput(t) }}</span>
                      </div>
                    </div>
                    <div v-if="t.status === 'error'" class="step-error">
                      {{ truncate(stepError(t), 200) }}
                    </div>
                  </div>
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

          <template v-else-if="node.kind === 'verify'">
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

          <!-- A2-P2：上下文压缩水位与次数；拆分建议常驻高亮 -->
          <div
            v-else-if="node.kind === 'compaction'"
            class="exec-node is-compaction"
            :class="{ 'is-compaction-hint': node.compaction.hint }"
          >
            <Icon name="sparkles" :size="12" />
            <span :title="compactionSummary(node.compaction)">{{ compactionSummary(node.compaction) }}</span>
            <span
              v-if="node.compaction.hintMessage"
              class="exec-node-detail"
              :title="node.compaction.hintMessage"
            >{{ node.compaction.hintMessage }}</span>
          </div>

          <!-- 多次压缩合并为一行，展开看每次明细 -->
          <div
            v-else-if="node.kind === 'compaction-group'"
            class="exec-node is-compaction"
          >
            <button class="exec-node-toggle" @click="toggleTail('compaction-group')">
              <Icon name="sparkles" :size="12" />
              <span>{{ compactionGroupSummary(node.compactions) }}</span>
              <Icon :name="tailOpen['compaction-group'] ? 'chevron-down' : 'chevron-right'" :size="11" />
            </button>
            <div v-if="tailOpen['compaction-group']" class="compaction-detail-list">
              <div
                v-for="(c, i) in node.compactions"
                :key="i"
                class="compaction-detail-item"
                :class="{ 'is-compaction-hint': c.hint }"
              >
                <span :title="compactionSummary(c)">{{ compactionSummary(c) }}</span>
                <span v-if="c.hintMessage" class="exec-node-detail" :title="c.hintMessage">{{ c.hintMessage }}</span>
              </div>
            </div>
          </div>
        </template>
      </div>
    </div>
  </div>
</template>

<script setup lang="ts">
import { computed, reactive, ref, watch } from 'vue';
import * as agentApi from '../api/agent';
import type { ToolInvocation, UiMessage } from '../types/api';
import type { DiagnosticsInfo, SubtaskStatus, SubtaskUpdate, VerifyInfo } from '../types/chat';
import type { ExecutionItem } from '../utils/executionTimeline';
import {
  buildExecutionGroups,
  buildTailNodes,
  buildThoughtMonologue,
  commandPurpose,
  compactionGroupSummary,
  compactionSummary,
  countCompileErrors,
  diagnosticsSummary,
  formatDuration,
  formatSubtaskDuration,
  isSubtaskActive,
  parseToolArgs,
  planStepStatusLabel,
  readRangeLabel,
  splitThoughtParagraphs,
  subtaskEventLine,
  subtaskRoleLabel,
  subtaskStatusLabel,
  subtaskTone,
  toolActionSummary,
  toolGroupLabel,
  toolGroupStatus,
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

const interrupted = computed(() => !!props.msg.failed || !!props.msg.stopped);
const runningTool = computed(() => props.msg.tools.find((t) => t.status === 'running'));
const activeSubtasks = computed(() =>
  (props.msg.subtasks ?? []).filter((s) => isSubtaskActive(s.status))
);
// 已失败/已停止的消息绝不能显示「执行中」或转圈，否则残留 running 工具会让时间线假死
const isActive = computed(
  () => !interrupted.value
    && (!!props.msg.streaming || !!runningTool.value || activeSubtasks.value.length > 0)
);

function displayStatus(tool: ToolInvocation): ToolInvocation['status'] {
  return interrupted.value && tool.status === 'running' ? 'error' : tool.status;
}

function displayGroupStatus(item: ExecutionItem): 'running' | 'success' | 'error' {
  const status = toolGroupStatus(item);
  return interrupted.value && status === 'running' ? 'error' : status;
}

function groupStatusText(item: ExecutionItem): string {
  if (displayGroupStatus(item) === 'running') return '进行中';
  if (interrupted.value && toolGroupStatus(item) === 'running') return '已中断';
  return '部分失败';
}

// 运行中默认展开、完成后默认收起；用户手动点过之后不再被自动状态覆盖
const open = ref(isActive.value);
const userToggled = ref(false);
// 工作详情：运行中默认展开便于看进度，完成后折叠，需点「工作详情」按钮再展开
const workOpen = ref(isActive.value);
const userToggledWork = ref(false);
watch(isActive, (active) => {
  if (!userToggled.value) open.value = active;
  if (!userToggledWork.value) workOpen.value = active;
});
function toggleOpen() {
  userToggled.value = true;
  open.value = !open.value;
}
function toggleWork() {
  userToggledWork.value = true;
  workOpen.value = !workOpen.value;
}

// 运行中的实时计时统一放在聊天区三点打字动画后；时间线只在结束后展示总耗时;

const statusText = computed(() => {
  if (isActive.value) return '执行中';
  // 只分已完成 / 未完成：停止、失败、未验证与未完成都算未完成
  if (props.msg.stopped || props.msg.failed) return '未完成';
  if (props.msg.completion?.status === 'COMPLETED') return '已完成';
  if (props.msg.completion) return '未完成';
  return '已完成';
});

// 结束后固定展示本轮总耗时；运行中不显示实时时间（实时计时在三点打字动画后）
const durationText = computed(() => (
  isActive.value ? '' : formatDuration(props.msg.durationMs)
));

const summaryText = computed(() =>
  durationText.value ? `${statusText.value} · ${durationText.value}` : statusText.value
);

/** 文件/命令/联网操作的聚合摘要，不展开也能看到这一步做了什么 */
const actionSummary = computed(() => toolActionSummary(props.msg.tools));

const hasModelReasoning = computed(() => !!props.msg.reasoning?.trim());

/** 运行中只露推理末尾，避免外层摘要被长思考撑高 */
const reasoningTail = computed(() => {
  const text = props.msg.reasoning ?? '';
  return text.length > 400 ? `…${text.slice(-400)}` : text;
});

/** 区域一内容：模型真实思考优先（运行中只露末尾），没有则按计划与工具轨迹合成简要总结 */
const thoughtMonologue = computed(() => {
  if (isActive.value && hasModelReasoning.value) return reasoningTail.value;
  return buildThoughtMonologue({
    reasoning: props.msg.reasoning,
    thinking: props.msg.thinking,
    streaming: isActive.value,
    tools: props.msg.tools ?? [],
    subtasks: props.msg.subtasks,
    plan: props.msg.plan
  });
});

/** 工具行展开状态：按 item.key 记录，避免切会话后串台 */
const toolOpen = reactive<Record<string, boolean>>({});
function toggleTool(key: string) {
  toolOpen[key] = !toolOpen[key];
}

/** 尾部节点展开状态（目前用于压缩分组） */
const tailOpen = reactive<Record<string, boolean>>({});
function toggleTail(key: string) {
  tailOpen[key] = !tailOpen[key];
}

function hasToolDetail(tool: ToolInvocation): boolean {
  return !!(stepParams(tool) || stepOutput(tool));
}

function groupItemKey(groupKey: string, index: number): string {
  return `${groupKey}-item-${index}`;
}

function toolGroupIcon(item: { tools?: ToolInvocation[] }): string {
  const type = item.tools?.[0]?.name ?? '';
  if (type === 'run_command') return 'terminal';
  if (type === 'read_file') return 'book';
  return 'search';
}

function groupItemPrimary(tool: ToolInvocation): string {
  const args = parseToolArgs(tool);
  const pick = (key: string) => (typeof args[key] === 'string' ? (args[key] as string).trim() : '');
  const short = (s: string, n = 80) => (s.length > n ? s.slice(0, n) + '…' : s);
  switch (tool.name) {
    case 'read_file':
      return pick('path') || '读取文件内容';
    case 'search_files': {
      const pattern = pick('pattern');
      const glob = pick('glob');
      if (!pattern) return '搜索文件内容';
      return glob ? `搜索 ${pattern}（${glob}）` : `搜索 ${pattern}`;
    }
    case 'find_files':
      return pick('pattern') ? `查找文件名 ${pick('pattern')}` : '按文件名查找';
    case 'find_references':
      return pick('symbol') ? `查找引用 ${pick('symbol')}` : '查找符号引用';
    case 'run_command':
      return short(pick('command') ? `$ ${pick('command')}` : '终端命令');
    default:
      return stepLabel(tool);
  }
}

function groupItemMeta(tool: ToolInvocation): string {
  const args = parseToolArgs(tool);
  const pick = (key: string) => (typeof args[key] === 'string' ? (args[key] as string).trim() : '');
  if (tool.name === 'read_file') return readRangeLabel(tool);
  if (tool.name === 'find_files' || tool.name === 'find_references') return pick('path');
  if (tool.name === 'search_files') return pick('glob');
  if (tool.name === 'run_command') return pick('cwd');
  return '';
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
  const running = tool.status === 'running' && !interrupted.value;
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
    case 'find_references': {
      const s = pick('symbol');
      return running ? `正在查找引用 ${s}…` : s ? `查找引用 ${s}` : '查找引用';
    }
    case 'repo_map': {
      const p = pick('path');
      return running ? `正在查看结构 ${p || '项目'}…` : p ? `查看结构 ${p}` : '查看项目结构';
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
  if (tool.status === 'running') return interrupted.value ? '已中断' : '进行中';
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
    case 'find_references':
      add('符号', 'symbol');
      add('范围', 'path');
      break;
    case 'repo_map':
      add('目录', 'path');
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
  // 运行中的实时计时统一在三点打字动画后，这里只展示已结束子任务的耗时
  if (isSubtaskActive(task.status)) return '';
  return formatSubtaskDuration(task, Date.now());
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
  border-radius: var(--radius-xs);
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

.exec-group-step {
  flex-shrink: 0;
  color: var(--text-tertiary);
  font-size: var(--fs-xs);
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
  font-size: var(--fs-xs);
}

.exec-group.is-in_progress .exec-group-status {
  color: var(--primary);
}

.exec-group-items {
  margin: 2px 0 4px 4px;
  padding-left: 0;
  border-left: none;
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
  border-radius: var(--radius-xs);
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

/* 区域一：思考与决策独白 */
.exec-thought {
  display: flex;
  flex-direction: column;
  gap: 6px;
}

.exec-reasoning-text {
  white-space: pre-wrap;
  word-break: break-word;
  color: var(--text-secondary);
}

.exec-monologue {
  max-height: 240px;
  overflow-y: auto;
  padding: 0;
  border: none;
  border-radius: 0;
  background: transparent;
  line-height: 1.6;
  font-size: var(--fs-sm);
}

.exec-monologue.is-live {
  max-height: 120px;
  overflow: hidden;
  color: var(--text-tertiary);
}

.exec-thought-head {
  display: flex;
  align-items: center;
  gap: 6px;
  color: var(--text-secondary);
  font-size: var(--fs-xs);
}

.exec-thought-hint {
  color: var(--text-tertiary);
  font-size: var(--fs-xs);
}

/* 区域二入口：无边框按钮 */
.work-details-toggle {
  align-self: flex-start;
  display: inline-flex;
  align-items: center;
  gap: 4px;
  padding: 2px 0;
  border: none;
  background: transparent;
  color: var(--text-secondary);
  font: inherit;
  font-size: var(--fs-xs);
  cursor: pointer;
}

.work-details-toggle:hover {
  color: var(--primary);
}

.work-details {
  display: flex;
  flex-direction: column;
  gap: var(--density-gap);
}

/* 准备阶段提示 */
.exec-prep {
  display: flex;
  flex-direction: column;
  gap: 2px;
  color: var(--text-tertiary);
  font-size: var(--fs-xs);
}

.exec-prep-line {
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
}

/* 工具分组展开后的明细：文件/搜索/命令逐条列出，可再点开看参数与结果 */
.tool-group-detail {
  display: flex;
  flex-direction: column;
  gap: 6px;
  margin: 2px 0 4px 20px;
}

.tool-group-call {
  display: flex;
  flex-direction: column;
  gap: 2px;
}

.tool-group-item {
  display: flex;
  align-items: center;
  gap: 6px;
  width: 100%;
  padding: 2px 4px;
  border: none;
  background: transparent;
  border-radius: var(--radius-xs);
  color: var(--text-secondary);
  font: inherit;
  font-size: var(--fs-xs);
  text-align: left;
  cursor: pointer;
}

.tool-group-item:hover {
  background: var(--surface-hover);
}

.tool-group-item-main {
  min-width: 0;
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
  color: var(--text);
}

.tool-group-item-meta {
  flex-shrink: 0;
  color: var(--text-tertiary);
  font-size: var(--fs-xs);
  white-space: nowrap;
}

.tool-group-purpose {
  display: flex;
  gap: 6px;
  margin: 0 4px 2px 10px;
  font-size: var(--fs-xs);
  line-height: 1.45;
  color: var(--text-tertiary);
}

.tool-group-purpose-label {
  flex-shrink: 0;
  color: var(--text-secondary);
}

.tool-group-purpose-text {
  min-width: 0;
  word-break: break-word;
}

.step-detail.is-nested {
  margin-left: 10px;
}

/* 子任务：一行状态 + 原地展开的 child 事件 */
.exec-subtask {
  border: none;
  border-radius: 0;
  background: transparent;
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
  border-radius: var(--radius-xs);
  background: var(--primary-light);
  color: var(--primary);
  font-size: var(--fs-xs);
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
  font-size: var(--fs-xs);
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
  font-size: var(--fs-xs);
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
  font-size: var(--fs-xs);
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

/* A2-P2：压缩水位默认低调展示；拆分建议用警示色提醒该开新会话了 */
.exec-node.is-compaction {
  color: var(--text-tertiary);
}

.exec-node.is-compaction.is-compaction-hint {
  color: var(--warning);
}

.exec-node-toggle {
  display: inline-flex;
  align-items: center;
  gap: 4px;
  background: none;
  border: none;
  padding: 0;
  cursor: pointer;
  color: inherit;
  font: inherit;
}

.compaction-detail-list {
  margin-top: 4px;
  margin-left: 18px;
  display: flex;
  flex-direction: column;
  gap: 2px;
}

.compaction-detail-item {
  font-size: var(--fs-xs);
  line-height: 1.5;
  color: var(--text-tertiary);
}

.compaction-detail-item.is-compaction-hint {
  color: var(--warning);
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
  padding: 6px 8px;
  border: 1px solid var(--border-subtle);
  border-radius: var(--radius-sm);
  background: var(--bg);
  color: var(--danger);
  font-size: var(--fs-xs);
  line-height: 1.5;
  white-space: pre-wrap;
  word-break: break-word;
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

  .file-list-item {
    display: block;
    font-family: var(--font-mono);
    font-size: var(--fs-xs);
    line-height: 1.6;
  }
}
</style>
