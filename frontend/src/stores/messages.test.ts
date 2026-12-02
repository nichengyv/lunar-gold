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
});
