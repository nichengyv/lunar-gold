<template>
  <div class="explorer">
    <aside class="ex-side">
      <WorkspaceFileTree
        :project-id="projectId"
        :workspace-path="workspacePath"
        :active-path="selected?.relativePath ?? null"
        @select-file="openFile"
        @open-in-editor="onOpenInEditor"
        @open-settings="emit('open-settings')"
      />
    </aside>

    <section class="ex-main">
      <div class="ex-brief-bar">
        <Icon name="sparkles" :size="13" />
        <input
          v-model="briefTarget"
          class="ex-brief-input"
          placeholder="输入工作区文件/目录路径，或 https:// 网页链接"
          @keydown.enter.prevent="generateBrief"
        />
        <button class="ex-btn" :disabled="!canGenerateBrief" @click="generateBrief">
          {{ briefLoading ? '整理中…' : brief ? '重新生成' : '生成简报' }}
        </button>
      </div>
      <p v-if="briefError" class="ex-brief-error">{{ briefError }}</p>

      <!-- 简报正文落到 .lunargold/briefs/ 并在右侧工作台按普通文件打开；
           这里只保留追问入口，不再重复一套卡片查看器 -->
      <form v-if="brief" class="ex-follow" @submit.prevent="askBriefQuestion">
        <Icon name="file-text" :size="12" />
        <span class="ex-follow-name" :title="brief.filePath">{{ brief.filePath }}</span>
        <input
          v-model="briefQuestion"
          class="ex-brief-input"
          :disabled="briefAsking"
          placeholder="对这份简报追问技术细节…"
        />
        <button class="ex-btn" type="submit" :disabled="briefAsking || !briefQuestion.trim()">
          {{ briefAsking ? '回答中…' : '追问' }}
        </button>
        <button class="ex-btn" type="button" title="结束这次追问" @click="closeBrief">结束</button>
      </form>

      <div class="ex-editor">
        <div class="ex-editor-bar">
          <button
            class="ex-btn ex-icon-btn"
            :disabled="!selected"
            title="把当前文件路径填入上方输入框"
            aria-label="把当前文件路径填入上方输入框"
            @click="fillBriefTarget"
          >
            <Icon name="arrow-up" :size="13" />
          </button>
          <span class="ex-path" :title="selected?.relativePath">
            {{ selected?.relativePath || '未选择文件' }}
          </span>
          <span v-if="selected" class="ex-size">{{ formatSize(selected.size) }}</span>
          <button v-if="selected" class="ex-btn" @click="onOpenInEditor">在编辑器中打开</button>
        </div>

        <div v-if="!selected" class="ex-state">
          <Icon name="file-text" :size="18" />
          <p>点击左侧文件开始编辑</p>
          <p class="ex-state-sub">右键文件可重命名、删除，或送到右侧工作台</p>
        </div>
        <FileEditorPane
          v-else
          :key="selected.relativePath"
          class="ex-file-editor"
          :path="selected.relativePath"
          @close="selected = null"
        />
      </div>
    </section>
  </div>
</template>

<script setup lang="ts">
import { computed, onBeforeUnmount, ref } from 'vue';
import * as briefApi from '../api/projectBrief';
import type { BriefCard } from '../api/projectBrief';
import type { FileNode } from '../types/api';
import FileEditorPane from './FileEditorPane.vue';
import Icon from './Icon.vue';
import WorkspaceFileTree from './WorkspaceFileTree.vue';

const props = defineProps<{
  projectId: number | null;
  workspacePath?: string;
}>();

const emit = defineEmits<{
  (e: 'open-in-editor', path: string): void;
  (e: 'open-settings'): void;
  (e: 'file-updated', path: string): void;
}>();

const selected = ref<FileNode | null>(null);

// ——— 定向简报 ———
// 简报文档由后端写入 .lunargold/briefs/，在右侧工作台按普通文件查看。
// 每张卡仍是独立短上下文，组件卸载时释放，后端另有 TTL 兜底。
const briefTarget = ref('');
const brief = ref<BriefCard | null>(null);
const briefLoading = ref(false);
const briefError = ref('');
const briefQuestion = ref('');
const briefAsking = ref(false);

const canGenerateBrief = computed(() => !!briefTarget.value.trim() && !briefLoading.value);

function errorText(e: unknown): string {
  return e instanceof Error ? e.message : String(e);
}

function openFile(node: FileNode) {
  selected.value = node;
}

function onOpenInEditor() {
  if (selected.value) emit('open-in-editor', selected.value.relativePath);
}

/** 上箭头：把当前选中文件路径直接填进简报目标输入框 */
function fillBriefTarget() {
  if (selected.value) briefTarget.value = selected.value.relativePath;
}

async function generateBrief() {
  if (!props.projectId || !briefTarget.value.trim() || briefLoading.value) return;
  releaseBriefCard();
  briefLoading.value = true;
  briefError.value = '';
  try {
    const card = await briefApi.createProjectBrief(props.projectId, briefTarget.value.trim());
    brief.value = card;
    briefQuestion.value = '';
    // 简报是普通 md 文件：交给右侧工作台，不在这里再做一个查看器
    emit('open-in-editor', card.filePath);
  } catch (e) {
    briefError.value = errorText(e);
  } finally {
    briefLoading.value = false;
  }
}

async function askBriefQuestion() {
  if (!props.projectId || !brief.value || briefAsking.value) return;
  const question = briefQuestion.value.trim();
  if (!question) return;
  briefAsking.value = true;
  briefError.value = '';
  try {
    await briefApi.askProjectBrief(props.projectId, brief.value.cardId, question);
    briefQuestion.value = '';
    // 追问会追加进同一份 md，通知右侧编辑器重新读取
    emit('file-updated', brief.value.filePath);
  } catch (e) {
    briefError.value = errorText(e);
  } finally {
    briefAsking.value = false;
  }
}

/** 只清理卡片状态（重新生成前也走这里），不等后端释放结果 */
function releaseBriefCard() {
  const current = brief.value;
  if (current && props.projectId) {
    void briefApi.releaseProjectBrief(props.projectId, current.cardId).catch(() => {});
  }
  brief.value = null;
  briefError.value = '';
}

function closeBrief() {
  releaseBriefCard();
  briefQuestion.value = '';
}

onBeforeUnmount(() => {
  releaseBriefCard();
});

function formatSize(bytes: number): string {
  if (bytes < 1024) return bytes + ' B';
  if (bytes < 1024 * 1024) return (bytes / 1024).toFixed(1) + ' KB';
  return (bytes / 1024 / 1024).toFixed(1) + ' MB';
}
</script>

<style scoped>
.explorer {
  display: flex;
  flex: 1;
  min-height: 0;
  overflow: hidden;
  /* 按悬浮窗自身宽度（而不是视口）做响应式：窗口拖小后按钮不会互相挤错位 */
  container-type: inline-size;
}

.ex-side {
  width: clamp(188px, 28%, 296px);
  flex-shrink: 0;
  display: flex;
  min-height: 0;
  border-right: 1px solid var(--border);
  overflow: hidden;
}

.ex-main {
  flex: 1;
  min-width: 0;
  display: flex;
  flex-direction: column;
  min-height: 0;
}

/* ——— 简报入口 ——— */
.ex-brief-bar {
  display: flex;
  align-items: center;
  gap: 6px;
  padding: 6px 10px;
  border-bottom: 1px solid var(--border);
  color: var(--text-secondary);
  flex-shrink: 0;
}

.ex-brief-input {
  flex: 1;
  min-width: 0;
  padding: 4px 8px;
  font-size: var(--fs-xs);
  color: var(--text);
  background: var(--surface);
  border: 1px solid var(--border);
  border-radius: var(--radius-sm);
  outline: none;
}

.ex-brief-input:focus { border-color: var(--primary); }
.ex-brief-input:disabled { opacity: 0.6; }

.ex-brief-error {
  margin: 0;
  padding: 6px 12px;
  font-size: var(--fs-xs);
  color: var(--danger);
  flex-shrink: 0;
}

.ex-follow {
  display: flex;
  align-items: center;
  gap: 6px;
  padding: 6px 10px;
  border-bottom: 1px solid var(--border);
  color: var(--text-secondary);
  flex-shrink: 0;
}

.ex-follow-name {
  flex: 0 1 auto;
  max-width: 34%;
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
  font-size: var(--fs-xs);
  color: var(--text-secondary);
}

/* ——— 编辑器 ——— */
.ex-editor {
  flex: 1;
  min-height: 0;
  display: flex;
  flex-direction: column;
}

.ex-editor-bar {
  display: flex;
  align-items: center;
  gap: 8px;
  padding: 6px 12px;
  border-bottom: 1px solid var(--border);
  color: var(--text-secondary);
  font-size: var(--fs-xs);
  flex-shrink: 0;
  overflow: hidden;
}

.ex-icon-btn {
  display: inline-flex;
  align-items: center;
  justify-content: center;
  padding: 3px 7px;
}

.ex-path {
  flex: 1 1 auto;
  min-width: 0;
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
  color: var(--text);
}

.ex-size { flex-shrink: 0; opacity: 0.7; }

.ex-btn {
  flex-shrink: 0;
  white-space: nowrap;
  padding: 3px 9px;
  font-size: var(--fs-xs);
  color: var(--primary);
  background: var(--surface);
  border: 1px solid var(--border);
  border-radius: var(--radius-sm);
  cursor: pointer;
}

.ex-btn:hover { background: var(--surface-hover); }
.ex-btn:disabled { opacity: 0.5; cursor: default; }

.ex-file-editor {
  flex: 1;
  min-height: 0;
}

.ex-state {
  display: flex;
  flex-direction: column;
  align-items: center;
  justify-content: center;
  gap: 6px;
  height: 100%;
  min-height: 120px;
  color: var(--text-secondary);
  font-size: var(--fs-sm);
  text-align: center;
}

.ex-state p { margin: 0; }
.ex-state-sub { font-size: var(--fs-xs); opacity: 0.7; }

/* 悬浮窗变窄时先收起次要信息，保证路径与按钮始终在同一行 */
@container (max-width: 580px) {
  .ex-size { display: none; }
  .ex-follow-name { display: none; }
}
</style>
