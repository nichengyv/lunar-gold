import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest';
import { createPinia, setActivePinia } from 'pinia';

describe('theme store 窗口按钮配色', () => {
  beforeEach(() => {
    localStorage.clear();
    setActivePinia(createPinia());
    vi.resetModules();
  });

  afterEach(() => {
    vi.unstubAllGlobals();
  });

  it('切换主题时把 --surface / --text 同步给桌面壳', async () => {
    const calls: Array<{ color: string; symbolColor: string }> = [];
    vi.stubGlobal('lunarWin', { setTitleBarOverlay: (options: { color: string; symbolColor: string }) => calls.push(options) });
    vi.stubGlobal('getComputedStyle', () => ({
      getPropertyValue: (name: string) => (name === '--surface' ? '#ffffff' : '#202124')
    }));

    const { useThemeStore } = await import('./theme');
    useThemeStore().set(false);

    expect(calls).toEqual([{ color: '#ffffff', symbolColor: '#202124' }]);
  });

  it('浏览器环境（无 lunarWin）不报错', async () => {
    const { useThemeStore } = await import('./theme');
    expect(() => useThemeStore().set(true)).not.toThrow();
  });
});

describe('theme store 减少动效', () => {
  beforeEach(() => {
    localStorage.clear();
    document.documentElement.removeAttribute('data-motion');
    setActivePinia(createPinia());
    vi.resetModules();
  });

  afterEach(() => {
    vi.unstubAllGlobals();
  });

  it('手动开启写入 data-motion，关闭后移除', async () => {
    const { useThemeStore } = await import('./theme');
    const store = useThemeStore();

    store.setReduceMotion(true);
    expect(document.documentElement.getAttribute('data-motion')).toBe('reduce');
    expect(localStorage.getItem('reduceMotion')).toBe('reduce');

    store.setReduceMotion(false);
    expect(document.documentElement.hasAttribute('data-motion')).toBe(false);
    expect(localStorage.getItem('reduceMotion')).toBe('full');
  });

  it('已保存 reduce 时初始化即生效', async () => {
    localStorage.setItem('reduceMotion', 'reduce');
    const { useThemeStore } = await import('./theme');
    const store = useThemeStore();
    expect(store.reduceMotion).toBe(true);

    store.init();
    expect(document.documentElement.getAttribute('data-motion')).toBe('reduce');
  });

  it('未手动设置时跟随系统偏好，并随系统变化更新', async () => {
    let listener: ((e: { matches: boolean }) => void) | undefined;
    vi.stubGlobal(
      'matchMedia',
      vi.fn(() => ({
        matches: true,
        addEventListener: (_: string, cb: (e: { matches: boolean }) => void) => {
          listener = cb;
        }
      }))
    );

    const { useThemeStore } = await import('./theme');
    const store = useThemeStore();
    expect(store.reduceMotion).toBe(true);

    store.init();
    expect(document.documentElement.getAttribute('data-motion')).toBe('reduce');

    listener?.({ matches: false });
    expect(document.documentElement.hasAttribute('data-motion')).toBe(false);
  });
});

describe('theme store 消息密度', () => {
  beforeEach(() => {
    localStorage.clear();
    document.documentElement.removeAttribute('data-density');
    setActivePinia(createPinia());
    vi.resetModules();
  });

  it('默认舒适，切紧凑写入 data-density 并持久化', async () => {
    const { useThemeStore } = await import('./theme');
    const store = useThemeStore();
    expect(store.density).toBe('comfortable');

    store.setDensity('compact');
    expect(document.documentElement.getAttribute('data-density')).toBe('compact');
    expect(localStorage.getItem('density')).toBe('compact');

    store.setDensity('comfortable');
    expect(document.documentElement.hasAttribute('data-density')).toBe(false);
  });

  it('已保存紧凑时初始化即生效', async () => {
    localStorage.setItem('density', 'compact');
    const { useThemeStore } = await import('./theme');
    const store = useThemeStore();
    expect(store.density).toBe('compact');

    store.init();
    expect(document.documentElement.getAttribute('data-density')).toBe('compact');
  });
});

describe('theme store 会话字号', () => {
  beforeEach(() => {
    localStorage.clear();
    document.documentElement.style.removeProperty('--chat-font-size');
    setActivePinia(createPinia());
    vi.resetModules();
  });

  it('默认 14px，init 时写入 --chat-font-size', async () => {
    const { useThemeStore } = await import('./theme');
    const store = useThemeStore();
    expect(store.fontSize).toBe(14);

    store.init();
    expect(document.documentElement.style.getPropertyValue('--chat-font-size')).toBe('14px');
  });

  it('setFont 调整字号并持久化，越界值收敛到 12–18 范围', async () => {
    const { useThemeStore, FONT_MIN_PX, FONT_MAX_PX } = await import('./theme');
    const store = useThemeStore();

    store.setFont(18);
    expect(store.fontSize).toBe(18);
    expect(localStorage.getItem('fontSize')).toBe('18');
    expect(document.documentElement.style.getPropertyValue('--chat-font-size')).toBe('18px');

    store.setFont(FONT_MAX_PX + 10);
    expect(store.fontSize).toBe(FONT_MAX_PX);
    store.setFont(FONT_MIN_PX - 10);
    expect(store.fontSize).toBe(FONT_MIN_PX);
  });

  it('旧版三档存量值迁移为对应 px（small=13/medium=14/large=15）', async () => {
    const { useThemeStore } = await import('./theme');

    setActivePinia(createPinia());
    localStorage.setItem('fontSize', 'small');
    expect(useThemeStore().fontSize).toBe(13);

    setActivePinia(createPinia());
    localStorage.setItem('fontSize', 'medium');
    expect(useThemeStore().fontSize).toBe(14);

    setActivePinia(createPinia());
    localStorage.setItem('fontSize', 'large');
    expect(useThemeStore().fontSize).toBe(15);
  });

  it('非法或越界的存量值回落默认 14px', async () => {
    const { useThemeStore } = await import('./theme');

    setActivePinia(createPinia());
    localStorage.setItem('fontSize', 'abc');
    expect(useThemeStore().fontSize).toBe(14);

    setActivePinia(createPinia());
    localStorage.setItem('fontSize', '99');
    expect(useThemeStore().fontSize).toBe(14);
  });
});
