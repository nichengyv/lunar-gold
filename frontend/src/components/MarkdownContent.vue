<template>
  <div class="md-content" v-html="html" @click="onClick"></div>
</template>

<script setup lang="ts">
import { computed } from 'vue';
import { copyToClipboard } from '../utils/format';
import { renderMarkdown, renderMarkdownStreaming } from '../utils/markdownSegments';
import { useChatStore } from '../stores/chat';
import { useProjectStore } from '../stores/project';

const props = defineProps<{ content: string; streaming?: boolean }>();

// P5-11-3：流式期间只重算变化段落；完成后再整篇解析一次，保证最终结果与整篇一致
const html = computed(() =>
  props.streaming ? renderMarkdownStreaming(props.content) : renderMarkdown(props.content)
);

/**
 * 唯一允许的彩色文字：智能体引用的文件。
 * 点击 file:// 链接时换算成工作区相对路径，在侧边栏编辑器中打开。
 */
function toWorkspacePath(href: string): string {
  let raw = href.replace(/^file:\/\//, '');
  try {
    raw = decodeURIComponent(raw);
  } catch {
    /* 保留原样，交给后端报错 */
  }
  raw = raw.replace(/^\/+/, '').replace(/\\/g, '/');
  const root = (useProjectStore().currentProject?.workspacePath || '')
    .replace(/\\/g, '/')
    .replace(/\/+$/, '');
  if (root && raw.toLowerCase().startsWith(root.toLowerCase() + '/')) {
    return raw.slice(root.length + 1);
  }
  return raw;
}

async function onClick(e: MouseEvent) {
  const target = e.target as HTMLElement | null;
  const anchor = target?.closest('a');
  const href = anchor?.getAttribute('href') || '';
  if (anchor && href.startsWith('file://')) {
    e.preventDefault();
    const path = toWorkspacePath(href);
    if (path) useChatStore().openFile(path);
    return;
  }
  const btn = target?.closest('.copy-code-btn') as HTMLElement | null;
  if (!btn || !btn.dataset.code) return;
  await copyToClipboard(decodeURIComponent(btn.dataset.code));
  btn.textContent = '已复制';
  btn.classList.add('copied');
  setTimeout(() => {
    btn.textContent = '复制';
    btn.classList.remove('copied');
  }, 2000);
}
</script>
