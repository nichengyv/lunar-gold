<template>
  <el-tooltip v-if="visible" effect="light" placement="bottom" :show-after="150">
    <template #content>
      <div class="wsc-tip">
        <div class="wsc-tip-row">
          <span>本轮输入</span>
          <span>{{ fmtTokens(lastUsage?.promptTokens) }} tokens</span>
        </div>
        <div v-if="cachePct !== null" class="wsc-tip-row">
          <span>其中缓存命中</span>
          <span>{{ fmtTokens(cachedTokens) }}（{{ cachePct }}%）</span>
        </div>
        <div class="wsc-tip-row">
          <span>本轮输出</span>
          <span>{{ fmtTokens(lastUsage?.completionTokens) }}</span>
        </div>
        <div v-if="ctxPct !== null" class="wsc-tip-row">
          <span>上下文窗口</span>
          <span>{{ fmtTokens(contextWindow) }}（已用 {{ ctxPct }}%）</span>
        </div>
        <div class="wsc-tip-row">
          <span>本会话累计</span>
          <span>输入 {{ fmtTokens(totalPrompt) }} · 输出 {{ fmtTokens(totalCompletion) }}</span>
        </div>
      </div>
    </template>
    <button
      type="button"
      class="wsc"
      :aria-label="summaryText"
      @click="openTrace"
    >
      <template v-if="ctxPct !== null">
        <span class="wsc-item wsc-ctx" :class="ctxClass">上下文 {{ ctxPct }}%</span>
      </template>
      <span v-if="ctxPct !== null && cachePct !== null" class="wsc-sep">·</span>
      <span v-if="cachePct !== null" class="wsc-item wsc-cache">缓存 {{ cachePct }}%</span>
    </button>
  </el-tooltip>
</template>

<script setup lang="ts">
import { computed } from 'vue';
import { useChatStore } from '../stores/chat';

/**
 * 工作台头部的上下文 / 缓存微胶囊。
 * 数据只来自每轮 usage 和模型目录里的 contextWindowTokens；没有数据时不渲染，不显示 0% 假数据。
 */
const chat = useChatStore();

type Usage = { promptTokens: number; completionTokens: number; totalTokens: number; cacheReadTokens?: number };

/** 当前会话最后一条带 usage 的助手消息 */
const lastUsage = computed<Usage | null>(() => {
  for (let i = chat.messages.length - 1; i >= 0; i--) {
    const m = chat.messages[i];
    if (m.role === 'assistant' && m.usage) return m.usage;
  }
  return null;
});

const contextWindow = computed(() => {
  const model = chat.modelOptions.find((m) => m.id === chat.model);
  const tokens = model?.contextWindowTokens ?? 0;
  return tokens > 0 ? tokens : 0;
});

const ctxPct = computed(() => {
  const usage = lastUsage.value;
  if (!usage || contextWindow.value <= 0 || usage.promptTokens <= 0) return null;
  return Math.round((usage.promptTokens / contextWindow.value) * 100);
});

const cachedTokens = computed(() => {
  const cached = lastUsage.value?.cacheReadTokens ?? 0;
  return cached > 0 ? cached : 0;
});

const cachePct = computed(() => {
  const usage = lastUsage.value;
  if (!usage || usage.promptTokens <= 0 || cachedTokens.value <= 0) return null;
  return Math.round((cachedTokens.value * 100) / usage.promptTokens);
});

const visible = computed(() => ctxPct.value !== null || cachePct.value !== null);

const ctxClass = computed(() => {
  const pct = ctxPct.value;
  if (pct === null) return '';
  if (pct >= 95) return 'is-danger';
  if (pct >= 80) return 'is-warning';
  return '';
});

const totalPrompt = computed(() =>
  chat.messages.reduce((sum, m) => sum + (m.role === 'assistant' && m.usage ? m.usage.promptTokens : 0), 0)
);
const totalCompletion = computed(() =>
  chat.messages.reduce((sum, m) => sum + (m.role === 'assistant' && m.usage ? m.usage.completionTokens : 0), 0)
);

const summaryText = computed(() => {
  const parts: string[] = [];
  if (ctxPct.value !== null) parts.push(`上下文 ${ctxPct.value}%`);
  if (cachePct.value !== null) parts.push(`缓存 ${cachePct.value}%`);
  return parts.join(' · ');
});

/** token 数量缩写：12345 → 12.3k，86000 → 86k */
function fmtTokens(n: number | undefined): string {
  if (!n || n <= 0) return '0';
  if (n < 1000) return String(n);
  if (n < 1_000_000) return (n / 1000).toFixed(1).replace(/\.0$/, '') + 'k';
  return (n / 1_000_000).toFixed(2).replace(/\.?0+$/, '') + 'M';
}

function openTrace() {
  chat.openDock('trace');
}
</script>

<style scoped>
.wsc {
  flex-shrink: 0;
  display: inline-flex;
  align-items: center;
  gap: var(--space-2);
  height: 24px;
  padding: 0 8px;
  border: none;
  background: none;
  border-radius: var(--radius-pill);
  font-size: var(--fs-xs);
  font-variant-numeric: tabular-nums;
  color: var(--text-secondary);
  white-space: nowrap;
  cursor: pointer;
}
.wsc:hover {
  background: var(--surface-hover);
  color: var(--text);
}
.wsc-sep { color: var(--text-tertiary); }
.wsc-ctx.is-warning { color: var(--warning); }
.wsc-ctx.is-danger { color: var(--danger); font-weight: 600; }

.wsc-tip {
  display: flex;
  flex-direction: column;
  gap: 2px;
  min-width: 220px;
  font-size: var(--fs-xs);
  font-variant-numeric: tabular-nums;
}
.wsc-tip-row {
  display: flex;
  justify-content: space-between;
  gap: 16px;
}
</style>
