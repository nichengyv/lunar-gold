import { mount } from '@vue/test-utils';
import { describe, expect, it } from 'vitest';
import ExecutionTimeline from './ExecutionTimeline.vue';
import type { UiMessage } from '../types/api';

describe('ExecutionTimeline 命令副作用提示', () => {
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
    const wrapper = mount(ExecutionTimeline, {
      props: { msg },
      global: { stubs: { Icon: true } }
    });

    expect(wrapper.find('.step-side-effect').exists()).toBe(false);
    expect(wrapper.text()).not.toContain('外部服务副作用不可撤回');
    wrapper.unmount();
  });

  it('折叠状态也展示文件与命令操作摘要', () => {
    const msg: UiMessage = {
      id: 2,
      role: 'assistant',
      content: '',
      streaming: false,
      tools: [
        { name: 'read_file', args: '{"path":"a.java"}', status: 'success' },
        { name: 'read_file', args: '{"path":"b.java"}', status: 'success' },
        { name: 'edit_file', args: '{"path":"a.java"}', status: 'success' },
        { name: 'search_files', args: '{"pattern":"foo"}', status: 'success' },
        { name: 'run_command', args: '{"command":"npm test"}', status: 'error' }
      ]
    };
    const wrapper = mount(ExecutionTimeline, {
      props: { msg },
      global: { stubs: { Icon: true } }
    });

    expect(wrapper.find('.progress-actions').text()).toBe('已读取 2 个文件，编辑 1 个文件，搜索代码 1 次');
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
    const wrapper = mount(ExecutionTimeline, {
      props: { msg },
      global: { stubs: { Icon: true } }
    });

    expect(wrapper.text()).toContain('批量修改 2 个文件');
    wrapper.unmount();
  });

  it('读取汇总行只显示当前正在查询的文件，不列出全部文件名', async () => {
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
    const wrapper = mount(ExecutionTimeline, {
      props: { msg },
      global: { stubs: { Icon: true } }
    });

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
    // 打开思考链后工作详情默认折叠，不直接列出文件名
    expect(wrapper.find('.work-details-toggle').text()).toContain('工作详情');
    expect(wrapper.find('.step-label').exists()).toBe(false);
    await wrapper.find('.work-details-toggle').trigger('click');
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

  it('思考链分两区域：先展示思考独白，点工作详情才展示执行过程', async () => {
    const msg: UiMessage = {
      id: 5,
      role: 'assistant',
      content: '完成',
      streaming: false,
      reasoning: '先梳理 CommandService 的两种执行模式，再决定先读入口方法。',
      thinking: '准备阶段：确认工作区结构',
      tools: [{ name: 'read_file', args: '{"path":"a.java","offset":10,"limit":20}', status: 'success' }]
    };
    const wrapper = mount(ExecutionTimeline, {
      props: { msg },
      global: { stubs: { Icon: true } }
    });

    // 完成后默认折叠，点开思考链
    expect(wrapper.find('.exec-monologue').exists()).toBe(false);
    await wrapper.find('.progress-toggle').trigger('click');
    expect(wrapper.find('.exec-monologue').text()).toContain('先梳理 CommandService');
    expect(wrapper.text()).toContain('准备阶段：确认工作区结构');
    expect(wrapper.find('.work-details-toggle').exists()).toBe(true);
    // 工作详情未点击前不展示时间线
    expect(wrapper.find('.work-details').exists()).toBe(false);

    await wrapper.find('.work-details-toggle').trigger('click');
    expect(wrapper.find('.work-details').exists()).toBe(true);
    expect(wrapper.text()).toContain('已读取 1 个文件');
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
    const wrapper = mount(ExecutionTimeline, {
      props: { msg },
      global: { stubs: { Icon: true } }
    });

    expect(wrapper.find('.steps-spinner').exists()).toBe(false);
    expect(wrapper.find('.progress-text').text()).toBe('未完成 · 2秒');
    expect(wrapper.find('.progress-text').text()).not.toContain('执行中');
    expect(wrapper.text()).not.toContain('正在执行');

    await wrapper.find('.progress-toggle').trigger('click');
    await wrapper.find('.work-details-toggle').trigger('click');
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
    const wrapper = mount(ExecutionTimeline, {
      props: { msg },
      global: { stubs: { Icon: true } }
    });

    expect(wrapper.find('.steps-spinner').exists()).toBe(false);
    expect(wrapper.find('.progress-text').text()).toContain('未完成');
    expect(wrapper.find('.progress-text').text()).not.toContain('执行中');
    expect(wrapper.text()).not.toContain('正在执行');

    await wrapper.find('.progress-toggle').trigger('click');
    await wrapper.find('.work-details-toggle').trigger('click');
    expect(wrapper.find('.step-state').text()).toBe('已中断');
    wrapper.unmount();
  });

  it('模型没有思考内容时生成简要总结；命令展开后带执行原因', async () => {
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
    const wrapper = mount(ExecutionTimeline, {
      props: { msg },
      global: { stubs: { Icon: true } }
    });

    await wrapper.find('.progress-toggle').trigger('click');
    expect(wrapper.find('.exec-thought-hint').text()).toContain('基于执行轨迹');
    expect(wrapper.find('.exec-monologue').text()).toContain('本轮已读取 1 个文件，执行 1 条命令');

    await wrapper.find('.work-details-toggle').trigger('click');
    const rows = wrapper.findAll('.tool-group-row');
    const commandRow = rows.find((row) => row.text().includes('执行 1 条命令'));
    expect(commandRow).toBeTruthy();
    await commandRow!.trigger('click');
    expect(wrapper.find('.tool-group-purpose-text').text()).toContain('运行测试验证改动');
    await wrapper.find('.tool-group-item').trigger('click');
    expect(wrapper.text()).toContain('mvn test -q');
    wrapper.unmount();
  });
});
