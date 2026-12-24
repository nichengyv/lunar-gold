import { expect, test } from '@playwright/test';
import { changeSetFixture, mockApi } from './fixtures/api';

const notice = '仅工作区内可识别的文本文件变更可撤回；此命令的网络、数据库、外部服务及工作区外副作用不可撤回。';

function commandStream(): string {
  const changes = [
    { path: 'm3-revert.txt', action: 'modify', source: 'run_command', additions: 1, deletions: 1, diff: '@@ -1 +1 @@\n-before\n+after' },
    { path: 'm3-delete.txt', action: 'delete', source: 'run_command', additions: 0, deletions: 1, diff: '@@ -1 +0 @@\n-delete-me' },
    { path: 'm3-moved.txt', action: 'create', source: 'run_command', additions: 1, deletions: 0, diff: '@@ -0 +1 @@\n+move-me' }
  ];
  return [
    'event: session_id\ndata: 1\n\n',
    'event: run_id\ndata: 102\n\n',
    'event: turn_id\ndata: turn-m3\n\n',
    `event: tool_call\ndata: ${JSON.stringify({ tool: 'run_command', args: '{"command":"python -c ..."}' })}\n\n`,
    `event: tool_result\ndata: ${JSON.stringify({ tool: 'run_command', success: true, content: '命令执行成功', costMs: 12, sideEffectNotice: notice })}\n\n`,
    ...changes.map((change) => `event: file_change\ndata: ${JSON.stringify(change)}\n\n`),
    `event: completion\ndata: ${JSON.stringify({ status: 'UNVERIFIED', reason: 'VERIFY_NOT_CONFIGURED', message: '未配置验证', filesChanged: true })}\n\n`,
    'event: done\ndata: {}\n\n'
  ].join('');
}

test('命令副作用提示与三个文件变更可在页面撤回', async ({ page }) => {
  const runtimeErrors: string[] = [];
  page.on('pageerror', (error) => runtimeErrors.push(error.message));
  page.on('console', (message) => {
    if (message.type() === 'error') runtimeErrors.push(message.text());
  });

  const pending = changeSetFixture({
    totals: { files: 3, additions: 2, deletions: 2, pending: 3, accepted: 0, reverted: 0 },
    changes: [
      { id: 9101, runId: 102, turnId: 'turn-m3', filePath: 'm3-revert.txt', action: 'modify', source: 'run_command', additions: 1, deletions: 1, diffText: '', status: 'PENDING' },
      { id: 9102, runId: 102, turnId: 'turn-m3', filePath: 'm3-delete.txt', action: 'delete', source: 'run_command', additions: 0, deletions: 1, diffText: '', status: 'PENDING' },
      { id: 9103, runId: 102, turnId: 'turn-m3', filePath: 'm3-moved.txt', action: 'create', source: 'run_command', additions: 1, deletions: 0, diffText: '', status: 'PENDING' }
    ]
  });
  const reverted = changeSetFixture({
    totals: { files: 3, additions: 2, deletions: 2, pending: 0, accepted: 0, reverted: 3 },
    changes: pending.changes.map((change) => ({ ...change, status: 'REVERTED' as const }))
  });
  await mockApi(page, {
    stream: commandStream(),
    changeSet: pending,
    changeSetAfterChange: reverted,
    revertResult: { ok: true, count: 3, failed: 0, skippedAccepted: 0, conflicts: [] }
  });
  await page.route('**/api/settings/models', (route) => route.fulfill({
    json: { code: 200, message: 'ok', data: [{ id: 'e2e-model', name: 'e2e-model', provider: 'DEEPSEEK', available: true }] }
  }));

  await page.goto('/chat');
  const input = page.getByPlaceholder(/输入消息/);
  await input.fill('执行命令修改、删除并移动文件');
  await input.press('Enter');

  await page.locator('.progress-toggle').click();
  // 命令不可撤回提示只在审批处提示一次，时间线不再每条命令重复展示
  await expect(page.locator('.step-side-effect')).toHaveCount(0);
  const answerBlock = page.locator('.answer-block').last();
  const blockBox = await answerBlock.boundingBox();
  const progressBox = await answerBlock.locator('.progress').boundingBox();
  expect(blockBox).not.toBeNull();
  expect(progressBox).not.toBeNull();
  expect(progressBox!.x).toBeGreaterThanOrEqual(blockBox!.x - 1);
  expect(progressBox!.x + progressBox!.width).toBeLessThanOrEqual(blockBox!.x + blockBox!.width + 1);
  // 会话正文收窄时，话下发的文件改动按钮同步收窄到文本区域宽度
  const messageCardBox = await page.locator('.file-changes').boundingBox();
  const textBlockBox = await page.locator('.answer-block').last().boundingBox();
  expect(messageCardBox).not.toBeNull();
  expect(textBlockBox).not.toBeNull();
  expect(Math.abs(messageCardBox!.width - textBlockBox!.width)).toBeLessThanOrEqual(1);
  await page.screenshot({ path: 'test-results/m3-revert-warning.png', fullPage: true });
  const card = page.locator('.pfc-card');
  await expect(card.locator('.pfc-count')).toHaveText('3');
  await card.locator('.pfc-title').click();
  await expect(card).toContainText('m3-revert.txt');
  await expect(card).toContainText('m3-delete.txt');
  await expect(card).toContainText('m3-moved.txt');
  await page.screenshot({ path: 'test-results/m3-revert-review.png', fullPage: true });

  const revertRequest = page.waitForRequest((request) =>
    request.url().includes('/api/file-changes/revert-session') && request.method() === 'POST'
  );
  await card.getByRole('button', { name: '全部撤销' }).click();
  await page.locator('.el-message-box').getByRole('button', { name: '全部撤销' }).click();
  expect((await revertRequest).url()).toContain('sessionId=1');
  await expect(page.getByText('已撤回 3 个文件变更')).toBeVisible();
  await expect(page.locator('.pfc-card')).toHaveCount(0);
  await expect(page.locator('.el-message-box')).toHaveCount(0);
  expect(runtimeErrors).toEqual([]);

  await page.screenshot({ path: 'test-results/m3-revert-integrity.png', fullPage: true });
});
