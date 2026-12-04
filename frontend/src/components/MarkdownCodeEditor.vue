<template>
  <div ref="host" class="cm-rule-host"></div>
</template>

<script setup lang="ts">
/**
 * 规则文件编辑器：复用工作台的 CodeMirror（Markdown 高亮、行号、查找、语法缩进），
 * 主题跟随设置页深浅色。只负责「显示 + 回传内容」，保存/删除仍由调用方处理。
 */
import { onBeforeUnmount, onMounted, ref, watch } from 'vue';
import { basicSetup } from 'codemirror';
import { Compartment, EditorState, type Extension } from '@codemirror/state';
import { EditorView, placeholder } from '@codemirror/view';
import { markdown } from '@codemirror/lang-markdown';
import { oneDark } from '@codemirror/theme-one-dark';
import { useThemeStore } from '../stores/theme';

const props = defineProps<{
  modelValue: string;
  disabled?: boolean;
  placeholder?: string;
}>();

const emit = defineEmits<{
  (e: 'update:modelValue', value: string): void;
}>();

const theme = useThemeStore();
const host = ref<HTMLElement | null>(null);
let view: EditorView | null = null;
/** 外部同步内容时屏蔽 updateListener，避免把程序化改动当成用户输入 */
let syncing = false;

const editableCompartment = new Compartment();
const themeCompartment = new Compartment();

const baseTheme = EditorView.theme({
  '&': { height: '100%', fontSize: '12px', backgroundColor: 'var(--surface)', color: 'var(--text)' },
  '.cm-scroller': { fontFamily: 'ui-monospace, SFMono-Regular, Menlo, monospace', lineHeight: '1.6' },
  '.cm-content': { padding: '8px 0' },
  '&.cm-focused': { outline: 'none' }
});

function themeExtension(): Extension {
  // oneDark 只负责语法配色；baseTheme 放后面让容器配色与设置页一致
  return theme.isDark ? [oneDark, baseTheme] : baseTheme;
}

onMounted(() => {
  if (!host.value) return;
  view = new EditorView({
    state: EditorState.create({
      doc: props.modelValue,
      extensions: [
        basicSetup,
        markdown(),
        EditorView.lineWrapping,
        placeholder(props.placeholder ?? ''),
        editableCompartment.of(EditorView.editable.of(!props.disabled)),
        themeCompartment.of(themeExtension()),
        EditorView.updateListener.of((update) => {
          if (update.docChanged && !syncing) {
            emit('update:modelValue', update.state.doc.toString());
          }
        })
      ]
    }),
    parent: host.value
  });
});

watch(
  () => props.modelValue,
  (value) => {
    if (!view || value === view.state.doc.toString()) return;
    syncing = true;
    view.dispatch({ changes: { from: 0, to: view.state.doc.length, insert: value } });
    syncing = false;
  }
);

watch(
  () => props.disabled,
  (disabled) => view?.dispatch({
    effects: editableCompartment.reconfigure(EditorView.editable.of(!disabled))
  })
);

watch(
  () => theme.isDark,
  () => view?.dispatch({ effects: themeCompartment.reconfigure(themeExtension()) })
);

onBeforeUnmount(() => {
  view?.destroy();
  view = null;
});
</script>

<style scoped>
.cm-rule-host {
  height: 300px;
  border: 1px solid var(--border);
  border-radius: 8px;
  overflow: hidden;
  background: var(--surface);
}
.cm-rule-host:focus-within { border-color: var(--primary); }
.cm-rule-host :deep(.cm-editor) { height: 100%; background: var(--surface); }
.cm-rule-host :deep(.cm-gutters) {
  background: var(--surface);
  color: var(--text-tertiary);
  border-right: 1px solid var(--border);
}
.cm-rule-host :deep(.cm-activeLine),
.cm-rule-host :deep(.cm-activeLineGutter) {
  background: var(--surface-hover, rgba(0, 0, 0, 0.03));
}
</style>
