<template>
  <div v-if="visible" class="sr-mask" @click.self="close">
    <div class="sr-panel" role="dialog" aria-modal="true" aria-labelledby="sr-title">
      <div class="sr-head">
        <span id="sr-title" class="sr-title">会话规则</span>
        <button class="sr-close" title="关闭" aria-label="关闭会话规则面板" @click="close">×</button>
      </div>
      <p class="sr-desc">
        只对当前会话生效的临时指令，优先级最高——会覆盖内置规则、全局规则文件和项目规则文件，随会话结束不再注入。
      </p>

      <div class="sr-list">
        <div v-if="isLoading" class="sr-empty">加载中…</div>
        <div v-else-if="rules.length === 0" class="sr-empty">本会话还没有规则</div>
        <div v-for="r in rules" :key="r.id" class="sr-item">
          <button
            class="rule-toggle"
            :class="{ on: r.enabled }"
            role="switch"
            :aria-checked="r.enabled"
            :aria-label="`开关规则：${r.name}`"
            @click="toggle(r)"
          >
            <span class="rule-toggle-thumb"></span>
          </button>
          <div class="sr-item-body">
            <div class="sr-item-name">{{ r.name }}</div>
            <div class="sr-item-content">{{ r.content }}</div>
          </div>
          <button class="sr-del" title="删除规则" aria-label="删除规则" @click="remove(r)">删除</button>
        </div>
      </div>

      <div class="sr-add">
        <textarea
          v-model="draft"
          class="sr-draft"
          rows="3"
          placeholder="写一条临时指令，例如：接下来以资深安全审查员的视角逐条检查我贴出的代码"
          @keydown.enter.exact.prevent="add"
        ></textarea>
        <button class="sr-add-btn" :disabled="!draft.trim() || isLoading" @click="add">添加</button>
      </div>
    </div>
  </div>
</template>

<script setup lang="ts">
/**
 * 会话规则面板（聊天输入框 /rules 命令打开，docs/agent-rules-files.md）：
 * SESSION 规则存 DB、仅当前会话注入，不参与文件化迁移；这里提供增删 + 开关。
 */
import { ref, watch } from 'vue';
import { ElMessage } from 'element-plus';
import * as agentApi from '../api/agent';
import type { AgentRule } from '../api/agent';

const props = defineProps<{
  visible: boolean;
  sessionId: number | null;
}>();

const emit = defineEmits<{ (e: 'update:visible', v: boolean): void }>();

const rules = ref<AgentRule[]>([]);
const isLoading = ref(false);
const draft = ref('');

async function load() {
  if (!props.sessionId) {
    rules.value = [];
    return;
  }
  isLoading.value = true;
  try {
    rules.value = await agentApi.getRules({ sessionId: props.sessionId });
  } catch {
    ElMessage.error('会话规则加载失败，请稍后重试');
  } finally {
    isLoading.value = false;
  }
}

watch(
  () => [props.visible, props.sessionId] as const,
  ([visible]) => {
    if (visible) load();
  },
  // 组件常驻聊天页（内部 v-if 控制显隐），初始就以 visible=true 打开时也要加载
  { immediate: true }
);

/** 名称取内容第一行截断，省掉单独的名称输入框 */
function deriveName(content: string) {
  const firstLine = content.trim().split(/\r?\n/, 1)[0] ?? '';
  return firstLine.length > 40 ? firstLine.slice(0, 40) + '…' : firstLine;
}

async function add() {
  const content = draft.value.trim();
  if (!content || !props.sessionId) return;
  try {
    await agentApi.createRule({
      name: deriveName(content),
      content,
      scope: 'SESSION',
      sessionId: props.sessionId
    });
    draft.value = '';
    await load();
    ElMessage.success('规则已添加，下一轮对话生效');
  } catch {
    ElMessage.error('规则添加失败，请稍后重试');
  }
}

async function toggle(r: AgentRule) {
  try {
    await agentApi.toggleRule(r.id, !r.enabled);
    r.enabled = !r.enabled;
  } catch {
    ElMessage.error('开关保存失败，请稍后重试');
  }
}

async function remove(r: AgentRule) {
  try {
    await agentApi.deleteRule(r.id);
    await load();
  } catch {
    ElMessage.error('删除失败，请稍后重试');
  }
}

function close() {
  emit('update:visible', false);
}
</script>

<style scoped>
.sr-mask {
  position: fixed; inset: 0; z-index: 60;
  background: rgba(0, 0, 0, 0.35);
  display: flex; align-items: center; justify-content: center;
}
.sr-panel {
  width: min(560px, calc(100vw - 48px));
  max-height: min(70vh, 640px);
  overflow: auto;
  background: var(--surface); border: 1px solid var(--border); border-radius: 12px;
  padding: 16px 18px;
  box-shadow: 0 12px 40px rgba(0, 0, 0, 0.18);
}
.sr-head { display: flex; justify-content: space-between; align-items: center; }
.sr-title { font-size: 14px; font-weight: 600; color: var(--text-primary); }
.sr-close {
  width: 24px; height: 24px; border: none; border-radius: 6px;
  background: transparent; color: var(--text-secondary);
  font-size: 16px; cursor: pointer; line-height: 1;
}
.sr-close:hover { background: var(--surface-3, rgba(0, 0, 0, 0.06)); }
.sr-desc { font-size: 12px; color: var(--text-secondary); margin: 6px 0 12px; }

.sr-list { display: flex; flex-direction: column; gap: 6px; margin-bottom: 12px; }
.sr-empty { font-size: 12px; color: var(--text-tertiary); padding: 8px 0; }
.sr-item {
  display: flex; align-items: flex-start; gap: 10px;
  padding: 8px 10px; border-radius: 8px;
  background: var(--surface-2); border: 1px solid transparent;
}
.sr-item:hover { border-color: var(--border); }
.sr-item-body { flex: 1; min-width: 0; }
.sr-item-name { font-size: 12px; font-weight: 600; color: var(--text-primary); }
.sr-item-content {
  font-size: 12px; color: var(--text-secondary); margin-top: 2px;
  overflow: hidden; text-overflow: ellipsis; display: -webkit-box;
  -webkit-line-clamp: 2; -webkit-box-orient: vertical;
}
.sr-del {
  flex-shrink: 0;
  font-size: 11px; padding: 3px 8px;
  border: 1px solid var(--border); border-radius: 4px;
  background: transparent; color: var(--text-secondary); cursor: pointer;
}
.sr-del:hover { border-color: var(--danger, #dc2626); color: var(--danger, #dc2626); }

.rule-toggle {
  width: 32px; height: 18px; border-radius: 9px;
  background: var(--surface-3, rgba(0, 0, 0, 0.12));
  position: relative; cursor: pointer; flex-shrink: 0;
  border: none; padding: 0;
  transition: background 0.15s;
}
.rule-toggle.on { background: var(--primary); }
.rule-toggle-thumb {
  width: 14px; height: 14px; border-radius: 7px;
  background: var(--surface); position: absolute; top: 2px; left: 2px;
  transition: left 0.15s; box-shadow: 0 1px 2px rgba(0, 0, 0, 0.2);
}
.rule-toggle.on .rule-toggle-thumb { left: 16px; }

.sr-add { display: flex; flex-direction: column; gap: 8px; }
.sr-draft {
  width: 100%; box-sizing: border-box; resize: vertical;
  font-family: inherit; font-size: 12px; line-height: 1.5;
  color: var(--text-primary);
  background: var(--surface); border: 1px solid var(--border); border-radius: 8px;
  padding: 8px 10px;
}
.sr-draft:focus { outline: none; border-color: var(--primary); }
.sr-add-btn {
  align-self: flex-end;
  font-size: 12px; padding: 5px 16px;
  border: none; border-radius: 6px; cursor: pointer;
  background: var(--primary); color: #fff;
}
.sr-add-btn:disabled { opacity: 0.45; cursor: not-allowed; }
</style>
