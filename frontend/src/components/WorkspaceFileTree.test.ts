import { beforeEach, describe, expect, it, vi } from 'vitest';
import { flushPromises, mount } from '@vue/test-utils';
import { createPinia } from 'pinia';
import WorkspaceFileTree from './WorkspaceFileTree.vue';

const listWorkspaceFiles = vi.fn();

vi.mock('../api/workspace', () => ({
  listWorkspaceFiles: (...args: unknown[]) => listWorkspaceFiles(...args),
  createWorkspaceEntry: vi.fn(),
  renameWorkspaceEntry: vi.fn(),
  deleteWorkspaceEntry: vi.fn()
}));

vi.mock('element-plus', () => ({
  ElMessage: { success: vi.fn(), error: vi.fn(), warning: vi.fn() },
  ElMessageBox: { confirm: vi.fn(), prompt: vi.fn() }
}));

describe('WorkspaceFileTree', () => {
  beforeEach(() => {
    listWorkspaceFiles.mockReset();
  });

  it('右键菜单不再提供链路入口，仍可送到编辑器', async () => {
    listWorkspaceFiles.mockResolvedValue([
      {
        name: 'orders.ts',
        isDirectory: false,
        size: 120,
        modifiedTime: 1,
        relativePath: 'src/api/orders.ts'
      }
    ]);
    const wrapper = mount(WorkspaceFileTree, {
      props: { projectId: 1, workspacePath: 'D:\\e2e-workspace' },
      global: {
        plugins: [createPinia()],
        stubs: {
          Icon: true,
          'el-dropdown': true,
          'el-dropdown-menu': true,
          'el-dropdown-item': true
        }
      }
    });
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
});
