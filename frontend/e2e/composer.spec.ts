import { expect, test } from '@playwright/test';
import { mockApi } from './fixtures/api';

test('圆脸切换输入气泡，保留草稿和全部控制按钮', async ({ page }) => {
  await page.setViewportSize({ width: 1440, height: 900 });
  await mockApi(page);
  await page.goto('/chat');
  // 等路由入场动画（.page fadeIn .2s）结束再量桌宠位置，避免把动画位移当成布局偏移
  await page.locator('.page').first().evaluate((el) => Promise.all(el.getAnimations().map((a) => a.finished)));

  const face = page.locator('.composer-face');
  const bubble = page.locator('.composer-bubble');
  const footer = page.locator('.input-bar-footer');
  const input = page.getByPlaceholder(/输入消息/);
  await expect(bubble).toBeVisible();
  const attachButton = footer.getByRole('button', { name: '上传文件' });
  const sendButton = footer.getByRole('button', { name: '发送消息' });
  await expect(attachButton).toBeVisible();
  await expect(sendButton).toBeVisible();
  await expect(attachButton.locator('path').first()).toHaveAttribute('d', 'M12 5v14M5 12h14');
  await expect(attachButton).toHaveAttribute('title', /支持 txt、md/);
  await expect(page.locator('input[type="file"]')).toHaveAttribute(
    'accept',
    '.txt,.md,.jpg,.jpeg,.png,.gif,.bmp,.webp'
  );
  // 附件 / 模型 / 工作权限三个下拉（推理强度入口已移除）
  await expect(footer.locator('.pill-chevron')).toHaveCount(3);
  await expect(attachButton).toHaveCSS('border-top-width', '0px');
  await expect(page.getByTitle(/切换对话模型|尚未配置模型/)).toBeVisible();
  await expect(page.getByTitle(/推理强度/)).toHaveCount(0);
  await expect(page.getByTitle(/调整工作权限/)).toBeVisible();

  const mainBox = await page.locator('.chat-main').boundingBox();
  const bubbleBox = await bubble.boundingBox();
  const expandedFaceBox = await face.boundingBox();
  expect(mainBox).not.toBeNull();
  expect(bubbleBox).not.toBeNull();
  expect(expandedFaceBox).not.toBeNull();
  expect(bubbleBox!.width).toBeCloseTo(320, 1);
  expect(bubbleBox!.x + bubbleBox!.width).toBeLessThan(expandedFaceBox!.x);
  await page.screenshot({ path: 'test-results/composer-expanded.png', fullPage: true });

  const restingBackground = await input.evaluate((el) => getComputedStyle(el).backgroundColor);
  await input.click();
  await expect(input).toHaveCSS('background-color', restingBackground);
  await input.fill('这段草稿不能在收起时丢失');
  await face.click();
  await expect(bubble).toHaveCount(0);
  await expect(face).toHaveAttribute('aria-label', '展开输入框');
  const collapsedFaceBox = await face.boundingBox();
  expect(collapsedFaceBox).not.toBeNull();
  expect(Math.abs(
    collapsedFaceBox!.x + collapsedFaceBox!.width - expandedFaceBox!.x - expandedFaceBox!.width
  )).toBeLessThanOrEqual(1);
  expect(Math.abs(
    collapsedFaceBox!.y + collapsedFaceBox!.height - expandedFaceBox!.y - expandedFaceBox!.height
  )).toBeLessThanOrEqual(1);
  await page.mouse.move(40, 40);
  await expect(face.locator('.composer-face-eye-left')).not.toHaveCSS('transform', 'none');
  await page.screenshot({ path: 'test-results/composer-collapsed.png', fullPage: true });

  await face.click();
  await expect(input).toBeVisible();
  await expect(input).toBeFocused();
  await expect(input).toHaveValue('这段草稿不能在收起时丢失');

  await face.click();
  await page.evaluate(() => {
    window.dispatchEvent(new KeyboardEvent('keydown', { key: 'k', ctrlKey: true, bubbles: true }));
  });
  await expect(input).toBeVisible();
  await expect(input).toBeFocused();
});

test('桌宠可拖动：拖动时气泡收起，松手展开并记住位置', async ({ page }) => {
  await page.setViewportSize({ width: 1440, height: 900 });
  await mockApi(page);
  await page.goto('/chat');

  const face = page.locator('.composer-face');
  const bubble = page.locator('.composer-bubble');
  await expect(bubble).toBeVisible();
  const before = (await face.boundingBox())!;
  const startX = before.x + before.width / 2;
  const startY = before.y + before.height / 2;
  await page.mouse.move(startX, startY);
  await page.mouse.down();
  await page.mouse.move(startX - 260, startY - 160, { steps: 6 });
  await expect(bubble).toHaveCount(0);
  await expect(face).toHaveClass(/is-dragging/);
  await page.mouse.up();
  await expect(bubble).toBeVisible();
  await expect(face).not.toHaveClass(/is-dragging/);
  expect(await face.getAttribute('aria-label')).toBe('收起输入框');

  await page.waitForTimeout(300);
  const after = (await face.boundingBox())!;
  expect(after.x).toBeLessThan(before.x - 200);
  expect(after.y).toBeLessThan(before.y - 100);

  // 位置持久化：刷新后桌宠仍在拖动后的位置，输入气泡贴在新锚点旁
  await page.reload();
  await expect(bubble).toBeVisible();
  await page.waitForTimeout(500);
  const reloadedFace = (await face.boundingBox())!;
  expect(Math.abs(reloadedFace.x - after.x)).toBeLessThanOrEqual(2);
  expect(Math.abs(reloadedFace.y - after.y)).toBeLessThanOrEqual(2);
  const reloadedBubble = (await bubble.boundingBox())!;
  expect(reloadedBubble.x + reloadedBubble.width).toBeLessThanOrEqual(reloadedFace.x);
  expect(reloadedBubble.x).toBeGreaterThanOrEqual(0);
});

test('气泡宽度不随会话区域缩放变化', async ({ page }) => {
  await page.setViewportSize({ width: 1440, height: 900 });
  await mockApi(page);
  await page.goto('/chat');
  const bubble = page.locator('.composer-bubble');
  await expect(bubble).toBeVisible();
  const initialWidth = (await bubble.boundingBox())!.width;

  await page.setViewportSize({ width: 1100, height: 900 });
  await expect(bubble).toHaveCSS('width', `${initialWidth}px`);
  expect((await bubble.boundingBox())!.width).toBeCloseTo(initialWidth, 1);
});

test('回答不越过提问右边界，隐藏分隔条可拖拽并限制宽度', async ({ page }) => {
  await page.setViewportSize({ width: 1440, height: 900 });
  await mockApi(page);
  const runtimeErrors: string[] = [];
  page.on('pageerror', (error) => runtimeErrors.push(error.message));
  page.on('console', (message) => {
    if (message.type() === 'error') runtimeErrors.push(message.text());
  });
  await page.goto('/chat');
  const input = page.getByPlaceholder(/输入消息/);
  await input.fill('回答宽度需要与提问右边界对齐');
  await input.press('Enter');

  const user = page.locator('.message.user').last();
  const assistant = page.locator('.message.assistant').last();
  const answer = assistant.locator('.ai-answer');
  const block = assistant.locator('.answer-block');
  await expect(answer).toContainText('你好，我是 E2E 助手。');
  await expect(answer).toHaveCSS('width', '720px');
  const messagesBox = (await page.locator('.messages').boundingBox())!;
  const startAnswer = (await block.boundingBox())!;
  const userBox = (await user.boundingBox())!;
  // 会话文本区域居中：左右留白相等，提问气泡右边界贴住回答右边界
  expect(Math.abs(startAnswer.x + startAnswer.width / 2 - (messagesBox.x + messagesBox.width / 2))).toBeLessThanOrEqual(1);
  expect(Math.abs(startAnswer.x + startAnswer.width - (userBox.x + userBox.width))).toBeLessThanOrEqual(1);
  // 回答底部操作栏的横线跟随文本区域宽度
  const actionsBox = (await assistant.locator('.msg-actions').boundingBox())!;
  expect(Math.abs(actionsBox.width - startAnswer.width)).toBeLessThanOrEqual(1);
  await page.screenshot({ path: 'test-results/chat-text-width-default.png', fullPage: true });

  const handles = block.locator('.answer-resize-handle');
  await expect(handles).toHaveCount(2);
  const leftHandle = block.locator('.answer-resize-handle.is-left');
  const rightHandle = block.locator('.answer-resize-handle.is-right');
  await expect(leftHandle).toHaveCSS('opacity', '0');
  await expect(rightHandle).toHaveCSS('opacity', '0');
  async function dragBy(handleLocator: typeof leftHandle, dx: number) {
    const box = await handleLocator.boundingBox();
    const y = box!.y + Math.min(80, box!.height / 2);
    await page.mouse.move(box!.x + box!.width / 2, y);
    await page.mouse.down();
    await page.mouse.move(box!.x + box!.width / 2 + dx, y, { steps: 8 });
    await page.mouse.up();
  }

  // 左侧把手向外拖同样变宽
  await dragBy(leftHandle, -60);
  await expect(block).toHaveCSS('width', '840px');
  const grownAnswer = (await block.boundingBox())!;
  // 左右边界同比例移动：左侧左移 60px，右侧右移 60px
  expect(Math.abs((startAnswer.x - grownAnswer.x) - (grownAnswer.x + grownAnswer.width - startAnswer.x - startAnswer.width))).toBeLessThanOrEqual(1);
  await dragBy(rightHandle, 1000);
  await expect(block).toHaveCSS('width', '960px');
  await dragBy(rightHandle, -2000);
  await expect(block).toHaveCSS('width', '480px');
  await page.mouse.move(40, 40);
  await expect(rightHandle).toHaveCSS('opacity', '0');
  await rightHandle.focus();
  await page.keyboard.press('ArrowRight');
  await expect(block).toHaveCSS('width', '504px');
  expect(runtimeErrors).toEqual([]);
  await page.screenshot({ path: 'test-results/chat-text-width-resize.png', fullPage: true });
});

test('窄窗口输入气泡不横向溢出且保留控制按钮', async ({ page }) => {
  await page.setViewportSize({ width: 480, height: 760 });
  await mockApi(page);
  await page.goto('/chat');

  await expect(page.locator('.composer-bubble')).toBeVisible();
  const footer = page.locator('.input-bar-footer');
  const attachButton = footer.getByRole('button', { name: '上传文件' });
  const sendButton = footer.getByRole('button', { name: '发送消息' });
  const permissionButton = footer.getByTitle(/调整工作权限/);
  await expect(attachButton).toBeVisible();
  await expect(sendButton).toBeVisible();
  await expect(permissionButton).toBeVisible();
  const attachBox = await attachButton.boundingBox();
  const sendBox = await sendButton.boundingBox();
  const permissionBox = await permissionButton.boundingBox();
  expect(Math.abs(attachBox!.y + attachBox!.height / 2 - sendBox!.y - sendBox!.height / 2)).toBeLessThanOrEqual(2);
  expect(Math.abs(attachBox!.y + attachBox!.height / 2 - permissionBox!.y - permissionBox!.height / 2)).toBeLessThanOrEqual(2);
  const overflow = await page.evaluate(() => document.documentElement.scrollWidth - window.innerWidth);
  expect(overflow).toBeLessThanOrEqual(1);
  await page.screenshot({ path: 'test-results/composer-narrow.png', fullPage: true });
});
