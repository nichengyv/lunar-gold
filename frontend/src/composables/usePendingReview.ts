import { computed } from 'vue';
import { ElMessageBox } from 'element-plus';
import { useChatStore } from '../stores/chat';
import type { ChangeSetChange, PendingFileChange } from '../types/api';

/** 待审查/已处理的文件变更：ChangeSet 与项目级 pending 列表的统一视图模型 */
export type ReviewChange = {
  id: number;
  filePath: string;
  action: string;
  source: string;
  additions?: number | null;
  deletions?: number | null;
  turnId?: string | null;
  runId?: number | null;
  revertUnsupportedReason?: string | null;
  diffText?: string | null;
  status?: ChangeSetChange['status'];
};

/** 待审查数据与动作的唯一来源：PendingChangesCard / WorkbenchDock / FileEditorPane 共用 */
export function usePendingReview() {
  const chat = useChatStore();

  /** 只把 PENDING 变更交给审查动作；有 ChangeSet 时以它的状态为准 */
  const pending = computed<ReviewChange[]>(() => {
    const set = chat.changeSet;
    if (!set) return chat.pendingChanges as PendingFileChange[];
    return set.changes.filter((c) => c.status === 'PENDING');
  });

  const totals = computed(() => {
    const items = pending.value;
    return {
      files: items.length,
      additions: items.reduce((sum, c) => sum + (c.additions ?? 0), 0),
      deletions: items.reduce((sum, c) => sum + (c.deletions ?? 0), 0)
    };
  });

  const unsupportedChanges = computed(() => pending.value.filter((c) => !!c.revertUnsupportedReason));
  /** 存在不支持撤回的变更（如单文件超过 256MB 熔断）时，整批撤回会冲突，按钮置灰并给出原因 */
  const hasUnsupported = computed(() => unsupportedChanges.value.length > 0);
  const revertDisabledTitle = computed(() => {
    const first = unsupportedChanges.value[0]?.revertUnsupportedReason;
    return first ? `包含不支持撤回的变更：${first}` : '';
  });

  /** 某个路径当前待审查的变更；没有则返回 null */
  function byPath(path: string): ReviewChange | null {
    return pending.value.find((c) => c.filePath === path) ?? null;
  }

  /** 某路径的审查状态：有 ChangeSet 时取它的状态，否则只能判断是否 PENDING */
  function statusOf(path: string): 'PENDING' | 'ACCEPTED' | 'REVERTED' | null {
    const set = chat.changeSet;
    if (!set) return pending.value.some((c) => c.filePath === path) ? 'PENDING' : null;
    const matches = set.changes.filter((c) => c.filePath === path);
    if (!matches.length) return null;
    if (matches.some((c) => c.status === 'PENDING')) return 'PENDING';
    return matches[matches.length - 1].status;
  }

  function acceptOne(id: number) {
    return chat.acceptChange(id);
  }

  /** 单条撤回不弹确认；不支持撤回时直接返回 false */
  function revertOne(change: ReviewChange) {
    if (change.revertUnsupportedReason) return Promise.resolve(false);
    return chat.revertChange(change.id);
  }

  /** 批量保留只针对本会话的待审查列表，不走项目级 accept-all */
  function acceptAll() {
    const ids = pending.value.map((c) => c.id);
    if (!ids.length) return Promise.resolve(false);
    return chat.acceptChanges(ids);
  }

  /** 批量撤回沿用现有确认文案与会话级 revert-session */
  async function revertAll(): Promise<boolean> {
    if (hasUnsupported.value) return false;
    try {
      await ElMessageBox.confirm(
        '撤回本任务中所有待审查的文件改动？文件会恢复为执行前的状态；执行后被外部修改过的文件不会被覆盖。',
        '全部撤回',
        { type: 'warning', confirmButtonText: '全部撤回', cancelButtonText: '取消' }
      );
    } catch {
      return false;
    }
    return chat.revertTask();
  }

  return {
    pending,
    totals,
    hasUnsupported,
    revertDisabledTitle,
    byPath,
    statusOf,
    acceptOne,
    revertOne,
    acceptAll,
    revertAll
  };
}
