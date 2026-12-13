import { describe, expect, it } from 'vitest';
import type { ToolInvocation } from '../types/api';
import { toolActionSummary } from './executionTimeline';

function tool(name: string, status: ToolInvocation['status'] = 'success', args = '{}'): ToolInvocation {
  return { name, args, status };
}

describe('toolActionSummary 执行摘要', () => {
  it('按文件、搜索、目录、命令、联网聚合计数', () => {
    const tools = [
      tool('read_file'),
      tool('read_file'),
      tool('edit_file'),
      tool('write_file'),
      tool('edit_files', 'success', JSON.stringify({ edits: [{ path: 'a' }, { path: 'b' }] })),
      tool('search_files'),
      tool('find_files'),
      tool('list_dir'),
      tool('run_command'),
      tool('web_search'),
      tool('mcp_demo_read')
    ];

    expect(toolActionSummary(tools)).toBe(
      '已读取 2 个文件，编辑 4 个文件，搜索 1 次，查找文件 1 次，查看 1 次目录，执行 1 条命令，联网 1 次，调用 1 次外部工具'
    );
  });

  it('失败调用不计入，纯对话工具返回空串', () => {
    expect(toolActionSummary([tool('read_file', 'error'), tool('calculator')])).toBe('');
    expect(toolActionSummary(undefined)).toBe('');
  });
});
