import { beforeEach, describe, expect, it } from 'vitest';
import { defineComponent } from 'vue';
import { mount } from '@vue/test-utils';
import { createPinia, setActivePinia } from 'pinia';
import WorkbenchStatusCapsule from './WorkbenchStatusCapsule.vue';
import { useChatStore } from '../stores/chat';
import { useMessagesStore } from '../stores/messages';
import type { UiMessage } from '../types/api';

const ElTooltipStub = defineComponent({
  name: 'ElTooltipStub',
  template: '<div class="el-tooltip-stub"><slot /><div class="tooltip-slot"><slot name="content" /></div></div>'
});

function mountCapsule() {
  return mount(WorkbenchStatusCapsule, {
    global: { stubs: { 'el-tooltip': ElTooltipStub } }
  });
}

function assistant(usage?: UiMessage['usage']): UiMessage {
  return { id: Math.random(), role: 'assistant', content: 'done', tools: [], usage } as UiMessage;
}

function setModel(chat: ReturnType<typeof useChatStore>, contextWindowTokens?: number) {
  chat.model = 'm1';
  chat.modelOptions = [
    { id: 'm1', name: 'm1', provider: 'P', available: true, contextWindowTokens } as never
  ];
}

describe('WorkbenchStatusCapsule', () => {
  beforeEach(() => {
    setActivePinia(createPinia());
  });

  it('没有 usage 时不渲染', () => {
    const chat = useChatStore();
    setModel(chat, 128000);
    useMessagesStore().messages = [assistant()];
    const wrapper = mountCapsule();
    expect(wrapper.find('.wsc').exists()).toBe(false);
  });

  it('只有上下文数据时只显示上下文', () => {
    const chat = useChatStore();
    setModel(chat, 128000);
    useMessagesStore().messages = [assistant({ promptTokens: 12800, completionTokens: 1200, totalTokens: 14000 })];
    const wrapper = mountCapsule();
    const text = wrapper.find('.wsc').text();
    expect(text).toContain('上下文 10%');
    expect(text).not.toContain('缓存');
  });

  it('只有缓存数据时只显示缓存', () => {
    const chat = useChatStore();
    setModel(chat); // 没有 contextWindowTokens，无法算上下文水位
    useMessagesStore().messages = [assistant({ promptTokens: 12400, completionTokens: 1200, totalTokens: 13600, cacheReadTokens: 9800 })];
    const wrapper = mountCapsule();
    const text = wrapper.find('.wsc').text();
    expect(text).toContain('缓存 79%');
    expect(text).not.toContain('上下文');
  });

  it('两者都有时同时显示，并给出 ≥80% / ≥95% 颜色类', () => {
    const chat = useChatStore();
    setModel(chat, 128000);
    useMessagesStore().messages = [assistant({ promptTokens: 102400, completionTokens: 1000, totalTokens: 103400, cacheReadTokens: 80900 })];
    let wrapper = mountCapsule();
    expect(wrapper.find('.wsc').text()).toContain('上下文 80%');
    expect(wrapper.find('.wsc-ctx').classes()).toContain('is-warning');
    expect(wrapper.find('.wsc-ctx').classes()).not.toContain('is-danger');

    useMessagesStore().messages = [assistant({ promptTokens: 121600, completionTokens: 1000, totalTokens: 122600, cacheReadTokens: 96000 })];
    wrapper = mountCapsule();
    expect(wrapper.find('.wsc').text()).toContain('上下文 95%');
    expect(wrapper.find('.wsc-ctx').classes()).toContain('is-danger');

    useMessagesStore().messages = [assistant({ promptTokens: 12400, completionTokens: 1200, totalTokens: 13600, cacheReadTokens: 9800 })];
    wrapper = mountCapsule();
    const text = wrapper.find('.wsc').text();
    expect(text).toContain('上下文 10%');
    expect(text).toContain('缓存 79%');
    expect(wrapper.find('.wsc-ctx').classes()).not.toContain('is-warning');
    expect(wrapper.find('.wsc-ctx').classes()).not.toContain('is-danger');
  });

  it('悬停提示展示本轮、缓存、窗口与本会话累计', () => {
    const chat = useChatStore();
    setModel(chat, 128000);
    useMessagesStore().messages = [
      assistant({ promptTokens: 73600, completionTokens: 7800, totalTokens: 81400 }),
      assistant({ promptTokens: 12400, completionTokens: 1200, totalTokens: 13600, cacheReadTokens: 9800 })
    ];
    const wrapper = mountCapsule();
    const tip = wrapper.find('.tooltip-slot').text();
    expect(tip).toContain('本轮输入');
    expect(tip).toContain('12.4k tokens');
    expect(tip).toContain('其中缓存命中');
    expect(tip).toContain('9.8k（79%）');
    expect(tip).toContain('本轮输出');
    expect(tip).toContain('1.2k');
    expect(tip).toContain('上下文窗口');
    expect(tip).toContain('128k（已用 10%）');
    expect(tip).toContain('本会话累计');
    expect(tip).toContain('输入 86k · 输出 9k');
  });

  it('点击胶囊进入追踪视图', async () => {
    const chat = useChatStore();
    setModel(chat, 128000);
    useMessagesStore().messages = [assistant({ promptTokens: 12800, completionTokens: 1200, totalTokens: 14000 })];
    const wrapper = mountCapsule();
    await wrapper.find('.wsc').trigger('click');
    expect(chat.dockTab).toBe('trace');
  });
});