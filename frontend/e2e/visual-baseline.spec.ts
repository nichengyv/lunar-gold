import { test, expect, type Page, type TestInfo } from '@playwright/test';
import { approvalStream, changeSetFixture, mockApi, usageStream, type ApiMockOptions } from './fixtures/api';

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

async function bootWith(
  page: Page,
  theme: (typeof THEMES)[number],
  viewport: { width: number; height: number },
  options: ApiMockOptions
) {
  await page.setViewportSize(viewport);
  await mockApi(page, options);
  await page.addInitScript((mode: string) => {
    localStorage.setItem('theme', mode);
    localStorage.setItem('themeVersion', '2');
  }, theme);
  await page.goto('/chat');
  await expect(page.locator('.ws-row').first()).toBeVisible();
}

async function sendChat(page: Page, text: string) {
  const input = page.getByPlaceholder(/输入消息/);
  await input.fill(text);
  await input.press('Enter');
}

const VISUAL_SESSIONS = [{ id: 1, title: '重设计工作台', projectId: 1, updateTime: '2026-12-31T10:00:00' }];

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

// V14–V17：B5a 工作台重塑与胶囊（暗色 / 浅色各一套）
for (const theme of THEMES) {
  test(`visual baseline workbench (B5a): ${theme}`, async ({ page }, testInfo) => {
    test.setTimeout(120_000);

    const changeSet = changeSetFixture({
      totals: { files: 3, additions: 32, deletions: 11, pending: 2, accepted: 1, reverted: 0 },
      changes: [
        {
          id: 9001,
          runId: 101,
          turnId: 'turn-e2e',
          filePath: 'src/App.java',
          action: 'modify',
          source: 'edit_file',
          additions: 30,
          deletions: 10,
          diffText: '@@ -1 +1 @@\n-old\n+new',
          status: 'PENDING'
        },
        {
          id: 9002,
          runId: 101,
          turnId: 'turn-e2e',
          filePath: 'src/Big.bin',
          action: 'modify',
          source: 'run_command',
          additions: 0,
          deletions: 0,
          diffText: '@@ -1 +1 @@\n-old\n+new',
          status: 'PENDING',
          revertUnsupportedReason: '文件超过 256MB，不支持撤回'
        },
        {
          id: 9003,
          runId: 101,
          turnId: 'turn-e2e',
          filePath: 'README.md',
          action: 'modify',
          source: 'edit_file',
          additions: 2,
          deletions: 1,
          diffText: '@@ -1 +1 @@\n-old\n+new',
          status: 'ACCEPTED'
        }
      ]
    });

    await bootWith(page, theme, VIEWPORTS.desktop, { sessions: VISUAL_SESSIONS, changeSet, stream: usageStream() });
    await sendChat(page, '修改 App.java');
    await expect(page.locator('.pfc-card')).toBeVisible();
    await page.getByRole('button', { name: '任务详情侧边栏' }).click();
    const wb = page.locator('.workbench');
    await expect(wb).toBeVisible();
    await expect(wb.locator('.wb-change')).toHaveCount(3);
    await expect(wb.locator('.wsc')).toContainText('上下文 10%');

    // V14 工作台「变更」：2 条 PENDING（含 1 条不支持撤回）+ 1 条已保留，胶囊可见
    await snap(page, testInfo, theme, 'V14-workbench-changes');

    // V17 胶囊悬停提示展开
    await wb.locator('.wsc').hover();
    await expect(page.locator('.wsc-tip')).toBeVisible();
    await snap(page, testInfo, theme, 'V17-capsule-tooltip');
    await page.mouse.move(4, 4);
    await expect(page.locator('.wsc-tip')).toHaveCount(0);

    // V15 打开 PENDING 文件：头部保留/撤回 + diff 装饰 + 未保存状态
    await wb.locator('.wb-change', { hasText: 'src/App.java' }).locator('.wb-item-name').click();
    const fe = page.locator('.fe-pane');
    await expect(fe).toBeVisible();
    await expect(fe.locator('.fe-review-tag')).toContainText('待审查');
    await expect(page.locator('.cm-line.cm-line-add').first()).toBeVisible();
    await page.locator('.cm-content').click();
    await page.keyboard.type('// 未保存修改');
    await expect(fe.locator('.fe-dirty')).toHaveText('未保存');
    await snap(page, testInfo, theme, 'V15-editor-review');

    // 切回「变更」列表并移开鼠标，再缩到 1024，截 V14 的窄屏形态
    await wb.locator('.wb-tab', { hasText: '变更' }).click();
    await expect(wb.locator('.wb-change').first()).toBeVisible();
    await page.mouse.move(4, 4);
    await expect(page.locator('.wsc-tip')).toHaveCount(0);

    // V14（1024×700）：胶囊和标签不重叠，标签区可横向滚动，右侧工具区不被挤出
    await page.setViewportSize(VIEWPORTS.medium);
    await page.waitForTimeout(200);
    const headerOverlap = await page.evaluate(() => {
      const tabs = document.querySelector('.workbench .wb-tabs')?.getBoundingClientRect();
      const capsule = document.querySelector('.workbench .wsc')?.getBoundingClientRect();
      const trace = document.querySelector('.workbench .wb-trace-btn')?.getBoundingClientRect();
      if (!tabs || !capsule || !trace) return null;
      return { tabsRight: tabs.right, capsuleLeft: capsule.left, capsuleRight: capsule.right, traceRight: trace.right, vw: window.innerWidth };
    });
    expect(headerOverlap).not.toBeNull();
    expect(headerOverlap!.tabsRight).toBeLessThanOrEqual(headerOverlap!.capsuleLeft + 1);
    expect(headerOverlap!.capsuleRight).toBeLessThanOrEqual(headerOverlap!.traceRight);
    expect(headerOverlap!.traceRight).toBeLessThanOrEqual(headerOverlap!.vw);
    await snap(page, testInfo, theme, 'V14-workbench-changes-1024x700');
  });

  test(`visual baseline trace (B5a): ${theme}`, async ({ page }, testInfo) => {
    test.setTimeout(120_000);
    const sessionStats = {
      overview: {
        totalRounds: 1,
        totalToolCalls: 2,
        toolSuccessRate: 1,
        uniqueTools: 1,
        uniqueFilesChanged: 1,
        totalDurationMs: 8400,
        reasoningPolicy: 'STANDARD',
        permission: 'MANUAL',
        startedAt: '2026-12-31T10:00:00',
        lastActiveAt: '2026-12-31T10:00:08'
      },
      tools: [],
      files: [],
      timeline: [
        {
          name: 'read_file',
          source: 'builtin',
          argsSummary: '{"path":"src/App.java"}',
          path: 'src/App.java',
          status: 'success',
          costMs: 820
        },
        {
          name: 'edit_file',
          source: 'builtin',
          argsSummary: '{"path":"src/App.java"}',
          path: 'src/App.java',
          additions: 30,
          deletions: 10,
          status: 'success',
          costMs: 1240
        }
      ],
      usage: { promptTokens: 12400, completionTokens: 1200, totalTokens: 13600, cacheReadTokens: 9800 },
      timeBreakdown: { setupMs: 300, toolsMs: 4200, answerMs: 3900, roundsWithSegments: 1 }
    };
    await bootWith(page, theme, VIEWPORTS.desktop, {
      sessions: VISUAL_SESSIONS,
      stream: approvalStream(),
      runEvents: { 102: { runId: 102, state: 'WAITING_APPROVAL', events: [] } },
      sessionStats,
      changeSet: changeSetFixture()
    });
    await sendChat(page, '修改 App.java');
    await expect(page.locator('.approval-card')).toBeVisible();
    await page.getByRole('button', { name: '任务详情侧边栏' }).click();
    const wb = page.locator('.workbench');
    await expect(wb).toBeVisible();
    const traceBtn = wb.getByRole('button', { name: '追踪' });
    await expect(wb.locator('.wb-trace-badge')).toHaveText('1');
    await traceBtn.click();
    await expect(traceBtn).toHaveClass(/active/);
    await wb.locator('.trace-details summary').click();
    await expect(wb.locator('.trace-card').first()).toBeVisible();
    await snap(page, testInfo, theme, 'V16-trace-details');
  });
}