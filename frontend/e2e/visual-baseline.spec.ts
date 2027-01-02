import { test, expect, type Page, type TestInfo } from '@playwright/test';
import { approvalStream, changeSetFixture, mockApi, multiApprovalStream, questionStream, usageStream, type ApiMockOptions } from './fixtures/api';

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
    const gitBadge = page.locator('.git-badge');
    await expect(gitBadge).toBeVisible();
    await expect(gitBadge.locator('.git-badge-branch')).toHaveText('main');
    await expect(gitBadge.locator('.git-badge-count')).toHaveText('3');
    await expect(gitBadge).toHaveAttribute('title', 'Git 分支 main · 3 个未提交改动（只读）');
    await snap(page, testInfo, theme, 'V1-chat-empty');

    // V2 打开任务详情工作台
    await page.getByRole('button', { name: '任务详情侧边栏' }).click();
    await expect(page.locator('.workbench')).toBeVisible();
    await snap(page, testInfo, theme, 'V2-chat-workbench');

    // V3 1024×700（宽度 = 1024 时仍显示改动计数）
    await page.setViewportSize(VIEWPORTS.medium);
    await page.goto('/chat');
    await expect(page.locator('.chat-empty')).toBeVisible();
    await expect(gitBadge.locator('.git-badge-branch')).toHaveText('main');
    await expect(gitBadge.locator('.git-badge-count')).toHaveText('3');
    await snap(page, testInfo, theme, 'V3-chat-1024x700');

    // V4 900×700 侧栏收起态（宽度 <1024 时隐藏计数，只留图标和分支名）
    await page.setViewportSize(VIEWPORTS.narrow);
    await page.goto('/chat');
    await expect(page.locator('.chat-empty')).toBeVisible();
    await expect(gitBadge.locator('.git-badge-branch')).toHaveText('main');
    await expect(gitBadge.locator('.git-badge-count')).toHaveCount(0);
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
      if (tab === 'models') {
        await expect(page.locator('.key-custom-tag')).toContainText('自定义 2 个');
        await expect(page.locator('.field-label', { hasText: '自定义模型 ID' })).toBeVisible();
      }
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
    // 顶栏不再占用状态胶囊宽度，上下文水位与缓存明细迁移到回答底部用量
    await expect(wb.locator('.wsc')).toHaveCount(0);
    await expect(page.locator('.msg-usage')).toContainText('上下文 10%');
    await expect(page.locator('.msg-usage')).toContainText('缓存 79%');

    // V14 工作台「变更」：2 条 PENDING（含 1 条不支持撤回）+ 1 条已保留，顶栏标签区更宽
    await snap(page, testInfo, theme, 'V14-workbench-changes');

    // V17 回答底部用量浮层展开
    await page.locator('.msg-usage').hover();
    await expect(page.locator('.usage-tip')).toBeVisible();
    await snap(page, testInfo, theme, 'V17-usage-tooltip');
    await page.mouse.move(4, 4);
    await expect(page.locator('.usage-tip')).toBeHidden();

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
    await expect(page.locator('.usage-tip')).toBeHidden();

    // V14（1024×700）：无胶囊占位，标签区与右侧工具区不重叠，标签区可横向滚轮滚动
    await page.setViewportSize(VIEWPORTS.medium);
    await page.waitForTimeout(200);
    await expect(wb.locator('.wsc')).toHaveCount(0);
    const headerOverlap = await page.evaluate(() => {
      const tabs = document.querySelector('.workbench .wb-tabs')?.getBoundingClientRect();
      const trace = document.querySelector('.workbench .wb-trace-btn')?.getBoundingClientRect();
      if (!tabs || !trace) return null;
      return { tabsRight: tabs.right, traceLeft: trace.left, traceRight: trace.right, vw: window.innerWidth };
    });
    expect(headerOverlap).not.toBeNull();
    expect(headerOverlap!.tabsRight).toBeLessThanOrEqual(headerOverlap!.traceLeft + 1);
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

// V18–V24：B5b 对话区视觉统一 + 小功能收口（暗色 / 浅色各一套）
for (const theme of THEMES) {
  test(`visual baseline conversation (B5b): ${theme}`, async ({ page }, testInfo) => {
    test.setTimeout(180_000);

    // V18 完整一轮对话：提问气泡 + 思考链展开 + 代码块 + 文件已更改块 + 用量
    const trace = {
      thinking: '先读取 App.java，确认现有入口后再补实现。',
      reasoning: '用户希望给 App.java 补一个跑马灯函数；先看现有代码风格，再写最小实现并补单测。',
      tools: [
        { name: 'read_file', args: '{"path":"src/App.java"}', status: 'success', result: 'ok', costMs: 120 },
        { name: 'edit_file', args: '{"path":"src/App.java"}', status: 'success', result: 'ok', costMs: 840 }
      ],
      changes: [
        { path: 'src/App.java', action: 'modify', source: 'edit_file', additions: 12, deletions: 3, diff: '' },
        { path: 'src/App.test.ts', action: 'create', source: 'edit_file', additions: 8, deletions: 0, diff: '' }
      ],
      durationMs: 8400,
      usage: { promptTokens: 1200, completionTokens: 800, totalTokens: 2000 }
    };
    const history = [
      { id: 11, role: 'USER', content: '帮我把 App.java 里加一个跑马灯函数', createTime: '2026-12-31T10:00:00' },
      {
        id: 12,
        role: 'ASSISTANT',
        content: '已完成修改：\n\n```ts\nconst marquee = (text: string) => text.trim();\n```\n\n并补充了单测。',
        trace: JSON.stringify(trace),
        createTime: '2026-12-31T10:00:08'
      }
    ];
    await bootWith(page, theme, VIEWPORTS.desktop, {
      sessions: VISUAL_SESSIONS,
      messages: { 1: history }
    });
    await page.locator('.session-item', { hasText: '重设计工作台' }).locator('.session-main').click();
    await expect(page.locator('.message.assistant')).toBeVisible();
    await page.locator('.progress-toggle').click();
    await expect(page.locator('.exec-body')).toBeVisible();
    await expect(page.locator('.timeline')).toBeVisible();
    await page.locator('.fc-summary').click();
    await expect(page.locator('.file-change-list')).toBeVisible();
    await expect(page.locator('.msg-usage')).toBeVisible();
    await page.locator('.messages').evaluate((el) => {
      el.scrollTop = el.scrollHeight;
    });
    await snap(page, testInfo, theme, 'V18-conversation-complete');

    // V19 审批队列 2 卡：选中/未选中 + 一张破坏性 + 停止态发送按钮，且不与底部输入区重叠
    await bootWith(page, theme, VIEWPORTS.desktop, {
      sessions: VISUAL_SESSIONS,
      stream: multiApprovalStream([
        { id: 'ap-write', tool: 'write_file', risk: 'WRITE', path: 'src/App.ts' },
        { id: 'ap-destructive', tool: 'run_command', risk: 'DESTRUCTIVE', command: 'rm -rf build' }
      ]),
      runEvents: { 102: { runId: 102, state: 'WAITING_APPROVAL', events: [] } }
    });
    await sendChat(page, '整理构建产物');
    await expect(page.locator('.approval-card')).toHaveCount(2);
    await expect(page.locator('.approval-card.selected')).toContainText('App.ts');
    await expect(page.locator('.approval-card.destructive')).toContainText('rm -rf build');
    await expect(page.locator('.btn-stop')).toBeVisible();
    const approvalBox = await page.locator('.approval-queue').boundingBox();
    const composerBox = await page.locator('.composer-area').boundingBox();
    expect(approvalBox).not.toBeNull();
    expect(composerBox).not.toBeNull();
    expect(approvalBox!.y + approvalBox!.height).toBeLessThanOrEqual(composerBox!.y + 1);
    // 两张审批卡必须同宽，且整组卡片不与底部断线恢复提示条重叠
    const cardWidths = await page
      .locator('.approval-card')
      .evaluateAll((els) => els.map((e) => Math.round(e.getBoundingClientRect().width)));
    expect(cardWidths).toHaveLength(2);
    expect(cardWidths[0]).toBe(cardWidths[1]);
    await expect(page.locator('.stream-status')).toBeVisible();
    const noticeBox = await page.locator('.stream-status').boundingBox();
    expect(noticeBox).not.toBeNull();
    expect(approvalBox!.y + approvalBox!.height).toBeLessThanOrEqual(noticeBox!.y + 1);
    await snap(page, testInfo, theme, 'V19-approval-cards');

    // V20 询问卡：推荐项 + 选中项 + 自由输入框同屏
    await bootWith(page, theme, VIEWPORTS.desktop, {
      sessions: VISUAL_SESSIONS,
      stream: questionStream(),
      runEvents: { 103: { runId: 103, state: 'WAITING_USER_INPUT', events: [] } }
    });
    await sendChat(page, '这次改接口还是加包装？');
    await expect(page.locator('.userq-card')).toBeVisible();
    await page.locator('.userq-option').first().click();
    await expect(page.locator('.userq-option.selected')).toBeVisible();
    await expect(page.locator('.userq-option.recommended')).toBeVisible();
    // 补充说明默认收起为轻量触发项，点击后再展开 textarea
    await page.locator('.userq-add-note').click();
    await page.locator('.userq-textarea').fill('尽量保留现有调用方式');
    await snap(page, testInfo, theme, 'V20-ask-user-card');

    // V21 待审查入口 + 抽屉展开（含不支持撤回行）+ 桌宠气泡同屏
    const reviewSet = changeSetFixture({
      totals: { files: 2, additions: 12, deletions: 3, pending: 2, accepted: 0, reverted: 0 },
      changes: [
        {
          id: 9201,
          runId: 101,
          turnId: 'turn-e2e',
          filePath: 'src/App.java',
          action: 'modify',
          source: 'edit_file',
          additions: 12,
          deletions: 3,
          diffText: '@@ -1 +1 @@\n-old\n+new',
          status: 'PENDING'
        },
        {
          id: 9202,
          runId: 101,
          turnId: 'turn-e2e',
          filePath: 'data/huge.bin',
          action: 'modify',
          source: 'edit_file',
          additions: 0,
          deletions: 0,
          diffText: '@@ -1 +1 @@\n-old\n+new',
          status: 'PENDING',
          revertUnsupportedReason: '文件超过 256MB，不支持撤回'
        }
      ]
    });
    await bootWith(page, theme, VIEWPORTS.desktop, { sessions: VISUAL_SESSIONS, changeSet: reviewSet });
    await sendChat(page, '修改大文件');
    await expect(page.locator('.pfc-card')).toBeVisible();
    await page.locator('.pfc-toggle').click();
    await expect(page.locator('.pfc-drawer')).toBeVisible();
    await expect(page.locator('.pfc-unsupported')).toBeVisible();
    await expect(page.locator('.composer-bubble')).toBeVisible();
    await snap(page, testInfo, theme, 'V21-review-drawer-pet');

    // V22 设置 → 对话默认 → 命令安全规则：默认折叠为一行，展开后正常态 + 400 错误态
    await page.setViewportSize(VIEWPORTS.desktop);
    await mockApi(page, { commandSaveError: '规则 "*" 无效：星号不能单独使用' });
    await page.addInitScript((mode: string) => {
      localStorage.setItem('theme', mode);
      localStorage.setItem('themeVersion', '2');
    }, theme);
    await page.goto('/settings?tab=chat');
    const rules = page.locator('.cmd-rules');
    await expect(rules).toBeVisible();
    await rules.scrollIntoViewIfNeeded();
    await expect(page.locator('.cmd-rules-toggle')).toHaveAttribute('aria-expanded', 'false');
    await expect(page.locator('.cmd-allow')).toHaveCount(0);
    await page.locator('.cmd-rules-toggle').click();
    await expect(page.locator('.cmd-allow')).toHaveValue('mvn test\nnpm run *');
    await rules.scrollIntoViewIfNeeded();
    await snap(page, testInfo, theme, 'V22-command-rules');
    await page.locator('.cmd-allow').fill('*');
    await rules.getByRole('button', { name: '保存' }).click();
    await expect(page.locator('.cmd-save-error')).toContainText('星号不能单独使用');
    await expect(page.locator('.cmd-allow')).toHaveValue('*');
    await rules.scrollIntoViewIfNeeded();
    await snap(page, testInfo, theme, 'V22-command-rules-error');

    // V23 侧栏当前会话 ⋯ 菜单展开（含导出为 Markdown）
    await bootWith(page, theme, VIEWPORTS.desktop, {
      sessions: [
        { id: 1, title: '重设计工作台', projectId: 1, updateTime: '2026-12-31T10:00:00' },
        { id: 2, title: '历史任务', projectId: 1, updateTime: '2026-12-30T10:00:00' }
      ]
    });
    await page.locator('.session-item', { hasText: '重设计工作台' }).locator('.session-main').click();
    const activeItem = page.locator('.session-item.active', { hasText: '重设计工作台' });
    await activeItem.locator('.more-btn').click();
    await expect(page.locator('.el-dropdown-menu__item', { hasText: '导出为 Markdown' })).toBeVisible();
    await snap(page, testInfo, theme, 'V23-session-menu-export');

    // V24 设置侧栏显示「扩展工具 (MCP)」+ 页面标题
    await page.goto('/settings?tab=mcp');
    await expect(page.locator('.mcp-panel')).toBeVisible();
    await expect(page.locator('.sidebar').getByText('扩展工具 (MCP)')).toBeVisible();
    await expect(page.locator('.settings-content').getByRole('heading', { name: '扩展工具 (MCP)' })).toBeVisible();
    await snap(page, testInfo, theme, 'V24-mcp-naming');
  });
}