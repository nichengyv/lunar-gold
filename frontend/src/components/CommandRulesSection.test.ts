import { describe, it, expect, vi, beforeEach } from 'vitest';
import { defineComponent } from 'vue';
import { flushPromises, mount } from '@vue/test-utils';
import CommandRulesSection from './CommandRulesSection.vue';
import * as settingsApi from '../api/settings';
import { ElMessage } from 'element-plus';
import type { CommandSettingsState } from '../api/settings';

vi.mock('../api/settings', () => ({
  getCommandSettings: vi.fn(),
  updateCommandSettings: vi.fn()
}));

vi.mock('element-plus', () => ({
  ElMessage: { success: vi.fn(), error: vi.fn() }
}));

const elButtonStub = defineComponent({
  name: 'ElButton',
  inheritAttrs: false,
  props: { disabled: { type: Boolean, default: false }, loading: { type: Boolean, default: false } },
  emits: ['click'],
  template: '<button v-bind="$attrs" :disabled="disabled" @click="$emit(\'click\')"><slot /></button>'
});

function state(over: Partial<CommandSettingsState> = {}): CommandSettingsState {
  return {
    mode: 'restricted',
    shellType: 'cmd',
    shellMode: false,
    allow: 'mvn test\nnpm run *',
    deny: 'rm -rf *',
    defaultAllow: ['git status', 'npm test'],
    builtinDeny: ['format *', 'shutdown'],
    ...over
  };
}

async function mountSection() {
  const wrapper = mount(CommandRulesSection, {
    global: {
      stubs: {
        'el-button': elButtonStub,
        'el-tooltip': defineComponent({
          props: ['content'],
          template: '<span class="tooltip-stub" :title="content"><slot /></span>'
        })
      }
    }
  });
  await flushPromises();
  return wrapper;
}

describe('CommandRulesSection', () => {
  beforeEach(() => {
    vi.clearAllMocks();
    vi.mocked(settingsApi.getCommandSettings).mockResolvedValue(state());
    vi.mocked(settingsApi.updateCommandSettings).mockResolvedValue(state({
      allow: 'npm run *',
      deny: 'rm -rf /'
    }));
  });

  it('加载后显示模式标签、受限模式说明和两个输入框', async () => {
    const wrapper = await mountSection();
    expect(wrapper.find('.cmd-mode').text()).toBe('restricted');
    expect(wrapper.find('.cmd-note').text()).toContain('当前为受限模式');
    expect((wrapper.find('.cmd-allow').element as HTMLTextAreaElement).value).toBe('mvn test\nnpm run *');
    expect((wrapper.find('.cmd-deny').element as HTMLTextAreaElement).value).toBe('rm -rf *');
    expect(wrapper.find('.cmd-save').attributes('disabled')).toBeDefined();
    expect(wrapper.find('.cmd-reset').attributes('disabled')).toBeDefined();
    const hint = wrapper.find('.cmd-allow-hint').text();
    expect(hint).toContain('留空使用内置开发工具白名单');
    expect(hint).toContain('命中允许规则的普通命令在自动审批下自动放行');
    expect(hint).toContain('未命中的普通命令会先弹窗请您确认');
    expect(hint).toContain('拒绝规则始终拦截');
  });

  it('修改后保存：PUT 请求体正确，成功后刷新本地值并提示', async () => {
    const wrapper = await mountSection();
    await wrapper.find('.cmd-allow').setValue('npm run *');
    await wrapper.find('.cmd-deny').setValue('rm -rf /');
    expect(wrapper.find('.cmd-save').attributes('disabled')).toBeUndefined();

    await wrapper.find('.cmd-save').trigger('click');
    await flushPromises();

    expect(settingsApi.updateCommandSettings).toHaveBeenCalledWith({ allow: 'npm run *', deny: 'rm -rf /' });
    expect(ElMessage.success).toHaveBeenCalledWith('命令安全规则已保存');
    expect((wrapper.find('.cmd-allow').element as HTMLTextAreaElement).value).toBe('npm run *');
    expect(wrapper.find('.cmd-save').attributes('disabled')).toBeDefined();
  });

  it('保存返回 400 时在区块内显示错误且保留输入', async () => {
    vi.mocked(settingsApi.updateCommandSettings).mockRejectedValue(new Error('规则 "*" 无效：星号不能单独使用'));
    const wrapper = await mountSection();
    await wrapper.find('.cmd-allow').setValue('*');
    await wrapper.find('.cmd-save').trigger('click');
    await flushPromises();

    expect(wrapper.find('.cmd-error').text()).toContain('规则 "*" 无效');
    expect((wrapper.find('.cmd-allow').element as HTMLTextAreaElement).value).toBe('*');
  });

  it('点击恢复回到最近一次加载值', async () => {
    const wrapper = await mountSection();
    await wrapper.find('.cmd-allow').setValue('echo *');
    await wrapper.find('.cmd-reset').trigger('click');
    expect((wrapper.find('.cmd-allow').element as HTMLTextAreaElement).value).toBe('mvn test\nnpm run *');
    expect(wrapper.find('.cmd-save').attributes('disabled')).toBeDefined();
  });

  it('GET 失败时显示错误和重试按钮，重试成功后恢复正常', async () => {
    vi.mocked(settingsApi.getCommandSettings).mockRejectedValueOnce(new Error('网络错误'));
    const wrapper = await mountSection();
    expect(wrapper.find('.cmd-load-error').text()).toContain('网络错误');

    await wrapper.find('.cmd-load-error button').trigger('click');
    await flushPromises();
    expect(wrapper.find('.cmd-mode').text()).toBe('restricted');
  });

  it('展开内置默认规则同时展示 defaultAllow 与 builtinDeny', async () => {
    const wrapper = await mountSection();
    await wrapper.find('.cmd-defaults-toggle').trigger('click');
    const text = wrapper.find('.cmd-defaults').text();
    expect(text).toContain('git status');
    expect(text).toContain('shutdown');
  });
});
