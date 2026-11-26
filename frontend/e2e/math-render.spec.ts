import { expect, test } from '@playwright/test';
import { mockApi } from './fixtures/api';

/**
 * R8e 回归：回答里的 LaTeX 必须渲染成排版公式。
 *
 * 之前 marked 只做文本解析，模型输出的 $$...$$ 会原样显示成反斜杠命令；
 * 这里用确定性 SSE 夹具覆盖「流式渲染 + 完成后整篇渲染」两条路径。
 */
test('知识问答中的 LaTeX 公式渲染为排版公式', async ({ page }) => {
  const answer =
    '高斯公式：$$\\oint_S \\mathbf{F}\\cdot d\\mathbf{S} = \\iint_V \\nabla\\cdot\\mathbf{F}\\,dV$$';
  const stream = [
    'event: session_id\ndata: 1\n\n',
    'event: run_id\ndata: 201\n\n',
    `event: content\ndata: ${JSON.stringify({ text: answer })}\n\n`,
    'event: done\ndata: {}\n\n'
  ].join('');

  await mockApi(page, { stream });
  await page.goto('/chat');

  const input = page.getByPlaceholder(/输入消息/);
  await input.fill('用 LaTeX 写出高斯定理');
  await input.press('Enter');

  const answerBox = page.locator('.md-content').last();
  await expect(answerBox.locator('.katex')).toHaveCount(1);
  await expect(answerBox.locator('.katex-display')).toBeVisible();
  // 渲染后不应再把 LaTeX 的分隔符暴露给用户（公式源码仍保留在 MathML annotation 里，供无障碍读取）
  await expect(answerBox).not.toContainText('$$');
});
