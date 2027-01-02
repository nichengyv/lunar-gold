/**
 * P5-11-3：Markdown 渲染的两条路径。
 *
 * - 非流式（历史消息、已完成的回答）：整篇解析，结果与改造前完全一致。
 * - 流式：按顶层 token 分段渲染并缓存，只重算新增或变化的段落；
 *   流式结束后调用方切回整篇解析，保证最终 HTML 不受分段语义影响。
 */
import { marked } from 'marked';
import type { Token } from 'marked';
import DOMPurify from 'dompurify';
import hljs from 'highlight.js/lib/common';
import markedKatex from 'marked-katex-extension';
import 'katex/dist/katex.min.css';

const CACHE_LIMIT = 200;
/** 已渲染段落缓存：key = token.type + 原始文本，value = HTML */
const segmentCache = new Map<string, string>();

// KaTeX 的数学标记（MathML）默认会被 DOMPurify 过滤掉 annotation/semantics 及 encoding 属性，
// 导致公式结构被拆散；这里显式放行，其余 HTML 仍按默认规则清洗。
const SANITIZE_CONFIG = {
  ADD_TAGS: ['annotation', 'semantics'],
  ADD_ATTR: ['encoding'],
  // 放行 file:// 链接：用于把智能体引用的文件渲染成可点击引用；
  // 点击由 MarkdownContent 拦截并转为工作区相对路径，不会真的导航到本地文件。
  ALLOWED_URI_REGEXP:
    /^(?:(?:(?:f|ht)tps?|mailto|tel|callto|sms|cid|xmpp|file):|[^a-z]|[a-z+.-]+(?:[^a-z+.\-:]|$))/i
};

// 代码块仍然在解析阶段产出语言标签、复制按钮与高亮，避免流式更新时操作 DOM
marked.use({
  renderer: {
    code({ text, lang }) {
      const language = (lang || '').split(/\s+/)[0];
      let highlighted: string;
      if (language && hljs.getLanguage(language)) {
        highlighted = hljs.highlight(text, { language }).value;
      } else {
        highlighted = hljs.highlightAuto(text).value;
      }
      const label = language || 'code';
      const encoded = encodeURIComponent(text);
      return (
        `<div class="code-block">` +
        `<div class="code-header"><span class="code-lang">${label}</span>` +
        `<button class="copy-code-btn" data-code="${encoded}">复制</button></div>` +
        `<pre><code class="hljs">${highlighted}</code></pre>` +
        `</div>`
      );
    }
  }
});

// 模型回答里的 LaTeX（$...$ / $$...$$）交给 KaTeX 渲染，否则会原样显示成一串反斜杠命令。
// nonStandard 打开：中文行文里 $ 前后常没有空格（如「积分：$$..$$」），按标准规则会漏识别。
// throwOnError 关闭：个别非法公式退化为红色原文，不影响整段回答展示。
marked.use(
  markedKatex({
    nonStandard: true,
    throwOnError: false
  })
);

/** 给表格套一层独立横向滚动容器，宽表格不撑出消息列表的水平滚动条 */
function wrapTables(html: string): string {
  return html
    .replace(/<table([^>]*)>/g, '<div class="md-table-wrap"><table$1>')
    .replace(/<\/table>/g, '</table></div>');
}

/** 整篇解析：非流式内容与流式结束后的最终结果 */
export function renderMarkdown(content: string): string {
  return wrapTables(DOMPurify.sanitize(marked.parse(content) as string, SANITIZE_CONFIG));
}

/** 流式解析：只重新渲染新增/变化的顶层段落，其余命中缓存 */
export function renderMarkdownStreaming(content: string): string {
  const tokens = marked.lexer(content);
  const next = new Map<string, string>();
  const parts: string[] = [];

  for (const token of tokens as Token[]) {
    const key = `${token.type}\u0000${token.raw}`;
    let html = segmentCache.get(key) ?? next.get(key);
    if (html === undefined) {
      html = marked.parser([token]);
    }
    next.set(key, html);
    if (next.size > CACHE_LIMIT) {
      const oldest = next.keys().next().value;
      if (oldest !== undefined) next.delete(oldest);
    }
    parts.push(html);
  }

  // 只保留本次仍出现的段落，避免跨消息缓存无限增长
  segmentCache.clear();
  next.forEach((html, key) => segmentCache.set(key, html));
  return wrapTables(DOMPurify.sanitize(parts.join(''), SANITIZE_CONFIG));
}

/** 测试用：清空段落缓存，避免用例之间互相影响 */
export function resetMarkdownSegmentCache(): void {
  segmentCache.clear();
}
