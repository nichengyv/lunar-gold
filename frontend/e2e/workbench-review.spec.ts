import { expect, test, type Page } from '@playwright/test';
import { approvalStream, changeSetFixture, mockApi, usageStream } from './fixtures/api';

async function openWorkbench(page: Page) {
  await page.getByRole('button', { name: '任务详情侧边栏' }).click();
  const wb = page.locator('.workbench');
  await expect(wb).toBeVisible();
  return wb;
}

async function sendMessage(page: Page, text: string) {
  const input = page.getByPlaceholder(/输入消息/);
  await input.fill(text);
  await input.press('Enter');
}

const sessions = [{ id: 1, title: '交付任务', projectId: 1, updateTime: '2026-11-14T10:00:00' }];

test('工作台没有「资料」标签，追踪是带待审批徽标的图标按钮且可来回切换', async ({ page }) => {
  const changeSet = changeSetFixture({
    totals: { files: 2, additions: 3, deletions: 1, pending: 2, accepted: 0, reverted: 0 },
    changes: [
      ...changeSetFixture().changes,
      {
        id: 9002,
        runId: 101,
        turnId: 'turn-e2e',
        filePath: 'src/other.ts',
        action: 'modify',
        source: 'agent',
        additions: 1,
        deletions: 0,
        diffText: '@@ -1 +1 @@\n-old\n+new',
        status: 'PENDING'
      }
    ]
  });
  await mockApi(page, { sessions, changeSet, stream: approvalStream() });
  await page.goto('/chat');
  await sendMessage(page, '修改文件');
  await expect(page.locator('.pfc-card')).toBeVisible();

  const wb = await openWorkbench(page);
  await expect(wb.locator('.wb-tabs')).not.toContainText('资料');
  const traceBtn = wb.getByRole('button', { name: '追踪' });
  await expect(traceBtn).toBeVisible();
  await expect(wb.locator('.wb-trace-badge')).toHaveText('1');
  await expect(traceBtn).toHaveAttribute('title', '追踪（1 项待审批）');

  // 切入追踪：待审批列表可见，图标处于激活态
  await traceBtn.click();
  await expect(traceBtn).toHaveClass(/active/);
  await expect(wb.locator('.trace-approvals')).toBeVisible();
  await expect(wb.locator('.wb-review-summary')).toHaveCount(0);

  // 再点一次回到进入前的「变更」视图
  await traceBtn.click();
  await expect(traceBtn).not.toHaveClass(/active/);
  await expect(wb.locator('.wb-review-summary')).toBeVisible();
  await expect(wb.locator('.wb-change', { hasText: 'src/demo.ts' })).toBeVisible();
});

test('变更列表行内「保留」触发 accept，该行状态变为已保留', async ({ page }) => {
  await mockApi(page, { sessions, changeSet: changeSetFixture() });
  await page.goto('/chat');
  await sendMessage(page, '修改 demo.ts');
  await expect(page.locator('.pfc-card')).toBeVisible();

  const wb = await openWorkbench(page);
  const row = wb.locator('.wb-change', { hasText: 'src/demo.ts' });
  await expect(row).toContainText('待审查');
  await expect(wb.locator('.wb-review-summary')).toContainText('1 个待审查');

  const acceptReq = page.waitForRequest(
    (req) => req.method() === 'POST' && req.url().includes('/api/file-changes/9001/accept')
  );
  await row.getByRole('button', { name: '保留' }).click();
  await acceptReq;

  await expect(row).toContainText('已保留');
  await expect(row.getByRole('button', { name: '保留' })).toHaveCount(0);
  await expect(wb.locator('.wb-review-summary')).toHaveCount(0);
});

test('不支持撤回的行显示标签且「撤回」置灰', async ({ page }) => {
  const changeSet = changeSetFixture({
    changes: [
      {
        id: 9101,
        runId: 101,
        turnId: 'turn-e2e',
        filePath: 'data/huge.bin',
        action: 'modify',
        source: 'edit_file',
        additions: 1,
        deletions: 1,
        diffText: '@@ -1 +1 @@\n-old\n+new',
        status: 'PENDING',
        revertUnsupportedReason: '文件超过 256MB，不支持撤回'
      }
    ],
    totals: { files: 1, additions: 1, deletions: 1, pending: 1, accepted: 0, reverted: 0 }
  });
  await mockApi(page, { sessions, changeSet });
  await page.goto('/chat');
  await sendMessage(page, '修改大文件');
  await expect(page.locator('.pfc-card')).toBeVisible();

  const wb = await openWorkbench(page);
  const row = wb.locator('.wb-change', { hasText: 'data/huge.bin' });
  await expect(row.locator('.wb-unsupported')).toHaveText('不支持撤回');
  await expect(row.getByRole('button', { name: '撤回' })).toBeDisabled();
  await expect(wb.locator('.wb-review-summary').getByRole('button', { name: '全部撤回' })).toBeDisabled();
});

test('编辑器头部「撤回」触发 revert 后重新加载文件内容', async ({ page }) => {
  let fileReads = 0;
  page.on('request', (req) => {
    if (req.method() === 'GET' && req.url().includes('/workspace/file')) fileReads += 1;
  });
  await mockApi(page, { sessions, changeSet: changeSetFixture() });
  await page.goto('/chat');
  await sendMessage(page, '修改 demo.ts');
  await expect(page.locator('.pfc-card')).toBeVisible();

  const wb = await openWorkbench(page);
  await wb.locator('.wb-change', { hasText: 'src/demo.ts' }).locator('.wb-item-name').click();
  const fe = page.locator('.fe-pane');
  await expect(fe).toBeVisible();
  await expect(fe.locator('.fe-review-tag')).toContainText('待审查');
  await expect(page.locator('.cm-content')).toContainText('const demo = 1;');
  const readsBefore = fileReads;

  const revertReq = page.waitForRequest(
    (req) => req.method() === 'POST' && req.url().includes('/api/file-changes/9001/revert')
  );
  await fe.getByRole('button', { name: '撤回' }).click();
  await revertReq;

  await expect(fe.locator('.fe-review-tag')).toHaveCount(0);
  await expect.poll(() => fileReads).toBeGreaterThan(readsBefore);
  await expect(page.locator('.cm-content')).toContainText('const demo = 1;');
});

test('回答底部展示上下文与缓存用量，工作台顶栏不再有状态胶囊，没有 usage 时不占位', async ({ page }) => {
  await mockApi(page, { stream: usageStream() });
  await page.goto('/chat');
  const wb = await openWorkbench(page);
  // 胶囊已从工作台顶栏迁移到回答底部，顶栏不再占位
  await expect(wb.locator('.wsc')).toHaveCount(0);
  await expect(page.locator('.msg-usage')).toHaveCount(0);

  await sendMessage(page, '修改 demo.ts');
  const usage = page.locator('.msg-usage');
  await expect(usage).toContainText('上下文 10%');
  await expect(usage).toContainText('缓存 79%');
  await usage.hover();
  const tip = page.locator('.usage-tip');
  await expect(tip).toBeVisible();
  await expect(tip).toContainText('12.4k tokens');
  await expect(tip).toContainText('9.8k（79%）');
  await expect(tip).toContainText('12.4k / 128k (10%)');
});

test('多文件标签超出宽度时，鼠标滚轮可横向滚动标签栏', async ({ page }) => {
  const changes = Array.from({ length: 10 }, (_, i) => ({
    id: 9300 + i,
    runId: 101,
    turnId: 'turn-e2e',
    filePath: `src/feature-long-name-${i}.ts`,
    action: 'modify',
    source: 'edit_file',
    additions: 1,
    deletions: 0,
    diffText: '@@ -1 +1 @@\n-old\n+new',
    status: 'PENDING'
  }));
  const changeSet = changeSetFixture({
    changes,
    totals: { files: changes.length, additions: 10, deletions: 0, pending: changes.length, accepted: 0, reverted: 0 }
  });
  await page.setViewportSize({ width: 1024, height: 700 });
  await mockApi(page, { sessions, changeSet });
  await page.goto('/chat');
  await sendMessage(page, '修改多个文件');
  await expect(page.locator('.pfc-card')).toBeVisible();

  const wb = await openWorkbench(page);
  await expect(wb.locator('.wsc')).toHaveCount(0);
  for (let i = 0; i < changes.length; i += 1) {
    await wb.locator('.wb-tab', { hasText: '变更' }).click();
    await wb.locator('.wb-change', { hasText: changes[i].filePath }).locator('.wb-item-name').click();
    await expect(wb.locator('.wb-tab-file')).toHaveCount(i + 1);
  }

  const tabs = wb.locator('.wb-tabs');
  const before = await tabs.evaluate((el) => ({
    left: el.scrollLeft,
    scrollWidth: el.scrollWidth,
    clientWidth: el.clientWidth
  }));
  expect(before.scrollWidth).toBeGreaterThan(before.clientWidth);
  await tabs.hover();
  await page.mouse.wheel(0, 200);
  await expect.poll(() => tabs.evaluate((el) => el.scrollLeft)).toBeGreaterThan(0);
});
