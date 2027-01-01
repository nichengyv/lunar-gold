import { describe, expect, it } from 'vitest';
// @ts-ignore 前端未安装 @types/node；Vitest 在 Node 环境运行，运行时可直接使用
import fs from 'node:fs';
// @ts-ignore
import path from 'node:path';

declare const process: { cwd(): string };

const TOKENS_PATH = path.resolve(process.cwd(), 'src', 'styles', 'tokens.css');

type Palette = Record<string, string>;

function extractHexTokens(block: string): Palette {
  const palette: Palette = {};
  for (const match of block.matchAll(/(--[a-zA-Z0-9-]+)\s*:\s*(#[0-9a-fA-F]{3,8})\s*;/g)) {
    palette[match[1]] = match[2];
  }
  return palette;
}

function parseThemeBlock(css: string, selector: string): Palette {
  const escaped = selector.replace(/[.*+?^${}()|[\]\\]/g, '\\$&');
  const match = css.match(new RegExp(`${escaped}\\s*\\{([^}]*)\\}`));
  if (!match) throw new Error(`tokens.css 缺少 ${selector} 主题块`);
  return extractHexTokens(match[1]);
}

function hexToRgb(hex: string): [number, number, number] {
  const raw = hex.replace('#', '');
  const full = raw.length === 3 ? raw.split('').map((c) => c + c).join('') : raw;
  if (!/^[0-9a-fA-F]{6}$/.test(full)) throw new Error(`不支持的十六进制色值：${hex}`);
  return [0, 2, 4].map((i) => parseInt(full.slice(i, i + 2), 16)) as [number, number, number];
}

function relativeLuminance(hex: string): number {
  const [r, g, b] = hexToRgb(hex).map((channel) => {
    const value = channel / 255;
    return value <= 0.03928 ? value / 12.92 : Math.pow((value + 0.055) / 1.055, 2.4);
  });
  return 0.2126 * r + 0.7152 * g + 0.0722 * b;
}

function contrastRatio(foreground: string, background: string): number {
  const fg = relativeLuminance(foreground);
  const bg = relativeLuminance(background);
  const [lighter, darker] = fg >= bg ? [fg, bg] : [bg, fg];
  return (lighter + 0.05) / (darker + 0.05);
}

const css = fs.readFileSync(TOKENS_PATH, 'utf8') as string;
const palettes = {
  light: parseThemeBlock(css, ':root'),
  dark: parseThemeBlock(css, '[data-theme="dark"]')
} as const;

type ThemeName = keyof typeof palettes;

const PAIRS: Array<[string, string, number]> = [
  ['--text', '--surface', 7],
  ['--text', '--bg-app', 7],
  ['--text-secondary', '--surface', 4.5],
  ['--text-secondary', '--surface-2', 4.5],
  ['--text-secondary', '--bg-app', 4.5],
  ['--text-tertiary', '--surface', 3],
  ['--primary', '--surface', 4.5],
  ['--primary', '--bg-app', 4.5],
  ['--on-primary', '--primary-strong', 4.5]
];

describe.each(Object.keys(palettes) as ThemeName[])('tokens 对比度 · %s', (theme) => {
  it.each(PAIRS)('%s 对 %s ≥ %s', (foreground, background, minimum) => {
    const palette = palettes[theme];
    const fg = palette[foreground];
    const bg = palette[background];
    expect(fg, `${theme} 缺少 ${foreground}`).toBeDefined();
    expect(bg, `${theme} 缺少 ${background}`).toBeDefined();
    expect(contrastRatio(fg, bg)).toBeGreaterThanOrEqual(minimum);
  });
});
