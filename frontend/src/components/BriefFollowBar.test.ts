import { beforeEach, describe, expect, it, vi } from 'vitest';
import { flushPromises, mount } from '@vue/test-utils';
import { createPinia, setActivePinia } from 'pinia';
import BriefFollowBar from './BriefFollowBar.vue';
import { useBriefStore } from '../stores/brief';

const mocks = vi.hoisted(() => ({
  createProjectBrief: vi.fn(),
  askProjectBrief: vi.fn(),
  releaseProjectBrief: vi.fn(),
  chat: {
    dockTab: 'file' as 'file' | 'changes',
    activeFilePath: null as string | null,
    openFile: vi.fn(),
    reloadFile: vi.fn()
  }
}));

vi.mock('../api/projectBrief', () => ({
  createProjectBrief: (...args: unknown[]) => mocks.createProjectBrief(...args),
  askProjectBrief: (...args: unknown[]) => mocks.askProjectBrief(...args),
  releaseProjectBrief: (...args: unknown[]) => mocks.releaseProjectBrief(...args)
}));

vi.mock('../stores/chat', () => ({ useChatStore: () => mocks.chat }));

function mountBar() {
  return mount(BriefFollowBar, { global: { stubs: { Icon: true } } });
}

async function generateBrief() {
  const store = useBriefStore();
  const card = await store.generate(1, 'src/App.java');
  await flushPromises();
  return { store, card: card! };
}

describe('BriefFollowBar 简报追问条', () => {
  beforeEach(() => {
    setActivePinia(createPinia());
    mocks.createProjectBrief.mockReset();
    mocks.askProjectBrief.mockReset();
    mocks.releaseProjectBrief.mockReset();
    mocks.chat.openFile.mockReset();
    mocks.chat.reloadFile.mockReset();
    mocks.chat.dockTab = 'file';
    mocks.chat.activeFilePath = null;
    mocks.createProjectBrief.mockResolvedValue({
      cardId: 'card-1',
      target: 'src/App.java',
      kind: 'file',
      brief: '## 一句话概览\n这是应用入口',
      filePath: '.lunargold/briefs/App.java-1.md'
    });
    mocks.askProjectBrief.mockResolvedValue({ answer: '鉴权逻辑在 AuthService.java:42' });
    mocks.releaseProjectBrief.mockResolvedValue(null);
  });

  it('仅当工作台当前打开的文件等于简报 filePath 时显示', async () => {
    const { card } = await generateBrief();

    mocks.chat.activeFilePath = 'README.md';
    expect(mountBar().find('.brief-follow').exists()).toBe(false);

    mocks.chat.activeFilePath = card.filePath;
    mocks.chat.dockTab = 'changes';
    expect(mountBar().find('.brief-follow').exists()).toBe(false);

    mocks.chat.dockTab = 'file';
    expect(mountBar().find('.brief-follow').exists()).toBe(true);
  });

  it('生成后交给工作台打开，追问条不重复渲染简报正文', async () => {
    const { card } = await generateBrief();
    mocks.chat.activeFilePath = card.filePath;

    const wrapper = mountBar();
    await flushPromises();

    expect(mocks.chat.openFile).toHaveBeenCalledWith(card.filePath);
    expect(wrapper.find('.brief-follow').text()).toContain('src/App.java');
    expect(wrapper.text()).not.toContain('这是应用入口');
  });

  it('追问后通知右侧工作台重新读取同一份 md，并清空输入', async () => {
    const { card } = await generateBrief();
    mocks.chat.activeFilePath = card.filePath;
    const wrapper = mountBar();

    await wrapper.find('.brief-follow input').setValue('鉴权逻辑在哪里');
    await wrapper.find('.brief-follow').trigger('submit');
    await flushPromises();

    expect(mocks.askProjectBrief).toHaveBeenCalledWith(1, 'card-1', '鉴权逻辑在哪里');
    expect(mocks.chat.reloadFile).toHaveBeenCalledWith(card.filePath);
    expect((wrapper.find('.brief-follow input').element as HTMLInputElement).value).toBe('');
  });

  it('点击「结束」时释放后端短上下文并隐藏追问条', async () => {
    const { card } = await generateBrief();
    mocks.chat.activeFilePath = card.filePath;
    const wrapper = mountBar();

    const end = wrapper
      .findAll('.brief-follow button')
      .find((button) => button.text() === '结束');
    expect(end).toBeTruthy();
    await end!.trigger('click');
    await flushPromises();

    expect(mocks.releaseProjectBrief).toHaveBeenCalledWith(1, 'card-1');
    expect(wrapper.find('.brief-follow').exists()).toBe(false);
  });
});
