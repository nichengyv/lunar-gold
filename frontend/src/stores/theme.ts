import { defineStore } from 'pinia';

const THEME_KEY = 'theme';
const FONT_KEY = 'fontSize';
/** 默认主题从亮色改为深色，老版本会把默认值自动写进 localStorage，需要一次性区分 */
const THEME_VERSION_KEY = 'themeVersion';
const THEME_VERSION = '2';
/** P5-10-4：减少动效。值为 reduce / full，缺省时跟随系统偏好 */
const MOTION_KEY = 'reduceMotion';
/** P5-09：消息密度。comfortable 为默认，compact 只切密度 token */
const DENSITY_KEY = 'density';
export type Density = 'comfortable' | 'compact';

/** 读取初始主题：v2 之前留下的值不算用户选择，统一按新的深色默认 */
export function resolveInitialDark(): boolean {
  const stored = localStorage.getItem(THEME_KEY);
  const version = localStorage.getItem(THEME_VERSION_KEY);
  if (version !== THEME_VERSION) return true;
  return stored !== 'light';
}

function applyTheme(isDark: boolean) {
  const root = document.documentElement;
  root.setAttribute('data-theme', isDark ? 'dark' : 'light');
  root.classList.toggle('dark', isDark);
  localStorage.setItem(THEME_KEY, isDark ? 'dark' : 'light');
  localStorage.setItem(THEME_VERSION_KEY, THEME_VERSION);
  syncTitleBarOverlay();
}

/**
 * 右上角最小化/最大化/关闭由系统绘制在页面之上，颜色只能在主进程改。
 * 取当前主题的 --surface / --text 传给桌面壳，让按钮区和顶栏完全同色；
 * 浏览器或无该桥接的环境直接跳过。
 */
function syncTitleBarOverlay() {
  const bridge = (window as unknown as {
    lunarWin?: { setTitleBarOverlay?: (options: { color: string; symbolColor: string }) => unknown };
  }).lunarWin;
  if (!bridge || typeof bridge.setTitleBarOverlay !== 'function') return;
  const styles = getComputedStyle(document.documentElement);
  const color = styles.getPropertyValue('--surface').trim();
  const symbolColor = styles.getPropertyValue('--text').trim();
  if (!color || !symbolColor) return;
  void bridge.setTitleBarOverlay({ color, symbolColor });
}

/** 未手动设置时读取系统偏好 */
function systemReducedMotion(): boolean {
  return typeof window.matchMedia === 'function' && window.matchMedia('(prefers-reduced-motion: reduce)').matches;
}

function storedMotion(): 'reduce' | 'full' | null {
  const value = localStorage.getItem(MOTION_KEY);
  return value === 'reduce' || value === 'full' ? value : null;
}

/** 写入 data-motion，样式只需一条 [data-motion="reduce"] 规则 */
function applyMotion(reduce: boolean) {
  const root = document.documentElement;
  if (reduce) root.setAttribute('data-motion', 'reduce');
  else root.removeAttribute('data-motion');
}

function initialReduceMotion(): boolean {
  const stored = storedMotion();
  return stored === null ? systemReducedMotion() : stored === 'reduce';
}

/** null 表示用户没有手动选择，此时跟随系统并监听变化 */
let manualMotion = storedMotion() === null ? null : storedMotion() === 'reduce';

function bindSystemMotion() {
  if (manualMotion !== null || typeof window.matchMedia !== 'function') return;
  window.matchMedia('(prefers-reduced-motion: reduce)').addEventListener?.('change', (e) => {
    applyMotion(e.matches);
  });
}

/** 读取已保存的密度档位，非法值回落到舒适 */
function storedDensity(): Density {
  return localStorage.getItem(DENSITY_KEY) === 'compact' ? 'compact' : 'comfortable';
}

/** 字号由用户自选（px），默认 14px（对齐 DeepSeek 正文档），范围 12–18px */
export const DEFAULT_FONT_PX = 14;
export const FONT_MIN_PX = 12;
export const FONT_MAX_PX = 18;
/** 老版本存的是 small/medium/large 三档，读到的旧值迁移成对应 px */
const LEGACY_FONT_PX: Record<string, number> = { small: 13, medium: 14, large: 15 };

function storedFontPx(): number {
  const raw = localStorage.getItem(FONT_KEY);
  if (raw && LEGACY_FONT_PX[raw] !== undefined) return LEGACY_FONT_PX[raw];
  const n = Number(raw);
  return Number.isFinite(n) && n >= FONT_MIN_PX && n <= FONT_MAX_PX ? Math.round(n) : DEFAULT_FONT_PX;
}

/** 写入 data-density；舒适档移除属性，样式默认即为舒适 */
function applyDensity(density: Density) {
  const root = document.documentElement;
  if (density === 'compact') root.setAttribute('data-density', 'compact');
  else root.removeAttribute('data-density');
}

/** 字号只作用于会话内容（用户提问与模型回答），界面其余部分固定用 --fs-* 设计档 */
function applyFont(px: number) {
  document.documentElement.style.setProperty('--chat-font-size', `${px}px`);
  localStorage.setItem(FONT_KEY, String(px));
}

export const useThemeStore = defineStore('theme', {
  state: () => ({
    // 默认深色：开发者工具的使用场景多在编辑器旁边，亮色太刺眼；用户手动切换后以 localStorage 为准
    isDark: resolveInitialDark(),
    fontSize: storedFontPx(),
    reduceMotion: initialReduceMotion(),
    density: storedDensity() as Density
  }),
  actions: {
    init() {
      applyTheme(this.isDark);
      applyFont(this.fontSize);
      applyMotion(this.reduceMotion);
      applyDensity(this.density);
      bindSystemMotion();
      // 生产构建里样式表可能比脚本晚一帧生效，读不到 CSS 变量时补一次同步
      if (typeof requestAnimationFrame === 'function') requestAnimationFrame(syncTitleBarOverlay);
    },
    set(isDark: boolean) {
      this.isDark = isDark;
      applyTheme(isDark);
    },
    toggle() {
      this.set(!this.isDark);
    },
    setFont(px: number) {
      const clamped = Math.min(FONT_MAX_PX, Math.max(FONT_MIN_PX, Math.round(px)));
      this.fontSize = clamped;
      applyFont(clamped);
    },
    /** P5-09：切换消息密度，只改根节点属性与持久化值 */
    setDensity(density: Density) {
      this.density = density;
      localStorage.setItem(DENSITY_KEY, density);
      applyDensity(density);
    },
    /** P5-10-4：手动开关后不再跟随系统，直到用户清除本地设置 */
    setReduceMotion(reduce: boolean) {
      this.reduceMotion = reduce;
      manualMotion = reduce;
      localStorage.setItem(MOTION_KEY, reduce ? 'reduce' : 'full');
      applyMotion(reduce);
    }
  }
});
