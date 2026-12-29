import { beforeEach, describe, expect, it, vi } from 'vitest';
import { flushPromises, mount } from '@vue/test-utils';
import { createPinia } from 'pinia';
import WorkspaceFileTree from './WorkspaceFileTree.vue';
import { useChatStore } from '../stores/chat';

const listWorkspaceFiles = vi.fn();
const createProjectBrief = vi.fn();

vi.mock('../api/workspace', () => ({
  listWorkspaceFiles: (...args: unknown[]) => listWorkspaceFiles(...args),
  createWorkspaceEntry: vi.fn(),
  renameWorkspaceEntry: vi.fn(),
  deleteWorkspaceEntry: vi.fn()
}));

vi.mock('../api/projectBrief', () => ({
  createProjectBrief: (...args: unknown[]) => createProjectBrief(...args),
  askProjectBrief: vi.fn(),
  releaseProjectBrief: vi.fn(async () => null)
}));

vi.mock('element-plus', () => ({
  ElMessage: { success: vi.fn(), error: vi.fn(), warning: vi.fn() },
  ElMessageBox: { confirm: vi.fn(), prompt: vi.fn() }
}));

function mountTree() {
  const pinia = createPinia();
  const wrapper = mount(WorkspaceFileTree, {
    props: { projectId: 1, workspacePath: 'D:\\e2e-workspace' },
    global: {
      plugins: [pinia],
      stubs: {
        Icon: true,
        'el-dropdown': true,
        'el-dropdown-menu': true,
        'el-dropdown-item': true
      }
    }
  });
  return { wrapper, pinia };
}

describe('WorkspaceFileTree', () => {
  beforeEach(() => {
    listWorkspaceFiles.mockReset();
    createProjectBrief.mockReset();
    listWorkspaceFiles.mockResolvedValue([
      {
        name: 'orders.ts',
        isDirectory: false,
        size: 120,
        modifiedTime: 1,
        relativePath: 'src/api/orders.ts'
      }
    ]);
    createProjectBrief.mockResolvedValue({
      cardId: 'card-1',
      target: 'src/api/orders.ts',
      kind: 'file',
      brief: '## 一句话概览',
      filePath: '.lunargold/briefs/orders.ts-1.md'
    });
  });

  it('右键菜单不再提供链路入口，仍可送到编辑器', async () => {
    const { wrapper } = mountTree();
    await flushPromises();

    await wrapper.find('.ws-row').trigger('contextmenu');
    const items = wrapper.findAll('.ws-menu-item');
    expect(items.some((item) => item.text().includes('显示调用链路'))).toBe(false);

    const editor = items.find((item) => item.text().includes('在编辑器中打开'));
    expect(editor).toBeTruthy();
    await editor!.trigger('click');
    expect(wrapper.emitted('open-in-editor')?.[0]?.[0]).toMatchObject({
      relativePath: 'src/api/orders.ts'
    });
  });

  it('右键「生成简报」直接以该文件路径为目标并交给工作台打开', async () => {
    const { wrapper, pinia } = mountTree();
    await flushPromises();

    await wrapper.find('.ws-row').trigger('contextmenu');
    const briefItem = wrapper.findAll('.ws-menu-item').find((item) => item.text() === '生成简报');
    expect(briefItem).toBeTruthy();
    await briefItem!.trigger('click');
    await flushPromises();

    expect(createProjectBrief).toHaveBeenCalledWith(1, 'src/api/orders.ts');
    expect(useChatStore(pinia).openFiles).toContain('.lunargold/briefs/orders.ts-1.md');
  });

  it('工具栏 ✦ 浮层支持输入 https 链接生成简报', async () => {
    const { wrapper } = mountTree();
    await flushPromises();

    await wrapper.find('button[aria-label="生成定向简报"]').trigger('click');
    expect(wrapper.find('.ws-brief-pop').exists()).toBe(true);

    await wrapper.find('.ws-brief-input').setValue('https://example.com/docs');
    await wrapper.find('.ws-brief-form').trigger('submit');
    await flushPromises();

    expect(createProjectBrief).toHaveBeenCalledWith(1, 'https://example.com/docs');
  });

  it('行内不显示文件大小，大小收进 tooltip', async () => {
    const { wrapper } = mountTree();
    await flushPromises();

    const row = wrapper.find('.ws-row');
    expect(row.find('.ws-row-size').exists()).toBe(false);
    expect(row.attributes('title')).toContain('src/api/orders.ts');
    expect(row.attributes('title')).toContain('120 B');
  });
});
