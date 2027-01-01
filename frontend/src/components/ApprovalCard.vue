<script setup lang="ts">
/**
 * 危险工具审批卡片。
 *
 * 参考 Claude Code / Cursor 的单行确认条：默认只回答「做什么、动哪个目标」，
 * 右侧直接给「拒绝 / 允许 / 更多」；完整命令、diff、沙箱说明与可撤回边界全部收进详情，
 * 需要细看时再展开，避免审批卡片本身变成一块横幅。
 */
import { computed, nextTick, onBeforeUnmount, onMounted, ref, watch } from 'vue';
import { ElMessage } from 'element-plus';
import { useChatStore } from '../stores/chat';
import type { PendingApproval } from '../types/api';
import type { ApprovalPreview } from '../types/chat';
import { copyToClipboard } from '../utils/format';

const props = defineProps<{
  approval: PendingApproval;
  /** P5-10-2：多项队列里的当前卡片，显示明确选中态 */
  selected?: boolean;
  /** 队列只有一张卡或多张里的当前选中卡：允许按钮使用实心主操作 */
  primaryAction?: boolean;
}>();
const emit = defineEmits<{ (e: 'select'): void }>();
const chat = useChatStore();

/** 详情默认折叠：卡片上只给摘要 */
const expanded = ref(false);
/** 文件摘要行：用于判断长路径是否被省略，避免详情里重复展示同一路径 */
const fileTargetEl = ref<HTMLElement | null>(null);
const pathTruncated = ref(false);
const commandCopied = ref(false);
let autoDismissTimer: number | undefined;
let copyResetTimer: number | undefined;

const isResolved = computed(() => props.approval.resolved !== undefined);
const preview = computed<ApprovalPreview | undefined>(() => props.approval.preview);

const riskLabel = computed(() => {
  if (props.approval.risk === 'DESTRUCTIVE') return '递归删除';
  if (props.approval.risk === 'EXECUTE') return '执行命令';
  if (preview.value?.kind === 'delete') return '删除文件';
  return props.approval.tool === 'edit_file' ? '修改文件' : '写入文件';
});

/** 路径拆成「目录 + 文件名」，文件名保持完整可读 */
const pathParts = computed(() => {
  const p = preview.value?.path ?? '';
  const idx = p.lastIndexOf('/');
  if (idx < 0) return { dir: '', name: p };
  return { dir: p.slice(0, idx), name: p.slice(idx + 1) };
});

const hasStats = computed(() => (preview.value?.additions ?? 0) > 0 || (preview.value?.deletions ?? 0) > 0);
const isFilePreview = computed(
  () => preview.value?.kind === 'write' || preview.value?.kind === 'edit' || preview.value?.kind === 'delete'
);
const canExpand = computed(() => !isResolved.value && !!preview.value);

/** P5-10-4：读屏名称只保留动作与目标，不把整段 diff 读出来 */
const cardLabel = computed(() => {
  const prefix = isResolved.value
    ? props.approval.resolved === 'APPROVE'
      ? '已批准'
      : '已拒绝'
    : '待审批';
  const target =
    preview.value?.kind === 'command'
      ? preview.value.command || '空命令'
      : preview.value?.path || riskLabel.value;
  return `${prefix}：${target}`;
});

/** diff 逐行分类，仅在展开时渲染；不向用户暴露裸 unified diff 的 @@ 符号 */
const diffLines = computed(() => {
  const text = preview.value?.diff;
  if (!text) return [] as { type: string; text: string }[];
  const isNewFile = !!preview.value?.newFile;
  return text
    .split('\n')
    .filter((line, idx, arr) => !(line === '' && idx === arr.length - 1))
    .filter((line) => !(isNewFile && line.startsWith('@@')))
    .map((line) => {
      if (line.startsWith('@@')) {
        const m = line.match(/^@@\s+-\d+(?:,\d+)?\s+\+(\d+)(?:,\d+)?\s+@@/);
        return { type: 'hunk', text: m ? `第 ${m[1]} 行起` : '改动片段' };
      }
      if (line.startsWith('+')) return { type: 'add', text: line.replace(/^\+ ?/, '') };
      if (line.startsWith('-')) return { type: 'del', text: line.replace(/^- ?/, '') };
      if (line.startsWith('…')) return { type: 'note', text: line };
      return { type: 'ctx', text: line };
    });
});

const resultLabel = computed(() => {
  if (!isResolved.value) return '';
  return props.approval.resolved === 'APPROVE' ? '已批准' : '已拒绝';
});

/** resolved 后 3 秒自动 dismiss，避免数组堆积挡下一张卡片 */
function scheduleAutoDismiss() {
  if (autoDismissTimer) return;
  autoDismissTimer = window.setTimeout(() => {
    chat.dismissApproval(props.approval.approvalId);
    autoDismissTimer = undefined;
  }, 3000);
}

/** 更多菜单只保留低频的「本会话总是允许」 */
function onMoreCommand(command: string | number | object) {
  if (command === 'remember') respond('APPROVE', true);
}

function updatePathTruncation() {
  const el = fileTargetEl.value;
  pathTruncated.value = !!el && el.scrollWidth > el.clientWidth + 1;
}

function toggleExpanded() {
  if (!canExpand.value) return;
  expanded.value = !expanded.value;
  if (expanded.value) void nextTick(updatePathTruncation);
}

watch(
  () => preview.value?.path,
  () => {
    if (expanded.value) void nextTick(updatePathTruncation);
  }
);

watch(
  () => props.approval.resolved,
  (val) => {
    if (val !== undefined) {
      expanded.value = false;
      scheduleAutoDismiss();
    }
  }
);

function onWindowResize() {
  if (expanded.value) updatePathTruncation();
}

onMounted(() => {
  if (isResolved.value) scheduleAutoDismiss();
  window.addEventListener('resize', onWindowResize);
});

onBeforeUnmount(() => {
  if (autoDismissTimer) window.clearTimeout(autoDismissTimer);
  if (copyResetTimer) window.clearTimeout(copyResetTimer);
  window.removeEventListener('resize', onWindowResize);
});

async function copyCommand() {
  const command = preview.value?.command;
  if (!command) return;
  try {
    await copyToClipboard(command);
    commandCopied.value = true;
    if (copyResetTimer) window.clearTimeout(copyResetTimer);
    copyResetTimer = window.setTimeout(() => {
      commandCopied.value = false;
      copyResetTimer = undefined;
    }, 2000);
  } catch {
    ElMessage.error('复制失败，请手动复制完整命令');
  }
}

function respond(decision: 'APPROVE' | 'REJECT', remember = false) {
  if (isResolved.value) return;
  chat.respondApproval(props.approval.approvalId, decision, remember);
}

function close() {
  chat.dismissApproval(props.approval.approvalId);
}
</script>

<template>
  <div
    class="approval-card"
    :class="{ resolved: isResolved, selected: selected && !isResolved, expanded, destructive: !isResolved && approval.risk === 'DESTRUCTIVE' }"
    role="group"
    :aria-label="cardLabel"
    @click="emit('select')"
  >
    <div class="approval-row">
      <Icon
        :name="isResolved ? (approval.resolved === 'APPROVE' ? 'check-circle' : 'x-circle') : 'shield'"
        :size="14"
        class="approval-icon"
        :class="{ 'is-destructive': !isResolved && approval.risk === 'DESTRUCTIVE' }"
      />
      <span class="approval-action">{{ riskLabel }}</span>

      <!-- 命令：单行摘要，点击或在详情里看完整命令 -->
      <button
        v-if="preview?.kind === 'command'"
        type="button"
        class="approval-target approval-cmd"
        :title="preview.command || '空命令'"
        @click.stop="toggleExpanded"
      >
        {{ preview.command || '（空命令）' }}
      </button>

      <!-- 文件：目录 + 文件名 + 增删行数；完整路径与 diff 在详情里 -->
      <button
        v-else-if="isFilePreview"
        ref="fileTargetEl"
        type="button"
        class="approval-target approval-file"
        :title="preview?.path || ''"
        @click.stop="toggleExpanded"
      >
        <Icon :name="preview?.kind === 'delete' ? 'trash' : 'file'" :size="12" class="file-icon" />
        <span v-if="pathParts.dir" class="file-dir">{{ pathParts.dir }}/</span>
        <span class="file-name">{{ pathParts.name || '（未提供路径）' }}</span>
        <span v-if="preview?.newFile" class="badge new">新建</span>
        <span v-if="hasStats" class="badge add">+{{ preview?.additions ?? 0 }}</span>
        <span v-if="hasStats" class="badge del">−{{ preview?.deletions ?? 0 }}</span>
      </button>

      <span v-else class="approval-target is-plain">{{ preview?.note || '工具参数无法解析' }}</span>

      <span class="approval-fill"></span>

      <template v-if="!isResolved">
        <el-button class="approval-btn" title="拒绝" @click.stop="respond('REJECT')">
          拒绝
        </el-button>
        <el-button
          class="approval-btn"
          :type="primaryAction && !isResolved ? 'primary' : 'default'"
          title="允许"
          @click.stop="respond('APPROVE')"
        >
          允许
        </el-button>
        <el-dropdown
          class="approval-more"
          trigger="click"
          placement="top-end"
          @command="onMoreCommand"
          @click.stop
        >
          <el-button text class="approval-more-btn" title="更多选项" aria-label="更多审批选项">
            ⋯
          </el-button>
          <template #dropdown>
            <el-dropdown-menu>
              <el-dropdown-item command="remember">本会话总是允许</el-dropdown-item>
            </el-dropdown-menu>
          </template>
        </el-dropdown>
        <button
          v-if="preview"
          type="button"
          class="approval-icon-btn approval-detail-toggle"
          :title="expanded ? '收起详情' : '查看详情'"
          :aria-label="expanded ? '收起审批详情' : '查看审批详情'"
          :aria-expanded="expanded"
          @click.stop="toggleExpanded"
        >
          <Icon name="chevron-down" :size="14" />
        </button>
        <button type="button" class="approval-close" title="关闭" aria-label="关闭审批卡片" @click.stop="close">
          ×
        </button>
      </template>
      <el-button v-else class="approval-btn resolved-btn" disabled>{{ resultLabel }}</el-button>
    </div>

    <div v-if="!isResolved && expanded" class="approval-details">
      <template v-if="preview?.kind === 'command'">
        <div class="approval-detail-head">
          <span class="approval-detail-label">完整命令</span>
          <button
            type="button"
            class="link-btn approval-copy-btn"
            :disabled="!preview.command"
            @click.stop="copyCommand"
          >
            {{ commandCopied ? '已复制' : '复制完整命令' }}
          </button>
        </div>
        <pre class="approval-cmd-full">{{ preview.command || '（空命令）' }}</pre>
        <div v-if="preview.note" class="approval-note">{{ preview.note }}</div>
        <div v-if="approval.risk === 'DESTRUCTIVE'" class="approval-risk-note">
          此操作不可撤回，请谨慎确认
        </div>
      </template>

      <template v-else-if="isFilePreview">
        <div v-if="pathTruncated" class="approval-detail-head">
          <span class="approval-full-path">{{ preview?.path || '（未提供路径）' }}</span>
        </div>
        <div v-if="diffLines.length" class="approval-diff">
          <div v-for="(line, i) in diffLines" :key="i" class="diff-line" :class="line.type">{{ line.text }}</div>
        </div>
      </template>

      <template v-else>
        <div class="approval-note">{{ preview?.note || '工具参数无法解析' }}</div>
      </template>
    </div>
  </div>
</template>

<style scoped>
.approval-card {
  position: relative;
  box-sizing: border-box;
  width: 100%;
  max-width: 100%;
  min-width: 0;
  padding: 6px 8px 6px 10px;
  border: none;
  border-radius: var(--radius-lg);
  background: var(--bg-app);
  box-shadow: var(--shadow-pop);
  flex-shrink: 0;
  transition: opacity .2s, background .2s, box-shadow .2s;
}
/* 左侧 2px 指示条：待处理 warning / 破坏性 danger / 已处理消失 */
.approval-card::before {
  content: '';
  position: absolute;
  left: 0;
  top: 8px;
  bottom: 8px;
  width: 2px;
  border-radius: var(--radius-xs);
  background: var(--warning);
}
.approval-card.destructive::before { background: var(--danger); }
.approval-card.resolved::before { display: none; }
/* 选中项用 surface-active 叠加，不再描橙边 */
.approval-card.selected {
  background-image: linear-gradient(var(--surface-active), var(--surface-active));
}
.approval-card.resolved {
  box-shadow: var(--shadow);
  opacity: 0.7;
}

.approval-row {
  display: flex;
  align-items: center;
  gap: 6px;
  min-height: 30px;
  min-width: 0;
}
.approval-icon {
  flex-shrink: 0;
  color: var(--warning);
}
.approval-icon.is-destructive { color: var(--danger); }
.approval-card.resolved .approval-icon { color: var(--text-tertiary); }
.approval-action {
  flex-shrink: 0;
  color: var(--text-secondary);
  font-size: var(--fs-sm);
  white-space: nowrap;
}

.approval-target {
  display: inline-flex;
  align-items: center;
  gap: 4px;
  min-width: 0;
  padding: 2px 0;
  border: none;
  background: transparent;
  color: var(--text);
  font-family: ui-monospace, SFMono-Regular, Menlo, Consolas, monospace;
  font-size: var(--fs-sm);
  line-height: 1.4;
  text-align: left;
  cursor: pointer;
}
button.approval-target:hover { color: var(--primary); }
.approval-cmd {
  display: block;
  overflow: hidden;
  white-space: nowrap;
  text-overflow: ellipsis;
}
.approval-target.is-plain {
  color: var(--text-secondary);
  font-family: inherit;
  cursor: default;
  overflow: hidden;
  white-space: nowrap;
  text-overflow: ellipsis;
}
.approval-file {
  flex: 0 1 auto;
  overflow: hidden;
  white-space: nowrap;
}
.file-icon { color: var(--text-tertiary); flex-shrink: 0; }
.file-dir {
  color: var(--text-tertiary);
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
  min-width: 0;
  flex-shrink: 1;
}
.file-name {
  color: var(--text);
  min-width: 0;
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
  flex-shrink: 1;
}
button.approval-file:hover .file-name { color: var(--primary); }
.badge {
  flex-shrink: 0;
  border-radius: var(--radius-xs);
  padding: 0 4px;
  font-family: inherit;
  font-size: var(--fs-xs);
  line-height: 1.4;
  font-variant-numeric: tabular-nums;
}
.badge.new { background: color-mix(in srgb, var(--primary) 14%, transparent); color: var(--primary); }
.badge.add { background: color-mix(in srgb, var(--success) 14%, transparent); color: var(--success); }
.badge.del { background: color-mix(in srgb, var(--danger) 14%, transparent); color: var(--danger); }

.approval-fill {
  flex: 1;
  min-width: 4px;
}

.approval-btn.el-button {
  flex-shrink: 0;
  height: 30px;
  margin: 0;
  padding: 0 10px;
  border-radius: var(--radius-sm);
  font-family: inherit;
  font-size: var(--fs-sm);
  white-space: nowrap;
}
.approval-btn.el-button:disabled {
  cursor: default;
  opacity: 0.7;
  text-decoration: line-through;
}

.approval-icon-btn {
  flex-shrink: 0;
  display: inline-flex;
  align-items: center;
  justify-content: center;
  width: 24px;
  height: 24px;
  padding: 0;
  border: none;
  border-radius: var(--radius-sm);
  background: transparent;
  color: var(--text-tertiary);
  cursor: pointer;
}
.approval-icon-btn:hover {
  background: var(--surface-hover);
  color: var(--text);
}
.approval-detail-toggle :deep(svg) {
  transition: transform .15s;
}
.approval-card.expanded .approval-detail-toggle :deep(svg) {
  transform: rotate(180deg);
}

.approval-close {
  flex-shrink: 0;
  width: 20px;
  height: 20px;
  padding: 0;
  border: none;
  border-radius: var(--radius-sm);
  background: transparent;
  color: var(--text-tertiary);
  font-size: var(--fs-lg);
  line-height: 1;
  cursor: pointer;
  opacity: 0;
  transition: opacity .15s, color .15s, background .15s;
}
.approval-card:hover .approval-close,
.approval-card.resolved .approval-close { opacity: 1; }
.approval-close:hover { color: var(--danger); background: var(--surface-hover); }

.approval-details {
  margin-top: 6px;
  padding-top: 8px;
  border-top: 1px solid var(--border);
  display: flex;
  flex-direction: column;
  gap: 6px;
  min-width: 0;
}
.approval-detail-head {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 8px;
  min-width: 0;
}
.approval-detail-label {
  color: var(--text-tertiary);
  font-size: var(--fs-xs);
}
.approval-full-path {
  color: var(--text-secondary);
  font-family: ui-monospace, SFMono-Regular, Menlo, Consolas, monospace;
  font-size: var(--fs-xs);
  word-break: break-all;
}
.link-btn {
  flex-shrink: 0;
  background: none;
  border: none;
  padding: 0 2px;
  color: var(--primary);
  font-family: inherit;
  font-size: var(--fs-xs);
  cursor: pointer;
}
.link-btn:hover { text-decoration: underline; }
.link-btn:disabled {
  color: var(--text-tertiary);
  cursor: default;
  text-decoration: none;
}

.approval-cmd-full {
  margin: 0;
  padding: 8px 10px;
  max-height: 160px;
  overflow-y: auto;
  border-radius: var(--radius-sm);
  background: var(--surface-2);
  color: var(--text);
  font-family: ui-monospace, SFMono-Regular, Menlo, Consolas, monospace;
  font-size: var(--fs-xs);
  line-height: 1.55;
  white-space: pre-wrap;
  word-break: break-all;
}

.approval-diff {
  background: var(--surface-2);
  border-radius: var(--radius-sm);
  padding: 5px 0;
  max-height: 160px;
  overflow-y: auto;
  font-family: ui-monospace, SFMono-Regular, Menlo, Consolas, monospace;
  font-size: var(--fs-xs);
  line-height: 1.55;
}
.diff-line {
  padding: 0 8px;
  white-space: pre-wrap;
  word-break: break-all;
  color: var(--text-secondary);
}
.diff-line.add { background: var(--diff-add-bg); color: var(--success); }
.diff-line.del { background: var(--diff-del-bg); color: var(--danger); }
.diff-line.hunk { color: var(--text-tertiary); }
.diff-line.note { color: var(--text-tertiary); font-style: italic; }

.approval-note {
  color: var(--text-tertiary);
  font-size: var(--fs-xs);
  line-height: 1.45;
}
.approval-risk-note {
  color: var(--danger);
  font-size: var(--fs-xs);
  line-height: 1.45;
}

/* 更多选项：低频操作收进 Element Plus 浮层菜单，避免被队列滚动容器裁剪 */
.approval-more { display: flex; flex-shrink: 0; }
.approval-more-btn.el-button {
  width: 24px;
  height: 24px;
  margin: 0;
  padding: 0;
  border: none;
  background: transparent;
  border-radius: var(--radius-sm);
  color: var(--text-tertiary);
  font-size: var(--fs-sm);
  line-height: 1;
}
.approval-more-btn.el-button:hover { background: var(--surface-hover); color: var(--text); }
</style>
