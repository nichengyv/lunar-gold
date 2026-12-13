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
  await expect(summary).toHaveText('已读取 2 个文件，编辑 3 个文件，搜索 1 次，查找文件 1 次，查看 1 次目录');

  await page.locator('.progress-toggle').last().click();
  await expect(page.getByText('思考过程')).toBeVisible();
  await expect(page.getByText('准备阶段：确认工作区结构')).toBeVisible();
  await page.getByText('展开全部').click();
  await expect(page.getByText('先确认 A.java 的结构')).toBeVisible();
  await expect(page.getByText('查找文件 *.java')).toBeVisible();
  await expect(page.getByText('批量修改 2 个文件')).toBeVisible();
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
