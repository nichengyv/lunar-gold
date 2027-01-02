import { readFile } from 'node:fs/promises';
import { expect, test } from '@playwright/test';
import { mockApi } from './fixtures/api';

const SESSIONS = [
  { id: 1, title: '导出测试任务', projectId: 1, updateTime: '2026-12-31T10:00:00' },
  { id: 2, title: '另一个任务', projectId: 1, updateTime: '2026-12-31T09:00:00' }
];

test('当前会话的 ⋯ 菜单可以导出 Markdown，追踪面板不再有导出入口', async ({ page }) => {
  await mockApi(page, { sessions: SESSIONS });
  await page.goto('/chat');
  await expect(page.locator('.session-item')).toHaveCount(2);
  await page.locator('.session-item', { hasText: '导出测试任务' }).locator('.session-main').click();

  const input = page.getByPlaceholder(/输入消息/);
  await input.fill('你好');
  await input.press('Enter');
  await expect(page.getByText('你好，我是 E2E 助手。')).toBeVisible();

  const currentItem = page.locator('.session-item.active', { hasText: '导出测试任务' });
  await currentItem.locator('.more-btn').click();
  const exportItem = page.locator('.el-dropdown-menu__item', { hasText: '导出为 Markdown' });
  await expect(exportItem).toBeVisible();

  const [download] = await Promise.all([
    page.waitForEvent('download'),
    exportItem.click()
  ]);
  expect(download.suggestedFilename()).toMatch(/\.md$/);
  const path = await download.path();
  expect(path).toBeTruthy();
  await expect(page.locator('.el-message--success')).toContainText('已导出为 Markdown：');
  const md = await readFile(path!, 'utf8');
  expect(md).toContain('# 导出测试任务');
  expect(md).toContain('### 用户');
  expect(md).toContain('你好');
  expect(md).toContain('### 助手');
  expect(md).toContain('你好，我是 E2E 助手。');

  // 追踪面板里不再有旧的「导出 .md」按钮
  await page.getByRole('button', { name: '任务详情侧边栏' }).click();
  await page.locator('.wb-trace-btn').click();
  await expect(page.locator('.workbench')).toBeVisible();
  await expect(page.getByRole('button', { name: '导出 .md' })).toHaveCount(0);
});

test('非当前会话的 ⋯ 菜单不出现导出为 Markdown', async ({ page }) => {
  await mockApi(page, { sessions: SESSIONS });
  await page.goto('/chat');
  await expect(page.locator('.session-item')).toHaveCount(2);
  await page.locator('.session-item', { hasText: '导出测试任务' }).locator('.session-main').click();

  const otherItem = page.locator('.session-item', { hasText: '另一个任务' });
  await otherItem.locator('.more-btn').click();
  await expect(page.locator('.el-dropdown-menu__item:visible', { hasText: '重命名' })).toBeVisible();
  await expect(page.locator('.el-dropdown-menu__item:visible', { hasText: '导出为 Markdown' })).toHaveCount(0);
});
