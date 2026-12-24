import { describe, expect, it } from 'vitest';
import { toUiMessage } from './messages';

describe('toUiMessage', () => {
  it('SA-02：从 trace 还原子任务时间线，刷新后仍可回看', () => {
    const msg = toUiMessage({
      role: 'ASSISTANT',
      content: '完成',
      trace: JSON.stringify({
        subtasks: [
          {
            type: 'status',
            subtaskId: 's1',
            childRunId: 7,
            status: 'SUCCEEDED',
            role: 'EXPLORE',
            objective: '调查入口',
            startedAt: 1,
            finishedAt: 2
          }
        ]
      })
    });

    expect(msg.subtasks).toEqual([
      expect.objectContaining({
        subtaskId: 's1',
        childRunId: 7,
        status: 'SUCCEEDED',
        role: 'EXPLORE',
        objective: '调查入口',
        finishedAt: 2
      })
    ]);
  });

  it('没有轨迹时不伪造子任务', () => {
    const msg = toUiMessage({ role: 'ASSISTANT', content: '完成' });

    expect(msg.subtasks).toBeUndefined();
  });

  it('从 trace 还原本轮 token 用量，刷新后仍能显示', () => {
    const msg = toUiMessage({
      role: 'ASSISTANT',
      content: '完成',
      trace: JSON.stringify({
        usage: { promptTokens: 1200, completionTokens: 800, totalTokens: 2000 }
      })
    });

    expect(msg.usage).toEqual({ promptTokens: 1200, completionTokens: 800, totalTokens: 2000 });
  });

  it('A2-P2：从 trace 还原上下文压缩事件，刷新后仍能回看', () => {
    const msg = toUiMessage({
      role: 'ASSISTANT',
      content: '完成',
      trace: JSON.stringify({
        compactions: [
          { count: 1, beforeTokens: 186000, afterTokens: 72000, levels: 'L0+L2+L3', forced: false },
          {
            count: 3,
            beforeTokens: 76000,
            afterTokens: 51000,
            levels: 'L1+L3',
            forced: true,
            hint: true,
            hintMessage: '建议新开会话或拆分子任务'
          }
        ]
      })
    });

    expect(msg.compactions).toHaveLength(2);
    expect(msg.compactions?.[0]).toMatchObject({ count: 1, levels: 'L0+L2+L3' });
    expect(msg.compactions?.[1]).toMatchObject({
      count: 3,
      forced: true,
      hint: true,
      hintMessage: '建议新开会话或拆分子任务'
    });
  });
});
