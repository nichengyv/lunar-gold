import { describe, it, expect, vi, beforeEach } from 'vitest';
import { mount, flushPromises } from '@vue/test-utils';
import SessionRulesDialog from './SessionRulesDialog.vue';
import * as agentApi from '../api/agent';
import type { AgentRule } from '../api/agent';

vi.mock('../api/agent', () => ({
  getRules: vi.fn(),
  toggleRule: vi.fn(),
  createRule: vi.fn(),
  deleteRule: vi.fn()
}));

function sessionRule(over: Partial<AgentRule> = {}): AgentRule {
  return {
    id: 1,
    name: '以安全审查员视角',
    content: '接下来逐条检查我贴出的代码',
    scope: 'SESSION',
    enabled: true,
    builtin: false,
    ...over
  } as AgentRule;
}

describe('SessionRulesDialog（/rules 斜杠命令面板）', () => {
  beforeEach(() => {
    vi.clearAllMocks();
    vi.mocked(agentApi.getRules).mockResolvedValue([
      sessionRule(),
      sessionRule({ id: 2, name: '停用规则', content: '已停用内容', enabled: false })
    ]);
  });

  async function mountPanel(visible = true, sessionId: number | null = 1) {
    const wrapper = mount(SessionRulesDialog, {
      props: { visible, sessionId }
    });
    await flushPromises();
    return wrapper;
  }

  it('visible=false 时不渲染面板', async () => {
    const wrapper = await mountPanel(false);
    expect(wrapper.find('.sr-mask').exists()).toBe(false);
  });

  it('打开时按 sessionId 拉取会话规则并渲染', async () => {
    const wrapper = await mountPanel();

    expect(agentApi.getRules).toHaveBeenCalledWith({ sessionId: 1 });
    expect(wrapper.findAll('.sr-item')).toHaveLength(2);
    expect(wrapper.text()).toContain('以安全审查员视角');
  });

  it('添加规则：scope 固定 SESSION、名称取首行截断、添加后清空输入', async () => {
    vi.mocked(agentApi.createRule).mockResolvedValue(sessionRule());
    const wrapper = await mountPanel();

    await wrapper.find('.sr-draft').setValue('以资深架构师视角回答\n第二行补充');
    await wrapper.find('.sr-add-btn').trigger('click');
    await flushPromises();

    expect(agentApi.createRule).toHaveBeenCalledWith({
      name: '以资深架构师视角回答',
      content: '以资深架构师视角回答\n第二行补充',
      scope: 'SESSION',
      sessionId: 1
    });
    expect((wrapper.find('.sr-draft').element as HTMLTextAreaElement).value).toBe('');
    expect(agentApi.getRules).toHaveBeenCalledTimes(2);
  });

  it('开关与删除分别调用 toggleRule / deleteRule 并刷新列表', async () => {
    vi.mocked(agentApi.toggleRule).mockResolvedValue(sessionRule({ enabled: false }));
    vi.mocked(agentApi.deleteRule).mockResolvedValue(undefined);
    const wrapper = await mountPanel();

    await wrapper.find('.rule-toggle').trigger('click');
    await flushPromises();
    expect(agentApi.toggleRule).toHaveBeenCalledWith(1, false);

    await wrapper.find('.sr-del').trigger('click');
    await flushPromises();
    expect(agentApi.deleteRule).toHaveBeenCalledWith(1);
  });

  it('关闭按钮向父组件发出 update:visible=false', async () => {
    const wrapper = await mountPanel();

    await wrapper.find('.sr-close').trigger('click');

    expect(wrapper.emitted('update:visible')?.[0]).toEqual([false]);
  });
});
