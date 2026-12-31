import { expect, test } from '@playwright/test';
import { changeSetFixture, mockApi } from './fixtures/api';

test('超过 256MB 熔断的文件变更显示「不支持撤回」并禁用全部撤回', async ({ page }) => {
  const runtimeErrors: string[] = [];
  page.on('pageerror', (error) => runtimeErrors.push(error.message));
  page.on('console', (message) => {
    if (message.type() === 'error') runtimeErrors.push(message.text());
  });

  const changeSet = changeSetFixture({
    changes: [{
      id: 9101,
      runId: 101,
      turnId: 'turn-e2e',
      filePath: 'data/huge.bin',
      action: 'modify',
      source: 'edit_file',
      additions: 1,
      deletions: 1,
      diffText: '@@ -1 +1 @@\n-old\n+new',
      status: 'PENDING',
      revertUnsupportedReason: '文件超过 256MB，不支持撤回'
    }],
    totals: { files: 1, additions: 1, deletions: 1, pending: 1, accepted: 0, reverted: 0 }
  });
  await mockApi(page, {
    sessions: [{ id: 1, title: '交付任务', projectId: 1, updateTime: '2026-11-14T10:00:00' }],
    changeSet
  });

  await page.goto('/chat');
  const input = page.getByPlaceholder(/输入消息/);
  await input.fill('修改大文件');
  await input.press('Enter');

  const card = page.locator('.pfc-card');
  await expect(card).toBeVisible();
  await card.locator('.pfc-toggle').click();
  const badge = card.locator('.pfc-unsupported');
  await expect(badge).toBeVisible();
  await expect(badge).toHaveText('不支持撤回');
  await expect(badge).toHaveAttribute('title', /256MB/);

  const revertAll = card.getByRole('button', { name: '全部撤回' });
  await expect(revertAll).toBeDisabled();
  await expect(revertAll).toHaveAttribute('title', /256MB/);
  await page.screenshot({ path: 'test-results/m3-pending-unsupported.png', fullPage: true });

  expect(runtimeErrors).toEqual([]);
});