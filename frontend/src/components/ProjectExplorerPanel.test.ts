import { beforeEach, describe, expect, it, vi } from 'vitest';
import { flushPromises, mount } from '@vue/test-utils';
import { defineComponent } from 'vue';
import ProjectExplorerPanel from './ProjectExplorerPanel.vue';

const createProjectBrief = vi.fn();
const askProjectBrief = vi.fn();
const releaseProjectBrief = vi.fn();

vi.mock('../api/projectBrief', () => ({
  createProjectBrief: (...args: unknown[]) => createProjectBrief(...args),
  askProjectBrief: (...args: unknown[]) => askProjectBrief(...args),
  releaseProjectBrief: (...args: unknown[]) => releaseProjectBrief(...args)
}));

const TreeStub = defineComponent({
  name: 'WorkspaceFileTree',
  emits: ['select-file', 'open-in-editor', 'open-settings'],
  template: '<div class="tree-stub" />'
});

function mountPanel() {
  return mount(ProjectExplorerPanel, {
    props: { projectId: 1, workspacePath: 'D:\\demo' },
    global: {
      stubs: {
        WorkspaceFileTree: TreeStub,
        FileEditorPane: true,
        Icon: true
      }
    }
  });
}

async function selectFile(wrapper: ReturnType<typeof mountPanel>) {
  wrapper.findComponent(TreeStub).vm.$emit('select-file', {
    name: 'App.java',
    relativePath: 'src/App.java',
    isDirectory: false,
    size: 42,
    modifiedTime: 1
  });
  await flushPromises();
}

async function generateCard(wrapper: ReturnType<typeof mountPanel>) {
  await wrapper.find('.ex-brief-bar input').setValue('src/App.java');
  await wrapper.find('.ex-brief-bar button').trigger('click');
  await flushPromises();
}

describe('ProjectExplorerPanel 定向简报', () => {
  beforeEach(() => {
    createProjectBrief.mockReset();
    askProjectBrief.mockReset();
    releaseProjectBrief.mockReset();
    createProjectBrief.mockResolvedValue({
      cardId: 'card-1',
      target: 'src/App.java',
      kind: 'file',
      brief: '## 一句话概览\n这是应用入口',
      filePath: '.lunargold/briefs/App.java-1.md'
    });
    askProjectBrief.mockResolvedValue({ answer: '鉴权逻辑在 AuthService.java:42' });
    releaseProjectBrief.mockResolvedValue(null);
  });

  it('上箭头把当前文件路径填入简报输入框', async () => {
    const wrapper = mountPanel();
    await selectFile(wrapper);

    await wrapper.find('.ex-icon-btn').trigger('click');
    expect((wrapper.find('.ex-brief-bar input').element as HTMLInputElement).value)
      .toBe('src/App.java');
  });

  it('生成简报后把 md 交给右侧工作台打开，而不是在资源管理器内再渲染一遍', async () => {
    const wrapper = mountPanel();
    await generateCard(wrapper);

    expect(createProjectBrief).toHaveBeenCalledWith(1, 'src/App.java');
    expect(wrapper.emitted('open-in-editor')?.[0]).toEqual([
      '.lunargold/briefs/App.java-1.md'
    ]);
    expect(wrapper.find('.ex-follow').text()).toContain('App.java-1.md');
    expect(wrapper.text()).not.toContain('这是应用入口');
  });

  it('追问后通知右侧工作台重新读取同一份 md', async () => {
    const wrapper = mountPanel();
    await generateCard(wrapper);

    await wrapper.find('.ex-follow input').setValue('鉴权逻辑在哪里');
    await wrapper.find('.ex-follow').trigger('submit');
    await flushPromises();

    expect(askProjectBrief).toHaveBeenCalledWith(1, 'card-1', '鉴权逻辑在哪里');
    expect(wrapper.emitted('file-updated')?.[0]).toEqual([
      '.lunargold/briefs/App.java-1.md'
    ]);
  });

  it('结束追问时释放后端短上下文', async () => {
    const wrapper = mountPanel();
    await generateCard(wrapper);

    const end = wrapper
      .findAll('.ex-follow button')
      .find((button) => button.text() === '结束');
    expect(end).toBeTruthy();
    await end!.trigger('click');
    await flushPromises();

    expect(releaseProjectBrief).toHaveBeenCalledWith(1, 'card-1');
    expect(wrapper.find('.ex-follow').exists()).toBe(false);
  });
});
