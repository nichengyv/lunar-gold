<template>
  <div class="rules-split">
    <div class="rules-file-list">
      <button
        v-for="f in files"
        :key="f.name"
        type="button"
        class="rules-file-item"
        :class="{ active: f.name === selectedName }"
        :title="`${f.name}（双击在资源管理器中打开）`"
        @click="$emit('select', f.name)"
        @dblclick="$emit('reveal', f)"
      >
        <span class="rules-file-name">{{ f.name }}</span>
        <span class="rules-file-chars">{{ f.chars }}</span>
      </button>
      <div v-if="!files.length && !loading" class="rules-empty">{{ emptyText }}</div>
      <el-button
        class="rules-file-add"
        size="small"
        text
        type="primary"
        :disabled="loading || saving"
        @click="$emit('create')"
      >+ 新建规则文件</el-button>
    </div>

    <div class="rules-editor-pane">
      <template v-if="current">
        <div class="rules-path-row">
          <code class="rules-path" :title="current.path">{{ current.path }}</code>
          <el-button size="small" text @click="$emit('copy')">复制</el-button>
          <el-button
            v-if="canReveal"
            size="small"
            text
            title="在文件管理器中打开"
            @click="$emit('reveal', current)"
          >打开</el-button>
        </div>

        <MarkdownCodeEditor
          :class="editorClass"
          :model-value="modelValue"
          :disabled="loading || saving"
          placeholder="把规则写在这里，支持 Markdown；保存后下一轮对话生效"
          @update:model-value="$emit('update:modelValue', $event)"
        />

        <div class="rules-editor-footer">
          <span class="rules-editor-hint" :class="{ dirty }">{{ hint }}</span>
          <div class="rules-editor-actions">
            <el-button
              class="rules-btn-danger"
              size="small"
              type="danger"
              text
              :disabled="saving"
              @click="$emit('remove')"
            >删除</el-button>
            <el-button
              class="rules-save"
              size="small"
              type="primary"
              :disabled="loading || saving || !dirty"
              @click="$emit('save')"
            >保存</el-button>
          </div>
        </div>
      </template>

      <div v-else class="rules-editor-empty">{{ emptyText }}</div>
    </div>
  </div>
</template>

<script setup lang="ts">
/**
 * 规则文件编辑器（全局 / 项目共用）：左侧文件列表 + 右侧选中文件编辑。
 * 纯展示组件，读写与确认弹窗都由调用方处理。
 */
import { computed } from 'vue';
import type { RuleFile } from '../api/agent';
import MarkdownCodeEditor from './MarkdownCodeEditor.vue';

const props = defineProps<{
  files: RuleFile[];
  selectedName: string | null;
  modelValue: string;
  dirty: boolean;
  hint: string;
  loading: boolean;
  saving: boolean;
  emptyText: string;
  editorClass: string;
  canReveal: boolean;
}>();

defineEmits<{
  'update:modelValue': [value: string];
  select: [name: string];
  create: [];
  save: [];
  remove: [];
  reveal: [file: RuleFile];
  copy: [];
}>();

const current = computed(() => props.files.find(f => f.name === props.selectedName) ?? null);
</script>

<style scoped>
.rules-split {
  display: flex;
  align-items: stretch;
  border: 1px solid var(--border-subtle);
  border-radius: var(--radius-md);
  background: var(--surface);
  overflow: hidden;
}

.rules-split:focus-within {
  border-color: var(--border-strong);
}

.rules-file-list {
  width: 200px;
  flex-shrink: 0;
  padding: var(--space-2);
  display: flex;
  flex-direction: column;
  gap: 2px;
  border-right: 1px solid var(--border-subtle);
  background: var(--surface-2);
  overflow-y: auto;
  max-height: 420px;
}

.rules-file-item {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 6px;
  width: 100%;
  padding: 6px 8px;
  border: none;
  border-radius: var(--radius-sm);
  cursor: pointer;
  background: transparent;
  color: var(--text-secondary);
  font-family: var(--font-mono);
  font-size: var(--fs-xs);
  text-align: left;
}

.rules-file-item:hover {
  background: var(--surface-hover);
  color: var(--text);
}

.rules-file-item.active {
  background: var(--surface-active);
  color: var(--text);
  font-weight: 600;
  box-shadow: inset 2px 0 0 var(--primary);
}

.rules-file-name {
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
}

.rules-file-chars {
  flex-shrink: 0;
  font-size: var(--fs-xs);
  color: var(--text-tertiary);
  font-variant-numeric: tabular-nums;
}

.rules-file-add {
  width: 100%;
  margin-top: var(--space-2);
  justify-content: flex-start;
}

.rules-empty {
  padding: var(--space-2);
  font-size: var(--fs-xs);
  color: var(--text-tertiary);
}

.rules-editor-pane {
  flex: 1;
  min-width: 0;
  padding: var(--space-3);
}

.rules-editor-empty {
  padding: 24px var(--space-2);
  font-size: var(--fs-xs);
  color: var(--text-tertiary);
}

.rules-path-row {
  display: flex;
  align-items: center;
  gap: 4px;
  min-width: 0;
  margin-bottom: var(--space-2);
}

.rules-path {
  flex: 1;
  min-width: 0;
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
  font-family: var(--font-mono);
  font-size: var(--fs-xs);
  color: var(--text-secondary);
}

/* 编辑器自带边框在这里去掉，整块只保留最外层 1 层边框 */
.rules-editor-pane :deep(.cm-rule-host) {
  border: none;
  border-radius: 0;
}

.rules-editor-footer {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: var(--space-2);
  margin-top: var(--space-2);
}

.rules-editor-actions {
  display: flex;
  align-items: center;
  gap: var(--space-2);
}

.rules-editor-hint {
  font-size: var(--fs-xs);
  color: var(--text-tertiary);
}

.rules-editor-hint.dirty {
  color: var(--warning);
}
</style>
