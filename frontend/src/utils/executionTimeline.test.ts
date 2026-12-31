import { describe, expect, it } from 'vitest';
import type { ToolInvocation } from '../types/api';
import {
  buildExecutionGroups,
  buildThoughtMonologue,
  commandPurpose,
  currentActionText,
  readRangeLabel,
  settleRunningTools,
  toolActionSummary,
  toolGroupLabel
} from './executionTimeline';
import type { PendingApproval } from '../types/api';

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
      tool('find_references'),
      tool('repo_map'),
      tool('list_dir'),
      tool('run_command'),
      tool('web_search'),
      tool('mcp_demo_read')
    ];

    expect(toolActionSummary(tools)).toBe(
      '已读取 2 个文件，编辑 4 个文件，搜索代码 1 次，按文件名查找 1 次，查找引用 1 次，查看结构 1 次，查看 1 次目录，执行 1 条命令，联网 1 次，调用 1 次外部工具'
    );
  });

  it('失败调用不计入，纯对话工具返回空串', () => {
    expect(toolActionSummary([tool('read_file', 'error'), tool('calculator')])).toBe('');
    expect(toolActionSummary(undefined)).toBe('');
  });

  it('读取文件数按去重路径统计', () => {
    const tools = [
      tool('read_file', 'success', '{"path":"a.java","offset":1,"limit":20}'),
      tool('read_file', 'success', '{"path":"a.java","offset":21,"limit":20}'),
      tool('read_file', 'success', '{"path":"b.java"}')
    ];
    expect(toolActionSummary(tools)).toBe('已读取 2 个文件');
  });
});

describe('思考链与工作详情文案', () => {
  it('优先使用模型真实思考，没有时按计划与工具轨迹合成', () => {
    expect(buildThoughtMonologue({
      reasoning: '模型真实思考',
      tools: [tool('read_file', 'success', '{"path":"a.java"}')]
    })).toBe('模型真实思考');

    const fallback = buildThoughtMonologue({
      thinking: '准备阶段：确认工作区结构',
      plan: { steps: [{ id: 's1', title: '梳理执行模式', status: 'completed' }] } as never,
      tools: [tool('read_file', 'success', '{"path":"a.java"}')]
    });
    expect(fallback).toContain('准备阶段：确认工作区结构');
    expect(fallback).toContain('执行计划：1. 梳理执行模式');
    expect(fallback).toContain('本轮已读取 1 个文件，最后给出回答');
  });

  it('读取范围、命令目的与分组文案', () => {
    const rangeTool = tool('read_file', 'success', '{"path":"a.java","offset":215,"limit":60}');
    expect(readRangeLabel(rangeTool)).toBe('第 215-274 行');
    expect(readRangeLabel(tool('read_file', 'success', '{"path":"a.java"}'))).toBe('全文');

    expect(commandPurpose(tool('run_command', 'success', '{"command":"mvn test -q"}')))
      .toBe('运行测试验证改动');
    expect(commandPurpose(tool('run_command', 'success', '{"command":"npm run build"}')))
      .toBe('编译/构建项目');
    expect(commandPurpose(tool('run_command', 'success', '{"command":"git status"}', ))
      .length).toBeGreaterThan(0);
    expect(commandPurpose(tool('run_command', 'success', '{"command":"x","reason":"验证接口"}', )))
      .toBe('验证接口');

    const groups = buildExecutionGroups({
      tools: [
        tool('read_file', 'success', '{"path":"a.java","offset":1,"limit":20}'),
        tool('read_file', 'success', '{"path":"a.java","offset":21,"limit":20}'),
        tool('run_command', 'success', '{"command":"mvn test"}')
      ]
    });
    const items = groups[0].items;
    expect(items.every((item) => item.kind === 'tool-group')).toBe(true);
    expect(toolGroupLabel(items[0])).toBe('已读取 1 个文件（2 次）');
    expect(toolGroupLabel(items[1])).toBe('执行 1 条命令');
  });
});

describe('settleRunningTools 收口运行中工具', () => {
  it('把 running 收口为 error，保留已有错误或补充「已中断」', () => {
    const tools = [
      tool('run_command', 'running'),
      { ...tool('read_file', 'running'), error: '已有原因' },
      tool('read_file', 'success')
    ];

    settleRunningTools(tools);

    expect(tools.map((t) => [t.status, t.error])).toEqual([
      ['error', '已中断'],
      ['error', '已有原因'],
      ['success', undefined]
    ]);
  });
});

describe('currentActionText 当前动作提示', () => {
  it('按工具类型给出动作与目标', () => {
    expect(currentActionText({
      streaming: true,
      tools: [tool('run_command', 'running')]
    })).toBe('正在执行命令…');
    expect(currentActionText({
      streaming: true,
      tools: [{ ...tool('read_file', 'running'), args: '{"path":"src/App.java"}' }]
    })).toBe('正在读取 src/App.java…');
    expect(currentActionText({
      streaming: true,
      tools: [{ ...tool('search_files', 'running'), args: '{"pattern":"condense"}' }]
    })).toBe('正在搜索 condense…');
    expect(currentActionText({
      streaming: true,
      tools: [{ ...tool('edit_file', 'running'), args: '{"path":"src/App.java"}' }]
    })).toBe('正在编辑 src/App.java…');
  });

  it('等待审批优先于运行中工具，审批通过后继续显示执行动作', () => {
    const approval = {
      approvalId: 'ap-1',
      sessionId: 1,
      tool: 'run_command',
      risk: 'EXECUTE',
      preview: { kind: 'command', command: 'npm test' },
      expiresAt: 0
    } as PendingApproval;
    const source = { streaming: true, tools: [tool('run_command', 'running')] };

    expect(currentActionText(source, [approval])).toBe('等待你确认命令…');
    expect(currentActionText(source, [{ ...approval, resolved: 'APPROVE' }])).toBe('正在执行命令…');
  });

  it('没有运行中工具时区分分析与生成回答，非运行态返回空串', () => {
    expect(currentActionText({ streaming: true, content: '', tools: [] })).toBe('正在分析结果…');
    expect(currentActionText({ streaming: true, content: '部分正文', tools: [] })).toBe('正在生成回答…');
    expect(currentActionText({ streaming: false, content: '完成', tools: [] })).toBe('');
  });
});
