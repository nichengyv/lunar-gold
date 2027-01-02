import { describe, expect, it } from 'vitest';
import type { ToolInvocation } from '../types/api';
import {
  buildExecutionGroups,
  commandPurpose,
  currentActionText,
  isInternalPlanEvidenceRetry,
  readRangeLabel,
  settleRunningTools,
  toolGroupLabel
} from './executionTimeline';
import type { PendingApproval } from '../types/api';

function tool(name: string, status: ToolInvocation['status'] = 'success', args = '{}'): ToolInvocation {
  return { name, args, status };
}

describe('命令目的与分组文案', () => {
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
    expect(items).toHaveLength(2);
    expect(items[0].kind).toBe('tool-group');
    expect(toolGroupLabel(items[0])).toBe('已读取 1 个文件（2 次）');
    // 单条命令不再收成「执行 1 条命令」分组，直接平铺为工具行
    expect(items[1].kind).toBe('tool');
    expect(items[1].tool?.name).toBe('run_command');
  });

  it('同类工具达到 2 条才合并分组，单条保持平铺', () => {
    const single = buildExecutionGroups({
      tools: [tool('run_command', 'success', '{"command":"mvn test"}')]
    });
    expect(single[0].items).toHaveLength(1);
    expect(single[0].items[0].kind).toBe('tool');
    expect(single[0].items[0].tool?.name).toBe('run_command');

    const pair = buildExecutionGroups({
      tools: [
        tool('run_command', 'success', '{"command":"mvn test"}'),
        tool('run_command', 'success', '{"command":"npm run build"}')
      ]
    });
    expect(pair[0].items).toHaveLength(1);
    expect(pair[0].items[0].kind).toBe('tool-group');
    expect(toolGroupLabel(pair[0].items[0])).toBe('执行 2 条命令');
  });
});

describe('内部计划校验重试静默消化', () => {
  it('update_plan 因计划完成证据不满足被打回时不进入时间线', () => {
    const retry = { ...tool('update_plan', 'error'), error: '计划完成证据不满足：步骤 2 需要验证' };
    expect(isInternalPlanEvidenceRetry(retry)).toBe(true);
    const groups = buildExecutionGroups({
      tools: [
        retry,
        tool('read_file', 'success', '{"path":"a.java"}')
      ]
    });
    const names = groups[0].items.flatMap((item) => item.kind === 'tool' ? [item.tool?.name] : (item.tools ?? []).map((t) => t.name));
    expect(names).not.toContain('update_plan');
    expect(names).toContain('read_file');
  });

  it('未知系统异常的 update_plan 仍保留在时间线中可见', () => {
    const boom = { ...tool('update_plan', 'error'), error: 'NullPointerException: boom' };
    expect(isInternalPlanEvidenceRetry(boom)).toBe(false);
    const groups = buildExecutionGroups({
      tools: [boom]
    });
    const names = groups[0].items.flatMap((item) => item.kind === 'tool' ? [item.tool?.name] : (item.tools ?? []).map((t) => t.name));
    expect(names).toContain('update_plan');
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
