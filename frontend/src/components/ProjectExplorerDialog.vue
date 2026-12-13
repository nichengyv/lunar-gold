<template>
  <Teleport to="body">
    <!-- 非模态悬浮窗：不铺遮罩，开着的编辑器和页面照常可点，可拖到不挡视线的地方 -->
    <div v-if="open" class="explorer-modal" :style="panelStyle" role="dialog" aria-label="项目资源管理器">
      <div class="explorer-modal-head" @pointerdown="onDragStart">
        <Icon name="folder" :size="14" />
        <span class="explorer-modal-title">项目资源管理器</span>
        <span class="explorer-modal-sub" :title="workspacePath">{{ workspacePath }}</span>
        <span class="explorer-modal-hint">按住标题拖动</span>
        <button class="explorer-modal-close" title="关闭" aria-label="关闭" @click="close">
          <Icon name="x" :size="14" />
        </button>
      </div>
      <div class="explorer-modal-body">
        <ProjectExplorerPanel
          :project-id="projectId"
          :workspace-path="workspacePath"
          @open-in-editor="(path) => emit('open-in-editor', path)"
          @file-updated="(path) => emit('file-updated', path)"
          @open-settings="emit('open-settings')"
        />
      </div>
    </div>
  </Teleport>
</template>

<script setup lang="ts">
import { computed, onBeforeUnmount, ref, watch } from 'vue';
import Icon from './Icon.vue';
import ProjectExplorerPanel from './ProjectExplorerPanel.vue';

const props = defineProps<{
  open: boolean;
  projectId: number | null;
  workspacePath?: string;
}>();

const emit = defineEmits<{
  (e: 'close'): void;
  (e: 'open-in-editor', path: string): void;
  (e: 'file-updated', path: string): void;
  (e: 'open-settings'): void;
}>();

const x = ref(0);
const y = ref(0);
const width = ref(1180);
const height = ref(760);

const panelStyle = computed(() => ({
  left: `${x.value}px`,
  top: `${y.value}px`,
  width: `${width.value}px`,
  height: `${height.value}px`
}));

/**
 * 默认停在左侧栏右边、只占约七成高度：
 * 右侧留给工作台编辑器，底部留给输入框，打开这个窗也不耽误别处操作。
 */
function resetPosition() {
  width.value = Math.max(560, Math.min(920, Math.round(window.innerWidth * 0.58)));
  height.value = Math.max(420, Math.min(680, Math.round(window.innerHeight * 0.7)));
  const sidebar = document.querySelector('.sidebar')?.getBoundingClientRect();
  const left = sidebar && sidebar.right > 0 && sidebar.width > 80 ? sidebar.right + 12 : 24;
  x.value = Math.max(16, Math.min(left, window.innerWidth - width.value - 16));
  y.value = 56;
}

let dragStart: { px: number; py: number; x: number; y: number } | null = null;

function onDragStart(event: PointerEvent) {
  if ((event.target as HTMLElement).closest('button')) return;
  dragStart = { px: event.clientX, py: event.clientY, x: x.value, y: y.value };
  window.addEventListener('pointermove', onDragMove);
  window.addEventListener('pointerup', onDragEnd);
}

function onDragMove(event: PointerEvent) {
  if (!dragStart) return;
  const nextX = dragStart.x + event.clientX - dragStart.px;
  const nextY = dragStart.y + event.clientY - dragStart.py;
  const maxX = window.innerWidth - 120;
  const maxY = window.innerHeight - 60;
  x.value = Math.min(maxX, Math.max(8 - width.value + 120, nextX));
  y.value = Math.min(maxY, Math.max(0, nextY));
}

function onDragEnd() {
  dragStart = null;
  window.removeEventListener('pointermove', onDragMove);
  window.removeEventListener('pointerup', onDragEnd);
}

function onKeydown(event: KeyboardEvent) {
  if (event.key === 'Escape') close();
}

function close() {
  emit('close');
}

function bindKeys(bind: boolean) {
  if (bind) window.addEventListener('keydown', onKeydown);
  else window.removeEventListener('keydown', onKeydown);
}

watch(
  () => props.open,
  (open) => {
    bindKeys(open);
    if (open) resetPosition();
  },
  { immediate: true }
);

onBeforeUnmount(() => {
  bindKeys(false);
  onDragEnd();
});
</script>

<style scoped>
.explorer-modal {
  position: fixed;
  z-index: 3000;
  display: flex;
  flex-direction: column;
  min-width: 520px;
  min-height: 360px;
  background: var(--surface);
  border: 1px solid var(--border);
  border-radius: 10px;
  box-shadow: 0 18px 48px rgb(0 0 0 / 28%);
  overflow: hidden;
}

.explorer-modal-head {
  display: flex;
  align-items: center;
  gap: 6px;
  padding: 8px 10px;
  border-bottom: 1px solid var(--border);
  background: var(--surface-hover);
  cursor: grab;
  user-select: none;
  flex-shrink: 0;
  color: var(--text);
}

.explorer-modal-head:active { cursor: grabbing; }

.explorer-modal-title {
  flex-shrink: 0;
  font-size: var(--fs-sm);
  font-weight: 600;
}

.explorer-modal-sub {
  flex: 0 1 auto;
  min-width: 0;
  font-size: var(--fs-xs);
  color: var(--text-secondary);
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
  max-width: 46%;
}

.explorer-modal-hint {
  flex-shrink: 0;
  font-size: var(--fs-xs);
  color: var(--text-secondary);
  opacity: 0.7;
  margin-left: auto;
  white-space: nowrap;
}

/* 窗口不宽时不显示拖动提示，把位置让给标题与路径 */
@media (max-width: 900px) {
  .explorer-modal-hint { display: none; }
}

.explorer-modal-close {
  display: inline-flex;
  align-items: center;
  justify-content: center;
  width: 22px;
  height: 22px;
  border: 0;
  border-radius: var(--radius-sm);
  background: none;
  color: var(--text-secondary);
  cursor: pointer;
}

.explorer-modal-close:hover {
  background: var(--surface);
  color: var(--text);
}

.explorer-modal-body {
  flex: 1;
  min-height: 0;
  display: flex;
  flex-direction: column;
}

.explorer-modal-body > * {
  flex: 1;
  min-height: 0;
}
</style>
