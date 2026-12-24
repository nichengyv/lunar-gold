<script setup lang="ts">
/**
 * M3 第三阶段：未完成文件写入（WAL）恢复提示。
 *
 * 启动或进入会话时拉取未完成 WAL，由用户显式选择 回滚 / 继续 / 忽略；
 * 后端只检测不静默修改文件，前端也不自动选择任何动作。
 */
import { onMounted, ref } from 'vue';
import { ElMessage } from 'element-plus';
import {
  fetchPendingFileWal,
  resolveFileWal,
  type FileWalEntry,
  type FileWalResolveAction
} from '../api/fileWal';

const entries = ref<FileWalEntry[]>([]);
const busy = ref('');

onMounted(() => {
  void load();
});

async function load() {
  try {
    entries.value = await fetchPendingFileWal();
  } catch {
    // 未登录/离线时不打扰主界面
  }
}

function actionLabel(action: string): string {
  if (action === 'create') return '新建';
  if (action === 'delete') return '删除';
  return '修改';
}

function shortHash(hash?: string | null): string {
  if (!hash) return '—';
  return hash.slice(0, 8);
}

async function resolve(entry: FileWalEntry, action: FileWalResolveAction) {
  if (busy.value) return;
  busy.value = `${entry.id}:${action}`;
  try {
    const result = await resolveFileWal(entry.id, entry.projectId, action);
    if (!result.ok) {
      ElMessage.error(result.message || '处理失败');
      return;
    }
    ElMessage.success(result.message || '已处理');
    entries.value = entries.value.filter((item) => item.id !== entry.id);
  } catch (error: any) {
    ElMessage.error(error?.message || '处理失败');
  } finally {
    busy.value = '';
  }
}
</script>

<template>
  <section v-if="entries.length" class="wal-banner" role="alert" aria-label="未完成文件写入恢复">
    <div class="wal-head">
      <span class="wal-dot" aria-hidden="true"></span>
      <div>
        <strong>发现 {{ entries.length }} 条未完成的文件写入</strong>
        <p>上次写入可能在完成前异常中断。请选择如何处理，系统不会自动修改你的文件。</p>
      </div>
    </div>
    <ul class="wal-list">
      <li v-for="entry in entries" :key="entry.id" class="wal-item" :data-wal-id="entry.id">
        <div class="wal-info">
          <div class="wal-path">
            <span class="wal-action">{{ actionLabel(entry.action) }}</span>
            <span class="wal-file" :title="entry.filePath">{{ entry.filePath }}</span>
          </div>
          <div class="wal-meta">
            {{ entry.source }} · 编辑前 {{ shortHash(entry.oldHash) }} → 预期 {{ shortHash(entry.newHash) }}
          </div>
        </div>
        <div class="wal-actions">
          <button
            type="button"
            class="wal-btn danger"
            :disabled="!!busy"
            data-action="ROLLBACK"
            @click="resolve(entry, 'ROLLBACK')"
          >回滚</button>
          <button
            type="button"
            class="wal-btn primary"
            :disabled="!!busy"
            data-action="CONTINUE"
            @click="resolve(entry, 'CONTINUE')"
          >继续</button>
          <button
            type="button"
            class="wal-btn"
            :disabled="!!busy"
            data-action="IGNORE"
            @click="resolve(entry, 'IGNORE')"
          >忽略</button>
        </div>
      </li>
    </ul>
    <p class="wal-hint">回滚：恢复编辑前内容；继续：保留当前磁盘状态；忽略：不改文件，仅关闭提示。</p>
  </section>
</template>

<style scoped>
.wal-banner {
  position: fixed;
  top: 16px;
  left: 50%;
  z-index: 1200;
  width: min(760px, calc(100vw - 32px));
  transform: translateX(-50%);
  padding: 14px 16px;
  border: 1px solid #e6a23c;
  border-radius: 12px;
  background: var(--surface, #fff);
  box-shadow: 0 8px 28px rgba(0, 0, 0, 0.16);
  font-size: 13px;
  color: var(--text, #1f2328);
}

.wal-head {
  display: flex;
  gap: 10px;
  align-items: flex-start;
}

.wal-dot {
  flex-shrink: 0;
  width: 10px;
  height: 10px;
  margin-top: 4px;
  border-radius: 50%;
  background: #e6a23c;
}

.wal-head p {
  margin: 2px 0 0;
  color: var(--text-secondary, #667085);
  font-size: 12px;
}

.wal-list {
  list-style: none;
  margin: 10px 0 0;
  padding: 0;
  max-height: 240px;
  overflow: auto;
}

.wal-item {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 12px;
  padding: 8px 0;
  border-top: 1px solid var(--border, #eaecf0);
}

.wal-info {
  min-width: 0;
}

.wal-path {
  display: flex;
  align-items: center;
  gap: 6px;
  font-weight: 600;
}

.wal-action {
  flex-shrink: 0;
  padding: 1px 6px;
  border-radius: 4px;
  background: rgba(230, 162, 60, 0.16);
  color: #b88230;
  font-size: 11px;
}

.wal-file {
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
}

.wal-meta {
  margin-top: 2px;
  color: var(--text-secondary, #667085);
  font-size: 11px;
}

.wal-actions {
  display: flex;
  flex-shrink: 0;
  gap: 6px;
}

.wal-btn {
  padding: 4px 10px;
  border: 1px solid var(--border, #d0d5dd);
  border-radius: 6px;
  background: transparent;
  color: var(--text, #1f2328);
  font: inherit;
  cursor: pointer;
}

.wal-btn:hover:not(:disabled) {
  border-color: var(--primary, #4f6ef7);
  color: var(--primary, #4f6ef7);
}

.wal-btn:disabled {
  opacity: 0.55;
  cursor: not-allowed;
}

.wal-btn.danger:hover:not(:disabled) {
  border-color: #d92d20;
  color: #d92d20;
}

.wal-btn.primary {
  border-color: var(--primary, #4f6ef7);
  color: var(--primary, #4f6ef7);
}

.wal-hint {
  margin: 8px 0 0;
  color: var(--text-secondary, #667085);
  font-size: 11px;
}
</style>
