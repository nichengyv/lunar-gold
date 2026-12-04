<template>
  <div class="rules-split">
    <div class="rules-file-list">
      <button
        v-for="f in files"
        :key="f.name"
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
      <button class="rules-file-add" @click="$emit('create')">+ 新建规则文件</button>
    </div>

    <div class="rules-editor-pane">
      <template v-if="current">
        <div class="rules-path-row">
          <code class="rules-path" :title="current.path">{{ current.path }}</code>
          <button class="rules-path-btn" title="复制完整路径" @click="$emit('copy')">复制</button>
          <button
            v-if="canReveal"
            class="rules-path-btn"
            title="在文件管理器中打开"
            @click="$emit('reveal', current)"
          >打开</button>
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
            <button class="rules-btn-danger" :disabled="saving" @click="$emit('remove')">删除</button>
            <button class="rules-save" :disabled="loading || saving || !dirty" @click="$emit('save')">保存</button>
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
  display: flex; gap: 12px; align-items: stretch;
  border: 1px solid var(--border); border-radius: 8px;
  background: var(--surface); overflow: hidden;
}
.rules-file-list {
  width: 190px; flex-shrink: 0; padding: 6px;
  display: flex; flex-direction: column; gap: 2px;
  border-right: 1px solid var(--border);
  background: var(--surface-2, var(--surface));
  overflow-y: auto; max-height: 420px;
}
.rules-file-item {
  display: flex; align-items: center; justify-content: space-between; gap: 6px;
  width: 100%; padding: 6px 8px;
  border: none; border-radius: 6px; cursor: pointer;
  background: transparent; color: var(--text-secondary);
  font-family: monospace; font-size: 12px; text-align: left;
}
.rules-file-item:hover { background: var(--surface-3, rgba(0, 0, 0, 0.04)); }
.rules-file-item.active { background: var(--primary); color: #fff; }
.rules-file-name { overflow: hidden; text-overflow: ellipsis; white-space: nowrap; }
.rules-file-chars { font-size: 10px; opacity: 0.7; flex-shrink: 0; }
.rules-file-add {
  margin-top: 4px; padding: 6px 8px;
  border: 1px dashed var(--border); border-radius: 6px; cursor: pointer;
  background: transparent; color: var(--text-secondary); font-size: 12px; text-align: left;
}
.rules-file-add:hover { border-color: var(--primary); color: var(--primary); }
.rules-empty { font-size: 12px; color: var(--text-tertiary); padding: 8px; }

.rules-editor-pane { flex: 1; min-width: 0; padding: 10px 12px; }
.rules-editor-empty { font-size: 12px; color: var(--text-tertiary); padding: 24px 8px; }

.rules-path-row {
  display: flex; align-items: center; gap: 6px;
  margin-bottom: 8px; min-width: 0;
}
.rules-path {
  flex: 1; min-width: 0;
  font-size: 11px; font-family: monospace;
  color: var(--text-secondary);
  background: var(--surface-3, rgba(0,0,0,0.04));
  padding: 4px 8px; border-radius: 4px;
  overflow: hidden; text-overflow: ellipsis; white-space: nowrap;
}
.rules-path-btn {
  flex-shrink: 0;
  font-size: 11px; padding: 3px 10px;
  border: 1px solid var(--border); border-radius: 4px;
  background: transparent; color: var(--text-secondary); cursor: pointer;
}
.rules-path-btn:hover { border-color: var(--primary); color: var(--primary); }

.rules-editor-footer {
  display: flex; justify-content: space-between; align-items: center;
  margin-top: 8px;
}
.rules-editor-actions { display: flex; gap: 8px; align-items: center; }
.rules-editor-hint { font-size: 11px; color: var(--text-tertiary); }
.rules-editor-hint.dirty { color: var(--warning, #d97706); }
.rules-save {
  font-size: 12px; padding: 5px 16px;
  border: none; border-radius: 6px; cursor: pointer;
  background: var(--primary); color: #fff;
}
.rules-save:disabled { opacity: 0.45; cursor: not-allowed; }
.rules-btn-danger {
  font-size: 12px; padding: 5px 12px;
  border: 1px solid var(--border); border-radius: 6px; cursor: pointer;
  background: transparent; color: var(--text-secondary);
}
.rules-btn-danger:hover { border-color: var(--danger, #dc2626); color: var(--danger, #dc2626); }
</style>
