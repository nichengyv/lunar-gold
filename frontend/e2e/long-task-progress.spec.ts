import { expect, test } from '@playwright/test';
import { mockApi } from './fixtures/api';

// 说明：Playwright 的 route.fulfill 无法逐块推送 SSE，因此「阶段随事件推进」由 Vitest 覆盖；
// 这里验证真实组件在长任务期间的当前动作提示、停止与继续、失败分级。

test('长任务运行中显示当前动作与停止入口，停止后收起', async ({ page }) => {
  await mockApi(page, { streamDelayMs: 8000 });
  await page.goto('/chat');

  const input = page.getByPlaceholder(/输入消息/);
  await input.fill('重构这个模块');
  await input.press('Enter');

  // 等待首包期间显示三点动画与当前动作，避免看起来像卡死
  await expect(page.locator('.typing')).toBeVisible({ timeout: 6000 });
  await expect(page.locator('.typing-action')).toContainText('正在');
  await expect(page.locator('.btn-stop')).toBeVisible();

  await page.locator('.btn-stop').click();
  await expect(page.locator('.stopped-hint')).toContainText('已停止生成');
  await expect(page.locator('.typing')).toHaveCount(0);
  await expect(page.locator('.btn-stop')).toHaveCount(0);
});

test('配置类失败在提问气泡内侧标记「去设置」并可跳转设置页', async ({ page }) => {
  await mockApi(page, {
    stream: [
      'event: session_id\ndata: 1\n\n',
      'event: run_id\ndata: 103\n\n',
      'event: error\ndata: 401 Unauthorized: API Key 未配置\n\n'
    ].join('')
  });
  await page.goto('/chat');

  const input = page.getByPlaceholder(/输入消息/);
  await input.fill('改一下 demo.ts');
  await input.press('Enter');

  const actionButton = page.locator('.failed-inline-btn');
  await expect(actionButton).toBeVisible();
  await expect(actionButton).toHaveAttribute('aria-label', '去设置');
  await expect(page.locator('.failed-inline-mark')).toHaveAttribute('title', /401 Unauthorized: API Key 未配置/);

  await actionButton.click();
  await expect(page).toHaveURL(/\/settings\?tab=models/);
  await expect(page.getByRole('heading', { name: '模型服务' })).toBeVisible();
});

test('停止后可以继续，并发送固定续写提示', async ({ page }) => {
  await mockApi(page, { streamDelayMs: 8000 });
  await page.goto('/chat');

  const input = page.getByPlaceholder(/输入消息/);
  await input.fill('写一个长任务');
  await input.press('Enter');

  await page.locator('.btn-stop').click();
  const hint = page.locator('.stopped-hint');
  await expect(hint).toContainText('已停止生成');
  await expect(hint.locator('.continue-btn')).toBeEnabled();

  await hint.locator('.continue-btn').click();
  await expect(page.getByText(/请继续完成上一条未完成的回答/)).toBeVisible();
  await expect(page.locator('.btn-stop')).toBeVisible();
  await expect(page.locator('.stopped-hint .continue-btn')).toBeDisabled();
});
