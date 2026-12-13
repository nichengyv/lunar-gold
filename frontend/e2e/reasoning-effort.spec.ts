import { expect, test } from '@playwright/test';
import { mockApi } from './fixtures/api';

const ok = (data: unknown = null) => ({ code: 200, message: 'ok', data });

const SUPPORTED_MODEL = {
  id: 'e2e-model',
  name: 'e2e-model',
  provider: 'DEEPSEEK',
  available: true,
  supportsReasoningEffort: true,
  reasoningEfforts: ['AUTO', 'LOW', 'MEDIUM', 'HIGH']
};

/**
 * RE-03：推理强度是页面上唯一的推理控件。
 *
 * 两条端到端约束：
 * 1. 设置页默认值用 reasoningEffort 落库，刷新后仍能恢复；
 * 2. 聊天页只出现「自动 / 低 / 中 / 高」，不再有旧的「深度」档与执行预算入口。
 */
test('设置页保存默认推理强度为「中」后刷新仍保留', async ({ page }) => {
  let defaults = { model: 'e2e-model', reasoningEffort: 'AUTO', permission: 'MANUAL' };
  await mockApi(page);
  // 后注册的路由优先于夹具里的静态默认值，并让 PUT 真正落进内存以便验证恢复
  await page.route('**/api/settings/defaults', async (route) => {
    if (route.request().method() === 'PUT') {
      defaults = { ...defaults, ...(route.request().postDataJSON() as object) };
    }
    return route.fulfill({ json: ok(defaults) });
  });
  await page.route('**/api/settings/models', (route) => route.fulfill({
    json: ok([SUPPORTED_MODEL, { ...SUPPORTED_MODEL, id: 'plain-model', name: 'plain-model', supportsReasoningEffort: false, reasoningEfforts: ['AUTO'] }])
  }));

  await page.goto('/settings');

  const card = page.locator('.card', { hasText: '默认推理强度' });
  await expect(card.getByRole('radio')).toHaveCount(4);
  // Element Plus 的 input 被 .el-radio__inner 遮住，点外层 label 更贴近真实操作
  await card.locator('.el-radio', { hasText: '中' }).click();
  await expect(page.getByText('默认值已保存')).toBeVisible();
  expect(defaults.reasoningEffort).toBe('MEDIUM');

  await page.reload();
  await expect(page.locator('.card', { hasText: '默认推理强度' }).getByRole('radio', { name: '中' })).toBeChecked();
});

test('聊天页只有四档推理强度，没有旧「深度」档', async ({ page }) => {
  await mockApi(page);
  await page.route('**/api/settings/defaults', (route) => route.fulfill({
    json: ok({ model: 'e2e-model', reasoningEffort: 'AUTO', permission: 'MANUAL' })
  }));
  await page.route('**/api/settings/models', (route) => route.fulfill({ json: ok([SUPPORTED_MODEL]) }));

  await page.goto('/chat');

  // 会话头参数只在有任务时出现：先发一条消息建立会话
  const input = page.getByPlaceholder(/输入消息/);
  await input.fill('你好');
  await input.press('Enter');
  await expect(page.getByText('你好，我是 E2E 助手。')).toBeVisible();

  const effortPill = page.locator('.chat-pill-btn[title^="推理强度"]');
  await expect(effortPill).toBeVisible();
  await effortPill.click();

  const menu = page.locator('.el-dropdown-menu:visible');
  await expect(menu).toContainText('自动');
  await expect(menu).toContainText('低');
  await expect(menu).toContainText('中');
  await expect(menu).toContainText('高');
  await expect(menu).not.toContainText('深度');
  await expect(page.getByText('执行预算')).toHaveCount(0);
});

test('设置页不展示命令执行规则，也不再请求命令设置接口', async ({ page }) => {
  const browserErrors: string[] = [];
  page.on('pageerror', (error) => browserErrors.push(error.message));
  page.on('console', (message) => {
    if (message.type() === 'error') browserErrors.push(message.text());
  });

  await mockApi(page);
  let commandSettingRequests = 0;
  await page.route('**/api/settings/command', async (route) => {
    commandSettingRequests += 1;
    await route.fulfill({ json: ok(null) });
  });

  await page.goto('/settings');

  await expect(page.getByRole('heading', { name: '默认工作权限' })).toBeVisible();
  await expect(page.getByRole('heading', { name: '快捷键' })).toBeVisible();
  await expect(page.getByRole('heading', { name: '命令执行', exact: true })).toHaveCount(0);
  await expect(page.getByText('允许列表（每行一条）', { exact: true })).toHaveCount(0);
  expect(commandSettingRequests).toBe(0);
  expect(browserErrors).toEqual([]);

  await page.screenshot({
    path: test.info().outputPath('settings-without-command-rules.png'),
    fullPage: true
  });
});
