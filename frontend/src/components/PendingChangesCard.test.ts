import { beforeEach, describe, expect, it, vi } from 'vitest';
import { mount } from '@vue/test-utils';
import { createPinia, setActivePinia } from 'pinia';
import { useFileChangeStore } from '../stores/fileChanges';
import PendingChangesCard from './PendingChangesCard.vue';

vi.mock('element-plus', () => ({
  ElMessageBox: { confirm: vi.fn().mockResolvedValue('confirm') }
}));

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

describe('PendingChangesCard 不支持撤销提示', () => {
  beforeEach(() => {
    setActivePinia(createPinia());
  });

  it('超过 256MB 熔断记录显示「不支持撤销」并禁用全部撤销', () => {
    const store = useFileChangeStore();
    store.changeSet = changeSet([{
      id: 1,
      filePath: 'huge.bin',
      action: 'modify',
      source: 'edit_file',
      additions: 1,
      deletions: 1,
      status: 'PENDING',
      revertUnsupportedReason: '文件超过 256MB，不支持撤销'
    }]) as never;

    const wrapper = mount(PendingChangesCard, {
      props: { expanded: true },
      global: { stubs: { Icon: true } }
    });

    expect(wrapper.find('.pfc-unsupported').text()).toBe('不支持撤销');
    expect(wrapper.find('.pfc-unsupported').attributes('title')).toContain('256MB');
    const revertBtn = wrapper.find('.pfc-head-btn.danger');
    expect(revertBtn.attributes('disabled')).toBeDefined();
    expect(revertBtn.attributes('title')).toContain('256MB');
  });

  it('普通 blob 记录仍可点击全部撤销', () => {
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

    const wrapper = mount(PendingChangesCard, {
      props: { expanded: true },
      global: { stubs: { Icon: true } }
    });

    expect(wrapper.find('.pfc-unsupported').exists()).toBe(false);
    expect(wrapper.find('.pfc-head-btn.danger').attributes('disabled')).toBeUndefined();
  });
});
