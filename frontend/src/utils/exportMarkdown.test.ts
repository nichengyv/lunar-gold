import { describe, it, expect } from 'vitest';
import { buildSessionMarkdown, exportFileName, fmtMs, resolveSessionTitle } from './exportMarkdown';
import type { UiMessage } from '../types/api';

function msg(over: Partial<UiMessage> = {}): UiMessage {
  return {
    id: 1,
    role: 'user',
    content: '问题',
    tools: [],
    ...over
  };
}

const NOW = new Date('2026-12-31T10:00:00');

describe('exportMarkdown', () => {
  it('标题为空时回退为 会话-{id}', () => {
    expect(resolveSessionTitle('  ', 42)).toBe('会话-42');
    expect(resolveSessionTitle('  我的任务 ', 42)).toBe('我的任务');
    const md = buildSessionMarkdown('', [], NOW, 42);
    expect(md.startsWith('# 会话-42\n')).toBe(true);
  });

  it('跳过 hint，并输出与旧实现逐字节一致的 Markdown', () => {
    const messages: UiMessage[] = [
      msg({ role: 'hint', content: '提示不应导出' }),
      msg({ role: 'user', content: '  帮我看看  ' }),
      msg({
        id: 2,
        role: 'assistant',
        content: '  已经修改完成。  ',
        thinking: '  先读文件再修改  ',
        tools: [
          { name: 'read_file', status: 'success', costMs: 120, args: '{}', result: '' },
          { name: 'run_command', status: 'error', costMs: 1500, args: '{}', result: '' },
          { name: 'search_files', status: 'running', args: '{}', result: '' }
        ],
        changes: [{ path: 'src/demo.ts', action: 'modify', source: 'edit_file', additions: 3, deletions: 1, diff: '' }],
        durationMs: 2300
      })
    ];
    const md = buildSessionMarkdown('我的任务', messages, NOW);
    const expected = [
      '# 我的任务',
      '',
      `> 导出时间：${NOW.toLocaleString()} | 共 1 轮问答`,
      '',
      '---',
      '## 第 1 轮 · 2.3s',
      '',
      '### 用户',
      '',
      '帮我看看',
      '',
      '### 助手',
      '',
      '已经修改完成。',
      '',
      '<details>',
      '<summary>思考过程</summary>',
      '',
      '先读文件再修改',
      '',
      '</details>',
      '',
      '<details>',
      '<summary>工具调用</summary>',
      '',
      '- ✓ read_file (120ms)',
      '- ✗ run_command (1.5s)',
      '- … search_files',
      '',
      '</details>',
      '',
      '<details>',
      '<summary>文件变更</summary>',
      '',
      '- `src/demo.ts`  +3 -1',
      '',
      '</details>',
      '',
      '---',
      ''
    ].join('\n');
    expect(md).toBe(expected);
  });

  it('失败轮次与空回答文案保持旧行为', () => {
    const md = buildSessionMarkdown('任务', [
      msg({ role: 'user', content: '执行一下' }),
      msg({ role: 'assistant', content: '', failed: true, errorText: '网络断开' }),
      msg({ role: 'user', content: '再试一次' }),
      msg({ role: 'assistant', content: '' })
    ], NOW);
    expect(md).toContain('❌ 本轮失败：网络断开');
    expect(md).toContain('（未生成内容）');
    expect(md).toContain('## 第 2 轮');
  });

  it('文件名替换非法字符并截断到 40 字符', () => {
    const long = 'a/b\\c:d*e?f"g<h>i|' + 'x'.repeat(60);
    const name = exportFileName(long, NOW);
    const base = name.replace('-20261231.md', '');
    expect(base.length).toBe(40);
    expect(base).not.toMatch(/[\\/:*?"<>|]/);
    expect(name.endsWith('-20261231.md')).toBe(true);
  });

  it('fmtMs 格式与旧实现一致', () => {
    expect(fmtMs(0)).toBe('0ms');
    expect(fmtMs(999)).toBe('999ms');
    expect(fmtMs(1000)).toBe('1.0s');
    expect(fmtMs(65000)).toBe('1m5s');
  });
});
