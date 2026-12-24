<script setup lang="ts">
/**
 * P6-08：待审查改动卡片（任务级）。
 *
 * 只回答两件事：还有哪些文件等你处理，一键保留还是撤销。
 * - 折叠入口与输入框同高同排，批量操作常驻；
 * - 展开后在入口右侧显示文件抽屉，点整行在工作台文件标签打开；
 * - 卡片内不再内嵌 diff 抽屉，逐行改动看工作台里的编辑器即可。
 */
import { computed } from 'vue';
import { ElMessageBox } from 'element-plus';
import { useChatStore } from '../stores/chat';
import Icon from './Icon.vue';

const chat = useChatStore();

const expanded = defineModel<boolean>('expanded', { default: false });

type ReviewChange = {
  id: number;
  filePath: string;
  action: string;
  source: string;
  additions?: number | null;
  deletions?: number | null;
  turnId?: string | null;
  runId?: number | null;
  revertUnsupportedReason?: string | null;
};

const changeSet = computed(() => chat.changeSet);

/** 只把 PENDING 变更交给审查动作；已接受/已撤回不再占用卡片 */
const pendingChanges = computed<ReviewChange[]>(() => {
  if (!changeSet.value) return chat.pendingChanges;
  return changeSet.value.changes.filter((c) => c.status === 'PENDING');
});
const count = computed(() => pendingChanges.value.length);
const totalAdditions = computed(() => pendingChanges.value.reduce((sum, c) => sum + (c.additions ?? 0), 0));
const totalDeletions = computed(() => pendingChanges.value.reduce((sum, c) => sum + (c.deletions ?? 0), 0));
/** 存在不支持撤销的变更（如单文件超过 256MB 熔断）时，整批撤回会冲突，按钮置灰并给出原因 */
const unsupportedChanges = computed(() => pendingChanges.value.filter((c) => !!c.revertUnsupportedReason));
const hasUnsupported = computed(() => unsupportedChanges.value.length > 0);
const revertDisabledTitle = computed(() => {
  const first = unsupportedChanges.value[0]?.revertUnsupportedReason;
  return first ? `包含不支持撤销的变更：${first}` : '';
});

/** 没有待审查文件就不再渲染卡片，避免留一个只剩审计信息的空壳 */
const visible = computed(() => count.value > 0);

function baseName(path: string): string {
  const idx = path.lastIndexOf('/');
  return idx < 0 ? path : path.slice(idx + 1);
}

function dirName(path: string): string {
  const idx = path.lastIndexOf('/');
  return idx < 0 ? '' : path.slice(0, idx);
}

function actionIcon(action: string): string {
  if (action === 'create') return 'plus';
  if (action === 'delete') return 'trash';
  return 'file-text';
}

/** 点整行：直接在工作台的文件标签里打开，改动行会自动标色 */
function onOpen(path: string) {
  chat.openFile(path);
  expanded.value = false;
}

async function onAcceptAll() {
  if (!count.value) return;
  const ids = pendingChanges.value.map((c) => c.id);
  await chat.acceptChanges(ids);
  expanded.value = false;
}

async function onRevertAll() {
  if (hasUnsupported.value) return;
  try {
    await ElMessageBox.confirm(
      '撤销本任务中所有待审查的文件改动？文件会恢复为执行前的状态；执行后被外部修改过的文件不会被覆盖。',
      '全部撤销',
      { type: 'warning', confirmButtonText: '全部撤销', cancelButtonText: '取消' }
    );
  } catch {
    return;
  }
  const ok = await chat.revertTask();
  if (ok) expanded.value = false;
}

async function onContinueFix() {
  await chat.continueFix();
}
</script>

<template>
  <div v-if="visible" class="pfc-card" :class="{ expanded }">
    <div class="pfc-header">
      <button
        type="button"
        class="pfc-toggle"
        aria-controls="pending-change-drawer"
        :aria-expanded="expanded"
        @click="expanded = !expanded"
      >
        <Icon name="file-text" :size="15" class="pfc-file-icon" />
        <span class="pfc-title"><span class="pfc-count">{{ count }}</span> 个文件待审查</span>
        <Icon name="chevron-right" :size="12" class="pfc-chev" />
      </button>

      <div class="pfc-head-actions">
        <button v-if="changeSet?.continuePrompt" class="pfc-head-btn" @click="onContinueFix">继续修复</button>
        <button
          class="pfc-head-btn danger"
          :disabled="hasUnsupported"
          :title="hasUnsupported ? revertDisabledTitle : '撤销本任务中所有待审查的文件改动'"
          @click="onRevertAll"
        >全部撤销</button>
        <button class="pfc-head-btn primary" @click="onAcceptAll">全部保留</button>
      </div>
    </div>

    <aside v-if="expanded" id="pending-change-drawer" class="pfc-drawer" aria-label="待审查文件">
      <div class="pfc-drawer-head">
        <Icon name="file-text" :size="16" />
        <strong>{{ count }} 个文件待审查</strong>
        <span class="pfc-drawer-stats">
          <span class="pfc-add">+{{ totalAdditions }}</span>
          <span class="pfc-del">-{{ totalDeletions }}</span>
        </span>
        <button type="button" class="pfc-close" title="收起文件审查" aria-label="收起文件审查" @click="expanded = false">
          <Icon name="x" :size="14" />
        </button>
      </div>
      <div class="pfc-list">
        <button
          v-for="c in pendingChanges"
          :key="c.id"
          class="pfc-item"
          :title="c.filePath"
          @click="onOpen(c.filePath)"
        >
          <span class="pfc-item-icon"><Icon :name="actionIcon(c.action)" :size="14" /></span>
          <span class="pfc-name">{{ baseName(c.filePath) }}</span>
          <span class="pfc-path">{{ dirName(c.filePath) }}</span>
          <span
            v-if="c.revertUnsupportedReason"
            class="pfc-unsupported"
            :title="c.revertUnsupportedReason"
          >不支持撤销</span>
          <span class="pfc-stat">
            <span class="pfc-add">+{{ c.additions ?? 0 }}</span>
            <span class="pfc-del">-{{ c.deletions ?? 0 }}</span>
          </span>
        </button>
      </div>
    </aside>
  </div>
</template>

<style scoped>
.pfc-card {
  position: relative;
  display: flex;
  align-items: flex-end;
  gap: 8px;
  flex: 0 1 auto;
  min-width: 0;
  font-size: 12px;
}

.pfc-header {
  box-sizing: border-box;
  display: flex;
  flex-direction: column;
  justify-content: space-between;
  gap: 8px;
  width: max-content;
  min-width: 192px;
  max-width: 240px;
  height: 96px;
  min-height: 96px;
  padding: 10px 12px;
  border: 1px solid var(--border);
  border-radius: 16px;
  background: var(--surface);
}

.pfc-toggle {
  display: flex;
  align-items: center;
  gap: 6px;
  width: 100%;
  padding: 0;
  border: none;
  background: transparent;
  color: var(--text);
  font: inherit;
  text-align: left;
  cursor: pointer;
}

.pfc-file-icon,
.pfc-chev { flex-shrink: 0; color: var(--text-secondary); }
.pfc-chev { margin-left: auto; }
.pfc-title { font-weight: 600; white-space: nowrap; }
.pfc-count { margin-right: 2px; font-variant-numeric: tabular-nums; }
.pfc-toggle:hover .pfc-title,
.pfc-toggle:hover .pfc-chev { color: var(--primary); }
.pfc-toggle:focus-visible { outline: 2px solid var(--primary); outline-offset: 4px; }

.pfc-head-actions {
  display: flex;
  align-items: center;
  justify-content: flex-end;
  gap: 6px;
}

.pfc-head-btn {
  padding: 4px 7px;
  border: 1px solid var(--border);
  border-radius: 6px;
  background: transparent;
  color: var(--text-secondary);
  font-size: 11px;
  white-space: nowrap;
  cursor: pointer;
}
.pfc-head-btn:hover { background: var(--surface-hover); color: var(--text); }
.pfc-head-btn.danger { color: var(--danger); }
.pfc-head-btn.danger:hover { border-color: var(--danger); }
.pfc-head-btn:disabled { opacity: 0.45; cursor: not-allowed; }
.pfc-head-btn.danger:disabled:hover { border-color: var(--border); }
.pfc-head-btn.primary { border-color: var(--primary); color: var(--primary); }
.pfc-head-btn.primary:hover { background: var(--primary); color: var(--on-primary); }

.pfc-drawer {
  box-sizing: border-box;
  display: flex;
  flex: 0 1 400px;
  flex-direction: column;
  width: 400px;
  min-width: 280px;
  max-height: min(320px, 60vh);
  min-height: 0;
  overflow: hidden;
  border: 1px solid var(--border);
  border-radius: 12px;
  background: var(--surface);
  box-shadow: var(--shadow-overlay, 0 6px 20px rgb(0 0 0 / 16%));
}

.pfc-drawer-head {
  display: flex;
  align-items: center;
  gap: 8px;
  min-height: 44px;
  padding: 8px 12px;
  color: var(--text-secondary);
}
.pfc-drawer-head strong { color: var(--text); font-size: 13px; white-space: nowrap; }
.pfc-drawer-stats { display: inline-flex; gap: 6px; margin-left: auto; font-variant-numeric: tabular-nums; }
.pfc-close {
  display: inline-flex;
  align-items: center;
  justify-content: center;
  width: 28px;
  height: 28px;
  padding: 0;
  border: none;
  border-radius: 6px;
  background: transparent;
  color: var(--text-secondary);
  cursor: pointer;
}
.pfc-close:hover { background: var(--surface-hover); color: var(--text); }

.pfc-list { flex: 0 1 auto; min-height: 0; overflow-y: auto; border-top: 1px solid var(--border); }
.pfc-item {
  display: grid;
  grid-template-columns: 18px minmax(80px, max-content) minmax(0, 1fr) auto auto;
  align-items: center;
  gap: 8px;
  width: 100%;
  min-height: 42px;
  padding: 7px 12px;
  border: none;
  border-bottom: 1px solid var(--border);
  background: transparent;
  color: var(--text);
  font: inherit;
  text-align: left;
  cursor: pointer;
}
.pfc-item:last-child { border-bottom: none; }
.pfc-item:hover { background: var(--surface-hover); }
.pfc-item-icon { display: inline-flex; color: var(--text-secondary); }
.pfc-name { overflow: hidden; font-weight: 600; text-overflow: ellipsis; white-space: nowrap; }
.pfc-path { min-width: 0; overflow: hidden; color: var(--text-tertiary); text-overflow: ellipsis; white-space: nowrap; }
.pfc-unsupported {
  padding: 1px 6px;
  border: 1px solid var(--danger);
  border-radius: 999px;
  color: var(--danger);
  font-size: 10px;
  white-space: nowrap;
  cursor: help;
}
.pfc-stat { display: inline-flex; gap: 6px; font-variant-numeric: tabular-nums; white-space: nowrap; }
.pfc-add { color: var(--success); }
.pfc-del { color: var(--danger); }

@media (max-width: 1100px) {
  .pfc-drawer {
    position: absolute;
    left: 0;
    bottom: calc(100% + 8px);
    z-index: 50;
    width: min(400px, calc(100vw - 32px));
    max-width: none;
  }
}

@media (max-width: 600px) {
  .pfc-header { min-width: 146px; padding: 10px; }
  .pfc-file-icon,
  .pfc-chev { display: none; }
  .pfc-head-btn { padding: 4px 6px; }
  .pfc-drawer {
    position: fixed;
    left: 12px;
    right: 12px;
    bottom: 118px;
    width: auto;
    max-height: min(340px, 55vh);
  }
}
</style>
