import { expect, test } from '@playwright/test';
import { approvalStream, mockApi, multiApprovalStream } from './fixtures/api';

async function triggerApproval(page: Parameters<typeof mockApi>[0]) {
  await mockApi(page, {
    stream: approvalStream(),
    // 审批挂起时后端轮次停在 WAITING_APPROVAL，前端恢复轮询不会重拉历史把卡片冲掉
    runEvents: { 102: { runId: 102, state: 'WAITING_APPROVAL', events: [] } }
  });
  await page.goto('/chat');
  const input = page.getByPlaceholder(/输入消息/);
  await input.fill('修改 demo.ts');
  await input.press('Enter');
  const card = page.locator('.approval-card');
  await expect(card).toBeVisible();
  return card;
}

test('允许审批后提交 APPROVE 并移除卡片', async ({ page }) => {
  const card = await triggerApproval(page);
  await expect(card.locator('.approval-action')).toHaveText('写入文件');
  await expect(card).toContainText('写入文件');

  const submitted = page.waitForRequest(
    (req) => req.url().includes('/api/agent/approvals/ap-1') && req.method() === 'POST'
  );
  // 单张审批卡的「允许」是唯一实心主操作
  const allowBtn = card.getByRole('button', { name: '允许', exact: true });
  await expect(allowBtn).toHaveClass(/el-button--primary/);
  await allowBtn.click();

  expect((await submitted).postDataJSON()).toMatchObject({ decision: 'APPROVE' });
  await expect(card).toHaveCount(0);
});

test('拒绝审批后提交 REJECT 并移除卡片', async ({ page }) => {
  const card = await triggerApproval(page);

  const submitted = page.waitForRequest(
    (req) => req.url().includes('/api/agent/approvals/ap-1') && req.method() === 'POST'
  );
  await card.getByRole('button', { name: '拒绝', exact: true }).click();

  expect((await submitted).postDataJSON()).toMatchObject({ decision: 'REJECT' });
  await expect(card).toHaveCount(0);
});

/** P5-10-2：发送一条会触发多个审批的消息，返回输入框以便失焦 */
async function triggerMultiApproval(
  page: Parameters<typeof mockApi>[0],
  items: Array<{
    id: string;
    tool: string;
    risk: string;
    path?: string;
    command?: string;
    newFile?: boolean;
    additions?: number;
    deletions?: number;
    diff?: string;
  }>
) {
  await mockApi(page, {
    stream: multiApprovalStream(items),
    runEvents: { 102: { runId: 102, state: 'WAITING_APPROVAL', events: [] } }
  });
  await page.goto('/chat');
  const input = page.getByPlaceholder(/输入消息/);
  await input.fill('执行多项操作');
  await input.press('Enter');
  await expect(page.locator('.approval-card')).toHaveCount(items.length);
  // 模拟真实键盘操作前失焦输入框
  await input.evaluate((el) => (el as HTMLTextAreaElement).blur());
  return input;
}

test('单键 a / d / j / k 不会误触发或切换审批', async ({ page }) => {
  const approvalRequests: string[] = [];
  page.on('request', (req) => {
    if (req.url().includes('/api/agent/approvals/') && req.method() === 'POST') approvalRequests.push(req.url());
  });
  await triggerMultiApproval(page, [
    { id: 'ap-1', tool: 'write_file', risk: 'WRITE', path: 'src/first.ts' },
    { id: 'ap-2', tool: 'edit_file', risk: 'WRITE', path: 'src/second.ts' }
  ]);

  const selected = page.locator('.approval-card.selected');
  await expect(selected).toContainText('first.ts');

  await page.keyboard.press('a');
  await page.keyboard.press('d');
  await page.keyboard.press('j');
  await page.keyboard.press('k');
  await page.waitForTimeout(150);

  expect(approvalRequests).toEqual([]);
  await expect(page.locator('.approval-card')).toHaveCount(2);
  await expect(selected).toContainText('first.ts');
});

test('多审批卡点击切换选中项并切换主操作按钮', async ({ page }) => {
  await triggerMultiApproval(page, [
    { id: 'ap-1', tool: 'write_file', risk: 'WRITE', path: 'src/first.ts' },
    { id: 'ap-2', tool: 'edit_file', risk: 'WRITE', path: 'src/second.ts' }
  ]);
  const first = page.locator('[data-approval-id="ap-1"]');
  const second = page.locator('[data-approval-id="ap-2"]');
  await expect(first.locator('.approval-btn.el-button--primary')).toContainText('允许');
  await expect(second.locator('.approval-btn.el-button--primary')).toHaveCount(0);

  await second.locator('.approval-action').click();
  await expect(second).toHaveClass(/selected/);
  await expect(second.locator('.approval-btn.el-button--primary')).toContainText('允许');
  await expect(first.locator('.approval-btn.el-button--primary')).toHaveCount(0);
});

test('审批更多菜单不被裁剪，本会话总是允许提交 remember SESSION', async ({ page }) => {
  const card = await triggerApproval(page);
  await card.getByRole('button', { name: '更多审批选项' }).click();
  const item = page.locator('.el-dropdown-menu__item', { hasText: '本会话总是允许' });
  await expect(item).toBeVisible();

  const viewport = page.viewportSize()!;
  const box = await item.boundingBox();
  expect(box).not.toBeNull();
  expect(box!.x).toBeGreaterThanOrEqual(0);
  expect(box!.y).toBeGreaterThanOrEqual(0);
  expect(box!.x + box!.width).toBeLessThanOrEqual(viewport.width);
  expect(box!.y + box!.height).toBeLessThanOrEqual(viewport.height);
  const visibleAtCenter = await item.evaluate((el) => {
    const r = el.getBoundingClientRect();
    const top = document.elementFromPoint(r.left + r.width / 2, r.top + r.height / 2);
    return !!top && (el === top || el.contains(top));
  });
  expect(visibleAtCenter).toBe(true);

  const submitted = page.waitForRequest(
    (req) => req.url().includes('/api/agent/approvals/ap-1') && req.method() === 'POST'
  );
  await item.click();
  expect((await submitted).postDataJSON()).toMatchObject({ decision: 'APPROVE', remember: 'SESSION' });
});

test('新建文件审批展开不出现 @@，写文件卡片不展示副作用免责声明', async ({ page }) => {
  await mockApi(page, {
    stream: multiApprovalStream([
      {
        id: 'ap-new',
        tool: 'write_file',
        risk: 'WRITE',
        path: 'src/new-file.ts',
        newFile: true,
        additions: 2,
        deletions: 0,
        diff: '@@ -0,0 +1,2 @@\n+hello\n+world'
      }
    ]),
    runEvents: { 102: { runId: 102, state: 'WAITING_APPROVAL', events: [] } }
  });
  await page.goto('/chat');
  const input = page.getByPlaceholder(/输入消息/);
  await input.fill('新建文件');
  await input.press('Enter');

  const card = page.locator('.approval-card');
  await expect(card).toBeVisible();
  await expect(card.locator('.approval-btn.el-button--primary')).toContainText('允许');
  await card.getByRole('button', { name: '查看审批详情' }).click();
  const details = card.locator('.approval-details');
  await expect(details).toBeVisible();
  await expect(details).not.toContainText('@@');
  await expect(details).toContainText('hello');
  await expect(details).toContainText('world');
  await expect(details).not.toContainText('其他副作用不可撤回');
  await expect(details.locator('.approval-full-path')).toHaveCount(0);
});

test('混合队列批量只提交低风险项，高危仍需逐条处理', async ({ page }) => {
  await triggerMultiApproval(page, [
    { id: 'ap-1', tool: 'write_file', risk: 'WRITE', path: 'src/first.ts' },
    { id: 'ap-2', tool: 'edit_file', risk: 'WRITE', path: 'src/second.ts' },
    { id: 'ap-3', tool: 'run_command', risk: 'EXECUTE', command: 'rm -rf build' }
  ]);

  const batchRequested = page.waitForRequest(
    (req) => req.url().includes('/api/agent/approvals/batch') && req.method() === 'POST'
  );
  await page.getByRole('button', { name: /允许全部低风险（2）/ }).click();

  expect((await batchRequested).postDataJSON()).toEqual({
    sessionId: 1,
    approvalIds: ['ap-1', 'ap-2']
  });

  // 低风险卡片自动消失，命令审批保留且批量入口隐藏
  await expect(page.locator('.approval-card')).toHaveCount(1);
  await expect(page.locator('[data-approval-id="ap-3"]')).toContainText('rm -rf build');
  await expect(page.locator('.approval-batch-btn')).toHaveCount(0);
});

test('命令审批展示风险并复制完整命令', async ({ page }) => {
  const runtimeErrors: string[] = [];
  page.on('pageerror', (error) => runtimeErrors.push(error.message));
  page.on('console', (message) => {
    if (message.type() === 'error') runtimeErrors.push(message.text());
  });
  await page.context().grantPermissions(['clipboard-read', 'clipboard-write']);
  const command = 'npm run build && npm run test';
  await triggerMultiApproval(page, [{ id: 'ap-command', tool: 'run_command', risk: 'EXECUTE', command }]);

  const card = page.locator('.approval-card');
  await expect(card.locator('.approval-action')).toHaveText('执行命令');
  await expect(card.locator('.approval-cmd')).toContainText(command);
  await expect(card.locator('.approval-cmd-full')).toHaveCount(0);

  await card.getByRole('button', { name: '查看审批详情' }).click();
  await expect(card.locator('.approval-cmd-full')).toContainText(command);
  await expect(card.locator('.approval-risk-note')).toHaveCount(0);
  await expect(card.locator('.approval-details')).not.toContainText('其他副作用不可撤回');
  await card.getByRole('button', { name: '复制完整命令' }).click();

  await expect(card.getByRole('button', { name: '已复制' })).toBeVisible();
  expect(await page.evaluate(() => navigator.clipboard.readText())).toBe(command);
  expect(runtimeErrors).toEqual([]);
  await page.screenshot({ path: 'test-results/p3-command-approval.png', fullPage: true });
});

test('破坏性命令展开显示不可撤回提示，普通命令不再展示固定免责声明', async ({ page }) => {
  await triggerMultiApproval(page, [
    { id: 'ap-destructive', tool: 'run_command', risk: 'DESTRUCTIVE', command: 'rm -rf build' }
  ]);

  const card = page.locator('.approval-card');
  await card.getByRole('button', { name: '查看审批详情' }).click();
  await expect(card.locator('.approval-risk-note')).toHaveText('此操作不可撤回，请谨慎确认');
  await expect(card.locator('.approval-details')).not.toContainText('其他副作用不可撤回');
});

test('追踪页回看审批历史来源，切会话不串历史', async ({ page }) => {
  await mockApi(page, {
    sessions: [
      { id: 1, title: '当前会话', projectId: 1, updateTime: '2026-11-14T10:00:00' },
      { id: 2, title: '另一个会话', projectId: 1, updateTime: '2026-11-14T09:00:00' }
    ],
    approvalHistory: {
      1: [
        { approvalId: 'ap-a', tool: 'write_file', risk: 'WRITE', state: 'APPROVED', decisionSource: 'USER', decisionTime: '2026-11-14T10:01:00', createTime: '2026-11-14T10:00:30', rememberSession: false },
        { approvalId: 'ap-b', tool: 'edit_file', risk: 'WRITE', state: 'APPROVED', decisionSource: 'BATCH', decisionTime: '2026-11-14T10:02:00', createTime: '2026-11-14T10:00:40', rememberSession: false },
        { approvalId: 'ap-c', tool: 'run_command', risk: 'EXECUTE', state: 'REJECTED', decisionSource: 'TIMEOUT', decisionTime: '2026-11-14T10:03:00', createTime: '2026-11-14T10:01:00', rememberSession: false },
        { approvalId: 'ap-d', tool: 'delete_file', risk: 'DESTRUCTIVE', state: 'REJECTED', decisionSource: 'SESSION_STOP', decisionTime: '2026-11-14T10:04:00', createTime: '2026-11-14T10:02:00', rememberSession: false },
        { approvalId: 'ap-e', tool: 'write_file', risk: 'WRITE', state: 'APPROVED', decisionSource: null, decisionTime: '2026-11-14T10:05:00', createTime: '2026-11-14T10:03:00', rememberSession: true }
      ],
      2: []
    }
  });
  await page.goto('/chat');
  // 打开已有会话（不在运行中，才能验证切会话隔离）
  await page.locator('.session-item', { hasText: '当前会话' }).click();

  // 打开右侧工作台，再切到追踪页
  await page.getByTitle('任务详情侧边栏').click();
  await page.getByRole('button', { name: /追踪/ }).click();
  const history = page.locator('.trace-approval-history');
  await expect(history).toBeVisible();
  await expect(history).toContainText('本人 · 批量');
  await expect(history).toContainText('超时自动拒绝');
  await expect(history).toContainText('会话停止');
  await expect(history).toContainText('来源未知');
  await expect(history).toContainText('本会话总是允许');

  // 切到另一个会话：旧会话历史不能串过来
  await page.locator('.session-item', { hasText: '另一个会话' }).click();
  await expect(page.locator('.trace-approval-history')).toHaveCount(0);
});
