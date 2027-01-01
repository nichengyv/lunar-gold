import { describe, expect, it } from 'vitest';
// @ts-ignore 前端未安装 @types/node；Vitest 在 Node 环境运行，运行时可直接使用
import fs from 'node:fs';
// @ts-ignore
import path from 'node:path';

declare const process: { cwd(): string; env: Record<string, string | undefined> };

const SRC_ROOT = path.resolve(process.cwd(), 'src');
const BASELINE_PATH = path.resolve(SRC_ROOT, 'styles', 'styleGuard.baseline.json');
const EXCLUDED_STYLE_FILES = new Set(['styles/tokens.css', 'styles/element-theme.css']);

// 与任务单一致的计数口径：十六进制颜色 / px 圆角 / px 字号（CSS + TS 对象写法）
const HEX_RE = /(?<![&\w])#[0-9a-fA-F]{3,8}\b/g;
const RADIUS_RE = /border-radius:\s*[^;]*\d+px/g;
const FONT_SIZE_RE = /font-size:\s*\d+(?:\.\d+)?px/g;
const FONT_SIZE_TS_RE = /fontSize:\s*['"]\d+(?:\.\d+)?px['"]/g;

/**
 * 由脚本动态写入、没有静态声明的变量白名单（仅登记运行时动态变量）。
 * --chat-text-width 由 useAnswerWidth 绑定在消息节点；
 * --bubble-tail-x / --bubble-tail-y 由 ChatView 按桌宠位置实时写入。
 */
const ALLOWLIST = ['--chat-text-width', '--bubble-tail-x', '--bubble-tail-y'];

type StyleCounts = { hex: number; radius: number; fontSize: number };

function walk(dir: string, out: string[] = []): string[] {
  for (const entry of fs.readdirSync(dir, { withFileTypes: true })) {
    const full = path.join(dir, entry.name);
    if (entry.isDirectory()) walk(full, out);
    else out.push(full);
  }
  return out;
}

function toRel(abs: string): string {
  return path.relative(SRC_ROOT, abs).replace(/\\/g, '/');
}

function read(abs: string): string {
  return fs.readFileSync(abs, 'utf8') as string;
}

function countStyleDebt(text: string): StyleCounts {
  let hex = 0;
  let radius = 0;
  let fontSize = 0;
  for (const line of text.split(/\r?\n/)) {
    if (line.includes('hljs')) continue;
    hex += line.match(HEX_RE)?.length ?? 0;
    radius += line.match(RADIUS_RE)?.length ?? 0;
    fontSize += (line.match(FONT_SIZE_RE)?.length ?? 0) + (line.match(FONT_SIZE_TS_RE)?.length ?? 0);
  }
  return { hex, radius, fontSize };
}

const allFiles = walk(SRC_ROOT);
const styleFiles = allFiles
  .filter((f) => /\.(vue|css)$/.test(f))
  .map(toRel)
  .filter((rel) => !EXCLUDED_STYLE_FILES.has(rel))
  .sort();

describe('styleGuard：视觉魔法数字与未定义变量守卫', () => {
  it('组件内的十六进制色值、px 圆角与 px 字号不超过基线（UPDATE_STYLE_BASELINE=1 生成基线）', () => {
    const current: Record<string, StyleCounts> = {};
    for (const rel of styleFiles) {
      current[rel] = countStyleDebt(read(path.resolve(SRC_ROOT, rel)));
    }

    if (process.env.UPDATE_STYLE_BASELINE === '1') {
      fs.writeFileSync(BASELINE_PATH, JSON.stringify(current, null, 2) + '\n', 'utf8');
      console.info(`[styleGuard] 已生成基线：${Object.keys(current).length} 个文件`);
      return;
    }

    const baseline = JSON.parse(read(BASELINE_PATH)) as Record<string, StyleCounts>;
    const violations: string[] = [];
    const descents: string[] = [];
    const zero: StyleCounts = { hex: 0, radius: 0, fontSize: 0 };

    for (const rel of styleFiles) {
      const now = current[rel];
      const limit = baseline[rel] ?? zero;
      for (const key of ['hex', 'radius', 'fontSize'] as const) {
        if (now[key] > limit[key]) {
          violations.push(`${rel} 的 ${key} 从 ${limit[key]} 增加到 ${now[key]}（基线只减不增）`);
        } else if (now[key] < limit[key]) {
          descents.push(`${rel} 的 ${key}: ${limit[key]} → ${now[key]}`);
        }
      }
    }

    if (descents.length) {
      console.info(`[styleGuard] 以下计数低于基线，可下调基线：\n${descents.join('\n')}`);
    }
    expect(violations).toEqual([]);
  });

  it('所有 var(--x) 引用的变量均已定义（--el-* 与动态变量白名单除外）', () => {
    const defined = new Set<string>();
    const sourceFiles = allFiles
      .filter((f) => /\.(vue|css|ts)$/.test(f) && !/\.(test|spec)\.ts$/.test(f))
      .map(toRel)
      .sort();

    for (const rel of sourceFiles) {
      const text = read(path.resolve(SRC_ROOT, rel));
      if (/\.(vue|css)$/.test(rel)) {
        for (const m of text.matchAll(/(--[a-zA-Z0-9-]+)\s*:/g)) defined.add(m[1]);
      }
      if (/\.(vue|ts)$/.test(rel)) {
        for (const m of text.matchAll(/['"](--[a-zA-Z0-9-]+)['"]/g)) defined.add(m[1]);
      }
    }

    const undefinedRefs: string[] = [];
    for (const rel of sourceFiles) {
      const lines = read(path.resolve(SRC_ROOT, rel)).split(/\r?\n/);
      lines.forEach((line, idx) => {
        if (line.includes('hljs')) return;
        for (const m of line.matchAll(/var\(\s*(--[a-zA-Z0-9-]+)/g)) {
          const name = m[1];
          if (defined.has(name) || name.startsWith('--el-') || ALLOWLIST.includes(name)) continue;
          undefinedRefs.push(`${rel}:${idx + 1} 引用了未定义变量 ${name}`);
        }
      });
    }

    expect(undefinedRefs).toEqual([]);
  });
});
