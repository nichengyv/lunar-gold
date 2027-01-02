import { describe, expect, it } from 'vitest';
import { mount } from '@vue/test-utils';
import ExecutionTimeline from './ExecutionTimeline.vue';
import type { UiMessage } from '../types/api';

function mountTimeline(msg: UiMessage) {
  return mount(ExecutionTimeline, {
    props: { msg },
    global: { stubs: { Icon: true } }
  });
}

describe('ExecutionTimeline 精简时间线', () => {
  it('时间线不再重复展示命令不可撤回的长提示', () => {
    const msg: UiMessage = {
      id: 1,
      role: 'assistant',
      content: '',
      streaming: true,
      tools: [{
        name: 'run_command',
        args: '{"command":"npm test"}',
        status: 'success',
        sideEffectNotice: '仅文本文件可撤回；网络、数据库和外部服务副作用不可撤回'
      }]
    };
    const wrapper = mountTimeline(msg);

    expect(wrapper.find('.step-side-effect').exists()).toBe(false);
    expect(wrapper.text()).not.toContain('外部服务副作用不可撤回');
    wrapper.unmount();
  });

  it('顶栏只显示轻量状态与耗时，不显示操作计数摘要和展开文案', async () => {
    const base: UiMessage = {
      id: 2,
      role: 'assistant',
      content: '',
      streaming: false,
      tools: [{ name: 'read_file', args: '{"path":"a.java"}', status: 'success' }]
    };
    const wrapper = mountTimeline(base);

    expect(wrapper.find('.progress-text').text()).toBe('执行过程');
    expect(wrapper.find('.progress-actions').exists()).toBe(false);
    expect(wrapper.find('.steps-chevron').exists()).toBe(true);
    expect(wrapper.text()).not.toContain('查看思考链');
    expect(wrapper.text()).not.toContain('收起');
    expect(wrapper.text()).not.toContain('已读取');

    await wrapper.setProps({ msg: { ...base, durationMs: 6000 } });
    expect(wrapper.find('.progress-text').text()).toBe('用时 6 秒');

    await wrapper.setProps({ msg: { ...base, streaming: true, tools: [{ name: 'read_file', args: '{"path":"a.java"}', status: 'running' }] } });
    expect(wrapper.find('.progress-text').text()).toBe('执行中');
    expect(wrapper.find('.steps-spinner').exists()).toBe(true);

    await wrapper.setProps({ msg: { ...base, failed: true, durationMs: 6000 } });
    expect(wrapper.find('.progress-text').text()).toBe('未完成 · 6 秒');
    expect(wrapper.find('.steps-spinner').exists()).toBe(false);

    await wrapper.setProps({ msg: { ...base, failed: true } });
    expect(wrapper.find('.progress-text').text()).toBe('未完成');
    wrapper.unmount();
  });

  it('批量编辑显示涉及的文件数', () => {
    const msg: UiMessage = {
      id: 3,
      role: 'assistant',
      content: '',
      streaming: true,
      tools: [{
        name: 'edit_files',
        args: JSON.stringify({ edits: [{ path: 'A.java' }, { path: 'B.java' }] }),
        status: 'success'
      }]
    };
    const wrapper = mountTimeline(msg);

    expect(wrapper.text()).toContain('批量修改 2 个文件');
    wrapper.unmount();
  });

  it('无二级折叠：展开顶栏后直接平铺时间线，读取汇总仍只展示当前文件/总数', async () => {
    const msg: UiMessage = {
      id: 4,
      role: 'assistant',
      content: '',
      streaming: true,
      tools: [
        { name: 'read_file', args: '{"path":"a.java"}', status: 'success', startedAt: 1 },
        { name: 'read_file', args: '{"path":"b.java"}', status: 'running', startedAt: 2 }
      ]
    };
    const wrapper = mountTimeline(msg);

    // 运行中只显示当前正在读取的那个文件，已读过的文件名不出现
    expect(wrapper.find('.step-label').text()).toBe('正在读取 b.java…');
    expect(wrapper.text()).not.toContain('a.java');

    await wrapper.setProps({
      msg: {
        ...msg,
        streaming: false,
        tools: [
          { name: 'read_file', args: '{"path":"a.java"}', status: 'success', startedAt: 1 },
          { name: 'read_file', args: '{"path":"b.java"}', status: 'success', startedAt: 2 }
        ]
      }
    });
    await wrapper.find('.progress-toggle').trigger('click');
    expect(wrapper.find('.work-details-toggle').exists()).toBe(false);
    expect(wrapper.find('.timeline').exists()).toBe(true);
    // 结束后只给总数，任何状态都不展开/列出全部文件名
    expect(wrapper.find('.step-label').text()).toBe('已读取 2 个文件');
    expect(wrapper.find('.step-detail').exists()).toBe(false);
    expect(wrapper.text()).not.toContain('a.java');
    // 点击分组可展开查看具体文件与读取范围
    await wrapper.find('.tool-group-row').trigger('click');
    expect(wrapper.find('.step-detail').exists()).toBe(true);
    expect(wrapper.text()).toContain('a.java');
    expect(wrapper.text()).toContain('b.java');
    wrapper.unmount();
  });

  it('有真实思考时直接展示思考内容与准备提示，单条工具直接平铺', async () => {
    const msg: UiMessage = {
      id: 5,
      role: 'assistant',
      content: '完成',
      streaming: false,
      reasoning: '先梳理 CommandService 的两种执行模式，再决定先读入口方法。',
      thinking: '准备阶段：确认工作区结构',
      tools: [{ name: 'read_file', args: '{"path":"a.java","offset":10,"limit":20}', status: 'success' }]
    };
    const wrapper = mountTimeline(msg);

    // 完成后默认折叠，点开顶栏直接看到思考与时间线
    expect(wrapper.find('.exec-reasoning-text').exists()).toBe(false);
    await wrapper.find('.progress-toggle').trigger('click');
    expect(wrapper.find('.exec-body').exists()).toBe(true);
    expect(wrapper.text()).toContain('思考过程');
    expect(wrapper.find('.exec-reasoning-text').text()).toContain('先梳理 CommandService');
    expect(wrapper.text()).toContain('准备阶段：确认工作区结构');
    expect(wrapper.find('.work-details-toggle').exists()).toBe(false);
    expect(wrapper.find('.step-label').text()).toBe('读取 a.java');
    expect(wrapper.find('.tool-group').exists()).toBe(false);
    wrapper.unmount();
  });

  it('仅有准备提示时展示提示但不再出现「思考过程」标题', async () => {
    const msg: UiMessage = {
      id: 51,
      role: 'assistant',
      content: '完成',
      streaming: false,
      thinking: '准备阶段：确认工作区结构',
      tools: [{ name: 'read_file', args: '{"path":"a.java"}', status: 'success' }]
    };
    const wrapper = mountTimeline(msg);
    await wrapper.find('.progress-toggle').trigger('click');

    expect(wrapper.text()).toContain('准备阶段：确认工作区结构');
    expect(wrapper.text()).not.toContain('思考过程');
    expect(wrapper.find('.exec-reasoning-text').exists()).toBe(false);
    wrapper.unmount();
  });

  it('失败消息里残留 running 工具显示「未完成」「已中断」，不转圈也不显示「正在执行」', async () => {
    const msg: UiMessage = {
      id: 9,
      role: 'assistant',
      content: '',
      streaming: false,
      failed: true,
      durationMs: 1500,
      tools: [
        { name: 'run_command', args: '{"command":"rm -rf build"}', status: 'running', startedAt: 1 },
        { name: 'read_file', args: '{"path":"a.java"}', status: 'running', startedAt: 2 }
      ]
    };
    const wrapper = mountTimeline(msg);

    expect(wrapper.find('.steps-spinner').exists()).toBe(false);
    expect(wrapper.find('.progress-text').text()).toBe('未完成 · 2 秒');
    expect(wrapper.find('.progress-text').text()).not.toContain('执行中');
    expect(wrapper.text()).not.toContain('正在执行');

    await wrapper.find('.progress-toggle').trigger('click');
    const states = wrapper.findAll('.step-state').map((node) => node.text());
    expect(states.length).toBeGreaterThan(0);
    expect(states.every((state) => state === '已中断')).toBe(true);
    expect(wrapper.text()).not.toContain('正在');
    expect(wrapper.text()).not.toContain('进行中');
    wrapper.unmount();
  });

  it('已停止消息里残留 running 工具同样显示「未完成」「已中断」', async () => {
    const msg: UiMessage = {
      id: 10,
      role: 'assistant',
      content: '半截',
      streaming: false,
      stopped: true,
      tools: [{ name: 'run_command', args: '{"command":"mvn test"}', status: 'running', startedAt: 1 }]
    };
    const wrapper = mountTimeline(msg);

    expect(wrapper.find('.steps-spinner').exists()).toBe(false);
    expect(wrapper.find('.progress-text').text()).toBe('未完成');
    expect(wrapper.find('.progress-text').text()).not.toContain('执行中');
    expect(wrapper.text()).not.toContain('正在执行');

    await wrapper.find('.progress-toggle').trigger('click');
    expect(wrapper.find('.work-details-toggle').exists()).toBe(false);
    expect(wrapper.find('.step-state').text()).toBe('已中断');
    wrapper.unmount();
  });

  it('补全 git / update_plan / ask_user_question 工具中文名', async () => {
    const msg: UiMessage = {
      id: 12,
      role: 'assistant',
      content: '完成',
      streaming: false,
      tools: [
        { name: 'git_status', args: '{}', status: 'success' },
        { name: 'git_diff', args: '{}', status: 'success' },
        { name: 'git_log', args: '{}', status: 'success' },
        { name: 'ask_user_question', args: '{}', status: 'success' },
        { name: 'update_plan', args: '{}', status: 'error', error: '系统内部异常' }
      ]
    };
    const wrapper = mountTimeline(msg);
    await wrapper.find('.progress-toggle').trigger('click');
    const labels = wrapper.findAll('.step-label').map((node) => node.text());
    expect(labels).toContain('查看 Git 状态');
    expect(labels).toContain('查看 Git 差异');
    expect(labels).toContain('查看 Git 历史');
    expect(labels).toContain('发起询问');
    expect(labels).toContain('更新计划');
    expect(labels.every((label) => label !== '查找信息')).toBe(true);
    wrapper.unmount();
  });

  it('内部计划完成证据打回不刷红字，未知系统异常仍展示', async () => {
    const msg: UiMessage = {
      id: 13,
      role: 'assistant',
      content: '完成',
      streaming: false,
      tools: [
        {
          name: 'update_plan',
          args: '{}',
          status: 'error',
          error: '计划完成证据不满足：步骤 2 要求验证通过'
        },
        { name: 'read_file', args: '{"path":"a.java"}', status: 'success' }
      ]
    };
    const wrapper = mountTimeline(msg);
    await wrapper.find('.progress-toggle').trigger('click');
    expect(wrapper.text()).not.toContain('计划完成证据不满足');
    expect(wrapper.text()).not.toContain('更新计划');
    expect(wrapper.text()).toContain('读取 a.java');

    const broken = mountTimeline({
      ...msg,
      id: 14,
      tools: [{ name: 'update_plan', args: '{}', status: 'error', error: '系统内部异常' }]
    });
    await broken.find('.progress-toggle').trigger('click');
    expect(broken.text()).toContain('更新计划');
    expect(broken.text()).toContain('系统内部异常');
    wrapper.unmount();
    broken.unmount();
  });

  it('无真实思考时不出现思考区；单条命令点击行后展开原因/参数/结果', async () => {
    const msg: UiMessage = {
      id: 6,
      role: 'assistant',
      content: '完成',
      streaming: false,
      tools: [
        { name: 'read_file', args: '{"path":"a.java"}', status: 'success' },
        { name: 'run_command', args: '{"command":"mvn test -q"}', status: 'success', result: 'BUILD SUCCESS' }
      ]
    };
    const wrapper = mountTimeline(msg);

    await wrapper.find('.progress-toggle').trigger('click');
    expect(wrapper.find('.exec-thought').exists()).toBe(false);
    expect(wrapper.text()).not.toContain('思考过程');
    expect(wrapper.text()).not.toContain('基于执行轨迹');

    expect(wrapper.find('.tool-group').exists()).toBe(false);
    const commandRow = wrapper.findAll('.step-row').find((row) => row.text().includes('运行 mvn test -q'));
    expect(commandRow).toBeTruthy();
    await commandRow!.trigger('click');
    const detail = wrapper.find('.step-detail');
    expect(detail.exists()).toBe(true);
    expect(detail.text()).toContain('为什么执行');
    expect(detail.text()).toContain('运行测试验证改动');
    expect(detail.text()).toContain('mvn test -q');
    expect(detail.text()).toContain('BUILD SUCCESS');
    wrapper.unmount();
  });
});
