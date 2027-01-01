<template>
  <div class="rules-panel">
    <!-- 全局规则 -->
    <div class="rules-block">
      <div class="rules-block-header">
        <span class="rules-block-title">全局规则</span>
      </div>
      <RulesFileEditor
        class="rules-global-editor"
        v-model="globalContent"
        :files="globalFiles"
        :selected-name="globalName"
        :dirty="globalDirty"
        :hint="globalHint"
        :loading="globalLoading"
        :saving="globalSaving"
        empty-text="还没有全局规则文件"
        editor-class="rules-editor-global"
        :can-reveal="canReveal"
        @select="selectGlobal"
        @create="createGlobal"
        @save="saveGlobal"
        @remove="removeGlobal"
        @reveal="revealFile"
        @copy="copyGlobalPath"
      />
    </div>

    <!-- 项目规则 -->
    <div class="rules-block">
      <div class="rules-block-header">
        <span class="rules-block-title">项目规则</span>
        <el-select
          v-model="selectedProjectId"
          class="rules-project-select"
          placeholder="选择项目"
          :disabled="projectLoading"
        >
          <el-option
            v-for="p in projectStore.projects"
            :key="p.id"
            :label="p.name"
            :value="p.id"
          />
        </el-select>
      </div>

      <div v-if="selectedProjectId != null && !selectedProject?.workspacePath" class="rules-project-hint">
        当前项目未绑定工作区文件夹
      </div>
      <template v-else-if="selectedProjectId != null">
        <RulesFileEditor
          class="rules-project-editor"
          v-model="projectContent"
          :files="projectFiles"
          :selected-name="projectName"
          :dirty="projectDirty"
          :hint="projectHint"
          :loading="projectLoading"
          :saving="projectSaving"
          empty-text="还没有项目规则文件"
          editor-class="rules-editor-project"
          :can-reveal="canReveal"
          @select="selectProjectFile"
          @create="createProjectFile"
          @save="saveProjectFile"
          @remove="removeProjectFile"
          @reveal="revealFile"
          @copy="copyProjectPath"
        />
      </template>
    </div>
  </div>
</template>

<script setup lang="ts">
/**
 * Agent 指令面板（设置页 tab 内容）：
 * 全局规则在 <数据目录>/rules/，项目规则在工作区 .lunargold/rules/，两边都是
 * 「多份 md 文件按文件名排序拼接注入」，面板只做列出 / 选中编辑 / 新建 / 删除。
 *
 * 内置规则已并入系统提示词（classpath:prompts/）；会话规则用聊天输入框 /rules 管理。
 */
import { computed, onMounted, ref, watch } from 'vue';
import { ElMessage, ElMessageBox } from 'element-plus';
import * as agentApi from '../api/agent';
import type { RuleFile } from '../api/agent';
import { revealPath } from '../api/desktop';
import { useProjectStore } from '../stores/project';
import RulesFileEditor from './RulesFileEditor.vue';

const projectStore = useProjectStore();
/** 桌面壳 preload 暴露了 lunarFiles.revealPath 才显示「打开」按钮 */
const canReveal = typeof window !== 'undefined' && !!window.lunarFiles?.revealPath;
const FILE_NAME_PATTERN = /^[\w\u4e00-\u9fa5.()\- ]{1,64}\.md$/;

const savedAtText = (date: Date | null) => (date ? `已保存 ${date.toLocaleTimeString()}` : '');

// ========== 全局规则 ==========

const globalFiles = ref<RuleFile[]>([]);
const globalName = ref<string | null>(null);
const globalContent = ref('');
const globalSaved = ref('');
const globalSavedAt = ref<Date | null>(null);
const globalLoading = ref(false);
const globalSaving = ref(false);

const globalDirty = computed(() => globalContent.value !== globalSaved.value);
const globalHint = computed(() => (globalDirty.value ? '有未保存的修改' : savedAtText(globalSavedAt.value)));

function applyGlobal(file: RuleFile) {
  globalName.value = file.name;
  globalContent.value = file.content;
  globalSaved.value = file.content;
  globalSavedAt.value = null;
}

async function loadGlobalFiles(prefer?: string) {
  globalLoading.value = true;
  try {
    const list = await agentApi.getGlobalRuleFiles();
    globalFiles.value = list;
    const target = list.find(f => f.name === (prefer ?? globalName.value)) ?? list[0];
    if (target) applyGlobal(target);
    else {
      globalName.value = null;
      globalContent.value = '';
      globalSaved.value = '';
    }
  } catch {
    ElMessage.error('全局规则文件读取失败，请稍后重试');
  } finally {
    globalLoading.value = false;
  }
}

async function selectGlobal(name: string) {
  if (name === globalName.value) return;
  if (globalDirty.value && !(await confirmDiscard())) return;
  const file = globalFiles.value.find(f => f.name === name);
  if (file) applyGlobal(file);
}

async function createGlobal() {
  const name = await promptFileName();
  if (!name) return;
  const existing = globalFiles.value.find(f => f.name === name);
  if (existing) {
    applyGlobal(existing);
    return;
  }
  globalSaving.value = true;
  try {
    await agentApi.saveGlobalRuleFile(name, '');
    await loadGlobalFiles(name);
  } catch (e) {
    ElMessage.error(e instanceof Error ? e.message : '创建失败，请稍后重试');
  } finally {
    globalSaving.value = false;
  }
}

async function saveGlobal() {
  const name = globalName.value;
  if (!name) return;
  globalSaving.value = true;
  try {
    const saved = await agentApi.saveGlobalRuleFile(name, globalContent.value);
    const index = globalFiles.value.findIndex(f => f.name === saved.name);
    if (index >= 0) globalFiles.value[index] = saved;
    globalContent.value = saved.content;
    globalSaved.value = saved.content;
    globalSavedAt.value = new Date();
    ElMessage.success('已保存，下一轮对话生效');
  } catch (e) {
    ElMessage.error(e instanceof Error ? e.message : '保存失败，请稍后重试');
  } finally {
    globalSaving.value = false;
  }
}

async function removeGlobal() {
  const name = globalName.value;
  if (!name || !(await confirmDelete(name))) return;
  globalSaving.value = true;
  try {
    await agentApi.deleteGlobalRuleFile(name);
    await loadGlobalFiles();
  } catch (e) {
    ElMessage.error(e instanceof Error ? e.message : '删除失败，请稍后重试');
  } finally {
    globalSaving.value = false;
  }
}

async function copyGlobalPath() {
  const file = globalFiles.value.find(f => f.name === globalName.value);
  if (file) await copyText(file.path);
}

// ========== 项目规则 ==========

const selectedProjectId = ref<number | null>(projectStore.currentProjectId ?? null);
const projectFiles = ref<RuleFile[]>([]);
const projectName = ref<string | null>(null);
const projectContent = ref('');
const projectSaved = ref('');
const projectSavedAt = ref<Date | null>(null);
const projectLoading = ref(false);
const projectSaving = ref(false);

const selectedProject = computed(() =>
  projectStore.projects.find(p => p.id === selectedProjectId.value)
);
const projectDirty = computed(() => projectContent.value !== projectSaved.value);
const projectHint = computed(() => (projectDirty.value ? '有未保存的修改' : savedAtText(projectSavedAt.value)));

function applyProject(file: RuleFile) {
  projectName.value = file.name;
  projectContent.value = file.content;
  projectSaved.value = file.content;
  projectSavedAt.value = null;
}

async function loadProjectFiles(prefer?: string) {
  const pid = selectedProjectId.value;
  if (pid == null) {
    projectFiles.value = [];
    projectName.value = null;
    projectContent.value = '';
    projectSaved.value = '';
    return;
  }
  projectLoading.value = true;
  try {
    const state = await agentApi.getProjectRuleFiles(pid);
    projectFiles.value = state.files;
    const target = state.files.find(f => f.name === (prefer ?? projectName.value)) ?? state.files[0];
    if (target) applyProject(target);
    else {
      projectName.value = null;
      projectContent.value = '';
      projectSaved.value = '';
    }
  } catch {
    projectFiles.value = [];
    projectName.value = null;
  } finally {
    projectLoading.value = false;
  }
}

async function selectProjectFile(name: string) {
  if (name === projectName.value) return;
  if (projectDirty.value && !(await confirmDiscard())) return;
  const file = projectFiles.value.find(f => f.name === name);
  if (file) applyProject(file);
}

async function createProjectFile() {
  const pid = selectedProjectId.value;
  if (pid == null) return;
  const name = await promptFileName();
  if (!name) return;
  const path = `.lunargold/rules/${name}`;
  const existing = projectFiles.value.find(f => f.name === path);
  if (existing) {
    applyProject(existing);
    return;
  }
  projectSaving.value = true;
  try {
    await agentApi.saveProjectRuleFile(pid, path, '');
    await loadProjectFiles(path);
  } catch (e) {
    ElMessage.error(e instanceof Error ? e.message : '创建失败，请稍后重试');
  } finally {
    projectSaving.value = false;
  }
}

async function saveProjectFile() {
  const pid = selectedProjectId.value;
  const name = projectName.value;
  if (pid == null || !name) return;
  projectSaving.value = true;
  try {
    const saved = await agentApi.saveProjectRuleFile(pid, name, projectContent.value);
    const index = projectFiles.value.findIndex(f => f.name === saved.name);
    if (index >= 0) projectFiles.value[index] = saved;
    projectContent.value = saved.content;
    projectSaved.value = saved.content;
    projectSavedAt.value = new Date();
    ElMessage.success('已保存，下一轮对话生效');
  } catch (e) {
    ElMessage.error(e instanceof Error ? e.message : '保存失败，请稍后重试');
  } finally {
    projectSaving.value = false;
  }
}

async function removeProjectFile() {
  const pid = selectedProjectId.value;
  const name = projectName.value;
  if (pid == null || !name || !(await confirmDelete(name))) return;
  projectSaving.value = true;
  try {
    await agentApi.deleteProjectRuleFile(pid, name);
    await loadProjectFiles();
  } catch (e) {
    ElMessage.error(e instanceof Error ? e.message : '删除失败，请稍后重试');
  } finally {
    projectSaving.value = false;
  }
}

async function copyProjectPath() {
  const file = projectFiles.value.find(f => f.name === projectName.value);
  if (file) await copyText(file.path);
}

// ========== 公共 ==========

async function promptFileName(): Promise<string | null> {
  try {
    const { value } = await ElMessageBox.prompt('文件名需要以 .md 结尾，例如 style.md', '新建规则文件', {
      inputValue: 'rules.md',
      inputPattern: FILE_NAME_PATTERN,
      inputErrorMessage: '只允许单层文件名，以 .md 结尾'
    });
    return value.trim();
  } catch {
    return null;
  }
}

async function confirmDiscard(): Promise<boolean> {
  try {
    await ElMessageBox.confirm('当前文件还有未保存的修改，切换后会丢失。', '未保存的修改', {
      type: 'warning',
      confirmButtonText: '放弃修改',
      cancelButtonText: '继续编辑'
    });
    return true;
  } catch {
    return false;
  }
}

async function confirmDelete(name: string): Promise<boolean> {
  try {
    await ElMessageBox.confirm(`确定删除「${name}」吗？删除后这份规则立即停止注入。`, '删除规则文件', {
      type: 'warning',
      confirmButtonText: '删除',
      cancelButtonText: '取消'
    });
    return true;
  } catch {
    return false;
  }
}

async function copyText(text: string) {
  try {
    await navigator.clipboard.writeText(text);
    ElMessage.success('路径已复制');
  } catch {
    ElMessage.error('复制失败，请手动选择路径文本');
  }
}

async function revealFile(file: RuleFile) {
  const ok = await revealPath(file.path);
  if (!ok) ElMessage.warning('打开失败：文件不存在或当前不是桌面端');
}

watch(selectedProjectId, () => loadProjectFiles());

onMounted(async () => {
  loadGlobalFiles();
  if (projectStore.projects.length === 0) {
    try {
      await projectStore.load();
    } catch { /* 未登录或后端未就绪：下拉为空 */ }
  }
  if (selectedProjectId.value == null) {
    selectedProjectId.value = projectStore.currentProjectId ?? projectStore.projects[0]?.id ?? null;
  }
  loadProjectFiles();
});
</script>

<style scoped>
.rules-panel { display: flex; flex-direction: column; }

.rules-block {
  padding: 20px 0;
  border-top: 1px solid var(--border-subtle);
}

.rules-block:first-child {
  padding-top: 0;
  border-top: none;
}

.rules-block-header {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: var(--space-3);
  min-height: 32px;
  margin-bottom: var(--space-2);
}

.rules-block-title {
  font-size: var(--fs-sm);
  font-weight: 600;
  color: var(--text);
}

.rules-project-select { width: 240px; }

.rules-project-hint {
  margin-bottom: var(--space-2);
  font-size: var(--fs-xs);
  color: var(--text-tertiary);
}
</style>
