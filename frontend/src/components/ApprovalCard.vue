<script setup lang="ts">
/**
 * 危险工具审批卡片。
 *
 * 参考主流 Agent（Trae / Cursor / Claude Code）的做法：审批提示只回答三件事
 * 「做什么、动哪个文件、改了多少行」，内容默认不展开——需要细看时再点「查看改动」，
 * 避免把整段源码塞进审批卡片。
 */
import { computed, onBeforeUnmount, onMounted, ref, watch } from 'vue';
import { ElMessage } from 'element-plus';
import { useChatStore } from '../stores/chat';
import type { PendingApproval } from '../types/api';
import type { ApprovalPreview } from '../types/chat';
import { copyToClipboard } from '../utils/format';

const props = defineProps<{
  approval: PendingApproval;
  /** P5-12-4：队列里只有当前选中项响应 A / D 快捷键，避免一次按键批掉全部 */
  shortcutActive?: boolean;
  /** P5-10-2：J/K 移动后的当前项，显示明确选中边框 */
  selected?: boolean;
}>();
const emit = defineEmits<{ (e: 'select'): void }>();
const chat = useChatStore();

/** 详情默认折叠：卡片上只给摘要 */
const expanded = ref(false);
/** 更多操作菜单：默认收起，避免三个按钮并排堆叠 */
const moreOpen = ref(false);
const moreRef = ref<HTMLElement | null>(null);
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

/** diff 逐行分类，仅在展开时渲染 */
const diffLines = computed(() => {
  const text = preview.value?.diff;
  if (!text) return [] as { type: string; text: string }[];
  return text
    .split('\n')
    .filter((line, idx, arr) => !(line === '' && idx === arr.length - 1))
    .map((line) => {
      if (line.startsWith('@@')) return { type: 'hunk', text: line };
      if (line.startsWith('+')) return { type: 'add', text: line.slice(2) };
      if (line.startsWith('-')) return { type: 'del', text: line.slice(2) };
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

/** 点击卡片外部收起更多菜单；不阻止卡片自身的选中事件 */
function onDocumentClick(e: MouseEvent) {
  if (moreOpen.value && !moreRef.value?.contains(e.target as Node)) moreOpen.value = false;
}

function respondRemember() {
  moreOpen.value = false;
  respond('APPROVE', true);
}

watch(
  () => props.approval.resolved,
  (val) => {
    if (val !== undefined) scheduleAutoDismiss();
  }
);

onMounted(() => {
  if (isResolved.value) scheduleAutoDismiss();
  document.addEventListener('click', onDocumentClick);
});

onBeforeUnmount(() => {
  if (autoDismissTimer) window.clearTimeout(autoDismissTimer);
  if (copyResetTimer) window.clearTimeout(copyResetTimer);
  document.removeEventListener('click', onDocumentClick);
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

/** P5-10：输入框内打字不触发审批快捷键，避免误批 */
function isEditableTarget(target: EventTarget | null): boolean {
  const el = target as HTMLElement | null;
  return !!el?.closest('input, textarea, select, [contenteditable="true"]');
}

/** P5-10：A 允许 / D 拒绝；带修饰键或正在输入时让给原行为 */
function onKeydown(e: KeyboardEvent) {
  if (props.shortcutActive === false) return;
  if (isResolved.value || e.metaKey || e.ctrlKey || e.altKey) return;
  if (isEditableTarget(e.target)) return;
  const key = e.key.toLowerCase();
  if (key === 'a') {
    e.preventDefault();
    respond('APPROVE');
  } else if (key === 'd') {
    e.preventDefault();
    respond('REJECT');
  }
}

onMounted(() => window.addEventListener('keydown', onKeydown));
onBeforeUnmount(() => window.removeEventListener('keydown', onKeydown));
</script>

<template>
  <div
    class="approval-card"
    :class="{ resolved: isResolved, selected: selected && !isResolved }"
    role="group"
    :aria-label="cardLabel"
    @click="emit('select')"
  >
    <div class="approval-head">
      <Icon
        :name="isResolved ? (approval.resolved === 'APPROVE' ? 'check-circle' : 'x-circle') : 'shield'"
        :size="13"
        class="approval-icon"
      />
      <span class="approval-title">{{ isResolved ? resultLabel : '需要你确认' }}</span>
      <button class="approval-close" title="关闭" aria-label="关闭审批卡片" @click="close">×</button>
    </div>

    <div v-if="!isResolved" class="approval-body">
      <!-- 命令：先标明动作，再展示完整命令；复制不会触发展开 -->
      <template v-if="preview?.kind === 'command'">
        <div class="approval-command-meta">
          <span class="approval-action">{{ riskLabel }}</span>
          <button class="link-btn approval-copy-btn" :disabled="!preview.command" @click.stop="copyCommand">
            {{ commandCopied ? '已复制' : '复制完整命令' }}
          </button>
        </div>
        <div class="approval-cmd" :class="{ wrapped: expanded }" @click="expanded = !expanded">
          <span class="cmd-prefix">$</span>{{ preview.command || '（空命令）' }}
        </div>
        <div v-if="preview.note" class="approval-note">{{ preview.note }}</div>
        <!-- 不可撤回边界只在真正做决策的审批处提示一次，时间线不再每条命令重复 -->
        <div class="approval-side-effect-note">仅工作区文本文件改动可撤回，其他副作用不可撤回</div>
      </template>

      <!-- 文件类：摘要一行；内容默认折叠，点「查看改动」才展开 -->
      <template v-else-if="preview?.kind === 'write' || preview?.kind === 'edit' || preview?.kind === 'delete'">
        <div class="approval-file">
          <span class="approval-action">{{ riskLabel }}</span>
          <span class="meta-sep">·</span>
          <Icon :name="preview.kind === 'delete' ? 'trash' : 'file'" :size="12" class="file-icon" />
          <span v-if="pathParts.dir" class="file-dir" :title="preview.path">{{ pathParts.dir }}/</span>
          <span class="file-name">{{ pathParts.name || '（未提供路径）' }}</span>
          <span v-if="preview.newFile" class="badge new">新建</span>
          <span v-if="hasStats" class="badge add">+{{ preview.additions ?? 0 }}</span>
          <span v-if="hasStats" class="badge del">−{{ preview.deletions ?? 0 }}</span>
          <button v-if="diffLines.length" class="link-btn" @click="expanded = !expanded">
            {{ expanded ? '收起' : preview.kind === 'delete' ? '查看将删除的内容' : '查看改动' }}
          </button>
        </div>
        <div v-if="expanded && diffLines.length" class="approval-diff">
          <div v-for="(line, i) in diffLines" :key="i" class="diff-line" :class="line.type">{{ line.text }}</div>
        </div>
      </template>

      <template v-else>
        <div class="approval-note">{{ preview?.note || '工具参数无法解析' }}</div>
      </template>
    </div>

    <div class="approval-actions">
      <template v-if="!isResolved">
        <button class="approval-btn" @click="respond('REJECT')">拒绝<span class="approval-kbd">D</span></button>
        <button class="approval-btn primary" @click="respond('APPROVE')">允许<span class="approval-kbd">A</span></button>
        <div ref="moreRef" class="approval-more">
          <button
            class="approval-more-btn"
            title="更多选项"
            aria-label="更多审批选项"
            aria-haspopup="menu"
            :aria-expanded="moreOpen"
            @click.stop="moreOpen = !moreOpen"
          >
            ⋯
          </button>
          <div v-if="moreOpen" class="approval-menu" role="menu">
            <button class="approval-menu-item" role="menuitem" @click.stop="respondRemember">本会话总是允许</button>
          </div>
        </div>
      </template>
      <button v-else class="approval-btn" :disabled="true">{{ resultLabel }}</button>
    </div>
  </div>
</template>

<style scoped>
.approval-card {
  background: var(--surface-2);
  border: 1px solid var(--warning);
  border-radius: var(--radius-sm);
  margin: 0 20px 6px;
  padding: 8px 10px;
  flex-shrink: 0;
  transition: opacity .2s, border-color .2s, background .2s, box-shadow .2s;
}
/* P5-10-2：当前选中项用主色描边，亮暗主题都保持可读 */
.approval-card.selected {
  border-color: var(--primary);
  box-shadow: 0 0 0 2px color-mix(in srgb, var(--primary) 30%, transparent);
}
.approval-card.resolved {
  border-color: var(--border);
  background: var(--surface);
  opacity: 0.7;
}
.approval-card.resolved .approval-title {
  text-decoration: line-through;
  color: var(--text-secondary);
}
.approval-head {
  display: flex;
  align-items: center;
  gap: 6px;
  font-size: var(--fs-sm);
}
.approval-icon { color: var(--warning); }
.approval-card.resolved .approval-icon { color: var(--text-tertiary); }
.approval-title { font-weight: 600; color: var(--text); }
.approval-action { color: var(--text-secondary); flex-shrink: 0; }
.meta-sep { color: var(--text-tertiary); flex-shrink: 0; }
.approval-close {
  margin-left: auto;
  background: none;
  border: none;
  color: var(--text-tertiary);
  font-size: 16px;
  line-height: 1;
  cursor: pointer;
  padding: 0 2px;
  opacity: 0;
  transition: opacity .15s, color .15s;
}
.approval-card:hover .approval-close,
.approval-card.resolved .approval-close { opacity: 1; }
.approval-close:hover { color: var(--danger); }

.approval-body { margin: 7px 0 8px; }

.approval-file {
  display: flex;
  align-items: center;
  gap: 4px;
  min-width: 0;
  font-size: var(--fs-xs);
}
.file-icon { color: var(--text-tertiary); flex-shrink: 0; }
.file-dir {
  font-family: ui-monospace, SFMono-Regular, Menlo, monospace;
  color: var(--text-tertiary);
  direction: rtl;
  text-align: left;
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
  min-width: 0;
  flex-shrink: 1;
}
.file-name {
  font-family: ui-monospace, SFMono-Regular, Menlo, monospace;
  color: var(--text);
  white-space: nowrap;
  flex-shrink: 0;
}
.badge {
  flex-shrink: 0;
  border-radius: 4px;
  padding: 0 5px;
  font-size: 11px;
  font-variant-numeric: tabular-nums;
}
.badge.new { background: color-mix(in srgb, var(--primary) 14%, transparent); color: var(--primary); }
.badge.add { background: color-mix(in srgb, var(--success) 14%, transparent); color: var(--success); }
.badge.del { background: color-mix(in srgb, var(--danger) 14%, transparent); color: var(--danger); }

.link-btn {
  margin-left: auto;
  flex-shrink: 0;
  background: none;
  border: none;
  padding: 0 2px;
  color: var(--primary);
  font-size: 11px;
  cursor: pointer;
}
.link-btn:hover { text-decoration: underline; }

.approval-command-meta {
  display: flex;
  align-items: center;
  gap: 6px;
  margin-bottom: 5px;
  font-size: var(--fs-xs);
}
.approval-copy-btn:disabled {
  color: var(--text-tertiary);
  cursor: default;
  text-decoration: none;
}

.approval-cmd {
  font-family: ui-monospace, SFMono-Regular, Menlo, monospace;
  font-size: 12px;
  color: var(--text);
  background: var(--surface);
  border-radius: 5px;
  padding: 6px 8px;
  white-space: nowrap;
  overflow: hidden;
  text-overflow: ellipsis;
  cursor: pointer;
}
.approval-cmd.wrapped {
  white-space: pre-wrap;
  word-break: break-all;
  cursor: default;
}
.cmd-prefix {
  color: var(--text-tertiary);
  margin-right: 5px;
}

.approval-diff {
  margin-top: 7px;
  background: var(--surface);
  border-radius: 5px;
  padding: 5px 0;
  max-height: 160px;
  overflow-y: auto;
  font-family: ui-monospace, SFMono-Regular, Menlo, monospace;
  font-size: 11px;
  line-height: 1.55;
}
.diff-line {
  padding: 0 8px;
  white-space: pre-wrap;
  word-break: break-all;
  color: var(--text-secondary);
}
.diff-line.add { background: color-mix(in srgb, var(--success) 12%, transparent); color: var(--success); }
.diff-line.del { background: color-mix(in srgb, var(--danger) 12%, transparent); color: var(--danger); }
.diff-line.hunk { color: var(--text-tertiary); }
.diff-line.note { color: var(--text-tertiary); font-style: italic; }

.approval-note {
  margin-top: 5px;
  font-size: 11px;
  color: var(--text-tertiary);
}

.approval-side-effect-note {
  margin-top: 4px;
  font-size: 11px;
  color: var(--text-tertiary);
  line-height: 1.4;
}

.approval-actions {
  display: flex;
  justify-content: flex-end;
  gap: 6px;
}
.approval-btn {
  padding: 3px 10px;
  border: 1px solid var(--border);
  background: var(--surface);
  border-radius: 5px;
  color: var(--text-secondary);
  font-size: var(--fs-xs);
  cursor: pointer;
}
.approval-btn:hover:not(:disabled) { border-color: var(--primary); color: var(--primary); }
.approval-btn:disabled {
  cursor: default;
  opacity: 0.6;
  text-decoration: line-through;
}
.approval-btn.primary {
  background: var(--primary);
  border-color: var(--primary);
  color: var(--on-primary);
}
.approval-btn.primary:hover { opacity: 0.9; color: var(--on-primary); }
/* P5-10：按钮上的键位提示，弱化显示不抢视觉 */
.approval-kbd {
  margin-left: 5px;
  padding: 0 4px;
  border: 1px solid currentColor;
  border-radius: 3px;
  font-size: 10px;
  line-height: 14px;
  opacity: 0.55;
}
/* 更多选项：低频操作收进菜单，不占主操作位 */
.approval-more { position: relative; display: flex; }
.approval-more-btn {
  padding: 3px 7px;
  border: 1px solid transparent;
  background: none;
  border-radius: 5px;
  color: var(--text-tertiary);
  font-size: var(--fs-xs);
  line-height: 1.4;
  cursor: pointer;
}
.approval-more-btn:hover { border-color: var(--border); color: var(--text); }
.approval-menu {
  position: absolute;
  right: 0;
  bottom: calc(100% + 4px);
  min-width: 132px;
  padding: 4px;
  background: var(--surface);
  border: 1px solid var(--border);
  border-radius: 6px;
  box-shadow: 0 6px 16px rgba(0, 0, 0, .18);
  z-index: 20;
}
.approval-menu-item {
  display: block;
  width: 100%;
  padding: 5px 8px;
  border: none;
  border-radius: 4px;
  background: none;
  color: var(--text);
  font-size: var(--fs-xs);
  text-align: left;
  white-space: nowrap;
  cursor: pointer;
}
.approval-menu-item:hover { background: var(--surface-2); }
</style>
