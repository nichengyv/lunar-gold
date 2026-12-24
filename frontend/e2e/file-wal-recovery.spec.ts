import { expect, test } from '@playwright/test';
import { mockApi } from './fixtures/api';

test('未完成文件写入 WAL 提示用户回滚/继续/忽略且冲突不静默覆盖', async ({ page }) => {
  const runtimeErrors: string[] = [];
  page.on('pageerror', (error) => runtimeErrors.push(error.message));
  page.on('console', (message) => {
    if (message.type() === 'error') runtimeErrors.push(message.text());
  });

  const resolved: Array<{ id: string; action: string }> = [];
  await mockApi(page, {
    fileWalPending: [
      {
        id: 'wal-1',
        changeSetId: 'cs-1',
        projectId: 1,
        workspacePath: 'D:\\e2e-workspace',
        filePath: 'src/Login.java',
        action: 'modify',
        source: 'edit_file',
        oldHash: 'aaaaaaaa11111111',
        newHash: 'bbbbbbbb22222222',
        existedBefore: true,
        status: 'PENDING',
        createdAt: 1
      },
      {
        id: 'wal-2',
        changeSetId: 'cs-2',
        projectId: 1,
        workspacePath: 'D:\\e2e-workspace',
        filePath: 'src/new-file.txt',
        action: 'create',
        source: 'write_file',
        oldHash: null,
        newHash: 'cccccccc33333333',
        existedBefore: false,
        status: 'PENDING',
        createdAt: 2
      }
    ],
    fileWalResolve: (id, action, url) => {
      resolved.push({ id, action });
      expect(url.searchParams.get('projectId')).toBe('1');
      if (id === 'wal-1' && action === 'ROLLBACK') {
        return {
          ok: true,
          action,
          id,
          filePath: 'src/Login.java',
          status: 'ROLLED_BACK',
          message: '已从备份恢复编辑前内容'
        };
      }
      if (id === 'wal-2' && action === 'ROLLBACK') {
        return {
          ok: false,
          action,
          id,
          filePath: 'src/new-file.txt',
          status: 'PENDING',
          message: '文件在写入后被外部修改，拒绝覆盖，请选择继续或忽略'
        };
      }
      return {
        ok: true,
        action,
        id,
        status: action === 'CONTINUE' ? 'CONTINUED' : 'IGNORED',
        message: '用户选择继续，保留当前文件状态'
      };
    }
  });

  await page.goto('/chat');

  const banner = page.locator('.wal-banner');
  await expect(banner).toBeVisible();
  await expect(banner).toContainText('发现 2 条未完成的文件写入');
  await expect(banner.locator('[data-wal-id="wal-1"]')).toContainText('src/Login.java');
  await expect(banner.locator('[data-wal-id="wal-1"]')).toContainText('修改');
  await expect(banner.locator('[data-wal-id="wal-2"]')).toContainText('新建');
  await expect(banner.locator('[data-wal-id="wal-1"]')).toContainText('aaaaaaaa');
  await page.screenshot({ path: 'test-results/m3-file-wal-prompt.png', fullPage: true });

  // 回滚第一条：成功后从待处理列表移除
  await banner.locator('[data-wal-id="wal-1"] [data-action="ROLLBACK"]').click();
  await expect(page.getByText('已从备份恢复编辑前内容')).toBeVisible();
  await expect(banner.locator('[data-wal-id="wal-1"]')).toHaveCount(0);
  await expect(banner).toContainText('发现 1 条未完成的文件写入');

  // 第二条回滚冲突：提示原因且记录保留，不静默覆盖
  await banner.locator('[data-wal-id="wal-2"] [data-action="ROLLBACK"]').click();
  await expect(page.getByText('文件在写入后被外部修改，拒绝覆盖，请选择继续或忽略')).toBeVisible();
  await expect(banner.locator('[data-wal-id="wal-2"]')).toHaveCount(1);

  // 选择继续：保留当前文件并关闭提示
  await banner.locator('[data-wal-id="wal-2"] [data-action="CONTINUE"]').click();
  await expect(banner).toHaveCount(0);
  await page.screenshot({ path: 'test-results/m3-file-wal-resolved.png', fullPage: true });

  expect(resolved).toEqual([
    { id: 'wal-1', action: 'ROLLBACK' },
    { id: 'wal-2', action: 'ROLLBACK' },
    { id: 'wal-2', action: 'CONTINUE' }
  ]);
  expect(runtimeErrors).toEqual([]);
});
