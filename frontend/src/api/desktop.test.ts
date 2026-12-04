import { describe, it, expect, vi } from 'vitest';
import { revealPath } from './desktop';

describe('revealPath（桌面壳文件桥）', () => {
  it('非桌面壳（无 lunarFiles 桥）直接返回 false', async () => {
    delete window.lunarFiles;
    await expect(revealPath('C:\\data\\rules\\global.md')).resolves.toBe(false);
  });

  it('桌面壳存在时转发路径并透传结果', async () => {
    const spy = vi.fn<(p: string) => Promise<boolean>>().mockResolvedValue(true);
    window.lunarFiles = { revealPath: spy };
    await expect(revealPath('D:\\data\\rules\\global.md')).resolves.toBe(true);
    expect(spy).toHaveBeenCalledWith('D:\\data\\rules\\global.md');
  });
});
