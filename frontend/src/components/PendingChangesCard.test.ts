import { beforeEach, describe, expect, it, vi } from 'vitest';
import { defineComponent } from 'vue';
import { mount } from '@vue/test-utils';
import { createPinia, setActivePinia } from 'pinia';
import { useFileChangeStore } from '../stores/fileChanges';
import PendingChangesCard from './PendingChangesCard.vue';

vi.mock('element-plus', () => ({
  ElMessageBox: { confirm: vi.fn().mockResolvedValue('confirm') }
}));

const elButtonStub = defineComponent({
  name: 'ElButton',
  inheritAttrs: false,
  props: { disabled: { type: Boolean, default: false } },
  emits: ['click'],
  template: '<button v-bind="$attrs" :disabled="disabled" @click="$emit(\'click\')"><slot /></button>'
});

function mountCard(expanded = true) {
  return mount(PendingChangesCard, {
    props: { expanded },
    global: { stubs: { Icon: true, 'el-button': elButtonStub } }
  });
}

function changeSet(changes: Array<Record<string, unknown>>) {
  return {
    sessionId: 1,
    status: 'UNVERIFIED',
    statusLabel: '未验证',
    accepted: false,
    verification: { status: 'MISSING', label: '未验证', commands: [] },
    approvals: { requested: 0, resolved: 0, items: [] },
    totals: { files: changes.length, additions: 0, deletions: 0, pending: changes.length, accepted: 0, reverted: 0 },
    runs: [],
    changes,
    continuePrompt: ''
  };
}

describe('PendingChangesCard 不支持撤回提示', () => {
  beforeEach(() => {
    setActivePinia(createPinia());
  });

  it('超过 256MB 熔断记录显示「不支持撤回」并禁用全部撤回', () => {
    const store = useFileChangeStore();
    store.changeSet = changeSet([{
      id: 1,
      filePath: 'huge.bin',
      action: 'modify',
      source: 'edit_file',
      additions: 1,
      deletions: 1,
      status: 'PENDING',
      revertUnsupportedReason: '文件超过 256MB，不支持撤回'
    }]) as never;

    const wrapper = mountCard();

    expect(wrapper.find('.pfc-unsupported').text()).toBe('不支持撤回');
    expect(wrapper.find('.pfc-unsupported').attributes('title')).toContain('256MB');
    const revertBtn = wrapper.findAll('button').find((b) => b.text() === '全部撤回')!;
    expect(revertBtn.attributes('disabled')).toBeDefined();
    expect(revertBtn.attributes('title')).toContain('256MB');
  });

  it('普通 blob 记录仍可点击全部撤回', () => {
    const store = useFileChangeStore();
    store.changeSet = changeSet([{
      id: 2,
      filePath: 'a.txt',
      action: 'modify',
      source: 'edit_file',
      additions: 1,
      deletions: 1,
      status: 'PENDING'
    }]) as never;

    const wrapper = mountCard();

    expect(wrapper.find('.pfc-unsupported').exists()).toBe(false);
    const revertBtn = wrapper.findAll('button').find((b) => b.text() === '全部撤回')!;
    expect(revertBtn.attributes('disabled')).toBeUndefined();
  });
});