import { beforeEach, describe, expect, it, vi } from 'vitest';
import { defineComponent, h } from 'vue';
import { flushPromises, mount } from '@vue/test-utils';
import KeysView from './KeysView.vue';
import * as keysApi from '../api/keys';
import * as settingsApi from '../api/settings';

vi.mock('../api/keys', () => ({
  listKeys: vi.fn(),
  saveKey: vi.fn(),
  testKey: vi.fn(),
  testSavedKey: vi.fn(),
  deleteKey: vi.fn()
}));

vi.mock('../api/settings', () => ({
  listProviders: vi.fn(),
  getWebSearch: vi.fn(),
  updateWebSearch: vi.fn()
}));

vi.mock('element-plus', () => ({
  ElMessage: { success: vi.fn(), error: vi.fn() },
  ElMessageBox: { confirm: vi.fn() }
}));

const ElInputStub = defineComponent({
  name: 'ElInput',
  inheritAttrs: false,
  props: { modelValue: { type: String, default: '' } },
  emits: ['update:modelValue'],
  setup(props, { attrs, emit }) {
    return () => h('input', {
      ...attrs,
      value: props.modelValue,
      onInput: (event: Event) => emit('update:modelValue', (event.target as HTMLInputElement).value)
    });
  }
});

const ElSelectStub = defineComponent({
  name: 'ElSelect',
  inheritAttrs: false,
  props: { modelValue: { type: [String, Array], default: null } },
  emits: ['update:modelValue'],
  setup(props, { attrs, emit }) {
    const multi = () => Array.isArray(props.modelValue);
    return () => h('input', {
      ...attrs,
      value: multi()
        ? (props.modelValue as string[]).join(',')
        : String(props.modelValue ?? ''),
      onInput: (event: Event) => {
        const raw = (event.target as HTMLInputElement).value;
        emit(
          'update:modelValue',
          multi()
            ? raw.split(/[,，\n]+/).map((item) => item.trim()).filter(Boolean)
            : raw
        );
      }
    });
  }
});

const ElButtonStub = defineComponent({
  name: 'ElButton',
  inheritAttrs: false,
  props: { loading: { type: Boolean, default: false }, disabled: { type: Boolean, default: false } },
  emits: ['click'],
  setup(props, { attrs, emit, slots }) {
    return () => h('button', {
      ...attrs,
      disabled: props.disabled || props.loading,
      onClick: (event: MouseEvent) => emit('click', event)
    }, slots.default?.());
  }
});

const ElSwitchStub = defineComponent({
  name: 'ElSwitch',
  props: { modelValue: { type: Boolean, default: false } },
  emits: ['update:modelValue', 'change'],
  template: '<input type="checkbox" />'
});

function mountView() {
  return mount(KeysView, {
    global: {
      stubs: {
        'el-button': ElButtonStub,
        'el-input': ElInputStub,
        'el-select': ElSelectStub,
        'el-option': true,
        'el-switch': ElSwitchStub
      }
    }
  });
}

describe('KeysView 自定义模型 ID', () => {
  beforeEach(() => {
    vi.clearAllMocks();
    vi.mocked(keysApi.listKeys).mockResolvedValue([
      {
        id: 1,
        provider: 'MYGATEWAY',
        alias: '代理网关',
        baseUrl: 'https://proxy.example.com/v1',
        customModels: 'model-a,model-b',
        createTime: '2026-12-31T10:00:00'
      },
      {
        id: 2,
        provider: 'DEEPSEEK',
        alias: '默认 DeepSeek',
        baseUrl: '',
        createTime: '2026-12-31T10:00:00'
      }
    ]);
    vi.mocked(keysApi.saveKey).mockResolvedValue(undefined);
    vi.mocked(settingsApi.listProviders).mockResolvedValue([]);
    vi.mocked(settingsApi.getWebSearch).mockResolvedValue({
      enabled: false,
      keyConfigured: false,
      ready: false
    });
  });

  it('列表显示自定义模型数量与悬停 ID，缺少 customModels 字段时优雅降级', async () => {
    const wrapper = mountView();
    await flushPromises();

    const tags = wrapper.findAll('.key-custom-tag');
    expect(tags).toHaveLength(1);
    expect(tags[0].text()).toBe('自定义 2 个');
    expect(tags[0].attributes('title')).toBe('model-a\nmodel-b');
    expect(wrapper.findAll('.key-item')).toHaveLength(2);
  });

  it('表单提供自定义模型多选输入与单行说明', async () => {
    const wrapper = mountView();
    await flushPromises();

    const label = wrapper.find('label[for="key-custom-models"]');
    expect(label.text()).toBe('自定义模型 ID 可选');
    expect(wrapper.text()).toContain('上游不提供 /models 时手动填写，会与自动拉取的列表合并去重');
  });

  it('填写多个自定义模型 ID 后保存为逗号拼接字符串', async () => {
    const wrapper = mountView();
    await flushPromises();

    await wrapper.find('#key-api-key').setValue('sk-test');
    await wrapper.find('#key-custom-models').setValue('model-a,model-b');
    const saveButton = wrapper.findAll('button').find((button) => button.text().includes('保存 Key'));
    expect(saveButton).toBeTruthy();
    await saveButton!.trigger('click');
    await flushPromises();

    expect(keysApi.saveKey).toHaveBeenCalledWith({
      provider: 'DEEPSEEK',
      apiKey: 'sk-test',
      alias: 'DEEPSEEK',
      baseUrl: undefined,
      customModels: 'model-a,model-b'
    });
  });
});
