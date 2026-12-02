<template>
  <div class="explorer">
    <aside class="ex-side">
      <WorkspaceFileTree
        :project-id="projectId"
        :workspace-path="workspacePath"
        :active-path="selected?.relativePath ?? null"
        @select-file="openFile"
        @open-in-editor="onOpenInEditor"
        @show-chain="showFileChain"
        @open-settings="emit('open-settings')"
      />
    </aside>

    <section class="ex-main">
      <div class="ex-preview">
        <div class="ex-preview-head">
          <Icon name="file-text" :size="13" />
          <span class="ex-path" :title="selected?.relativePath">
            {{ selected?.relativePath || '未选择文件' }}
          </span>
          <span v-if="selected" class="ex-size">{{ formatSize(selected.size) }}</span>
          <button v-if="selected" class="ex-btn" @click="onOpenInEditor">在编辑器中打开</button>
        </div>

        <div class="ex-preview-body" @contextmenu.prevent="onPreviewContextMenu">
          <div v-if="!selected" class="ex-state">
            <Icon name="file-text" :size="18" />
            <p>点击左侧文件查看内容</p>
            <p class="ex-state-sub">右键类文件查看调用链路；选中方法名右键也能看链路</p>
          </div>
          <div v-else-if="loading" class="ex-state">
            <Icon name="refresh" :size="18" class="spinning" />
            <p>正在读取文件…</p>
          </div>
          <div v-else-if="error" class="ex-state">
            <Icon name="alert" :size="18" />
            <p>{{ error }}</p>
          </div>
          <template v-else>
            <div class="ex-code">
              <div v-for="(line, index) in visibleLines" :key="index" class="ex-line">
                <span class="ex-ln">{{ index + 1 }}</span>
                <span class="ex-text">{{ line || ' ' }}</span>
              </div>
            </div>
            <p v-if="lines.length > visibleLines.length" class="ex-more">
              文件较大，仅展示前 {{ visibleLines.length }} 行
            </p>
          </template>
        </div>
      </div>

      <div v-if="chainTarget" class="ex-chain">
        <div class="ex-chain-head">
          <Icon name="network" :size="13" />
          <span class="ex-chain-title" :title="chainTitle">{{ chainTitle }}</span>
          <span v-if="chain" class="ex-chain-meta">
            {{ chain.nodes.length }} 个方法 · {{ chain.stats.boundaryHits }} 个 DB 边界
          </span>
          <span v-if="chain?.truncated" class="ex-chain-warn">已达上限</span>
          <label class="ex-chain-depth">
            深度
            <select v-model.number="depth">
              <option :value="4">4</option>
              <option :value="6">6</option>
              <option :value="8">8</option>
              <option :value="12">12</option>
            </select>
          </label>
          <button class="ex-btn" title="收起链路" @click="closeChain">收起</button>
        </div>
        <div v-if="chainLoading" class="ex-state"><Icon name="refresh" :size="16" class="spinning" /><p>正在追踪链路…</p></div>
        <div v-else-if="chainError" class="ex-state"><Icon name="alert" :size="16" /><p>{{ chainError }}</p></div>
        <div v-else-if="!chain || !chain.nodes.length" class="ex-state">
          <Icon name="network" :size="16" />
          <p>没有可展开的调用</p>
        </div>
        <ChainGraph v-else :nodes="chain.nodes" :edges="chain.edges" />
      </div>
      <div v-else class="ex-hint">
        右键左侧类文件可查看该类链路；在代码里选中方法名右键可查看该方法链路
      </div>
    </section>

    <!-- 代码区右键菜单：选中方法名时给出「显示链路」 -->
    <div
      v-if="previewMenu"
      class="ex-menu"
      :style="{ left: previewMenu.x + 'px', top: previewMenu.y + 'px' }"
      @mousedown.stop
    >
      <button v-if="previewMenu.method" class="ex-menu-item" @click="onPreviewMenu('chain')">
        显示链路：{{ previewMenu.method }}
      </button>
      <button class="ex-menu-item" @click="onPreviewMenu('editor')">在编辑器中打开</button>
    </div>
  </div>
</template>

<script setup lang="ts">
import { computed, onBeforeUnmount, onMounted, ref, watch } from 'vue';
import * as workspaceApi from '../api/workspace';
import * as architectureApi from '../api/architecture';
import type { ArchitectureFileChain } from '../api/architecture';
import type { FileNode } from '../types/api';
import ChainGraph from './ChainGraph.vue';
import Icon from './Icon.vue';
import WorkspaceFileTree from './WorkspaceFileTree.vue';

const props = defineProps<{
  projectId: number | null;
  workspacePath?: string;
}>();

const emit = defineEmits<{
  (e: 'open-in-editor', path: string): void;
  (e: 'open-settings'): void;
}>();

/** 预览渲染上限：再大的文件也只铺这么多行，避免一次塞进几万个 DOM 节点 */
const RENDER_LIMIT = 4000;

const selected = ref<FileNode | null>(null);
const content = ref('');
const loading = ref(false);
const error = ref('');

const lines = computed(() => (content.value ? content.value.split('\n') : []));
const visibleLines = computed(() => lines.value.slice(0, RENDER_LIMIT));
const isJava = computed(() => !!selected.value?.name.endsWith('.java'));

const chainTarget = ref<{ file: string; method?: string; label: string } | null>(null);
const chain = ref<ArchitectureFileChain | null>(null);
const chainLoading = ref(false);
const chainError = ref('');
const depth = ref(8);

const chainTitle = computed(() => {
  const target = chainTarget.value;
  if (!target) return '';
  const name = chain.value?.typeName || target.label;
  return target.method ? `${name} # ${target.method}` : `${name} · 链路`;
});

async function openFile(node: FileNode) {
  if (!props.projectId) return;
  selected.value = node;
  closeChain();
  loading.value = true;
  error.value = '';
  content.value = '';
  try {
    content.value = await workspaceApi.readWorkspaceFile(props.projectId, node.relativePath);
  } catch (e) {
    error.value = e instanceof Error ? e.message : String(e);
  } finally {
    loading.value = false;
  }
}

function onOpenInEditor() {
  if (selected.value) emit('open-in-editor', selected.value.relativePath);
}

function showFileChain(node: FileNode) {
  if (!node.name.endsWith('.java')) return;
  if (selected.value?.relativePath !== node.relativePath) void openFile(node);
  chainTarget.value = { file: node.relativePath, label: node.name };
  void loadChain();
}

function showMethodChain(name: string) {
  const file = selected.value;
  if (!file) return;
  chainTarget.value = { file: file.relativePath, method: name, label: file.name };
  void loadChain();
}

function closeChain() {
  chainTarget.value = null;
  chain.value = null;
  chainError.value = '';
}

async function loadChain() {
  const target = chainTarget.value;
  if (!target || !props.projectId) return;
  chainLoading.value = true;
  chainError.value = '';
  try {
    chain.value = await architectureApi.getArchitectureFileChain(props.projectId, target.file, {
      method: target.method,
      depth: depth.value
    });
  } catch (e) {
    chain.value = null;
    chainError.value = e instanceof Error ? e.message : String(e);
  } finally {
    chainLoading.value = false;
  }
}

watch(depth, () => {
  if (chainTarget.value) void loadChain();
});

// ——— 代码区右键菜单 ———
const previewMenu = ref<{ x: number; y: number; method: string | null } | null>(null);

function onPreviewContextMenu(event: MouseEvent) {
  if (!selected.value) return;
  const picked = (window.getSelection()?.toString() ?? '').trim();
  const method = isJava.value && /^[A-Za-z_$][\w$]*$/.test(picked) ? picked : null;
  previewMenu.value = {
    x: Math.max(4, Math.min(event.clientX, window.innerWidth - 200)),
    y: Math.max(4, Math.min(event.clientY, window.innerHeight - 90)),
    method
  };
}

function onPreviewMenu(command: string) {
  const menu = previewMenu.value;
  previewMenu.value = null;
  if (!menu) return;
  if (command === 'chain' && menu.method) showMethodChain(menu.method);
  else if (command === 'editor') onOpenInEditor();
}

function closePreviewMenu() {
  previewMenu.value = null;
}

onMounted(() => {
  window.addEventListener('click', closePreviewMenu);
  window.addEventListener('resize', closePreviewMenu);
  window.addEventListener('keydown', onMenuKeydown);
});

onBeforeUnmount(() => {
  window.removeEventListener('click', closePreviewMenu);
  window.removeEventListener('resize', closePreviewMenu);
  window.removeEventListener('keydown', onMenuKeydown);
});

function onMenuKeydown(event: KeyboardEvent) {
  if (event.key === 'Escape') closePreviewMenu();
}

function formatSize(bytes: number): string {
  if (bytes < 1024) return bytes + ' B';
  if (bytes < 1024 * 1024) return (bytes / 1024).toFixed(1) + ' KB';
  return (bytes / 1024 / 1024).toFixed(1) + ' MB';
}
</script>

<style scoped>
.explorer {
  display: flex;
  flex: 1;
  min-height: 0;
  overflow: hidden;
  /* 按悬浮窗自身宽度（而不是视口）做响应式：窗口拖小后按钮不会互相挤错位 */
  container-type: inline-size;
}

.ex-side {
  width: clamp(188px, 28%, 296px);
  flex-shrink: 0;
  display: flex;
  min-height: 0;
  border-right: 1px solid var(--border);
  overflow: hidden;
}

.ex-main {
  flex: 1;
  min-width: 0;
  display: flex;
  flex-direction: column;
  min-height: 0;
}

.ex-preview {
  flex: 1;
  min-height: 0;
  display: flex;
  flex-direction: column;
}

.ex-preview-head {
  display: flex;
  align-items: center;
  gap: 8px;
  padding: 6px 12px;
  border-bottom: 1px solid var(--border);
  color: var(--text-secondary);
  font-size: var(--fs-xs);
  flex-shrink: 0;
  overflow: hidden;
}

.ex-path {
  flex: 1 1 auto;
  min-width: 0;
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
  color: var(--text);
}

.ex-size { flex-shrink: 0; opacity: 0.7; }

.ex-btn {
  flex-shrink: 0;
  white-space: nowrap;
  padding: 3px 9px;
  font-size: var(--fs-xs);
  color: var(--primary);
  background: var(--surface);
  border: 1px solid var(--border);
  border-radius: var(--radius-sm);
  cursor: pointer;
}

.ex-btn:hover { background: var(--surface-hover); }

.ex-preview-body {
  flex: 1;
  min-height: 0;
  overflow: auto;
}

.ex-code {
  padding: 8px 0 16px;
  font-family: ui-monospace, SFMono-Regular, Menlo, Consolas, monospace;
  font-size: 12px;
  line-height: 18px;
}

.ex-line { display: flex; }
.ex-line:hover { background: var(--surface-hover); }

.ex-ln {
  width: 46px;
  flex-shrink: 0;
  padding-right: 12px;
  text-align: right;
  color: var(--text-secondary);
  opacity: 0.55;
  user-select: none;
}

.ex-text {
  flex: 1;
  white-space: pre;
  color: var(--text);
}

.ex-more {
  padding: 0 16px 16px;
  margin: 0;
  font-size: var(--fs-xs);
  color: var(--text-secondary);
}

.ex-state {
  display: flex;
  flex-direction: column;
  align-items: center;
  justify-content: center;
  gap: 6px;
  height: 100%;
  min-height: 120px;
  color: var(--text-secondary);
  font-size: var(--fs-sm);
  text-align: center;
}

.ex-state p { margin: 0; }
.ex-state-sub { font-size: var(--fs-xs); opacity: 0.7; }

.ex-hint {
  flex-shrink: 0;
  padding: 8px 12px;
  border-top: 1px solid var(--border);
  font-size: var(--fs-xs);
  color: var(--text-secondary);
  opacity: 0.75;
}

.ex-chain {
  height: 46%;
  min-height: 0;
  flex-shrink: 0;
  display: flex;
  flex-direction: column;
  border-top: 1px solid var(--border);
}

.ex-chain-head {
  display: flex;
  align-items: center;
  gap: 8px;
  padding: 6px 12px;
  border-bottom: 1px solid var(--border);
  font-size: var(--fs-xs);
  color: var(--text-secondary);
  flex-shrink: 0;
  overflow: hidden;
}

.ex-chain-title {
  flex: 0 1 auto;
  min-width: 0;
  color: var(--text);
  font-weight: 500;
  max-width: 42%;
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
}

.ex-chain-meta {
  flex: 0 1 auto;
  min-width: 0;
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
  opacity: 0.8;
}

.ex-chain-warn {
  flex-shrink: 0;
  color: var(--warning);
  white-space: nowrap;
}

.ex-chain-depth {
  flex-shrink: 0;
  margin-left: auto;
  display: flex;
  align-items: center;
  gap: 4px;
  white-space: nowrap;
}

.ex-chain-depth select {
  font-size: var(--fs-xs);
  color: var(--text);
  background: var(--surface);
  border: 1px solid var(--border);
  border-radius: 5px;
  padding: 1px 3px;
}

.ex-menu {
  position: fixed;
  z-index: 4000;
  min-width: 168px;
  padding: 4px;
  background: var(--surface);
  border: 1px solid var(--border);
  border-radius: 8px;
  box-shadow: 0 12px 30px rgb(0 0 0 / 24%);
}

.ex-menu-item {
  display: block;
  width: 100%;
  text-align: left;
  padding: 6px 10px;
  border: 0;
  border-radius: 5px;
  background: none;
  color: var(--text);
  font-size: var(--fs-sm);
  cursor: pointer;
}

.ex-menu-item:hover { background: var(--surface-hover); }

/* 悬浮窗变窄时先收起次要信息，保证标题、深度与按钮始终在同一行 */
@container (max-width: 720px) {
  .ex-chain-meta { display: none; }
}

@container (max-width: 580px) {
  .ex-size { display: none; }
  .ex-chain-title { max-width: 56%; }
}
</style>
