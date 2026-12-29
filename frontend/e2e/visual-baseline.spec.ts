import { test, expect, type Page, type TestInfo } from '@playwright/test';
import { mockApi } from './fixtures/api';

/**
 * UI 重设计基线截图：只生成像素留档，不做像素断言。
 * 输出到 test-results/visual/<dark|light>/，供后续批次人工比对。
 */

const VIEWPORTS = {
  desktop: { width: 1280, height: 800 },
  medium: { width: 1024, height: 700 },
  narrow: { width: 900, height: 700 }
} as const;

const THEMES = ['dark', 'light'] as const;

async function snap(page: Page, testInfo: TestInfo, theme: string, name: string) {
  await page.waitForTimeout(250);
  await page.screenshot({
    path: `test-results/visual/${theme}/${name}.png`,
    fullPage: false
  });
  // 让 Playwright 把截图挂到报告里，验收时可直接打开
  await testInfo.attach(`${theme}/${name}`, {
    path: `test-results/visual/${theme}/${name}.png`,
    contentType: 'image/png'
  });
}

async function boot(page: Page, theme: (typeof THEMES)[number], viewport: { width: number; height: number }) {
  await page.setViewportSize(viewport);
  await mockApi(page);
  await page.addInitScript((mode: string) => {
    localStorage.setItem('theme', mode);
    localStorage.setItem('themeVersion', '2');
  }, theme);
  await page.goto('/chat');
  await expect(page.locator('.ws-row').first()).toBeVisible();
}

const SETTINGS_TABS: Array<{ tab: string; panel: string; name: string }> = [
  { tab: 'chat', panel: '.shortcuts', name: 'V7-settings-chat' },
  { tab: 'models', panel: '.keys-page', name: 'V8-settings-models' },
  { tab: 'rules', panel: '.rules-panel', name: 'V9-settings-rules' },
  { tab: 'mcp', panel: '.mcp-panel', name: 'V10-settings-mcp' },
  { tab: 'lsp', panel: '.lsp-panel', name: 'V11-settings-lsp' },
  { tab: 'appearance', panel: '.theme-options', name: 'V12-settings-appearance' },
  { tab: 'about', panel: '.about-row', name: 'V13-settings-about' }
];

for (const theme of THEMES) {
  test(`visual baseline: ${theme}`, async ({ page }, testInfo) => {
    test.setTimeout(120_000);

    // V1 首屏空会话
    await boot(page, theme, VIEWPORTS.desktop);
    await expect(page.locator('.chat-empty')).toBeVisible();
    await snap(page, testInfo, theme, 'V1-chat-empty');

    // V2 打开任务详情工作台
    await page.getByRole('button', { name: '任务详情侧边栏' }).click();
    await expect(page.locator('.workbench')).toBeVisible();
    await snap(page, testInfo, theme, 'V2-chat-workbench');

    // V3 1024×700
    await page.setViewportSize(VIEWPORTS.medium);
    await page.goto('/chat');
    await expect(page.locator('.chat-empty')).toBeVisible();
    await snap(page, testInfo, theme, 'V3-chat-1024x700');

    // V4 900×700 侧栏收起态
    await page.setViewportSize(VIEWPORTS.narrow);
    await page.goto('/chat');
    await expect(page.locator('.chat-empty')).toBeVisible();
    await snap(page, testInfo, theme, 'V4-chat-900x700');

    // V5 侧栏「文件」视图：展开多级目录，工具栏提供简报入口，单击文件在右侧工作台打开
    await boot(page, theme, VIEWPORTS.desktop);
    await page.getByRole('tab', { name: '文件' }).click();
    const fileSidebar = page.locator('.sidebar');
    await expect(fileSidebar.locator('.ws-tree-wrap')).toBeVisible();
    await expect(fileSidebar.locator('.ws-row', { hasText: 'src' })).toBeVisible();
    await fileSidebar.locator('.ws-row', { hasText: 'src' }).click();
    await expect(fileSidebar.locator('.ws-row', { hasText: 'components' })).toBeVisible();
    await fileSidebar.locator('.ws-row', { hasText: 'components' }).click();
    await expect(fileSidebar.locator('.ws-row', { hasText: 'HelloWorld.vue' })).toBeVisible();

    // 工具栏 ✦ 打开定向简报小浮层，Esc 关闭后再截图保留干净的多级目录
    await fileSidebar.getByRole('button', { name: '生成定向简报' }).click();
    await expect(page.locator('.ws-brief-pop')).toBeVisible();
    await page.keyboard.press('Escape');
    await expect(page.locator('.ws-brief-pop')).toHaveCount(0);
    await snap(page, testInfo, theme, 'V5-explorer');

    // 单击文件：在右侧工作台文件 tab 打开（全站唯一编辑器）
    await fileSidebar.locator('.ws-row', { hasText: 'HelloWorld.vue' }).click();
    await expect(page.locator('.workbench .wb-tab-file', { hasText: 'HelloWorld.vue' })).toBeVisible();
    await expect(page.locator('.wb-file')).toBeVisible();

    // V6 侧栏工作区 ⋯ 菜单 + 工作区设置对话框
    await page.goto('/chat');
    await expect(page.locator('.ws-row').first()).toBeVisible();
    const moreBtn = page.locator('.sidebar .ws-row .more-btn').first();
    await moreBtn.click();
    const menuItem = page.locator('.el-dropdown-menu__item', { hasText: '工作区设置' });
    await expect(menuItem).toBeVisible();
    await menuItem.click();
    const dialog = page.locator('.el-dialog', { hasText: '工作区设置' });
    await expect(dialog).toBeVisible();
    await page.waitForTimeout(300);
    await moreBtn.evaluate((el) => (el as HTMLElement).click());
    await expect(menuItem).toBeVisible();
    await snap(page, testInfo, theme, 'V6-workspace-menu-dialog');
    await page.keyboard.press('Escape');
    await page.keyboard.press('Escape');

    // V7–V13 设置页七个桌面态 tab
    for (const { tab, panel, name } of SETTINGS_TABS) {
      await page.goto(`/settings?tab=${tab}`);
      await expect(page.locator(panel)).toBeVisible();
      await page.waitForTimeout(300);
      await snap(page, testInfo, theme, name);
    }
  });
}
