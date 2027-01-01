import { beforeEach, describe, expect, it, vi } from 'vitest';
import { createPinia, setActivePinia } from 'pinia';
import { useBriefStore } from './brief';

const mocks = vi.hoisted(() => ({
  createProjectBrief: vi.fn(),
  askProjectBrief: vi.fn(),
  releaseProjectBrief: vi.fn(),
  chat: { openFile: vi.fn(), reloadFile: vi.fn() }
}));

vi.mock('../api/projectBrief', () => ({
  createProjectBrief: (...args: unknown[]) => mocks.createProjectBrief(...args),
  askProjectBrief: (...args: unknown[]) => mocks.askProjectBrief(...args),
  releaseProjectBrief: (...args: unknown[]) => mocks.releaseProjectBrief(...args)
}));

vi.mock('./chat', () => ({ useChatStore: () => mocks.chat }));

describe('brief store 定向简报', () => {
  beforeEach(() => {
    setActivePinia(createPinia());
    mocks.createProjectBrief.mockReset();
    mocks.askProjectBrief.mockReset();
    mocks.releaseProjectBrief.mockReset();
    mocks.chat.openFile.mockReset();
    mocks.chat.reloadFile.mockReset();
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

  it('指定路径目标：原样提交给后端，生成后把 md 交给右侧工作台打开', async () => {
    const store = useBriefStore();
    const card = await store.generate(1, '  src/App.java  ');

    expect(mocks.createProjectBrief).toHaveBeenCalledWith(1, 'src/App.java');
    expect(card?.filePath).toBe('.lunargold/briefs/App.java-1.md');
    expect(store.card?.cardId).toBe('card-1');
    // 简报是普通 md 文件：交给右侧工作台打开（唯一编辑器），本 store 只保留卡片状态
    expect(mocks.chat.openFile).toHaveBeenCalledWith('.lunargold/briefs/App.java-1.md');
  });

  it('重新生成新简报前释放上一张卡片的后端上下文', async () => {
    const store = useBriefStore();
    await store.generate(1, 'src/App.java');
    mocks.createProjectBrief.mockResolvedValueOnce({
      cardId: 'card-2',
      target: 'src',
      kind: 'directory',
      brief: '## 目录简报',
      filePath: '.lunargold/briefs/src-2.md'
    });

    await store.generate(1, 'src');

    expect(mocks.releaseProjectBrief).toHaveBeenCalledWith(1, 'card-1');
    expect(store.card?.cardId).toBe('card-2');
    expect(mocks.chat.openFile).toHaveBeenLastCalledWith('.lunargold/briefs/src-2.md');
  });

  it('追问后通知右侧工作台重新读取同一份 md', async () => {
    const store = useBriefStore();
    await store.generate(1, 'src/App.java');

    const ok = await store.ask('鉴权逻辑在哪里');

    expect(ok).toBe(true);
    expect(mocks.askProjectBrief).toHaveBeenCalledWith(1, 'card-1', '鉴权逻辑在哪里');
    expect(mocks.chat.reloadFile).toHaveBeenCalledWith('.lunargold/briefs/App.java-1.md');
  });

  it('结束时释放后端短上下文并清空卡片', async () => {
    const store = useBriefStore();
    await store.generate(1, 'src/App.java');

    store.release();

    expect(mocks.releaseProjectBrief).toHaveBeenCalledWith(1, 'card-1');
    expect(store.card).toBeNull();
    expect(store.projectId).toBeNull();
  });

  it('空目标不发请求；生成失败时记录错误且不打开空白标签', async () => {
    const store = useBriefStore();

    expect(await store.generate(1, '   ')).toBeNull();
    expect(mocks.createProjectBrief).not.toHaveBeenCalled();

    mocks.createProjectBrief.mockRejectedValueOnce(new Error('模型不可用'));
    expect(await store.generate(1, 'src/App.java')).toBeNull();
    expect(store.error).toBe('模型不可用');
    expect(store.card).toBeNull();
    expect(mocks.chat.openFile).not.toHaveBeenCalled();
  });
});
