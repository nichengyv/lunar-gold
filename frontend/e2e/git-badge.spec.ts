import { expect, test, type Page } from '@playwright/test';
import {
  E2E_PROJECT,
  changeSetFixture,
  mockApi,
  usageStream,
  type ApiMockOptions
} from './fixtures/api';

const sessions = [{ id: 1, title: '交付任务', projectId: 1, updateTime: '2026-12-31T10:00:00' }];

async function sendMessage(page: Page, text: string) {
  const input = page.getByPlaceholder(/输入消息/);
  await input.fill(text);
  await input.press('Enter');
}

test('Git 仓库在面包屑工作区名后显示只读分支微标与改动数', async ({ page }) => {
  await mockApi(page, { sessions });
  await page.goto('/chat');
  const badge = page.locator('.git-badge');
  await expect(badge).toBeVisible();
  await expect(badge.locator('.git-badge-branch')).toHaveText('main');
  await expect(badge.locator('.git-badge-count')).toHaveText('3');
  await expect(badge).toHaveAttribute('title', 'Git 分支 main · 3 个未提交改动（只读）');

  const order = await page.locator('.titlebar-breadcrumb').evaluate((el) =>
    Array.from(el.children).map((child) => child.className)
  );
  expect(order[0]).toContain('crumb-workspace');
  expect(order[1]).toContain('git-badge');
  expect(order[2]).toContain('crumb-sep');

  expect(await badge.evaluate((el) => el.tagName)).toBe('SPAN');
  const appRegion = await badge.evaluate((el) =>
    getComputedStyle(el).getPropertyValue('-webkit-app-region').trim()
  );
  expect(appRegion).toBe('no-drag');
  await expect(page.getByRole('button', { name: '任务详情侧边栏' })).toBeVisible();
  expect(await page.evaluate(() => document.documentElement.scrollWidth <= window.innerWidth)).toBe(true);
});

test('dirtyCount 为 0 时只显示分支名，不显示 · 0', async ({ page }) => {
  await mockApi(page, {
    sessions,
    gitSummary: { isGitRepo: true, branch: 'release/1.2', dirtyCount: 0 }
  });
  await page.goto('/chat');
  const badge = page.locator('.git-badge');
  await expect(badge).toBeVisible();
  await expect(badge.locator('.git-badge-branch')).toHaveText('release/1.2');
  await expect(badge.locator('.git-badge-count')).toHaveCount(0);
  await expect(badge.locator('.git-badge-sep')).toHaveCount(0);
  await expect(badge).not.toContainText('·');
  await expect(badge).not.toContainText('0');
  await expect(badge).toHaveAttribute('title', 'Git 分支 release/1.2（只读）');
});

test('非 Git 仓库静默隐藏微标且不弹提示', async ({ page }) => {
  await mockApi(page, {
    sessions,
    gitSummary: { isGitRepo: false, branch: null, dirtyCount: 0 }
  });
  const nonGitResponse = page.waitForResponse((res) => res.url().includes('/workspace/git-summary'));
  await page.goto('/chat');
  await nonGitResponse;
  await expect(page.locator('.ws-row').first()).toBeVisible();
  await expect(page.locator('.git-badge')).toHaveCount(0);
  await expect(page.locator('.el-message')).toHaveCount(0);
});

test('git-summary 接口 404 时静默隐藏微标且不弹提示', async ({ page }) => {
  await mockApi(page, { sessions, gitSummary: 'not-found' });
  const notFoundResponse = page.waitForResponse((res) => res.url().includes('/workspace/git-summary'));
  await page.goto('/chat');
  expect((await notFoundResponse).status()).toBe(404);
  await expect(page.locator('.ws-row').first()).toBeVisible();
  await expect(page.locator('.git-badge')).toHaveCount(0);
  await expect(page.locator('.el-message')).toHaveCount(0);
});

test('窗口宽度小于 1024 时隐藏计数，只保留图标和分支名', async ({ page }) => {
  await page.setViewportSize({ width: 1024, height: 700 });
  await mockApi(page, { sessions });
  await page.goto('/chat');
  const badge = page.locator('.git-badge');
  await expect(badge).toBeVisible();
  await expect(badge.locator('.git-badge-count')).toHaveText('3');

  await page.setViewportSize({ width: 1000, height: 700 });
  await expect(badge.locator('.git-badge-count')).toHaveCount(0);
  await expect(badge.locator('.git-badge-sep')).toHaveCount(0);
  await expect(badge.locator('.git-badge-branch')).toHaveText('main');
  await expect(badge.locator('svg.icon')).toBeVisible();
});

test('切换工作区时刷新 Git 微标', async ({ page }) => {
  const projects: NonNullable<ApiMockOptions['projects']> = [
    { ...E2E_PROJECT, id: 1, name: '工作区一', workspacePath: 'D:\\repo-one' },
    { ...E2E_PROJECT, id: 2, name: '工作区二', workspacePath: 'D:\\repo-two', defaultFlag: false }
  ];
  await mockApi(page, {
    projects,
    gitSummary: (_count, projectId) =>
      projectId === 2
        ? { isGitRepo: true, branch: 'feature/ui', dirtyCount: 1 }
        : { isGitRepo: true, branch: 'main', dirtyCount: 3 }
  });
  await page.goto('/chat');
  const badge = page.locator('.git-badge');
  await expect(badge.locator('.git-badge-branch')).toHaveText('main');

  const switched = page.waitForResponse(
    (res) => res.url().includes('/api/projects/2/workspace/git-summary')
  );
  await page.locator('.ws-row', { hasText: '工作区二' }).click();
  await switched;
  await expect(badge.locator('.git-badge-branch')).toHaveText('feature/ui');
  await expect(badge.locator('.git-badge-count')).toHaveText('1');
});

test('chat.isProcessing 从 true 变为 false 时刷新 Git 微标', async ({ page }) => {
  let summaryCalls = 0;
  await mockApi(page, {
    sessions,
    stream: usageStream(),
    gitSummary: () => {
      summaryCalls += 1;
      return { isGitRepo: true, branch: 'main', dirtyCount: summaryCalls === 1 ? 3 : 2 };
    }
  });
  await page.goto('/chat');
  const badge = page.locator('.git-badge');
  await expect(badge.locator('.git-badge-count')).toHaveText('3');

  await sendMessage(page, '完成修改');
  await expect(page.getByText('已完成修改。')).toBeVisible();
  await expect(badge.locator('.git-badge-count')).toHaveText('2');
  expect(summaryCalls).toBeGreaterThanOrEqual(2);
});

test('单条保留完成后刷新 Git 微标', async ({ page }) => {
  let summaryCalls = 0;
  await mockApi(page, {
    sessions,
    changeSet: changeSetFixture(),
    stream: usageStream(),
    gitSummary: () => {
      summaryCalls += 1;
      return { isGitRepo: true, branch: 'main', dirtyCount: Math.max(0, 3 - summaryCalls + 1) };
    }
  });
  await page.goto('/chat');
  const badge = page.locator('.git-badge');
  await expect(badge).toBeVisible();
  await sendMessage(page, '修改 demo.ts');
  await expect(page.locator('.pfc-card')).toBeVisible();
  await expect(page.getByText('已完成修改。')).toBeVisible();

  await page.getByRole('button', { name: '任务详情侧边栏' }).click();
  const wb = page.locator('.workbench');
  const row = wb.locator('.wb-change', { hasText: 'src/demo.ts' });
  await expect(row).toContainText('待审查');

  const before = summaryCalls;
  const refreshed = page.waitForRequest(
    (req) => req.url().includes('/workspace/git-summary') && req.method() === 'GET'
  );
  await row.getByRole('button', { name: '保留' }).click();
  await refreshed;
  await expect.poll(() => summaryCalls).toBeGreaterThan(before);
});
