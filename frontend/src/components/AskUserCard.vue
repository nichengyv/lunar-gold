<script setup lang="ts">
/**
 * P7-06：agent 执行中提出的决策询问卡片。
 *
 * 和 ApprovalCard（危险工具审批）并列的第二张"用户在环"卡片：
 * 审批是"风险门禁"（要不要让 agent 执行危险操作），
 * 这张是"决策分支"（agent 停下来问方向选 A 还是 B）。
 *
 * 设计约束：**用户必须明确做出选择才能提交**——
 * 不选也能自动用推荐项的行为已移除，避免临时离开时 agent 替用户做决定。
 */
import { computed, nextTick, ref } from 'vue';
import { useChatStore } from '../stores/chat';
import type { UserQuestion } from '../types/chat';
import Icon from './Icon.vue';

const props = defineProps<{
  question: UserQuestion & { runId: number };
}>();
const chat = useChatStore();

/** 用户选中的选项 labels */
const selected = ref<string[]>([]);
/** 用户自由输入文本（无 options 或需要补充说明时用） */
const custom = ref('');
/** 有选项时「补充说明」默认收起为单行触发项，点击后才展开 textarea */
const showCustom = ref(false);
const customInput = ref<HTMLTextAreaElement | null>(null);
/** 已提交后禁用，防止重复提交 */
const submitted = ref(false);

const hasOptions = computed(() => (props.question.options?.length ?? 0) > 0);

function isRecommended(opt: { label: string; description?: string; recommended?: boolean }) {
  return opt.recommended ?? /recommended|推荐/i.test(`${opt.label} ${opt.description ?? ''}`);
}

/** 选项标题去掉前缀/后缀的 (Recommended) / （推荐），避免与橙色「推荐」徽标双重出现 */
function cleanLabel(label: string): string {
  const stripped = label
    .replace(/^\s*[（(]\s*(?:recommended|推荐)\s*[)）]\s*/i, '')
    .replace(/\s*[（(]\s*(?:recommended|推荐)\s*[)）]\s*$/i, '')
    .trim();
  return stripped || label;
}

async function openCustom() {
  if (submitted.value) return;
  showCustom.value = true;
  await nextTick();
  customInput.value?.focus();
}

/** 必须明确选择一个选项或输入文本才能提交 */
const canSubmit = computed(() => {
  if (submitted.value) return false;
  return selected.value.length > 0 || custom.value.trim().length > 0;
});

function toggleOption(label: string) {
  if (submitted.value) return;
  if (props.question.multiSelect) {
    const idx = selected.value.indexOf(label);
    if (idx >= 0) selected.value.splice(idx, 1);
    else selected.value.push(label);
  } else {
    selected.value = selected.value[0] === label ? [] : [label];
  }
}

function isSelected(label: string) {
  return selected.value.includes(label);
}

async function submit() {
  if (!canSubmit.value) return;
  const customText = custom.value.trim();
  const picked = selected.value;
  submitted.value = true;
  try {
    await chat.answerUserQuestion(
      props.question.runId,
      props.question.questionId,
      picked,
      customText || undefined
    );
  } catch (e) {
    submitted.value = false;
    console.error('回答决策询问失败', e);
  }
}

/** Esc 清空选择，不自动提交 */
function onKeydown(e: KeyboardEvent) {
  if (submitted.value) return;
  if (e.key === 'Escape') {
    selected.value = [];
    custom.value = '';
  }
}
</script>

<template>
  <div class="userq-card" role="group" aria-label="agent 询问">
    <div class="userq-head">
      <Icon name="chat" :size="14" class="userq-icon" />
      <span v-if="question.header" class="userq-header">{{ question.header }}</span>
      <span v-else class="userq-header">需要你决定</span>
    </div>

    <div class="userq-body">
      <div class="userq-question">{{ question.question }}</div>

      <!-- 有选项：卡片式单选/多选 -->
      <div v-if="hasOptions" class="userq-options" @keydown="onKeydown">
        <button
          v-for="opt in question.options"
          :key="opt.label"
          class="userq-option"
          :class="{ selected: isSelected(opt.label), recommended: isRecommended(opt) }"
          :disabled="submitted"
          type="button"
          @click="toggleOption(opt.label)"
        >
          <span class="opt-label">{{ cleanLabel(opt.label) }}<span v-if="isRecommended(opt)" class="opt-badge">推荐</span></span>
          <span v-if="opt.description" class="opt-desc">{{ opt.description }}</span>
        </button>
      </div>

      <!-- 自由输入：有选项时默认收起为轻量触发项「+ 补充说明」，无选项时作为唯一答案 -->
      <div class="userq-free">
        <template v-if="hasOptions">
          <button
            v-if="!showCustom"
            type="button"
            class="userq-add-note"
            :disabled="submitted"
            @click="openCustom"
          >+ 补充说明</button>
          <textarea
            v-else
            ref="customInput"
            v-model="custom"
            class="userq-textarea"
            rows="2"
            :disabled="submitted"
            placeholder="补充说明（可选）…"
            @keydown="onKeydown"
          />
        </template>
        <textarea
          v-else
          v-model="custom"
          class="userq-textarea"
          rows="2"
          :disabled="submitted"
          placeholder="请输入你的想法…"
          @keydown="onKeydown"
        />
      </div>
    </div>

    <div class="userq-actions">
      <span class="userq-hint">{{ question.multiSelect ? '可多选' : '请选择一个选项' }}</span>
      <el-button type="primary" class="userq-submit" :disabled="!canSubmit" @click="submit">
        {{ submitted ? '已回答' : '提交回答' }}
      </el-button>
    </div>
  </div>
</template>

<style scoped>
.userq-card {
  background: var(--bg-app);
  border: none;
  border-radius: var(--radius-lg);
  box-shadow: var(--shadow-pop);
  margin: 0 20px 6px;
  padding: 9px 12px;
  flex-shrink: 0;
}
.userq-head {
  display: flex;
  align-items: center;
  gap: 6px;
  font-size: var(--fs-sm);
}
.userq-icon { color: var(--primary); flex-shrink: 0; }
.userq-header { font-weight: 600; color: var(--text); }

.userq-body { margin: 6px 0 8px; }
.userq-question {
  font-size: var(--fs-sm);
  color: var(--text);
  line-height: 1.5;
  margin-bottom: 6px;
}

.userq-options {
  display: flex;
  flex-direction: column;
  gap: 5px;
  margin-bottom: 6px;
}
.userq-option {
  position: relative;
  display: flex;
  flex-direction: column;
  align-items: flex-start;
  gap: 2px;
  padding: 6px 9px;
  background: transparent;
  border: 1px solid var(--border-subtle);
  border-radius: var(--radius-sm);
  color: var(--text);
  font-size: var(--fs-sm);
  cursor: pointer;
  transition: background .15s, border-color .15s;
  text-align: left;
  overflow: hidden;
}
.userq-option:hover:not(:disabled) {
  background: var(--surface-hover);
}
.userq-option.selected {
  background: var(--surface-active);
  border-color: var(--border-subtle);
}
.userq-option.selected::before {
  content: '';
  position: absolute;
  left: 0;
  top: 0;
  bottom: 0;
  width: 2px;
  background: var(--primary);
}
.opt-label { font-weight: 500; }
.opt-badge {
  margin-left: 6px;
  padding: 0 5px;
  border-radius: var(--radius-xs);
  background: var(--primary-light);
  color: var(--primary);
  font-size: var(--fs-xs);
  font-weight: 600;
}
.opt-desc { color: var(--text-tertiary); font-size: var(--fs-xs); }

.userq-textarea {
  width: 100%;
  background: var(--bg);
  border: 1px solid var(--border-subtle);
  border-radius: var(--radius-sm);
  padding: 8px 10px;
  color: var(--text);
  font-size: var(--fs-xs);
  resize: vertical;
  box-sizing: border-box;
}
.userq-textarea:focus {
  outline: none;
  border-color: var(--primary);
  box-shadow: var(--focus-ring);
}

.userq-add-note {
  padding: 2px 0;
  border: none;
  background: none;
  color: var(--text-tertiary);
  font-size: var(--fs-xs);
  cursor: pointer;
}
.userq-add-note:hover:not(:disabled) {
  color: var(--text);
}

.userq-actions {
  display: flex;
  justify-content: flex-end;
  align-items: center;
  gap: 8px;
}
.userq-hint {
  font-size: var(--fs-xs);
  color: var(--text-tertiary);
}
.userq-submit.el-button {
  height: 30px;
  margin: 0;
  padding: 0 12px;
  border-radius: var(--radius-sm);
  font-size: var(--fs-xs);
}
</style>
