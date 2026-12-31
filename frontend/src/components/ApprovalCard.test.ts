import { beforeEach, describe, expect, it, vi } from 'vitest';
import { defineComponent, h, inject, provide } from 'vue';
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

const DROPDOWN_COMMAND = Symbol('dropdown-command');
const DropdownStub = defineComponent({
  name: 'ElDropdown',
  emits: ['command'],
  setup(_, { slots, emit }) {
    provide(DROPDOWN_COMMAND, (cmd: unknown) => emit('command', cmd));
    return () => h('div', { class: 'el-dropdown' }, [slots.default?.(), slots.dropdown?.()]);
  }
});
const DropdownItemStub = defineComponent({
  name: 'ElDropdownItem',
  props: { command: { type: [String, Number, Object], default: '' } },
  setup(props, { slots }) {
    const dispatch = inject<(cmd: unknown) => void>(DROPDOWN_COMMAND, () => undefined);
    return () =>
      h(
        'button',
        {
          type: 'button',
          class: 'el-dropdown-menu__item',
          onClick: (e: MouseEvent) => {
            e.stopPropagation();
            dispatch(props.command);
          }
        },
        slots.default?.()
      );
  }
});
const ButtonStub = defineComponent({
  name: 'ElButton',
  props: {
    type: { type: String, default: 'default' },
    disabled: Boolean,
    text: Boolean
  },
  template:
    '<button type="button" class="el-button" :class="type ? \'el-button--\' + type : \'\'" :disabled="disabled"><slot /></button>'
});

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

function mountCard(
  approval: PendingApproval = baseApproval,
  opts: { selected?: boolean; primaryAction?: boolean } = {}
) {
  return mount(ApprovalCard, {
    props: {
      approval,
      selected: opts.selected,
      primaryAction: opts.primaryAction ?? true
    },
    global: {
      stubs: {
        Icon: true,
        'el-dropdown': DropdownStub,
        'el-dropdown-menu': { template: '<div class="el-dropdown-menu"><slot /></div>' },
        'el-dropdown-item': DropdownItemStub,
        'el-button': ButtonStub
      }
    }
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
    expect(wrapper.find('.file-dir').text()).toBe('src/');
    expect(wrapper.find('.file-name').text()).toBe('demo.ts');
    expect(wrapper.findAll('.approval-btn').map((b) => b.text())).toEqual(['拒绝', '允许']);
    expect(wrapper.find('.approval-more-btn').exists()).toBe(true);
    expect(wrapper.find('.approval-details').exists()).toBe(false);
  });

  it('单张审批卡（或当前选中卡）的允许按钮使用实心主操作', () => {
    const single = mountCard(baseApproval, { primaryAction: true });
    const singleButtons = single.findAll('.approval-btn');
    expect(singleButtons[1].classes()).toContain('el-button--primary');

    const secondary = mountCard(baseApproval, { primaryAction: false });
    expect(secondary.findAll('.approval-btn')[1].classes()).not.toContain('el-button--primary');
  });

  it('命令审批默认只显示单行摘要，展开详情后才能复制完整命令且不展示固定免责声明', async () => {
    const command = 'npm run build && npm run test';
    const note = '风险提示：该命令不在默认允许列表中，请确认后再执行';
    const wrapper = mountCard({
      ...baseApproval,
      tool: 'run_command',
      risk: 'EXECUTE',
      preview: { kind: 'command', command, note }
    } as PendingApproval);

    expect(wrapper.find('.approval-action').text()).toBe('执行命令');
    expect(wrapper.find('.approval-cmd').text()).toBe(command);
    expect(wrapper.find('.approval-side-effect-note').exists()).toBe(false);
    expect(wrapper.find('.approval-risk-note').exists()).toBe(false);

    await wrapper.find('.approval-detail-toggle').trigger('click');
    expect(wrapper.find('.approval-cmd-full').text()).toBe(command);
    expect(wrapper.find('.approval-note').text()).toBe(note);
    expect(wrapper.find('.approval-risk-note').exists()).toBe(false);
    expect(wrapper.text()).not.toContain('其他副作用不可撤回');
    await wrapper.find('.approval-copy-btn').trigger('click');

    expect(copyMock).toHaveBeenCalledWith(command);
    expect(wrapper.find('.approval-copy-btn').text()).toBe('已复制');
  });

  it('破坏性命令展开显示不可撤回提示，普通命令无 note 时只呈现命令与复制按钮', async () => {
    const destructive = mountCard({
      ...baseApproval,
      tool: 'run_command',
      risk: 'DESTRUCTIVE',
      preview: { kind: 'command', command: 'rm -rf build' }
    } as PendingApproval);
    await destructive.find('.approval-detail-toggle').trigger('click');
    expect(destructive.find('.approval-cmd-full').text()).toBe('rm -rf build');
    expect(destructive.find('.approval-copy-btn').exists()).toBe(true);
    expect(destructive.find('.approval-risk-note').text()).toBe('此操作不可撤回，请谨慎确认');
    expect(destructive.find('.approval-note').exists()).toBe(false);

    const plain = mountCard({
      ...baseApproval,
      tool: 'run_command',
      risk: 'EXECUTE',
      preview: { kind: 'command', command: 'echo hello' }
    } as PendingApproval);
    await plain.find('.approval-detail-toggle').trigger('click');
    expect(plain.find('.approval-cmd-full').text()).toBe('echo hello');
    expect(plain.find('.approval-copy-btn').exists()).toBe(true);
    expect(plain.find('.approval-note').exists()).toBe(false);
    expect(plain.find('.approval-risk-note').exists()).toBe(false);
    expect(plain.find('.approval-side-effect-note').exists()).toBe(false);
  });

  it('写文件审批展开后格式化 hunk 行号、不重复路径且不展示副作用免责声明', async () => {
    const wrapper = mountCard({
      ...baseApproval,
      preview: {
        kind: 'write',
        path: 'src/demo.ts',
        newFile: false,
        additions: 1,
        deletions: 1,
        diff: '@@ -12,3 +14,5 @@\n-old\n+new'
      }
    } as PendingApproval);

    await wrapper.find('.approval-detail-toggle').trigger('click');
    const hunk = wrapper.find('.diff-line.hunk');
    expect(hunk.text()).toBe('第 14 行起');
    expect(wrapper.find('.approval-diff').text()).not.toContain('@@');
    expect(wrapper.find('.approval-full-path').exists()).toBe(false);
    expect(wrapper.find('.approval-risk-note').exists()).toBe(false);
  });

  it('兼容后端带空格的 "+ "/"- " diff 行且不留前导空格', async () => {
    const wrapper = mountCard({
      ...baseApproval,
      preview: {
        kind: 'write',
        path: 'src/demo.ts',
        newFile: false,
        additions: 1,
        deletions: 1,
        diff: '@@ -1,2 +1,2 @@\n- # old\n+ # title\n ctx'
      }
    } as PendingApproval);

    await wrapper.find('.approval-detail-toggle').trigger('click');
    expect(wrapper.findAll('.diff-line.add').map((line) => line.text())).toEqual(['# title']);
    expect(wrapper.findAll('.diff-line.del').map((line) => line.text())).toEqual(['# old']);
    expect(wrapper.findAll('.diff-line.ctx').map((line) => line.text())).toEqual(['ctx']);
  });

  it('新建文件审批展开不出现 @@ 行，直接展示绿色新增内容', async () => {
    const wrapper = mountCard({
      ...baseApproval,
      preview: {
        kind: 'write',
        path: 'src/new.ts',
        newFile: true,
        additions: 2,
        deletions: 0,
        diff: '@@ -0,0 +1,2 @@\n+hello\n+world'
      }
    } as PendingApproval);

    await wrapper.find('.approval-detail-toggle').trigger('click');
    expect(wrapper.find('.diff-line.hunk').exists()).toBe(false);
    expect(wrapper.find('.approval-diff').text()).not.toContain('@@');
    expect(wrapper.findAll('.diff-line.add').map((line) => line.text())).toEqual(['hello', 'world']);
    expect(wrapper.find('.approval-risk-note').exists()).toBe(false);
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

    expect(wrapper.find('.approval-more-btn').exists()).toBe(true);
    const item = wrapper.find('.el-dropdown-menu__item');
    expect(item.text()).toBe('本会话总是允许');
    await item.trigger('click');

    expect(spy).toHaveBeenLastCalledWith('ap-1', 'APPROVE', true);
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

  it('无修饰键单键 a / d 不再触发审批', () => {
    const chat = useChatStore();
    const spy = vi.spyOn(chat, 'respondApproval').mockResolvedValue();
    mountCard();

    document.body.dispatchEvent(new KeyboardEvent('keydown', { key: 'a', bubbles: true }));
    document.body.dispatchEvent(new KeyboardEvent('keydown', { key: 'd', bubbles: true }));
    expect(spy).not.toHaveBeenCalled();
  });

  it('P5-10-2：当前选中项显示选中态，点击卡片通知选中', async () => {
    const wrapper = mount(ApprovalCard, {
      props: { approval: baseApproval, selected: true, primaryAction: true },
      global: {
        stubs: {
          Icon: true,
          'el-dropdown': DropdownStub,
          'el-dropdown-menu': { template: '<div><slot /></div>' },
          'el-dropdown-item': DropdownItemStub,
          'el-button': ButtonStub
        }
      }
    });
    const card = wrapper.find('.approval-card');
    expect(card.classes()).toContain('selected');

    await card.trigger('click');
    expect(wrapper.emitted('select')).toHaveLength(1);
  });

  it('P5-10-2：已处理卡片不显示选中态', () => {
    const wrapper = mount(ApprovalCard, {
      props: { approval: { ...baseApproval, resolved: 'APPROVE' }, selected: true, primaryAction: true },
      global: {
        stubs: {
          Icon: true,
          'el-dropdown': DropdownStub,
          'el-dropdown-menu': { template: '<div><slot /></div>' },
          'el-dropdown-item': DropdownItemStub,
          'el-button': ButtonStub
        }
      }
    });
    expect(wrapper.find('.approval-card').classes()).not.toContain('selected');
  });
});
