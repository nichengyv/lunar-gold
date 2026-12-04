import { describe, expect, it } from 'vitest';
import type { RunEventItem } from '../api/agent';
import type { ToolInvocation } from '../types/api';
import type { PlanSnapshot, SubtaskUpdate } from '../types/chat';
import {
  buildExecutionGroups,
  buildTailNodes,
  countCompileErrors,
  diagnosticsSummary,
  formatDuration,
  formatSubtaskDuration,
  isSubtaskActive,
  splitThoughtParagraphs,
  subtaskEventLine,
  subtaskStatusLabel,
  subtaskTone,
  verifySummary
} from './executionTimeline';

function tool(name: string, startedAt?: number, stepId?: string): ToolInvocation {
  return { name, args: '{}', status: 'success', startedAt, stepId };
}

function subtask(
  id: string,
  status: SubtaskUpdate['status'],
  startedAt?: number,
  stepId?: string
): SubtaskUpdate {
  return { type: 'status', subtaskId: id, childRunId: 10, status, startedAt, stepId };
}

function plan(steps: { title: string; status: PlanSnapshot['steps'][number]['status']; id?: string }[]): PlanSnapshot {
  return { updatedAt: 1, steps };
}

function event(type: string, payload: Record<string, unknown>, seq = 1): RunEventItem {
  return { seq, type, payload: JSON.stringify(payload) };
}

describe('executionTimeline', () => {
  it('思考按空行切段，去掉空白段', () => {
    expect(splitThoughtParagraphs('第一段\n\n  \n第二段\n')).toEqual(['第一段', '第二段']);
    expect(splitThoughtParagraphs('')).toEqual([]);
    expect(splitThoughtParagraphs(undefined)).toEqual([]);
  });

  it('没有计划时条目落在无标题分组，按开始时间排序', () => {
    const groups = buildExecutionGroups({
      tools: [tool('read_file', 30), tool('search_files', 10)],
      subtasks: [subtask('s1', 'SUCCEEDED', 20)]
    });

    expect(groups).toHaveLength(1);
    expect(groups[0].title).toBe('');
    expect(groups[0].items.map((item) => item.tool?.name ?? item.subtask?.subtaskId)).toEqual([
      'search_files',
      's1',
      'read_file'
    ]);
  });

  it('有计划时按步骤骨架分组，缺少 stepId 的条目归入「其他步骤」', () => {
    const groups = buildExecutionGroups({
      plan: plan([
        { id: 'p1', title: '查找问题', status: 'completed' },
        { id: 'p2', title: '修改实现', status: 'in_progress' }
      ]),
      tools: [tool('read_file', 10, 'p1'), tool('edit_file', 30, 'p2'), tool('run_command', 40)],
      subtasks: [subtask('s1', 'SUCCEEDED', 20, 'p1')]
    });

    expect(groups.map((group) => group.title)).toEqual(['查找问题', '修改实现', '其他步骤']);
    expect(groups[0].index).toBe(1);
    expect(groups[0].total).toBe(2);
    expect(groups[0].items.map((item) => item.tool?.name ?? item.subtask?.subtaskId)).toEqual([
      'read_file',
      's1'
    ]);
    expect(groups[1].items.map((item) => item.tool?.name)).toEqual(['edit_file']);
    expect(groups[2].items.map((item) => item.tool?.name)).toEqual(['run_command']);
  });

  it('没有 stepId 的旧计划仍保留步骤骨架，条目进入「其他步骤」', () => {
    const groups = buildExecutionGroups({
      plan: plan([
        { title: '第一步', status: 'completed' },
        { title: '第二步', status: 'in_progress' }
      ]),
      tools: [tool('read_file', 10)]
    });

    expect(groups.map((group) => group.title)).toEqual(['第一步', '第二步', '其他步骤']);
    expect(groups[2].items.map((item) => item.tool?.name)).toEqual(['read_file']);
  });

  it('工具没有开始时间时保持数组顺序', () => {
    const groups = buildExecutionGroups({ tools: [tool('a'), tool('b')] });
    expect(groups[0].items.map((item) => item.tool?.name)).toEqual(['a', 'b']);
  });

  it('计划与委派这两个合成工具成功时不占行，失败时保留', () => {
    const groups = buildExecutionGroups({
      tools: [
        tool('update_plan', 1),
        { ...tool('delegate_subtasks', 2), status: 'error' },
        tool('read_file', 3)
      ]
    });

    expect(groups[0].items.map((item) => item.tool?.name)).toEqual(['delegate_subtasks', 'read_file']);
  });

  it('诊断与验证追加在末尾，没有内容时省略诊断节点', () => {
    expect(buildTailNodes({
      tools: [],
      diagnostics: {
        provider: 'tsc',
        available: true,
        analyzedFiles: 2,
        totalCount: 1,
        truncated: false,
        diagnostics: [{ file: 'a.ts', line: 1, column: 1, severity: 'ERROR', message: '类型错误' }]
      },
      verify: {
        status: 'FAILED',
        configured: true,
        attempt: 1,
        maxAttempts: 1,
        commands: []
      }
    }).map((node) => node.kind)).toEqual(['diagnostics', 'verify']);

    expect(buildTailNodes({
      tools: [],
      diagnostics: {
        provider: 'tsc',
        available: true,
        analyzedFiles: 0,
        totalCount: 0,
        truncated: false,
        diagnostics: []
      }
    })).toHaveLength(0);
  });

  it('外层只需要编译错误数，诊断不可用时不计', () => {
    expect(countCompileErrors({
      provider: 'tsc',
      available: true,
      analyzedFiles: 1,
      totalCount: 2,
      truncated: false,
      diagnostics: [
        { file: 'a.ts', line: 1, column: 1, severity: 'ERROR', message: 'e' },
        { file: 'a.ts', line: 2, column: 1, severity: 'WARNING', message: 'w' }
      ]
    })).toBe(1);
    expect(countCompileErrors(undefined)).toBe(0);
  });

  it('子任务耗时进行中用当前时间推进，结束后固定', () => {
    const running = subtask('s1', 'RUNNING', 1000);
    expect(formatSubtaskDuration(running, 13000)).toBe('12s');
    expect(formatSubtaskDuration({ ...running, finishedAt: 65000 }, 99000)).toBe('1m4s');
    // 没有可用的当前时间时不硬造耗时
    expect(formatSubtaskDuration(running, 0)).toBe('');
  });

  it('重试中与执行中同等对待并显示「重试中」', () => {
    expect(isSubtaskActive('RETRYING')).toBe(true);
    expect(subtaskStatusLabel('RETRYING')).toBe('重试中');
    expect(subtaskTone('RETRYING')).toBe('is-running');
    const retrying = subtask('s1', 'RETRYING', 1000);
    expect(formatSubtaskDuration(retrying, 4000)).toBe('3s');
  });

  it('验证与诊断文案区分通过、失败与不可用', () => {
    expect(verifySummary({ status: 'PASSED', configured: true, attempt: 1, maxAttempts: 1, commands: [] })).toBe('验证通过');
    expect(verifySummary({ status: 'FAILED', configured: true, attempt: 1, maxAttempts: 1, commands: [] })).toBe('验证失败');
    expect(verifySummary(undefined)).toBe('');
    expect(diagnosticsSummary(undefined)).toBe('');
    expect(diagnosticsSummary({
      provider: 'tsc', available: false, analyzedFiles: 0, totalCount: 0, truncated: false, diagnostics: []
    })).toBe('诊断不可用');
  });

  it('耗时按「n秒 / m分n秒」格式化，不足 1 秒按 1 秒', () => {
    expect(formatDuration(0)).toBe('');
    expect(formatDuration(400)).toBe('1秒');
    expect(formatDuration(4000)).toBe('4秒');
    expect(formatDuration(65000)).toBe('1分5秒');
    expect(formatDuration(120000)).toBe('2分');
  });

  it('child 事件映射成可读行，未知类型忽略', () => {
    expect(subtaskEventLine(event('TOOL_CALL', { tool: 'read_file' }, 3))).toEqual({
      seq: 3, label: '工具调用', text: 'read_file'
    });
    expect(subtaskEventLine(event('TOOL_RESULT', { tool: 'read_file', success: false, error: '拒绝' }))).toEqual({
      seq: 1, label: '工具失败', text: 'read_file：拒绝'
    });
    expect(subtaskEventLine(event('VERIFY', { status: 'PASSED' }))).toEqual({
      seq: 1, label: '验证', text: '验证通过'
    });
    expect(subtaskEventLine(event('MESSAGE', { text: '正文' }))).toBeNull();
    expect(subtaskEventLine({ seq: 2, type: 'TOOL_CALL', payload: 'not-json' })).toBeNull();
  });
});
