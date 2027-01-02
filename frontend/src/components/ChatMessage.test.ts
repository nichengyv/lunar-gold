import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest';
import { defineComponent } from 'vue';
import { mount } from '@vue/test-utils';
import { createPinia, setActivePinia } from 'pinia';
import type { UiMessage } from '../types/api';
import { useChatStore } from '../stores/chat';
import { useApprovalStore } from '../stores/approvals';
import ChatMessage from './ChatMessage.vue';

const routerPush = vi.hoisted(() => vi.fn());

vi.mock('vue-router', () => ({
  useRouter: () => ({ push: routerPush })
}));

vi.mock('element-plus', () => ({
  ElMessage: { warning: vi.fn(), error: vi.fn(), success: vi.fn() }
}));

const ElTooltipStub = defineComponent({
  name: 'ElTooltip',
  template: '<span class="tooltip-stub"><slot /><span class="tooltip-content"><slot name="content" /></span></span>'
});

function mountMessage(msg: UiMessage, failedReply?: UiMessage) {
  return mount(ChatMessage, {
    props: { msg, failedReply },
    global: { stubs: { Icon: true, MarkdownContent: true, 'el-tooltip': ElTooltipStub } }
  });
}

function message(overrides: Partial<UiMessage>): UiMessage {
  return {
    id: 1,
    role: 'assistant',
    content: '',
    tools: [],
    streaming: false,
    ...overrides
  } as UiMessage;
}

describe('ChatMessage P5-10-3', () => {
  beforeEach(() => {
    setActivePinia(createPinia());
    routerPush.mockReset();
  });

  it('停止后显示「已停止生成」和「继续」', async () => {
    const chat = useChatStore();
    const spy = vi.spyOn(chat, 'continueTask').mockResolvedValue();
    const wrapper = mountMessage(message({ id: 5, content: '半截', stopped: true }));

    expect(wrapper.text()).toContain('已停止生成');
    const btn = wrapper.find('.continue-btn');
    expect(btn.text()).toBe('继续');
    await btn.trigger('click');
    expect(spy).toHaveBeenCalledWith(5);
  });

  it('停止后思考链摘要显示「已停止」，不能显示「已完成」', () => {
    const wrapper = mountMessage(message({
      id: 7,
      content: '半截',
      stopped: true,
      durationMs: 18000,
      tools: [{ name: 'list_dir', args: '{}', status: 'success' }]
    }));

    expect(wrapper.find('.progress-text').text()).toBe('未完成 · 18 秒');
  });

  it('配置类失败在提问气泡左侧给出「去设置」入口', async () => {
    const user = message({ role: 'user', content: '帮我改个名字' });
    const wrapper = mountMessage(
      user,
      message({ failed: true, errorText: '401 Unauthorized: API Key 未配置' })
    );

    const btn = wrapper.find('.message.user .failed-inline .failed-inline-btn');
    expect(btn.exists()).toBe(true);
    expect(btn.attributes('title')).toBe('去设置');
    expect(btn.attributes('aria-label')).toBe('去设置');
    expect(wrapper.find('.failed-inline-mark').attributes('title')).toContain('401 Unauthorized');
    expect(wrapper.find('.failed-box').exists()).toBe(false);
    await btn.trigger('click');
    expect(routerPush).toHaveBeenCalledWith({ path: '/settings', query: { tab: 'models' } });
  });

  it('失败回复仍在生成中时不显示失败标记，结束后才显示', async () => {
    const user = message({ role: 'user', content: '执行一下' });
    const failedReply = message({ failed: true, streaming: true, errorText: '网络中断' });
    const wrapper = mountMessage(user, failedReply);

    expect(wrapper.find('.failed-inline').exists()).toBe(false);
    expect(wrapper.find('.message.user').classes()).not.toContain('has-failed-reply');

    await wrapper.setProps({ failedReply: { ...failedReply, streaming: false } });
    expect(wrapper.find('.failed-inline').exists()).toBe(true);
    expect(wrapper.find('.message.user').classes()).toContain('has-failed-reply');
  });

  it('审批拒绝时把原因收进感叹号 tooltip', () => {
    const user = message({ role: 'user', content: '执行一下' });
    const wrapper = mountMessage(
      user,
      message({
        failed: true,
        errorText: '审批被拒绝',
        completion: { status: 'INCOMPLETE', reason: 'APPROVAL_REJECTED' } as never
      })
    );

    expect(wrapper.find('.failed-inline-mark').attributes('title')).toContain('审批被拒绝');
    expect(wrapper.find('.failed-box').exists()).toBe(false);
  });

  it('权限类失败点击重试会重发这一轮，而不是只刷新历史', async () => {
    const chat = useChatStore();
    const regenerate = vi.spyOn(chat, 'regenerate').mockResolvedValue();
    const failed = message({ id: 9, failed: true, errorText: '文件写入失败：权限不足' });
    const wrapper = mountMessage(message({ role: 'user', content: '写文件' }), failed);

    const btn = wrapper.find('.failed-inline-btn');
    expect(btn.attributes('title')).toBe('重试这一轮');
    await btn.trigger('click');
    expect(regenerate).toHaveBeenCalledWith(9);
  });

  it('进程重启中断且保留断点时给出「继续执行」', async () => {
    const chat = useChatStore();
    const resume = vi.spyOn(chat, 'resumeInterrupted').mockResolvedValue();
    const failed = message({
      failed: true,
      errorText: '上一轮被应用重启中断，已保留断点',
      resumableRunId: 42
    });
    const wrapper = mountMessage(message({ role: 'user', content: '继续上次任务' }), failed);

    const btn = wrapper.find('.failed-inline-btn');
    expect(btn.attributes('title')).toBe('继续执行');
    await btn.trigger('click');
    expect(resume).toHaveBeenCalledWith(failed);
  });
});

describe('ChatMessage 本轮用量', () => {
  beforeEach(() => {
    setActivePinia(createPinia());
  });

  it('在重新生成右侧显示本轮 token，浮层展示累计输入输出', () => {
    const wrapper = mountMessage(
      message({
        content: '完成',
        durationMs: 12_600,
        usage: { promptTokens: 1200, completionTokens: 800, totalTokens: 2000 }
      })
    );

    const usage = wrapper.find('.msg-usage');
    expect(usage.text()).toBe('2.0k token');
    const tip = wrapper.find('.tooltip-content').text();
    expect(tip).toContain('本轮累计输入');
    expect(tip).toContain('1.2k tokens');
    expect(tip).toContain('本轮累计输出');
    expect(tip).toContain('800');
    expect(tip).not.toContain('最近单次上下文水位');
  });

  it('同时显示上下文水位与缓存命中率，浮层给出完整明细', () => {
    const chat = useChatStore();
    chat.model = 'm1';
    chat.modelOptions = [{ id: 'm1', contextWindowTokens: 128000 } as never];
    const wrapper = mountMessage(
      message({
        content: '完成',
        usage: {
          promptTokens: 12400,
          completionTokens: 1200,
          totalTokens: 13600,
          cacheReadTokens: 9800,
          lastPromptTokens: 12400
        }
      })
    );

    const usage = wrapper.find('.msg-usage');
    expect(usage.text()).toBe('13.6k token · 上下文 10% · 缓存 79%');
    const tip = wrapper.find('.tooltip-content').text();
    expect(tip).toContain('12.4k tokens');
    expect(tip).toContain('9.8k（79%）');
    expect(tip).toContain('最近单次上下文水位');
    expect(tip).toContain('12.4k / 128k (10%)');
  });

  it('仅有上下文水位时不显示缓存', () => {
    const chat = useChatStore();
    chat.model = 'm1';
    chat.modelOptions = [{ id: 'm1', contextWindowTokens: 128000 } as never];
    const wrapper = mountMessage(
      message({
        content: '完成',
        usage: { promptTokens: 12800, completionTokens: 500, totalTokens: 13300, lastPromptTokens: 12800 }
      })
    );

    const usage = wrapper.find('.msg-usage');
    expect(usage.text()).toContain('上下文 10%');
    expect(usage.text()).not.toContain('缓存');
  });

  it('仅有缓存命中率时不显示上下文水位', () => {
    const wrapper = mountMessage(
      message({
        content: '完成',
        usage: { promptTokens: 12400, completionTokens: 1200, totalTokens: 13600, cacheReadTokens: 9800 }
      })
    );

    const usage = wrapper.find('.msg-usage');
    expect(usage.text()).toBe('13.6k token · 缓存 79%');
    expect(usage.text()).not.toContain('上下文');
  });

  it('严禁用累计 promptTokens 计算上下文水位，缺少 lastPromptTokens 时不显示百分比', () => {
    const chat = useChatStore();
    chat.model = 'm1';
    chat.modelOptions = [{ id: 'm1', contextWindowTokens: 128000 } as never];
    const wrapper = mountMessage(
      message({
        content: '完成',
        usage: { promptTokens: 102400, completionTokens: 1200, totalTokens: 103600 }
      })
    );

    const usage = wrapper.find('.msg-usage');
    expect(usage.text()).not.toContain('上下文');
    expect(usage.text()).not.toContain('%');
    expect(wrapper.find('.tooltip-content').text()).not.toContain('最近单次上下文水位');
  });

  it('上下文水位达到 80%/95% 时切换警示与危险样式', () => {
    const chat = useChatStore();
    chat.model = 'm1';
    chat.modelOptions = [{ id: 'm1', contextWindowTokens: 128000 } as never];
    const warning = mountMessage(
      message({
        content: '完成',
        usage: { promptTokens: 102400, completionTokens: 100, totalTokens: 102500, lastPromptTokens: 102400 }
      })
    );
    expect(warning.find('.msg-usage').classes()).toContain('is-warning');
    expect(warning.find('.msg-usage').text()).toContain('上下文 80%');

    const danger = mountMessage(
      message({
        content: '完成',
        usage: { promptTokens: 122000, completionTokens: 100, totalTokens: 122100, lastPromptTokens: 122000 }
      })
    );
    expect(danger.find('.msg-usage').classes()).toContain('is-danger');
    expect(danger.find('.msg-usage').text()).toContain('上下文 95%');
  });

  it('没有 usage 时不占位，耗时只留在执行摘要', () => {
    const withDuration = mountMessage(message({ content: '完成', durationMs: 3000 }));
    expect(withDuration.find('.msg-usage').exists()).toBe(false);

    const bare = mountMessage(message({ content: '完成' }));
    expect(bare.find('.msg-usage').exists()).toBe(false);
  });
});

describe('ChatMessage 运行中当前动作提示', () => {
  beforeEach(() => {
    setActivePinia(createPinia());
  });

  it('三点动画后显示当前正在执行的工具动作', () => {
    const wrapper = mountMessage(message({
      streaming: true,
      tools: [{
        name: 'read_file',
        args: '{"path":"src/App.java"}',
        status: 'running',
        startedAt: Date.now()
      } as never]
    }));

    expect(wrapper.find('.typing-action').text()).toBe('正在读取 src/App.java…');
  });

  it('已有部分正文时正文末尾也显示当前动作', () => {
    const wrapper = mountMessage(message({
      streaming: true,
      content: '先搜索一下',
      tools: [{
        name: 'search_files',
        args: '{"pattern":"condense"}',
        status: 'running',
        startedAt: Date.now()
      } as never]
    }));

    expect(wrapper.find('.typing-inline .typing-action').text()).toBe('正在搜索 condense…');
  });

  it('等待审批时显示等待确认，审批通过后到工具结果返回前继续显示执行动作', async () => {
    const chat = useChatStore();
    chat.currentSessionId = 21;
    const approvals = useApprovalStore();
    approvals.request({
      approvalId: 'ap-1',
      tool: 'run_command',
      risk: 'EXECUTE',
      preview: { kind: 'command', command: 'npm test' },
      expiresAt: 0
    }, 21);
    const wrapper = mountMessage(message({
      streaming: true,
      tools: [{
        name: 'run_command',
        args: '{"command":"npm test"}',
        status: 'running',
        startedAt: Date.now()
      } as never]
    }));

    expect(wrapper.find('.typing-action').text()).toBe('等待你确认命令…');

    approvals.resolve('ap-1', 'APPROVE');
    await wrapper.vm.$nextTick();
    expect(wrapper.find('.typing-action').text()).toBe('正在执行命令…');
  });
});

describe('ChatMessage P5-09 工具运行耗时', () => {
  beforeEach(() => {
    setActivePinia(createPinia());
    vi.useFakeTimers();
    vi.setSystemTime(new Date('2026-11-15T10:00:00Z'));
  });

  afterEach(() => {
    vi.useRealTimers();
  });

  it('运行中在三点打字动画后按秒刷新已用时，时间线不实时跳秒，结束后切回已完成', async () => {
    const running = message({
      streaming: true,
      tools: [
        {
          name: 'read_file',
          args: '{"path":"a.ts"}',
          status: 'running',
          startedAt: Date.now() - 4000
        } as never
      ]
    });
    const wrapper = mountMessage(running);

    // 运行中时间线默认展开，不需要再点一次；实时计时在三点打字动画后
    expect(wrapper.find('.progress-text').text()).toContain('执行中');
    expect(wrapper.find('.progress-text').text()).not.toContain('4秒');
    expect(wrapper.find('.step-state').text()).toBe('进行中');
    expect(wrapper.find('.typing-elapsed').text()).toBe('已用时 4秒');

    vi.advanceTimersByTime(3000);
    await wrapper.vm.$nextTick();
    expect(wrapper.find('.progress-text').text()).toContain('执行中');
    expect(wrapper.find('.step-state').text()).toBe('进行中');
    expect(wrapper.find('.typing-elapsed').text()).toBe('已用时 7秒');

    await wrapper.setProps({
      msg: message({
        streaming: false,
        durationMs: 7500,
        tools: [
          { name: 'read_file', args: '{"path":"a.ts"}', status: 'success', costMs: 2500 } as never
        ]
      })
    });
    await wrapper.vm.$nextTick();
    // 成功步骤不再显示「已完成」，只保留进行中/失败；总耗时回到顶栏按钮
    expect(wrapper.find('.step-state').exists()).toBe(false);
    expect(wrapper.find('.progress-text').text()).toBe('用时 8 秒');
    expect(wrapper.find('.typing-elapsed').exists()).toBe(false);
  });
});
