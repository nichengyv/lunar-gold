import { beforeEach, describe, expect, it, vi } from 'vitest';
import { createPinia, setActivePinia } from 'pinia';
import { ElMessageBox } from 'element-plus';
import { usePendingReview } from './usePendingReview';
import { useChatStore } from '../stores/chat';
import { useFileChangeStore } from '../stores/fileChanges';
import * as fileChangesApi from '../api/fileChanges';

vi.mock('element-plus', () => ({
  ElMessage: { success: vi.fn(), error: vi.fn(), warning: vi.fn(), info: vi.fn() },
  ElMessageBox: { confirm: vi.fn().mockResolvedValue('confirm') }
}));

vi.mock('../api/fileChanges', () => ({
  fetchPendingChanges: vi.fn(async () => []),
  fetchChangeSet: vi.fn(async () => null),
  acceptChange: vi.fn(async () => ({ ok: true })),
  revertChange: vi.fn(async () => ({ ok: true, count: 1, failed: 0, skippedAccepted: 0, conflicts: [] })),
  acceptAll: vi.fn(async () => ({ ok: true, count: 0 })),
  revertAll: vi.fn(async () => ({ ok: true, count: 0, failed: 0, skippedAccepted: 0, conflicts: [] })),
  revertSession: vi.fn(async () => ({ ok: true, count: 1, failed: 0, skippedAccepted: 0, conflicts: [] })),
  revertTurn: vi.fn(async () => ({ ok: true, count: 0, failed: 0, skippedAccepted: 0, conflicts: [] })),
  revertRun: vi.fn(async () => ({ ok: true, count: 0, failed: 0, skippedAccepted: 0, conflicts: [] }))
}));

function changeSet(changes: Array<Record<string, unknown>>) {
  return {
    sessionId: 1,
    status: 'UNVERIFIED',
    statusLabel: '未验证',
    accepted: false,
    verification: { status: 'MISSING', label: '未验证', commands: [] },
    approvals: { requested: 0, resolved: 0, items: [] },
    totals: { files: changes.length, additions: 0, deletions: 0, pending: 0, accepted: 0, reverted: 0 },
    runs: [],
    changes,
    continuePrompt: ''
  };
}

describe('usePendingReview', () => {
  beforeEach(() => {
    vi.clearAllMocks();
    setActivePinia(createPinia());
  });

  it('没有 ChangeSet 时使用项目级 pendingChanges，并能按路径查询', () => {
    const files = useFileChangeStore();
    files.pendingChanges = [
      { id: 1, filePath: 'src/a.ts', action: 'modify', source: 'edit_file', additions: 2, deletions: 1, status: 'PENDING' },
      { id: 2, filePath: 'data/big.bin', action: 'modify', source: 'edit_file', additions: 1, deletions: 0, status: 'PENDING', revertUnsupportedReason: '文件超过 256MB，不支持撤回' }
    ] as never;

    const review = usePendingReview();
    expect(review.pending.value.map((c) => c.id)).toEqual([1, 2]);
    expect(review.totals.value).toEqual({ files: 2, additions: 3, deletions: 1 });
    expect(review.byPath('src/a.ts')?.id).toBe(1);
    expect(review.byPath('missing.ts')).toBeNull();
    expect(review.statusOf('src/a.ts')).toBe('PENDING');
    expect(review.statusOf('missing.ts')).toBeNull();
    expect(review.hasUnsupported.value).toBe(true);
    expect(review.revertDisabledTitle.value).toContain('256MB');
  });

  it('有 ChangeSet 时只把 PENDING 交给审查，状态按 ChangeSet 判断', () => {
    const files = useFileChangeStore();
    files.changeSet = changeSet([
      { id: 10, filePath: 'src/pending.ts', action: 'modify', source: 'edit_file', additions: 5, deletions: 2, status: 'PENDING' },
      { id: 11, filePath: 'src/kept.ts', action: 'modify', source: 'edit_file', additions: 1, deletions: 1, status: 'ACCEPTED' },
      { id: 12, filePath: 'src/reverted.ts', action: 'create', source: 'edit_file', additions: 3, deletions: 0, status: 'REVERTED' }
    ]) as never;

    const review = usePendingReview();
    expect(review.pending.value.map((c) => c.id)).toEqual([10]);
    expect(review.totals.value).toEqual({ files: 1, additions: 5, deletions: 2 });
    expect(review.byPath('src/kept.ts')).toBeNull();
    expect(review.byPath('src/pending.ts')?.id).toBe(10);
    expect(review.statusOf('src/pending.ts')).toBe('PENDING');
    expect(review.statusOf('src/kept.ts')).toBe('ACCEPTED');
    expect(review.statusOf('src/reverted.ts')).toBe('REVERTED');
    expect(review.statusOf('src/none.ts')).toBeNull();
    expect(review.hasUnsupported.value).toBe(false);
  });

  it('revertOne 遇到不支持撤回时不调用接口，普通记录调用单条撤回', async () => {
    const files = useFileChangeStore();
    files.changeSet = changeSet([
      { id: 20, filePath: 'big.bin', action: 'modify', source: 'edit_file', status: 'PENDING', revertUnsupportedReason: '超过 256MB' },
      { id: 21, filePath: 'ok.txt', action: 'modify', source: 'edit_file', status: 'PENDING' }
    ]) as never;
    const review = usePendingReview();

    const blocked = await review.revertOne(review.byPath('big.bin')!);
    expect(blocked).toBe(false);
    expect(fileChangesApi.revertChange).not.toHaveBeenCalled();

    const ok = await review.revertOne(review.byPath('ok.txt')!);
    expect(ok).toBe(true);
    expect(fileChangesApi.revertChange).toHaveBeenCalledWith(21);
  });

  it('acceptAll 只传本会话待审查的 id 列表', async () => {
    const files = useFileChangeStore();
    files.changeSet = changeSet([
      { id: 31, filePath: 'a.ts', action: 'modify', source: 'edit_file', status: 'PENDING' },
      { id: 32, filePath: 'b.ts', action: 'modify', source: 'edit_file', status: 'PENDING' },
      { id: 33, filePath: 'c.ts', action: 'modify', source: 'edit_file', status: 'ACCEPTED' }
    ]) as never;
    const review = usePendingReview();

    const ok = await review.acceptAll();
    expect(ok).toBe(true);
    expect(fileChangesApi.acceptChange).toHaveBeenCalledTimes(2);
    expect(fileChangesApi.acceptChange).toHaveBeenCalledWith(31);
    expect(fileChangesApi.acceptChange).toHaveBeenCalledWith(32);
  });

  it('revertAll 取消确认时不调用，确认后调用会话级撤回', async () => {
    const chat = useChatStore();
    chat.currentSessionId = 5;
    const files = useFileChangeStore();
    files.changeSet = changeSet([
      { id: 41, filePath: 'a.ts', action: 'modify', source: 'edit_file', status: 'PENDING' }
    ]) as never;
    const review = usePendingReview();

    vi.mocked(ElMessageBox.confirm).mockRejectedValueOnce(new Error('cancel'));
    const cancelled = await review.revertAll();
    expect(cancelled).toBe(false);
    expect(fileChangesApi.revertSession).not.toHaveBeenCalled();

    const confirmed = await review.revertAll();
    expect(confirmed).toBe(true);
    expect(fileChangesApi.revertSession).toHaveBeenCalledWith(5);
  });
});
