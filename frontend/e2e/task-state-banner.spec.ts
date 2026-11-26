import { expect, test } from '@playwright/test';
import { mockApi } from './fixtures/api';

/**
 * R8d 回归：上一任务未完成时显示横幅，点击「清除」后不再关联旧任务。
 *
 * 之前没有页面级覆盖：任务态清除接口改了但前端横幅是否真的隐藏只能靠人工试用。
 * 这里用确定性夹具固定后端返回，覆盖「显示 → 清除 → 隐藏」完整链路。
 */
test('任务态横幅显示后可清除', async ({ page }) => {
  await mockApi(page, {
    sessions: [{ id: 1, title: '登录修复', projectId: 1, updateTime: '2026-11-26T10:00:00' }],
    taskState: {
      objective: '修复登录接口的报错',
      status: 'RUNNING',
      unfinished: false,
      steps: [{ title: '定位报错', status: 'in_progress' }]
    }
  });

  await page.goto('/chat');
  await page.getByText('登录修复').first().click();

  const banner = page.locator('.task-state-banner');
  await expect(banner).toBeVisible();
  await expect(banner).toContainText('上一任务未完成：');
  await expect(banner).toContainText('修复登录接口的报错');

  await page.locator('.task-state-banner-btn').click();
  await expect(banner).toHaveCount(0);
});
