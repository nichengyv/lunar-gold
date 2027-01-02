<template>
  <!-- 用户消息：失败轮的标记贴在提问气泡左侧 -->
  <div
    v-if="msg.role === 'user'"
    class="message user"
    :class="{ 'has-failed-reply': showFailedReply }"
    :style="answerStyle"
  >
    <div v-if="showFailedReply" class="failed-inline">
      <el-button
        text
        class="failed-inline-btn"
        :disabled="chat.isProcessing"
        :title="retryTitle"
        :aria-label="retryTitle"
        @click="retryFailed"
      >
        <Icon name="refresh" :size="15" />
      </el-button>
      <span class="failed-inline-mark" :title="failureText">
        <Icon name="alert" :size="16" />
      </span>
    </div>
    {{ msg.content }}
  </div>

  <!-- 附件提示条 -->
  <div v-else-if="msg.role === 'hint'" class="message attachment-hint">{{ msg.content }}</div>

  <!-- 助手消息 -->
  <div v-else class="message assistant" :style="answerStyle">
    <div class="answer-block">
      <!-- 思考 / 计划 / 工具 / 子任务 / 验证统一收在气泡内的一条执行时间线 -->
      <ExecutionTimeline :msg="msg" />

      <div class="ai-answer">
      <MarkdownContent v-if="msg.content" :content="msg.content" :streaming="msg.streaming" />
      <div v-else-if="showWorking" class="md-content">
        <div class="typing">
          <span></span><span></span><span></span>
          <!-- 当前动作（等待审批/执行命令/读取搜索编辑等）+ 本轮已用时，避免像卡死 -->
          <span v-if="currentAction" class="typing-action">{{ currentAction }}</span>
          <span v-if="taskElapsedText" class="typing-elapsed">已用时 {{ taskElapsedText }}</span>
        </div>
      </div>
      <!-- 已有部分正文但仍在运行：末尾追加动态省略号与当前动作，避免看起来像回答卡住 -->
      <span v-if="msg.content && showWorking" class="typing-inline" aria-label="正在生成">
        <i></i><i></i><i></i>
        <span v-if="currentAction" class="typing-action">{{ currentAction }}</span>
        <span v-if="taskElapsedText" class="typing-elapsed">已用时 {{ taskElapsedText }}</span>
      </span>
      <div v-if="completionHint" class="completion-hint">
        <Icon name="alert" :size="14" />
        <span>{{ completionHint }}</span>
      </div>
      <div v-if="msg.stopped" class="stopped-hint">
        <Icon name="stop" :size="12" /> 已停止生成
        <el-button text class="continue-btn" :disabled="chat.isProcessing" @click="chat.continueTask(msg.id)">继续</el-button>
      </div>
      <div v-if="msg.sources?.length" class="sources">
        <span class="sources-label">参考了</span>
        <span
          v-for="s in msg.sources"
          :key="s.id"
          class="source-chip"
          :class="{ expanded: expandedSources.has(s.id) }"
          :title="`相关度 ${s.score.toFixed(2)}${s.chunkIndex != null ? ` · 第 ${s.chunkIndex + 1} 段` : ''} · 点击${expandedSources.has(s.id) ? '收起' : '查看片段'}`"
          @click="toggleSource(s.id)"
        ><Icon name="file-text" :size="12" /> {{ s.name }}<span
            v-if="s.chunkIndex != null"
            class="source-pos"
          >第 {{ s.chunkIndex + 1 }} 段</span></span>
        <div
          v-for="s in msg.sources"
          v-show="expandedSources.has(s.id) && s.content"
          :key="'c-' + s.id"
          class="source-content"
        >
          <p class="source-text" :class="{ truncated: !expandedAll.has(s.id) }">
            {{ (expandedAll.has(s.id) ? s.content! : truncate(s.content!, 300)).trim() }}
          </p>
          <button
            v-if="s.content && s.content.length > 300"
            class="source-toggle"
            @click.stop="toggleAll(s.id)"
          >{{ expandedAll.has(s.id) ? '收起片段' : '展开全部' }}</button>
        </div>
      </div>

      </div>

    <!-- P5-10-3：失败分级——先说明属于哪一类，再给对应动作 -->
    <div v-if="!msg.streaming && msg.content && !msg.failed" class="msg-actions">
      <button class="msg-action-btn" @click="onCopy" title="复制" aria-label="复制"><Icon name="copy" :size="13" /></button>
      <button class="msg-action-btn" @click="chat.regenerate(msg.id)" title="重新生成" aria-label="重新生成"><Icon name="refresh" :size="13" /></button>
      <el-tooltip v-if="usageText" effect="light" placement="top" :show-after="150">
        <template #content>
          <div class="usage-tip">
            <div class="usage-tip-row">
              <span>本轮累计输入</span>
              <span>{{ formatTokenCount(usage?.promptTokens ?? 0) }} tokens</span>
            </div>
            <div v-if="cachePct !== null" class="usage-tip-row">
              <span>其中缓存命中</span>
              <span>{{ formatTokenCount(usage?.cacheReadTokens ?? 0) }}（{{ cachePct }}%）</span>
            </div>
            <div class="usage-tip-row">
              <span>本轮累计输出</span>
              <span>{{ formatTokenCount(usage?.completionTokens ?? 0) }}</span>
            </div>
            <div v-if="contextWatermark" class="usage-tip-row">
              <span>最近单次上下文水位</span>
              <span>{{ formatTokenCount(contextWatermark.used) }} / {{ formatTokenCount(contextWatermark.window) }} ({{ contextWatermark.pct }}%)</span>
            </div>
          </div>
        </template>
        <span class="msg-usage" :class="contextTone" :aria-label="usageTitle">{{ usageText }}</span>
      </el-tooltip>
    </div>

    <button
      v-for="side in resizeSides"
      :key="side"
      type="button"
      class="answer-resize-handle"
      :class="'is-' + side"
      role="separator"
      aria-label="调整会话文本宽度"
      aria-orientation="vertical"
      title="拖拽调整会话文本宽度；左右方向键可微调"
      :aria-valuemin="ANSWER_WIDTH_MIN"
      :aria-valuemax="ANSWER_WIDTH_MAX"
      :aria-valuenow="answerWidth"
      @pointerdown="startAnswerResize"
      @keydown="onAnswerResizeKeydown"
    ></button>

    <!-- 本次改动放在回答最下面：先看总变动，展开是文件清单，点某个文件再到右侧查看逐行 diff -->
    <div v-if="msg.changes?.length" class="file-changes">
      <button class="fc-summary" @click="changesOpen = !changesOpen">
        <span class="fc-summary-left">
          <Icon name="file-text" :size="15" />
          <span class="fc-title">{{ msg.changes.length }} 个文件已更改</span>
        </span>
        <span class="fc-summary-right">
          <span class="fc-add">+{{ totalAdditions }} 行</span>
          <span class="fc-del">-{{ totalDeletions }} 行</span>
          <span class="steps-chevron">{{ changesOpen ? '收起' : '展开' }}</span>
        </span>
      </button>
      <div v-if="changesOpen" class="file-change-list">
        <button
          v-for="c in msg.changes"
          :key="c.path"
          class="file-change-row"
          :title="c.action === 'delete' ? `${c.path} 已删除，可在待审查改动中撤回` : `在右侧查看 ${c.path} 的改动`"
          @click="emit('open-change', c.path, c.action)"
        >
          <Icon :name="c.action === 'create' ? 'plus' : c.action === 'delete' ? 'trash' : 'file-text'" :size="14" class="fc-icon" />
          <span class="fc-name">{{ fileName(c.path) }}</span>
          <span class="fc-path" :title="c.path">{{ dirName(c.path) }}</span>
          <span v-if="c.source === 'run_command'" class="fc-source">命令</span>
          <span class="fc-stat">
            <span class="fc-add">+{{ c.additions }}</span>
            <span class="fc-del">-{{ c.deletions }}</span>
          </span>
          <Icon name="chevron-right" :size="13" class="fc-arrow" />
        </button>
      </div>
    </div>
    </div>
  </div>
</template>

<script setup lang="ts">
import { computed, onUnmounted, ref, watch } from 'vue';
import { useRouter } from 'vue-router';
import type { UiMessage } from '../types/api';
import { classifyFailure, useChatStore } from '../stores/chat';
import { copyToClipboard } from '../utils/format';
import { currentActionText, formatDuration } from '../utils/executionTimeline';
import MarkdownContent from './MarkdownContent.vue';
import Icon from './Icon.vue';
import ExecutionTimeline from './ExecutionTimeline.vue';
import { ANSWER_WIDTH_MAX, ANSWER_WIDTH_MIN, useAnswerWidth } from '../composables/useAnswerWidth';

const props = defineProps<{ msg: UiMessage; failedReply?: UiMessage }>();
const emit = defineEmits<{ (e: 'open-change', path: string, action: string): void }>();
const chat = useChatStore();
const router = useRouter();
const { answerWidth, answerStyle, startAnswerResize, onAnswerResizeKeydown } = useAnswerWidth();
const resizeSides = ['left', 'right'] as const;

// 文件改动清单的展开状态；点某个文件后统一到右侧面板看 diff
const changesOpen = ref(false);

const totalAdditions = computed(() =>
  (props.msg.changes || []).reduce((sum, c) => sum + (c.additions || 0), 0)
);
const totalDeletions = computed(() =>
  (props.msg.changes || []).reduce((sum, c) => sum + (c.deletions || 0), 0)
);

/** 文件清单里把文件名和所在目录拆开显示，长路径在窄屏也能看清文件本身 */
function fileName(path: string): string {
  const parts = path.replace(/\\/g, '/').split('/');
  return parts[parts.length - 1] || path;
}
function dirName(path: string): string {
  const idx = path.replace(/\\/g, '/').lastIndexOf('/');
  return idx < 0 ? '' : path.slice(0, idx + 1);
}

//片段展开状态：Set<sourceId>
const expandedSources = ref(new Set<number>());
const expandedAll = ref(new Set<number>());

function toggleSource(id: number) {
  const next = new Set(expandedSources.value);
  if (next.has(id)) next.delete(id);
  else next.add(id);
  expandedSources.value = next;
}
function toggleAll(id: number) {
  const next = new Set(expandedAll.value);
  if (next.has(id)) next.delete(id);
  else next.add(id);
  expandedAll.value = next;
}
function truncate(s: string, n: number): string {
  return s.length <= n ? s : s.slice(0, n) + '…';
}
// 当前动作：等待审批 > 运行中工具 > 子任务 > 分析/生成；审批只取当前会话未处理的项
const pendingApprovalsForSession = computed(() =>
  chat.pendingApprovals.filter(
    (a) => !a.resolved && (a.sessionId == null || a.sessionId === chat.currentSessionId)
  )
);
const currentAction = computed(() => currentActionText(props.msg, pendingApprovalsForSession.value));
const showWorking = computed(() => !!props.msg.streaming || !!currentAction.value);

// ——— 本轮任务已用时：显示在三点打字动画后，每秒刷新 ———
// 开始时间优先用本轮 run 的开始时间；拿不到时退回最早的工具开始时间
const elapsedNow = ref(Date.now());
let elapsedTimer: ReturnType<typeof setInterval> | undefined;
const taskStartedAt = computed(() => {
  if (chat.runStartedAt > 0) return chat.runStartedAt;
  const starts = props.msg.tools
    .map((t) => t.startedAt)
    .filter((v): v is number => typeof v === 'number' && v > 0);
  return starts.length ? Math.min(...starts) : 0;
});
const taskElapsedText = computed(() => {
  if (!props.msg.streaming || !taskStartedAt.value) return '';
  return formatDuration(elapsedNow.value - taskStartedAt.value);
});
watch(
  () => props.msg.streaming,
  (streaming) => {
    if (streaming) {
      elapsedNow.value = Date.now();
      if (!elapsedTimer) {
        elapsedTimer = setInterval(() => {
          elapsedNow.value = Date.now();
        }, 1000);
      }
    } else if (elapsedTimer) {
      clearInterval(elapsedTimer);
      elapsedTimer = undefined;
    }
  },
  { immediate: true }
);
onUnmounted(() => {
  if (elapsedTimer) clearInterval(elapsedTimer);
});

// P5-10-3：失败分级与对应动作；失败态挂在上一轮提问上，因此以 failedReply 为准
// 仅当失败回复已不在生成中才展示失败标记，避免与进行中态并存
const showFailedReply = computed(() => !!props.failedReply && !props.failedReply.streaming);
const failureInfo = computed(() => classifyFailure(props.failedReply?.errorText, props.failedReply?.completion));

/** 失败原因只放在 tooltip，避免在气泡外再铺一条红色提示 */
const failureText = computed(() => props.failedReply?.errorText || failureInfo.value.hint || failureInfo.value.label);
const retryTitle = computed(() => {
  if (props.failedReply?.resumableRunId != null) return '继续执行';
  return failureInfo.value.primaryAction === 'settings' ? '去设置' : '重试这一轮';
});

function retryFailed() {
  const target = props.failedReply;
  if (!target) return;
  if (target.resumableRunId != null) {
    void chat.resumeInterrupted(target);
    return;
  }
  if (failureInfo.value.primaryAction === 'settings') {
    router.push({ path: '/settings', query: { tab: 'models' } });
    return;
  }
  void chat.regenerate(target.id);
}

const completionHint = computed(() => {
  const completion = props.msg.completion;
  if (completion?.status === 'UNVERIFIED') {
    return completion.message || '文件已修改，但尚未运行诊断或验证。';
  }
  if (completion?.status === 'INCOMPLETE') {
    return completion.message || '任务尚未完成。';
  }
  return '';
});

const usage = computed(() => props.msg.usage);

/** 缓存命中率：仅在有缓存命中 token 时展示 */
const cachePct = computed(() => {
  const u = usage.value;
  if (!u || u.promptTokens <= 0 || !u.cacheReadTokens || u.cacheReadTokens <= 0) return null;
  return Math.round((u.cacheReadTokens * 100) / u.promptTokens);
});

const contextWindowTokens = computed(() => {
  const model = chat.modelOptions.find((m) => m.id === chat.model);
  const tokens = model?.contextWindowTokens ?? 0;
  return tokens > 0 ? tokens : 0;
});

/**
 * 最近单次上下文水位：严禁用整轮累计 promptTokens 除以窗口（会算出 1511% 这类假水位）。
 * 仅当后端透传了 lastPromptTokens > 0 且模型配置了 contextWindowTokens 时才计算。
 */
const contextWatermark = computed(() => {
  const u = usage.value;
  const last = u?.lastPromptTokens ?? 0;
  const window = contextWindowTokens.value;
  if (last <= 0 || window <= 0) return null;
  return { used: last, window, pct: Math.round((last / window) * 100) };
});

/** 气泡操作栏右侧的本轮用量：耗时已在执行摘要里展示，这里合并展示 token 与水位/缓存摘要 */
const contextTone = computed(() => {
  const pct = contextWatermark.value?.pct;
  if (pct == null) return '';
  if (pct >= 95) return 'is-danger';
  if (pct >= 80) return 'is-warning';
  return '';
});

const usageText = computed(() => {
  const u = usage.value;
  if (!u?.totalTokens) return '';
  const parts = [`${formatTokenCount(u.totalTokens)} token`];
  if (contextWatermark.value) parts.push(`上下文 ${contextWatermark.value.pct}%`);
  if (cachePct.value !== null) parts.push(`缓存 ${cachePct.value}%`);
  return parts.join(' · ');
});

const usageTitle = computed(() => {
  const u = usage.value;
  if (!u) return '';
  const parts = [`本轮累计输入 ${u.promptTokens} / 输出 ${u.completionTokens} token`];
  if (contextWatermark.value) {
    parts.push(`最近单次上下文水位 ${formatTokenCount(contextWatermark.value.used)} / ${formatTokenCount(contextWatermark.value.window)} (${contextWatermark.value.pct}%)`);
  }
  if (cachePct.value !== null) parts.push(`缓存命中 ${cachePct.value}%`);
  return parts.join('；');
});

function formatTokenCount(n: number): string {
  if (!n || n <= 0) return '0';
  if (n >= 1000000) return (n / 1000000).toFixed(2).replace(/\.?0+$/, '') + 'M';
  if (n >= 100000) return `${Math.round(n / 1000)}k`;
  if (n >= 1000) return `${(n / 1000).toFixed(1)}k`;
  return String(n);
}

async function onCopy() {
  await copyToClipboard(props.msg.content);
}
</script>

<style scoped>
.answer-resize-handle {
  position: absolute;
  top: 0;
  bottom: 0;
  z-index: 8;
  width: 12px;
  padding: 0;
  border: none;
  background: transparent;
  opacity: 0;
  cursor: col-resize;
  touch-action: none;
}
.answer-resize-handle.is-left { left: -6px; }
.answer-resize-handle.is-right { right: -6px; }

.answer-resize-handle::after {
  content: '';
  position: absolute;
  top: 50%;
  left: 5px;
  width: 2px;
  height: 32px;
  border-radius: var(--radius-xs);
  background: var(--border);
  background: color-mix(in srgb, var(--text-tertiary) 40%, transparent);
  transform: translateY(-50%);
}

.answer-resize-handle:hover,
.answer-resize-handle:focus-visible,
.answer-resize-handle:active { opacity: 1; }
.answer-resize-handle:focus-visible { outline: none; }
.completion-hint {
  display: flex;
  align-items: center;
  gap: 6px;
  margin-top: 8px;
  padding: 8px 12px;
  border: 1px solid color-mix(in srgb, var(--warning) 45%, transparent);
  border-radius: var(--radius-md);
  background: color-mix(in srgb, var(--warning) 8%, transparent);
  color: var(--warning);
  font-size: var(--fs-sm);
  line-height: 1.5;
  word-break: break-word;
}

/* 失败提示：轻量无底框的图标 + 重试按钮，保留 tooltip 与可点击重试 */
.failed-inline {
  position: absolute;
  right: calc(100% + 6px);
  top: 50%;
  transform: translateY(-50%);
  display: flex;
  align-items: center;
  gap: 2px;
}

.failed-inline-btn.el-button {
  display: inline-flex;
  align-items: center;
  justify-content: center;
  width: 24px;
  height: 24px;
  margin: 0;
  padding: 0;
  border: none;
  border-radius: var(--radius-sm);
  background: transparent;
  color: var(--text-tertiary);
}

.failed-inline-btn.el-button:hover:not(:disabled) {
  background: var(--surface-hover);
  color: var(--text);
}

.failed-inline-btn.el-button:disabled {
  opacity: 0.5;
  cursor: default;
}

.failed-inline-mark {
  display: inline-flex;
  align-items: center;
  color: var(--text-tertiary);
  transition: color .15s;
}
.failed-inline:hover .failed-inline-mark {
  color: var(--warning);
}

.continue-btn.el-button {
  margin-left: 4px;
  padding: 1px 6px;
  border: none;
  border-radius: var(--radius-xs);
  background: transparent;
  color: var(--primary);
  font-size: var(--fs-xs);
  height: auto;
}

.continue-btn.el-button:hover:not(:disabled) {
  color: var(--primary-hover);
  text-decoration: underline;
}

.continue-btn.el-button:disabled {
  opacity: 0.5;
  cursor: default;
}

/* 图标与文字统一基线：只在需要的地方补对齐，不改动原有排版 */
.thinking-title,
.fc-title,
.stopped-hint,
.source-chip,
.msg-action-btn {
  display: inline-flex;
  align-items: center;
  gap: 5px;
}

.fc-icon {
  display: inline-flex;
  align-items: center;
  color: var(--text-secondary);
}

/* 正文末尾的动态省略号：现有内容还在继续输出时给一个明确信号 */
.typing-inline {
  display: inline-flex;
  align-items: center;
  gap: 4px;
  height: auto;
  margin-top: 4px;
}

/* 三点打字动画后面的本轮已用时与当前动作 */
.typing-elapsed {
  margin-left: 4px;
  font-size: var(--fs-xs);
  color: var(--text-tertiary);
  line-height: 1.4;
  white-space: nowrap;
}

.typing-action {
  margin-left: 4px;
  font-size: var(--fs-xs);
  color: var(--text-secondary);
  line-height: 1.4;
  white-space: nowrap;
}

/* 全局 .typing span 会把所有 span 画成动画圆点，这里把文字 span 还原为文本样式 */
.typing span.typing-action,
.typing span.typing-elapsed {
  width: auto;
  height: auto;
  border-radius: 0;
  background: transparent;
  animation: none;
}

.typing-inline i {
  width: 5px;
  height: 5px;
  border-radius: 50%;
  background: var(--primary);
  animation: typing-blink 1.4s infinite ease-in-out both;
}

.typing-inline i:nth-child(1) { animation-delay: -0.32s; }
.typing-inline i:nth-child(2) { animation-delay: -0.16s; }

@keyframes typing-blink {
  0%, 80%, 100% { transform: scale(0.4); opacity: 0.4; }
  40% { transform: scale(1); opacity: 1; }
}

.usage-tip {
  display: flex;
  flex-direction: column;
  gap: 2px;
  min-width: 220px;
  font-size: var(--fs-xs);
  font-variant-numeric: tabular-nums;
}
.usage-tip-row {
  display: flex;
  justify-content: space-between;
  gap: 16px;
}
.msg-usage.is-warning { color: var(--warning); }
.msg-usage.is-danger { color: var(--danger); font-weight: 600; }

</style>
