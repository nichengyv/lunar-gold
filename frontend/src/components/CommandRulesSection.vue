<template>
  <section class="cmd-rules">
    <header class="cmd-head">
      <h3 class="cmd-title">命令安全规则</h3>
      <p class="cmd-desc">控制 Agent 可以自动执行的终端命令；修改后点击保存生效</p>
    </header>

    <div v-if="loading" class="cmd-loading">加载中…</div>

    <div v-else-if="loadError" class="cmd-load-error">
      <span class="cmd-error">{{ loadError }}</span>
      <el-button text @click="load">重试</el-button>
    </div>

    <template v-else>
      <div class="cmd-row">
        <span class="cmd-label">执行模式</span>
        <el-tooltip effect="light" :content="modeHint" placement="top">
          <span class="cmd-mode">{{ state?.mode || '—' }}</span>
        </el-tooltip>
      </div>

      <p v-if="state && !state.shellMode" class="cmd-note">当前为受限模式，以下规则在桌面 shell 模式下生效</p>

      <div class="cmd-field">
        <label class="cmd-label" for="cmd-allow">允许规则</label>
        <textarea
          id="cmd-allow"
          v-model="allow"
          class="cmd-textarea cmd-allow"
          :rows="allowRows"
          spellcheck="false"
          placeholder="每行一条；星号只能放在末尾"
        ></textarea>
        <p class="cmd-hint cmd-allow-hint">
          留空使用内置开发工具白名单；命中允许规则的普通命令在自动审批下自动放行，未命中的普通命令会先弹窗请您确认；拒绝规则始终拦截
        </p>
      </div>

      <div class="cmd-field">
        <label class="cmd-label" for="cmd-deny">拒绝规则</label>
        <textarea
          id="cmd-deny"
          v-model="deny"
          class="cmd-textarea cmd-deny"
          :rows="denyRows"
          spellcheck="false"
          placeholder="每行一条；星号只能放在末尾"
        ></textarea>
      </div>

      <p v-if="saveError" class="cmd-error cmd-save-error">{{ saveError }}</p>

      <div class="cmd-defaults-wrap">
        <el-button text class="cmd-defaults-toggle" @click="showDefaults = !showDefaults">
          {{ showDefaults ? '收起内置默认规则' : '查看内置默认规则' }}
        </el-button>
        <div v-if="showDefaults" class="cmd-defaults">
          <div class="cmd-defaults-group">
            <div class="cmd-defaults-title">内置允许规则</div>
            <pre class="cmd-defaults-code">{{ (state?.defaultAllow || []).join("\n") || "（无）" }}</pre>
          </div>
          <div class="cmd-defaults-group">
            <div class="cmd-defaults-title">内置拒绝规则</div>
            <pre class="cmd-defaults-code">{{ (state?.builtinDeny || []).join("\n") || "（无）" }}</pre>
          </div>
        </div>
      </div>

      <div class="cmd-actions">
        <el-button text class="cmd-reset" :disabled="!dirty || saving" @click="reset">恢复</el-button>
        <el-button
          type="primary"
          class="cmd-save"
          :disabled="!dirty || saving"
          :loading="saving"
          @click="save"
        >保存</el-button>
      </div>
    </template>
  </section>
</template>

<script setup lang="ts">
import { computed, onMounted, ref } from 'vue';
import { ElMessage } from 'element-plus';
import * as settingsApi from '../api/settings';
import type { CommandSettingsState } from '../api/settings';

const state = ref<CommandSettingsState | null>(null);
const loading = ref(false);
const loadError = ref('');
const saving = ref(false);
const saveError = ref('');
const showDefaults = ref(false);
const allow = ref('');
const deny = ref('');
const savedAllow = ref('');
const savedDeny = ref('');

const dirty = computed(() => allow.value !== savedAllow.value || deny.value !== savedDeny.value);
const modeHint = computed(() => {
  const s = state.value;
  if (!s) return '';
  const modeText = s.shellMode ? '桌面 shell 模式' : '受限模式';
  return `${modeText} · shell: ${s.shellType || '未知'} · mode: ${s.mode || '未知'}`;
});

function linesOf(text: string): number {
  return Math.max(1, text.split('\n').length + 1);
}
const allowRows = computed(() => Math.min(10, Math.max(4, linesOf(allow.value))));
const denyRows = computed(() => Math.min(10, Math.max(4, linesOf(deny.value))));

function applyState(next: CommandSettingsState) {
  state.value = next;
  allow.value = next.allow ?? '';
  deny.value = next.deny ?? '';
  savedAllow.value = allow.value;
  savedDeny.value = deny.value;
}

async function load() {
  loading.value = true;
  loadError.value = '';
  try {
    applyState(await settingsApi.getCommandSettings());
  } catch (e) {
    loadError.value = e instanceof Error && e.message ? e.message : '命令安全规则加载失败';
  } finally {
    loading.value = false;
  }
}

async function save() {
  if (!dirty.value || saving.value) return;
  saving.value = true;
  saveError.value = '';
  try {
    const next = await settingsApi.updateCommandSettings({ allow: allow.value, deny: deny.value });
    applyState(next);
    ElMessage.success('命令安全规则已保存');
  } catch (e) {
    saveError.value = e instanceof Error && e.message ? e.message : '保存失败';
  } finally {
    saving.value = false;
  }
}

function reset() {
  allow.value = savedAllow.value;
  deny.value = savedDeny.value;
  saveError.value = '';
}

onMounted(load);
</script>

<style scoped>
.cmd-rules {
  display: flex;
  flex-direction: column;
  gap: 10px;
  padding: 14px 0;
  border-top: 1px solid var(--border-subtle);
}

.cmd-head {
  display: flex;
  flex-direction: column;
  gap: 4px;
}

.cmd-title {
  margin: 0;
  font-size: var(--fs-sm);
  font-weight: 600;
  color: var(--text);
}

.cmd-desc,
.cmd-note,
.cmd-hint,
.cmd-loading {
  margin: 0;
  font-size: var(--fs-xs);
  color: var(--text-tertiary);
}

.cmd-row {
  display: flex;
  align-items: center;
  gap: 10px;
}

.cmd-label {
  font-size: var(--fs-sm);
  color: var(--text-secondary);
}

.cmd-mode {
  padding: 2px 8px;
  border-radius: var(--radius-xs);
  background: var(--surface-3);
  color: var(--text);
  font-family: var(--font-mono);
  font-size: var(--fs-xs);
}

.cmd-field {
  display: flex;
  flex-direction: column;
  gap: 6px;
}

.cmd-textarea {
  width: 100%;
  box-sizing: border-box;
  padding: 8px 10px;
  border: 1px solid var(--border);
  border-radius: var(--radius-md);
  background: var(--input-bg);
  color: var(--text);
  font-family: var(--font-mono);
  font-size: var(--fs-xs);
  line-height: 1.6;
  resize: vertical;
}

.cmd-textarea:focus {
  outline: none;
  border-color: var(--primary);
  box-shadow: var(--focus-ring);
}

.cmd-error {
  margin: 0;
  color: var(--danger);
  font-size: var(--fs-xs);
}

.cmd-load-error {
  display: flex;
  align-items: center;
  gap: 8px;
}

.cmd-defaults-wrap {
  display: flex;
  flex-direction: column;
  align-items: flex-start;
  gap: 6px;
}

.cmd-defaults {
  width: 100%;
  display: flex;
  flex-direction: column;
  gap: 8px;
  padding: 10px;
  border-radius: var(--radius-md);
  background: var(--bg);
  box-sizing: border-box;
}

.cmd-defaults-group {
  display: flex;
  flex-direction: column;
  gap: 4px;
}

.cmd-defaults-title {
  font-size: var(--fs-xs);
  color: var(--text-secondary);
}

.cmd-defaults-code {
  margin: 0;
  font-family: var(--font-mono);
  font-size: var(--fs-xs);
  color: var(--text-tertiary);
  white-space: pre-wrap;
  word-break: break-word;
}

.cmd-actions {
  display: flex;
  justify-content: flex-end;
  gap: 8px;
}
</style>
