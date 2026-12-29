import { expect, test, type Page } from '@playwright/test';
import { changeSetFixture, mockApi } from './fixtures/api';

const sessions = [{ id: 1, title: '交付任务', projectId: 1, updateTime: '2026-11-14T10:00:00' }];

/** 发一条任务，等「待审查改动」卡片出现 */
async function sendTask(page: Page) {
  await page.goto('/chat');
  const input = page.getByPlaceholder(/输入消息/);
  await input.fill('修改 demo.ts');
  await input.press('Enter');
  const card = page.locator('.pfc-card');
  await expect(card).toBeVisible();
  return card;
}

test('折叠态即可全部保留，成功后卡片消失', async ({ page }) => {
  const accepted = changeSetFixture({
    status: 'ACCEPTED',
    statusLabel: '已接受',
    accepted: true,
    totals: { files: 1, additions: 2, deletions: 1, pending: 0, accepted: 1, reverted: 0 },
    changes: [{ ...changeSetFixture().changes[0], status: 'ACCEPTED' }]
  });
  await mockApi(page, {
    sessions,
    changeSet: changeSetFixture(),
    changeSetAfterChange: accepted
  });

  const card = await sendTask(page);
  // P6-08：未展开就有批量操作，且不再渲染交付摘要
  await expect(card.locator('.pfc-list')).toHaveCount(0);
  await expect(card.getByRole('button', { name: '全部撤销' })).toBeVisible();
  await expect(card.getByRole('button', { name: '全部保留' })).toBeVisible();
  await expect(card.locator('.pfc-summary')).toHaveCount(0);

  await card.getByRole('button', { name: '全部保留' }).click();

  // 保留成功后没有待审查文件，卡片整体消失
  await expect(card).toHaveCount(0);
});

test('展开只列文件，点整行在工作台打开并显示路径', async ({ page }) => {
  await mockApi(page, { sessions, changeSet: changeSetFixture() });

  const card = await sendTask(page);
  const headerBox = await card.locator('.pfc-header').boundingBox();
  const bubbleBox = await page.locator('.composer-bubble').boundingBox();
  const areaBox = await page.locator('.composer-area').boundingBox();
  expect(headerBox).not.toBeNull();
  expect(bubbleBox).not.toBeNull();
  expect(areaBox).not.toBeNull();
  expect(Math.abs(headerBox!.height - bubbleBox!.height)).toBeLessThanOrEqual(1);
  expect(Math.abs(headerBox!.y - bubbleBox!.y)).toBeLessThanOrEqual(1);
  // 审查入口贴住会话区最左侧，输入框留在右侧
  expect(headerBox!.x - areaBox!.x).toBeLessThanOrEqual(21);
  expect(headerBox!.x + headerBox!.width).toBeLessThan(bubbleBox!.x);
  await expect(card.locator('.pfc-status')).toHaveCount(0);
  await card.locator('.pfc-toggle').click();

  const drawer = card.locator('.pfc-drawer');
  const drawerBox = await drawer.boundingBox();
  const expandedHeaderBox = await card.locator('.pfc-header').boundingBox();
  expect(drawerBox!.x).toBeGreaterThan(expandedHeaderBox!.x + expandedHeaderBox!.width);
  // 展开抽屉后输入气泡会按可用宽度收窄让位，等布局收敛后再断言两者不重叠
  await expect.poll(async () => {
    const d = await drawer.boundingBox();
    const c = await page.locator('.composer-bubble').boundingBox();
    return Math.round((d?.x ?? 0) + (d?.width ?? 0) - ((c?.x ?? 0) + 1));
  }).toBeLessThanOrEqual(0);
  await page.screenshot({ path: 'test-results/review-drawer-desktop.png', fullPage: true });

  const row = card.locator('.pfc-item').first();
  await expect(row).toContainText('demo.ts');
  await expect(row).toContainText('src');
  await expect(row).toContainText('+2');
  await expect(row).toContainText('-1');
  // 旧版摘要、Run 分组与 inline diff 抽屉都不再出现
  await expect(card.locator('.pfc-summary')).toHaveCount(0);
  await expect(card.locator('.pfc-run-head')).toHaveCount(0);
  await expect(card.locator('.pfc-diff')).toHaveCount(0);

  await row.click();

  // 文件在工作台的标签栏打开；详情头部展示相对路径而不是只有文件名
  await expect(page.locator('.wb-tab-file.active')).toContainText('demo.ts');
  // 监控属于开发者视角，不再占用工作台一级标签
  await expect(page.locator('.wb-tabs').getByText('监控')).toHaveCount(0);
  await expect(page.locator('.fe-file-path')).toContainText('src/demo.ts');
  // 编辑器直接铺满工作台，不再像内嵌一层抽屉卡片
  const widths = await page.evaluate(() => {
    const dock = document.querySelector('.wb-file')?.getBoundingClientRect().width ?? 0;
    const pane = document.querySelector('.fe-pane')?.getBoundingClientRect().width ?? 0;
    return { dock, pane };
  });
  expect(Math.abs(widths.dock - widths.pane)).toBeLessThan(2);
  // 编辑器底色走凹陷区 --bg，工作台面板走 --surface，不再出现 oneDark 更亮的“抽屉”
  const colors = await page.evaluate(() => {
    const probe = document.createElement('div');
    document.body.appendChild(probe);
    probe.style.backgroundColor = 'var(--surface)';
    const dockToken = getComputedStyle(probe).backgroundColor;
    probe.style.backgroundColor = 'var(--bg)';
    const editorToken = getComputedStyle(probe).backgroundColor;
    probe.remove();
    return {
      dock: getComputedStyle(document.querySelector('.workbench') as Element).backgroundColor,
      editor: getComputedStyle(document.querySelector('.cm-editor') as Element).backgroundColor,
      dockToken,
      editorToken
    };
  });
  expect(colors.editor).toBe(colors.editorToken);
  expect(colors.dock).toBe(colors.dockToken);
});

test('保留后编辑器不再标绿，只剩可读内容', async ({ page }) => {
  const accepted = changeSetFixture({
    status: 'ACCEPTED',
    statusLabel: '已接受',
    accepted: true,
    totals: { files: 1, additions: 2, deletions: 1, pending: 0, accepted: 1, reverted: 0 },
    changes: [{ ...changeSetFixture().changes[0], status: 'ACCEPTED' }]
  });
  await mockApi(page, {
    sessions,
    changeSet: changeSetFixture(),
    changeSetAfterChange: accepted
  });

  const card = await sendTask(page);
  await card.locator('.pfc-toggle').click();
  await card.locator('.pfc-item').first().click();
  // 待审查时新增行有绿底
  await expect(page.locator('.cm-line.cm-line-add').first()).toBeVisible();

  // 全部保留后该文件不再需要审查，绿标应消失
  await card.getByRole('button', { name: '全部保留' }).click();
  await expect(card).toHaveCount(0);
  await expect(page.locator('.cm-line.cm-line-add')).toHaveCount(0);
});

test('窄屏审查入口仍与输入框并排，文件抽屉不溢出', async ({ page }) => {
  await page.setViewportSize({ width: 480, height: 760 });
  await mockApi(page, { sessions, changeSet: changeSetFixture() });
  const card = await sendTask(page);

  const headerBox = await card.locator('.pfc-header').boundingBox();
  const bubbleBox = await page.locator('.composer-bubble').boundingBox();
  expect(Math.abs(headerBox!.y - bubbleBox!.y)).toBeLessThanOrEqual(1);
  await card.locator('.pfc-toggle').click();
  const drawerBox = await card.locator('.pfc-drawer').boundingBox();
  expect(drawerBox!.x).toBeGreaterThanOrEqual(0);
  expect(drawerBox!.x + drawerBox!.width).toBeLessThanOrEqual(480);
  expect(await page.evaluate(() => document.documentElement.scrollWidth - window.innerWidth)).toBeLessThanOrEqual(1);
  await page.screenshot({ path: 'test-results/review-drawer-mobile.png', fullPage: true });
});

test('全部撤销遇到外部修改时提示冲突且不覆盖', async ({ page }) => {
  await mockApi(page, {
    sessions,
    changeSet: changeSetFixture(),
    revertResult: {
      ok: false,
      count: 0,
      failed: 0,
      skippedAccepted: 0,
      conflicts: [{ id: 9001, filePath: 'src/demo.ts', reason: '文件在 Agent 修改后被外部改动' }]
    }
  });

  const card = await sendTask(page);
  await card.getByRole('button', { name: '全部撤销' }).click();

  const confirm = page.locator('.el-message-box');
  await expect(confirm).toBeVisible();
  await confirm.getByRole('button', { name: '全部撤销' }).click();

  await expect(page.getByText(/冲突未覆盖：文件在 Agent 修改后被外部改动/)).toBeVisible();
});
