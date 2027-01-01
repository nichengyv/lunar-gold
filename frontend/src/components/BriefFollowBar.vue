<template>
  <div v-if="visible" class="brief-follow-wrap">
    <form class="brief-follow" @submit.prevent="onAsk">
      <Icon name="sparkles" :size="12" class="brief-follow-icon" />
      <span class="brief-follow-target" :title="brief.card!.filePath">{{ brief.card!.target }}</span>
      <input
        v-model="question"
        class="brief-follow-input"
        :disabled="brief.asking"
        placeholder="对这份简报追问技术细节…"
        aria-label="对简报追问"
      />
      <button class="brief-follow-btn" type="submit" :disabled="brief.asking || !question.trim()">
        {{ brief.asking ? '回答中…' : '追问' }}
      </button>
      <button class="brief-follow-btn" type="button" title="结束这次追问" @click="brief.release()">结束</button>
    </form>
    <p v-if="brief.error" class="brief-follow-error">{{ brief.error }}</p>
  </div>
</template>

<script setup lang="ts">
import { computed, ref } from 'vue';
import { useBriefStore } from '../stores/brief';
import { useChatStore } from '../stores/chat';
import Icon from './Icon.vue';

const brief = useBriefStore();
const chat = useChatStore();
const question = ref('');

/** 只在右侧工作台当前打开的文件正是这份简报的 md 时出现 */
const visible = computed(
  () => !!brief.card && chat.dockTab === 'file' && chat.activeFilePath === brief.card.filePath
);

async function onAsk() {
  const text = question.value.trim();
  if (!text || brief.asking) return;
  if (await brief.ask(text)) question.value = '';
}
</script>

<style scoped>
.brief-follow-wrap {
    flex-shrink: 0;
    border-bottom: 1px solid var(--border-subtle);
    background: var(--surface-2);
}
.brief-follow {
    display: flex;
    align-items: center;
    gap: 6px;
    padding: 6px 8px;
    color: var(--text-secondary);
}
.brief-follow-icon { flex-shrink: 0; color: var(--primary); }
.brief-follow-target {
    flex: 0 1 auto;
    max-width: 32%;
    overflow: hidden;
    text-overflow: ellipsis;
    white-space: nowrap;
    font-size: var(--fs-xs);
    color: var(--text-secondary);
}
.brief-follow-input {
    flex: 1;
    min-width: 0;
    height: 28px;
    padding: 0 8px;
    font-size: var(--fs-xs);
    color: var(--text);
    background: var(--input-bg);
    border: 1px solid var(--border);
    border-radius: var(--radius-sm);
    outline: none;
}
.brief-follow-input:focus { border-color: var(--primary); }
.brief-follow-input:disabled { opacity: .6; }
.brief-follow-btn {
    flex-shrink: 0;
    height: 28px;
    padding: 0 10px;
    border: 1px solid var(--border);
    border-radius: var(--radius-sm);
    background: var(--surface);
    color: var(--primary);
    font-size: var(--fs-xs);
    white-space: nowrap;
    cursor: pointer;
}
.brief-follow-btn:hover:not(:disabled) { background: var(--surface-hover); }
.brief-follow-btn:disabled { opacity: .5; cursor: default; }
.brief-follow-error {
    margin: 0;
    padding: 0 10px 6px;
    font-size: var(--fs-xs);
    color: var(--danger);
}
</style>
