import { beforeEach, describe, expect, it, vi } from 'vitest';
import { mount } from '@vue/test-utils';
import { createPinia, setActivePinia } from 'pinia';
import ApprovalCard from './ApprovalCard.vue';
import { useChatStore } from '../stores/chat';
import type { PendingApproval } from '../types/api';
import { copyToClipboard } from '../utils/format';

vi.mock('element-plus', () => ({
  ElMessage: { warning: vi.fn(), error: vi.fn(), success: vi.fn() }
}));

vi.mock('../utils/format', () => ({
  copyToClipboard: vi.fn(async () => undefined)
}));

vi.mock('../api/agent', () => ({
  respondApproval: vi.fn(async () => undefined),
  stopGeneration: vi.fn(async () => undefined)
}));

const copyMock = vi.mocked(copyToClipboard);

const baseApproval: PendingApproval = {
  approvalId: 'ap-1',
  sessionId: 3,
  tool: 'write_file',
  risk: 'WRITE',
  preview: {
    kind: 'write',
    path: 'src/demo.ts',
    newFile: false,
    additions: 2,
    deletions: 1,
    diff: '@@ -1 +1 @@\n-old\n+new'
  },
  expiresAt: Date.now() + 60_000
} as PendingApproval;

function mountCard(approval: PendingApproval = baseApproval, shortcutActive?: boolean) {
  return mount(ApprovalCard, {
    props: { approval, shortcutActive },
    global: { stubs: { Icon: true } }
  });
}

describe('ApprovalCard', () => {
  beforeEach(() => {
    setActivePinia(createPinia());
    copyMock.mockReset();
    copyMock.mockResolvedValue(undefined);
  });

  it('渲染风险、文件名与操作按钮，默认不展开详情', () => {
    const wrapper = mountCard();
    expect(wrapper.find('.approval-action').text()).toBe('写入文件');
    expect(wrapper.find('.file-name').text()).toBe('demo.ts');
    expect(wrapper.findAll('.approval-btn').map((b) => b.text())).toEqual(['拒绝', '允许']);
    expect(wrapper.find('.approval-more-btn').exists()).toBe(true);
    expect(wrapper.find('.approval-details').exists()).toBe(false);
  });

  it('命令审批默认只显示单行摘要，展开详情后才能复制完整命令', async () => {
    const command = 'npm run build && npm run test';
    const wrapper = mountCard({
      ...baseApproval,
      tool: 'run_command',
      risk: 'EXECUTE',
      preview: { kind: 'command', command, note: 'Shell 模式 · 默认超时 120 秒' }
    } as PendingApproval);

    expect(wrapper.find('.approval-action').text()).toBe('执行命令');
    expect(wrapper.find('.approval-cmd').text()).toBe(command);
    expect(wrapper.find('.approval-side-effect-note').exists()).toBe(false);

    await wrapper.find('.approval-detail-toggle').trigger('click');
    expect(wrapper.find('.approval-cmd-full').text()).toBe(command);
    expect(wrapper.find('.approval-note').text()).toContain('Shell 模式');
    await wrapper.find('.approval-copy-btn').trigger('click');

    expect(copyMock).toHaveBeenCalledWith(command);
    expect(wrapper.find('.approval-copy-btn').text()).toBe('已复制');
  });

  it('点击允许与拒绝提交对应决策', async () => {
    const chat = useChatStore();
    const spy = vi.spyOn(chat, 'respondApproval').mockResolvedValue();
    const wrapper = mountCard();
    const buttons = wrapper.findAll('.approval-btn');

    await buttons[0].trigger('click');
    expect(spy).toHaveBeenLastCalledWith('ap-1', 'REJECT', false);

    await buttons[1].trigger('click');
    expect(spy).toHaveBeenLastCalledWith('ap-1', 'APPROVE', false);
  });

  it('更多菜单里提交本会话总是允许', async () => {
    const chat = useChatStore();
    const spy = vi.spyOn(chat, 'respondApproval').mockResolvedValue();
    const wrapper = mountCard();

    await wrapper.find('.approval-more-btn').trigger('click');
    await wrapper.find('.approval-menu-item').trigger('click');

    expect(spy).toHaveBeenLastCalledWith('ap-1', 'APPROVE', true);
    expect(wrapper.find('.approval-menu').exists()).toBe(false);
  });

  it('已处理状态不渲染操作按钮并显示结果', () => {
    const wrapper = mountCard({ ...baseApproval, resolved: 'APPROVE' });
    expect(wrapper.text()).toContain('已批准');
    expect(wrapper.findAll('.approval-btn')).toHaveLength(1);
    expect(wrapper.find('.approval-btn').attributes('disabled')).toBeDefined();
    expect(wrapper.find('.approval-more-btn').exists()).toBe(false);
  });

  it('不显示倒计时，过期也不自行关闭卡片', () => {
    vi.useFakeTimers();
    try {
      const chat = useChatStore();
      const spy = vi.spyOn(chat, 'dismissApproval');
      const wrapper = mountCard({ ...baseApproval, expiresAt: Date.now() + 1500 });

      expect(wrapper.find('.approval-timer').exists()).toBe(false);
      vi.advanceTimersByTime(2500);
      expect(spy).not.toHaveBeenCalled();
    } finally {
      vi.useRealTimers();
    }
  });

  it('快捷键 A / D 触发允许与拒绝', () => {
    const chat = useChatStore();
    const spy = vi.spyOn(chat, 'respondApproval').mockResolvedValue();
    mountCard();

    document.body.dispatchEvent(new KeyboardEvent('keydown', { key: 'a', bubbles: true }));
    expect(spy).toHaveBeenLastCalledWith('ap-1', 'APPROVE', false);

    document.body.dispatchEvent(new KeyboardEvent('keydown', { key: 'd', bubbles: true }));
    expect(spy).toHaveBeenLastCalledWith('ap-1', 'REJECT', false);
  });

  it('非首张卡片不响应快捷键', () => {
    const chat = useChatStore();
    const spy = vi.spyOn(chat, 'respondApproval').mockResolvedValue();
    mountCard(baseApproval, false);
    document.body.dispatchEvent(new KeyboardEvent('keydown', { key: 'a', bubbles: true }));
    expect(spy).not.toHaveBeenCalled();
  });

  it('P5-10-2：当前选中项显示选中态，点击卡片通知选中', async () => {
    const wrapper = mount(ApprovalCard, {
      props: { approval: baseApproval, shortcutActive: true, selected: true },
      global: { stubs: { Icon: true } }
    });
    const card = wrapper.find('.approval-card');
    expect(card.classes()).toContain('selected');

    await card.trigger('click');
    expect(wrapper.emitted('select')).toHaveLength(1);
  });

  it('P5-10-2：已处理卡片不显示选中态', () => {
    const wrapper = mount(ApprovalCard, {
      props: { approval: { ...baseApproval, resolved: 'APPROVE' }, selected: true },
      global: { stubs: { Icon: true } }
    });
    expect(wrapper.find('.approval-card').classes()).not.toContain('selected');
  });
});
