import { expect, test } from '@playwright/test';
import { mockApi } from './fixtures/api';

/** 多条工具事件：验证执行摘要按文件/搜索/命令聚合，且折叠状态可见 */
function toolSummaryStream(): string {
  const tool = (name: string, args: Record<string, unknown>, content: string) =>
    `event: tool_call\ndata: ${JSON.stringify({ tool: name, args: JSON.stringify(args) })}\n\n`
    + `event: tool_result\ndata: ${JSON.stringify({ tool: name, success: true, content, costMs: 8 })}\n\n`;
  return [
    'event: session_id\ndata: 1\n\n',
    'event: run_id\ndata: 103\n\n',
    'event: turn_id\ndata: turn-a1\n\n',
    `event: reasoning\ndata: ${JSON.stringify({ text: '先确认 A.java 的结构，再替换类名，最后用搜索验证没有遗漏。' })}\n\n`,
    `event: thinking\ndata: ${JSON.stringify({ thought: '准备阶段：确认工作区结构' })}\n\n`,
    tool('read_file', { path: 'A.java' }, 'class A {}'),
    tool('read_file', { path: 'B.java' }, 'class B {}'),
    tool('edit_file', { path: 'A.java', oldText: 'class A', newText: 'class A2' }, '替换成功'),
    tool('edit_files', {
      edits: [
        { path: 'A.java', oldText: 'class A2', newText: 'class A3' },
        { path: 'B.java', oldText: 'class B', newText: 'class B2' }
      ]
    }, '批量替换成功'),
    tool('search_files', { pattern: 'class B' }, 'B.java:1: class B {}'),
    tool('find_files', { pattern: '*.java', path: 'src' }, 'src/A.java'),
    tool('find_references', { symbol: 'A' }, '找到「A」2 处（声明 1、引用 1）'),
    tool('repo_map', { path: 'src' }, '目录：src\nsrc/\n  A.java：class A'),
    tool('list_dir', { path: 'src' }, 'src: A.java B.java'),
    `event: content\ndata: ${JSON.stringify({
      text: '改动在 [A.java](file:///D:/e2e-workspace/A.java)，透明度从 `0.8` 改为 **0.5**。'
    })}\n\n`,
    `event: completion\ndata: ${JSON.stringify({ status: 'COMPLETED', message: '已完成', filesChanged: true })}\n\n`,
    'event: done\ndata: {}\n\n'
  ].join('');
}

test('执行摘要展示文件与搜索操作计数', async ({ page }) => {
  const runtimeErrors: string[] = [];
  page.on('pageerror', (error) => runtimeErrors.push(error.message));
  page.on('console', (message) => {
    if (message.type() === 'error') runtimeErrors.push(message.text());
  });

  await mockApi(page, { stream: toolSummaryStream() });
  await page.goto('/chat');
  const input = page.getByPlaceholder(/输入消息/);
  await input.fill('读取文件并搜索');
  await input.press('Enter');

  const summary = page.locator('.progress-actions').last();
  await expect(summary).toHaveText(
    '已读取 2 个文件，编辑 3 个文件，搜索代码 1 次，按文件名查找 1 次，查找引用 1 次，查看结构 1 次，查看 1 次目录'
  );

  await page.locator('.progress-toggle').last().click();
  // 区域一：思考过程（模型真实思考直接可见）+ 准备阶段提示
  await expect(page.getByText('思考过程')).toBeVisible();
  await expect(page.getByText('准备阶段：确认工作区结构')).toBeVisible();
  await expect(page.getByText('先确认 A.java 的结构')).toBeVisible();
  // 工作过程在工作详情按钮下面，默认折叠
  await expect(page.locator('.work-details')).toHaveCount(0);
  await page.locator('.work-details-toggle').click();
  await expect(page.locator('.work-details')).toBeVisible();
  // 摘要行与工作详情里都会出现聚合计数，这里限定在工作详情区域内断言
  const workDetails = page.locator('.work-details');
  await expect(workDetails.getByText('搜索代码 1 次')).toBeVisible();
  await expect(workDetails.getByText('按文件名查找 1 次')).toBeVisible();
  await expect(workDetails.getByText('查找引用 1 次')).toBeVisible();
  await expect(page.getByText('查看结构 src')).toBeVisible();
  await expect(page.getByText('批量修改 2 个文件')).toBeVisible();

  // 文件/查找/引用分组可展开查看具体目标
  await page.locator('.tool-group-row', { hasText: '已读取 2 个文件' }).click();
  await expect(page.locator('.tool-group-item', { hasText: 'A.java' })).toBeVisible();
  await page.locator('.tool-group-row', { hasText: '按文件名查找 1 次' }).click();
  await expect(page.getByText('查找文件名 *.java')).toBeVisible();
  await page.locator('.tool-group-row', { hasText: '查找引用 1 次' }).click();
  await expect(page.getByText('查找引用 A')).toBeVisible();
  // 成功步骤不再显示「已完成」
  await expect(page.locator('.step-state')).toHaveCount(0);

  // 正文里只有文件引用是彩色，行内代码与加粗与正文同色
  const bodyColor = await page.locator('.md-content p').first()
    .evaluate((el) => getComputedStyle(el).color);
  const codeColor = await page.locator('.md-content code').first()
    .evaluate((el) => getComputedStyle(el).color);
  const linkColor = await page.locator('.md-content a[href^="file://"]').first()
    .evaluate((el) => getComputedStyle(el).color);
  expect(codeColor).toBe(bodyColor);
  expect(linkColor).not.toBe(bodyColor);

  // 点击文件引用在侧边栏打开对应文件，而不是在页面内导航
  await page.locator('.md-content a[href^="file://"]').first().click();
  await expect(page.locator('.fe-pane')).toBeVisible();
  await expect(page).not.toHaveURL(/A\.java/);

  await page.screenshot({ path: 'test-results/a1-execution-summary.png', fullPage: true });
  expect(runtimeErrors).toEqual([]);
});

test('追踪面板的 Token 卡片展示缓存命中率', async ({ page }) => {
  const runtimeErrors: string[] = [];
  page.on('pageerror', (error) => runtimeErrors.push(error.message));
  page.on('console', (message) => {
    if (message.type() === 'error') runtimeErrors.push(message.text());
  });

  await mockApi(page, {
    stream: toolSummaryStream(),
    sessionStats: {
      overview: {
        totalRounds: 1,
        totalToolCalls: 10,
        toolSuccessRate: 1,
        uniqueTools: 8,
        uniqueFilesChanged: 2,
        totalDurationMs: 100400,
        reasoningPolicy: 'FAST',
        permission: 'AUTO',
        startedAt: null,
        lastActiveAt: null
      },
      tools: [],
      files: [],
      timeline: [],
      usage: {
        promptTokens: 111622,
        completionTokens: 3212,
        totalTokens: 114834,
        cacheReadTokens: 100736
      }
    }
  });
  await page.goto('/chat');
  const input = page.getByPlaceholder(/输入消息/);
  await input.fill('读取文件并搜索');
  await input.press('Enter');

  await page.getByRole('button', { name: '任务详情侧边栏' }).click();
  await page.getByRole('button', { name: '追踪' }).click();
  await page.locator('.trace-details summary').click();
  const tokenCard = page.locator('.trace-card').filter({ hasText: 'Token' });
  await expect(tokenCard).toBeVisible();
  await expect(tokenCard).toHaveAttribute('title', /缓存命中/);
  await expect(tokenCard.getByText('缓存命中 90%')).toBeVisible();
  expect(await tokenCard.getAttribute('title')).toContain('90%');

  await page.screenshot({ path: 'test-results/a1-09-cache-usage.png', fullPage: true });
  expect(runtimeErrors).toEqual([]);
});
