import { mount } from '@vue/test-utils';
import { describe, expect, it } from 'vitest';
import ExecutionTimeline from './ExecutionTimeline.vue';
import type { UiMessage } from '../types/api';

describe('ExecutionTimeline 命令副作用提示', () => {
  it('展示命令不可撤回边界', () => {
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

    expect(wrapper.find('.step-side-effect').text()).toContain('网络、数据库和外部服务副作用不可撤回');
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

    expect(wrapper.find('.progress-actions').text()).toBe('已读取 2 个文件，编辑 1 个文件，搜索 1 次');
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
});
