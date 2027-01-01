import { expect, test } from '@playwright/test';
import { defaultCommandSettings, mockApi } from './fixtures/api';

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
 * RE-03（2026-12-17 调整）：推理强度入口已从界面移除，统一由后端默认 AUTO。
 *
 * 两条端到端约束：
 * 1. 设置页不再展示默认推理强度卡片，默认工作权限仍可保存并持久化，reasoningEffort 保持 AUTO；
 * 2. 聊天页不再展示推理强度与执行预算入口，发送请求时 reasoningEffort 仍按默认 AUTO 下发。
 */
test('设置页隐藏默认推理强度，默认工作权限仍可保存并持久化', async ({ page }) => {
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
  await expect(page.locator('.settings-row', { hasText: '默认推理强度' })).toHaveCount(0);

  const permissionCard = page.locator('.settings-row', { hasText: '默认工作权限' });
  // Element Plus 的 input 被 .el-radio__inner 遮住，点外层 label 更贴近真实操作
  await permissionCard.locator('.el-radio', { hasText: '自动审批' }).click();
  await expect(page.getByText('默认值已保存')).toBeVisible();
  expect(defaults.permission).toBe('AUTO');
  expect(defaults.reasoningEffort).toBe('AUTO');

  await page.reload();
  await expect(
    page.locator('.settings-row', { hasText: '默认工作权限' }).getByRole('radio', { name: '自动审批' })
  ).toBeChecked();
  await expect(page.locator('.settings-row', { hasText: '默认推理强度' })).toHaveCount(0);
});

test('聊天页不再暴露推理强度与执行预算，请求按默认 AUTO 下发', async ({ page }) => {
  await mockApi(page);
  await page.route('**/api/settings/defaults', (route) => route.fulfill({
    json: ok({ model: 'e2e-model', reasoningEffort: 'AUTO', permission: 'MANUAL' })
  }));
  await page.route('**/api/settings/models', (route) => route.fulfill({ json: ok([SUPPORTED_MODEL]) }));

  await page.goto('/chat');
  await expect(page.locator('.chat-pill-btn[title^="调整工作权限"]')).toBeVisible();
  await expect(page.locator('.chat-pill-btn[title^="推理强度"]')).toHaveCount(0);
  await expect(page.getByText('执行预算')).toHaveCount(0);

  const streamRequest = page.waitForRequest(
    (req) => req.url().includes('/api/agent/chat/stream') && req.method() === 'POST'
  );
  const input = page.getByPlaceholder(/输入消息/);
  await input.fill('你好');
  await input.press('Enter');

  const body = (await streamRequest).postDataJSON() as Record<string, unknown>;
  expect(body.reasoningEffort).toBe('AUTO');
  await expect(page.getByText('你好，我是 E2E 助手。')).toBeVisible();
  await expect(page.locator('.chat-pill-btn[title^="推理强度"]')).toHaveCount(0);
  await expect(page.getByText('执行预算')).toHaveCount(0);
});

test('设置页展示命令安全规则，并加载一次命令设置接口', async ({ page }) => {
  const browserErrors: string[] = [];
  page.on('pageerror', (error) => browserErrors.push(error.message));
  page.on('console', (message) => {
    if (message.type() === 'error') browserErrors.push(message.text());
  });

  await mockApi(page);
  let commandSettingRequests = 0;
  await page.route('**/api/settings/command', async (route) => {
    commandSettingRequests += 1;
    await route.fulfill({ json: ok(defaultCommandSettings) });
  });

  await page.goto('/settings');

  await expect(page.getByRole('heading', { name: '默认工作权限' })).toBeVisible();
  await expect(page.getByRole('heading', { name: '快捷键' })).toBeVisible();
  const shortcutTable = page.locator('.shortcuts');
  await expect(shortcutTable).toContainText('聚焦输入框');
  await expect(shortcutTable).not.toContainText('批准当前审批');
  await expect(shortcutTable).not.toContainText('拒绝当前审批');
  await expect(shortcutTable).not.toContainText('切换待审批');
  const rulesToggle = page.locator('.cmd-rules-toggle');
  await expect(rulesToggle).toBeVisible();
  await expect(rulesToggle).toContainText('高级：命令允许 / 拒绝规则');
  await expect(rulesToggle).toHaveAttribute('aria-expanded', 'false');
  await expect(page.locator('.cmd-allow')).toHaveCount(0);
  await rulesToggle.click();
  await expect(rulesToggle).toHaveAttribute('aria-expanded', 'true');
  await expect(page.locator('.cmd-mode')).toHaveCount(0);
  await expect(page.locator('.cmd-allow')).toHaveValue('mvn test\nnpm run *');
  await expect(page.locator('.cmd-deny')).toHaveAttribute('placeholder', '每行一条关键词，如 rm -rf');
  await expect(page.locator('.cmd-allow-hint')).toHaveText('留空用内置白名单；未命中命令将弹窗确认');
  expect(commandSettingRequests).toBe(1);
  expect(browserErrors).toEqual([]);

  await page.screenshot({
    path: test.info().outputPath('settings-with-command-rules.png'),
    fullPage: true
  });
});
