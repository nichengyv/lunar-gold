<template>
  <div class="fe-pane">
    <div class="fe-header">
      <div class="fe-file">
        <Icon name="file-text" :size="14" />
        <!-- 标签栏已经显示文件名，这里改显示相对路径：目录弱化、文件名可读 -->
        <span class="fe-file-path" :title="path">
          <span v-if="pathParts.dir" class="fe-dir">{{ pathParts.dir }}/</span>{{ pathParts.dir ? '' : './' }}{{ pathParts.name }}
        </span>
        <span v-if="dirty" class="fe-dirty">未保存</span>
      </div>
      <div class="fe-actions">
        <template v-if="currentReview">
          <span class="fe-review-tag">
            待审查
            <span class="fe-add">+{{ currentReview.additions ?? 0 }}</span>
            <span class="fe-del">−{{ currentReview.deletions ?? 0 }}</span>
          </span>
          <el-tooltip
            :disabled="!currentReview.revertUnsupportedReason"
            :content="currentReview.revertUnsupportedReason || ''"
            placement="bottom"
          >
            <span class="fe-tip-wrap">
              <el-button
                size="small"
                text
                type="danger"
                :disabled="!!currentReview.revertUnsupportedReason || saving || loading"
                @click="onRevertChange"
              >撤回</el-button>
            </span>
          </el-tooltip>
          <span class="fe-action">
            <el-button size="small" :disabled="saving || loading" @click="onAcceptChange">保留</el-button>
          </span>
          <span class="fe-actions-divider"></span>
        </template>
        <span class="fe-action">
          <el-button size="small" :disabled="saving || loading" title="重新加载" aria-label="重新加载文件" @click="reload()">
            <Icon name="refresh" :size="13" />
          </el-button>
        </span>
        <span class="fe-action">
          <el-button size="small" :type="dirty ? 'primary' : 'default'" :disabled="!dirty || saving" @click="save">
            <Icon name="save" :size="13" /><span class="fe-save-text">{{ saving ? '保存中…' : '保存' }}</span>
          </el-button>
        </span>
        <span class="fe-action">
          <el-button size="small" title="关闭" aria-label="关闭编辑器" @click="$emit('close')">
            <Icon name="x" :size="13" />
          </el-button>
        </span>
      </div>
    </div>

    <div class="fe-body">
      <div v-show="loading" class="fe-empty">读取中…</div>
      <div v-show="!loading && error" class="fe-empty">
        <Icon name="alert" :size="22" />
        <p>无法打开这个文件</p>
        <p class="fe-empty-sub">{{ error }}</p>
      </div>
      <!-- 单一视图：CodeMirror 编辑 + 红绿 diff 行装饰 -->
      <div v-show="!loading && !error" ref="cmHost" class="fe-cm"></div>
    </div>

    <div class="fe-status">
      <span>{{ lineCount }} 行 · {{ content.length }} 字符</span>
      <template v-if="hasDiff">
        <span class="fe-diff-stat">
          <span class="fe-add">+{{ change?.additions || 0 }}</span>
          <span class="fe-del">-{{ change?.deletions || 0 }}</span>
          <span class="fe-diff-src">来自助手最近一次改动</span>
        </span>
      </template>
      <span v-if="savedAt">已保存 {{ savedAt }}</span>
      <span v-else>Ctrl / Cmd + S 保存 · Ctrl / Cmd + F 查找</span>
    </div>
  </div>
</template>

<script setup lang="ts">
import { computed, nextTick, onBeforeUnmount, onMounted, ref, watch } from 'vue';
import { ElMessage, ElMessageBox } from 'element-plus';
import { basicSetup } from 'codemirror';
import { Compartment, EditorState, Prec, type Extension } from '@codemirror/state';
import { Decoration, EditorView, keymap } from '@codemirror/view';
import { indentWithTab } from '@codemirror/commands';
import { javascript } from '@codemirror/lang-javascript';
import { java } from '@codemirror/lang-java';
import { html } from '@codemirror/lang-html';
import { css } from '@codemirror/lang-css';
import { json } from '@codemirror/lang-json';
import { markdown } from '@codemirror/lang-markdown';
import { python } from '@codemirror/lang-python';
import { xml } from '@codemirror/lang-xml';
import { sql } from '@codemirror/lang-sql';
import { yaml } from '@codemirror/lang-yaml';
import { oneDark } from '@codemirror/theme-one-dark';
import { useProjectStore } from '../stores/project';
import { useChatStore } from '../stores/chat';
import { useThemeStore } from '../stores/theme';
import { usePendingReview } from '../composables/usePendingReview';
import * as workspaceApi from '../api/workspace';
import type { FileChange } from '../types/api';
import Icon from './Icon.vue';

const props = defineProps<{
  path: string;
  change?: FileChange | null;
  focusLine?: number | null;
  focusTick?: number;
}>();

const emit = defineEmits<{
  (e: 'close'): void;
  (e: 'update:dirty', dirty: boolean): void;
}>();

const project = useProjectStore();
const chat = useChatStore();
const theme = useThemeStore();
const review = usePendingReview();

/** 当前文件仍待审查的变更（由路径驱动）；已保留/已撤回后为 null */
const currentReview = computed(() => review.byPath(props.path));

const content = ref('');
const dirty = ref(false);
const originalContent = ref('');
const loading = ref(false);
const saving = ref(false);
const error = ref('');
const savedAt = ref('');
const cmHost = ref<HTMLElement | null>(null);
const view = ref<EditorView | null>(null);
let syncingDoc = false;

watch(dirty, (v) => emit('update:dirty', v));

const hasDiff = computed(() => !!props.change?.diff);

/** 头部展示相对路径：目录弱化、文件名保持可读 */
const pathParts = computed(() => {
  const idx = props.path.lastIndexOf('/');
  if (idx < 0) return { dir: '', name: props.path };
  return { dir: props.path.slice(0, idx), name: props.path.slice(idx + 1) };
});

const lineCount = computed(() => (content.value ? content.value.split('\n').length : 1));

// 项目是异步加载的，等 currentProjectId 到位才读文件
watch(
  () => [props.path, project.currentProjectId] as const,
  ([path, pid]) => {
    if (path && pid) void load();
    else resetState();
  },
  { immediate: true }
);

// 变更列表点同一文件的另一个改动行 / 重复点同一行时，重新定位
watch(() => [props.focusLine, props.focusTick] as const, () => void relocate());

// 文件被外部更新（简报追问追加内容）时重新读取；有未保存改动则提示，不强行覆盖
watch(
  () => chat.fileReloadTick,
  () => {
    if (props.path !== chat.activeFilePath) return;
    if (dirty.value) {
      ElMessage.warning('文件已被更新，但当前有未保存改动；保存或重新加载后可见');
      return;
    }
    void load();
  }
);

// 有 diff 变化时重绘行装饰
watch(
  () => props.change?.diff,
  () => {
    view.value?.dispatch({ effects: diffCompartment.reconfigure(diffExtension()) });
  }
);

// 主题切换时重配高亮
watch(
  () => theme.isDark,
  () => {
    view.value?.dispatch({ effects: themeCompartment.reconfigure(themeExtension()) });
  }
);

/** 基础配色 */
const baseTheme = EditorView.theme({
  '&': { height: '100%', fontSize: 'var(--fs-xs)', backgroundColor: 'var(--bg)', color: 'var(--text)' },
  '.cm-scroller': { fontFamily: 'var(--font-mono)', lineHeight: '1.6' },
  '.cm-content': { padding: '8px 0' },
  '.cm-gutters': {
    backgroundColor: 'var(--bg)',
    color: 'var(--text-secondary)',
    borderRight: '1px solid var(--border)'
  },
  '.cm-activeLine': { backgroundColor: 'var(--surface-hover)' },
  '.cm-activeLineGutter': { backgroundColor: 'var(--surface-hover)' },
  '&.cm-focused': { outline: 'none' },
  '.cm-selectionBackground, ::selection': { backgroundColor: 'var(--primary-light) !important' },
  /** diff 行装饰：新增行浅绿背景 */
  '.cm-line.cm-line-add': { backgroundColor: 'var(--diff-add-bg)' },
  '.cm-line.cm-line-del': { backgroundColor: 'var(--diff-del-bg)', textDecoration: 'line-through', color: 'var(--text-secondary)' }
});

const themeCompartment = new Compartment();
const diffCompartment = new Compartment();

function themeExtension(): Extension {
  // oneDark 只负责语法配色；放在前面，让 baseTheme 的背景色（与侧栏一致的 --bg）生效
  return theme.isDark ? [oneDark, baseTheme] : baseTheme;
}

/**
 * 解析 unified diff，找出当前文件里的新增行（+ 开头，非 +++ 文件头）和删除行。
 * 删除行在当前文件里已经不存在了，所以只标新增行。
 * 返回 CodeMirror DecorationSet，给新增行加 cm-line-add class。
 */
// 用更简洁正确的方式实现：
function diffExtension(): Extension {
  const diff = props.change?.diff;
  if (!diff) return [];

  const addedLineNos: number[] = [];
  let newLineNo = 0;
  let inHunk = false;

  for (const raw of diff.split('\n')) {
    if (raw.startsWith('@@')) {
      const m = raw.match(/\+(\d+)/);
      newLineNo = m ? parseInt(m[1], 10) : 1;
      inHunk = true;
      continue;
    }
    if (!inHunk) continue;
    if (raw.startsWith('+++') || raw.startsWith('---')) continue;
    if (raw.startsWith('+')) {
      addedLineNos.push(newLineNo);
      newLineNo++;
    } else if (raw.startsWith('-')) {
      continue;
    } else {
      newLineNo++;
    }
  }

  if (addedLineNos.length === 0) return [];

  // EditorView.decorations.compute 返回一个 DecorationSet
  return EditorView.decorations.compute(['doc'], (state) => {
    const builder: { from: number; to: number; value: Decoration }[] = [];
    for (const ln of addedLineNos) {
      if (ln < 1 || ln > state.doc.lines) continue;
      const line = state.doc.line(ln);
      builder.push({ from: line.from, to: line.from, value: Decoration.line({ class: 'cm-line-add' }) });
    }
    return Decoration.set(builder, true);
  });
}

/** 按扩展名挑语法高亮 */
function languageFor(path: string): Extension {
  const ext = path.slice(path.lastIndexOf('.') + 1).toLowerCase();
  switch (ext) {
    case 'ts':
    case 'tsx':
    case 'jsx':
    case 'js':
    case 'mjs':
    case 'cjs':
      return javascript({ typescript: ext === 'ts' || ext === 'tsx', jsx: ext === 'tsx' || ext === 'jsx' });
    case 'java':
      return java();
    case 'html':
    case 'vue':
      return html();
    case 'css':
    case 'scss':
    case 'less':
      return css();
    case 'json':
      return json();
    case 'md':
    case 'markdown':
      return markdown();
    case 'py':
      return python();
    case 'xml':
      return xml();
    case 'sql':
      return sql();
    case 'yml':
    case 'yaml':
      return yaml();
    default:
      return [];
  }
}

onMounted(() => {
  if (!cmHost.value) return;
  view.value = new EditorView({
    state: EditorState.create({
      doc: content.value,
      extensions: [
        basicSetup,
        Prec.highest(
          keymap.of([
            indentWithTab,
            {
              key: 'Mod-s',
              run: () => {
                if (dirty.value && !saving.value) void save();
                return true;
              }
            }
          ])
        ),
        languageFor(props.path),
        themeCompartment.of(themeExtension()),
        diffCompartment.of(diffExtension()),
        EditorView.updateListener.of((update) => {
          if (update.docChanged && !syncingDoc) {
            dirty.value = true;
          }
        })
      ]
    }),
    parent: cmHost.value
  });
});

onBeforeUnmount(() => {
  view.value?.destroy();
  view.value = null;
});

/** 从后端读文件内容 */
async function load() {
  if (!project.currentProjectId || !props.path) return;
  loading.value = true;
  error.value = '';
  try {
    const text = await workspaceApi.readWorkspaceFile(project.currentProjectId, props.path);
    content.value = text;
    originalContent.value = text;
    syncingDoc = true;
    view.value?.dispatch({
      changes: { from: 0, to: view.value.state.doc.length, insert: text }
    });
    syncingDoc = false;
    dirty.value = false;
    savedAt.value = '';
    await nextTick();
    relocate();
  } catch (e: any) {
    error.value = e?.message || '读取失败';
  } finally {
    loading.value = false;
  }
}

function resetState() {
  content.value = '';
  error.value = '';
  dirty.value = false;
  savedAt.value = '';
}

async function save() {
  if (!project.currentProjectId || !props.path || saving.value || !dirty.value) return;
  saving.value = true;
  try {
    const text = view.value?.state.doc.toString() ?? '';
    await workspaceApi.writeWorkspaceFile(project.currentProjectId, props.path, text);
    content.value = text;
    originalContent.value = text;
    dirty.value = false;
    const d = new Date();
    savedAt.value = `${d.getHours().toString().padStart(2, '0')}:${d.getMinutes().toString().padStart(2, '0')}:${d.getSeconds().toString().padStart(2, '0')}`;
    ElMessage.success('已保存');
  } catch (e: any) {
    ElMessage.error(e?.message || '保存失败');
  } finally {
    saving.value = false;
  }
}

async function reload(force = false) {
  if (dirty.value && !force) {
    try {
      await ElMessageBox.confirm('当前修改还没保存，重新加载会丢掉这些改动。', '重新加载', {
        confirmButtonText: '放弃并加载',
        cancelButtonText: '取消',
        type: 'warning'
      });
    } catch {
      return;
    }
  }
  await load();
}

/** 保留当前文件的变更：成功后 diff 装饰自然消失 */
async function onAcceptChange() {
  const change = currentReview.value;
  if (!change) return;
  await review.acceptOne(change.id);
}

/** 撤回当前文件的变更：编辑器有未保存修改时先确认；新建文件直接关闭标签页 */
async function onRevertChange() {
  const change = currentReview.value;
  if (!change || change.revertUnsupportedReason) return;
  if (dirty.value) {
    try {
      await ElMessageBox.confirm('当前文件还有未保存的修改，撤回后会丢失。', '撤回文件变更', {
        confirmButtonText: '放弃修改并撤回',
        cancelButtonText: '取消',
        type: 'warning'
      });
    } catch {
      return;
    }
  }
  const ok = await review.revertOne(change);
  if (!ok) return;
  if (change.action === 'create') {
    emit('close');
    return;
  }
  dirty.value = false;
  await reload(true);
}

/** 定位到 focusLine */
async function relocate() {
  if (!props.focusLine || !view.value) return;
  await nextTick();
  const target = Math.max(1, Math.min(props.focusLine, view.value.state.doc.lines));
  const line = view.value.state.doc.line(target);
  view.value.dispatch({
    selection: { anchor: line.from },
    scrollIntoView: true
  });
  view.value.focus();
}
</script>

<style scoped>
.fe-pane {
  display: flex;
  flex-direction: column;
  flex: 1;
  min-width: 0;
  height: 100%;
  /* 直接嵌进工作台：不画边框/圆角，避免看起来像抽屉里再套一层卡片 */
  background: transparent;
  overflow: hidden;
}
/* oneDark 主题自带深色底，这里强制与编辑器背景同色 */
.fe-pane :deep(.cm-editor),
.fe-pane :deep(.cm-scroller),
.fe-pane :deep(.cm-gutters) {
  background-color: var(--bg) !important;
}
.fe-header {
  display: flex;
  align-items: center;
  justify-content: space-between;
  flex-wrap: wrap;
  gap: 4px 8px;
  padding: 6px 10px;
  border-bottom: 1px solid var(--border-subtle);
  background: var(--surface);
  flex-shrink: 0;
}
.fe-file {
  display: flex;
  align-items: center;
  gap: 6px;
  flex: 1 1 auto;
  font-size: var(--fs-sm);
  min-width: 0;
}
.fe-file-path {
  font-weight: 600;
  color: var(--text);
  font-family: var(--font-mono);
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
  max-width: 320px;
}
.fe-dir { color: var(--text-tertiary); font-weight: 500; }
.fe-dirty {
  flex-shrink: 0;
  font-size: var(--fs-xs);
  padding: 1px 5px;
  border-radius: var(--radius-xs);
  background: var(--warning-bg);
  color: var(--warning);
}
.fe-actions {
  display: flex;
  align-items: center;
  justify-content: flex-end;
  flex-wrap: wrap;
  gap: 4px;
  max-width: 100%;
  margin-left: auto;
}
/* 窄工作台（≤300px）下收紧按钮内边距，保证头部所有操作都能完整显示 */
.fe-actions .el-button {
  padding: 0 7px;
}
.fe-action,
.fe-tip-wrap {
  display: inline-flex;
  align-items: center;
}
.fe-save-text {
  margin-left: 4px;
}
.fe-actions-divider {
  width: 1px;
  height: 14px;
  margin: 0 4px;
  background: var(--border);
}
.fe-review-tag {
  display: inline-flex;
  align-items: center;
  gap: 4px;
  padding: 1px 6px;
  border-radius: var(--radius-xs);
  background: var(--warning-bg);
  color: var(--warning);
  font-size: var(--fs-xs);
  font-variant-numeric: tabular-nums;
  white-space: nowrap;
}

.fe-body {
  flex: 1;
  overflow: hidden;
  position: relative;
  background: var(--bg);
}
.fe-cm {
  height: 100%;
  width: 100%;
}
.fe-empty {
  display: flex;
  flex-direction: column;
  align-items: center;
  justify-content: center;
  height: 100%;
  gap: 8px;
  color: var(--text-secondary);
  font-size: var(--fs-sm);
}
.fe-empty p { margin: 0; }
.fe-empty-sub { font-size: var(--fs-xs); color: var(--text-tertiary); }

.fe-status {
  display: flex;
  align-items: center;
  gap: 10px;
  padding: 3px 10px;
  border-top: 1px solid var(--border-subtle);
  font-size: var(--fs-xs);
  color: var(--text-tertiary);
  font-variant-numeric: tabular-nums;
  background: var(--surface-2);
  flex-shrink: 0;
}
.fe-diff-stat {
  display: inline-flex;
  align-items: center;
  gap: 6px;
  margin-left: auto;
}
.fe-add { color: var(--success); font-weight: 600; }
.fe-del { color: var(--danger); font-weight: 600; }
.fe-diff-src { color: var(--text-tertiary); }
</style>
