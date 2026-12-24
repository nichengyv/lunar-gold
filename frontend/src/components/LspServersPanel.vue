<template>
  <div class="lsp-panel">
    <div class="lsp-panel-header">
      <div class="lsp-panel-desc">
        自动探测本机与项目本地已有服务器；缺失时按需安装到应用数据目录，不读取仓库内命令配置。
      </div>
      <div class="lsp-header-actions">
        <button class="lsp-refresh-btn" :disabled="refreshing" @click="refresh">
          <Icon name="refresh" :size="13" :class="{ spinning: refreshing }" />
          {{ refreshing ? '探测中…' : '重新探测' }}
        </button>
      </div>
    </div>

    <div v-if="status" class="lsp-runtime">
      <span v-if="status.node.available" class="lsp-runtime-ok">
        Node 运行时：{{ status.node.version || '已找到' }}（{{ status.node.path }}）
      </span>
      <span v-else class="lsp-runtime-warn">
        <Icon name="alert" :size="12" /> {{ status.node.error || '未找到 Node.js 运行时' }}
      </span>
      <span class="lsp-runtime-dir">数据目录：{{ status.dataDir }}</span>
    </div>

    <div v-if="loading && !status" class="lsp-empty">加载中…</div>
    <div v-else-if="loadError && !status" class="lsp-empty">
      <span>{{ loadError }}</span>
      <el-button size="small" @click="load()">重试</el-button>
    </div>

    <template v-else>
      <div v-for="server in servers" :key="server.id" class="lsp-server">
        <div class="lsp-server-main">
          <div class="lsp-server-title">
            <span class="lsp-name">{{ server.displayName }}</span>
            <span class="lsp-state" :class="stateClass(server.status)">{{ server.statusLabel }}</span>
            <span v-if="server.version" class="lsp-version">v{{ server.version }}</span>
            <span v-if="server.installed && server.updateAvailable" class="lsp-update">
              可更新至 {{ server.targetVersion }}
            </span>
            <span v-if="server.override.command && server.status !== 'DISABLED'" class="lsp-custom">自定义</span>
          </div>
          <div v-if="server.command.length" class="lsp-command">{{ server.command.join(' ') }}</div>
          <div v-if="server.error" class="lsp-error">
            <Icon name="alert" :size="12" /> {{ server.error }}
          </div>
          <div v-if="!server.runtimeAvailable && server.enabled" class="lsp-error">
            <Icon name="alert" :size="12" /> 运行环境不足：{{ server.runtimeNote }}
          </div>

          <div v-if="isRunning(server)" class="lsp-job">
            <el-progress :percentage="server.job?.progress || 0" :stroke-width="6" :show-text="false" />
            <div class="lsp-job-row">
              <span class="lsp-job-text">{{ server.job?.message }}（{{ server.job?.progress }}%）</span>
              <button class="lsp-link-btn" :disabled="busyId === server.id" @click="cancelInstall(server)">
                取消
              </button>
            </div>
          </div>
          <div v-else-if="server.job?.state === 'FAILED' && server.job.error" class="lsp-error">
            <Icon name="alert" :size="12" /> 上次安装失败：{{ server.job.error }}
          </div>
        </div>

        <div class="lsp-server-actions">
          <el-switch
            v-if="canToggle(server)"
            :model-value="server.enabled"
            :disabled="busyId === server.id || isRunning(server)"
            @change="(value: boolean) => toggle(server, value)"
          />
          <el-button
            v-if="canShowInstall(server)"
            type="primary"
            size="small"
            :loading="busyId === server.id"
            :disabled="isRunning(server)"
            @click="install(server)"
          >
            {{ server.installed ? '更新' : '安装' }}
          </el-button>
          <button
            class="lsp-icon-btn"
            title="自定义命令"
            :disabled="busyId === server.id"
            @click="openOverride(server)"
          >
            <Icon name="pencil" :size="13" />
          </button>
          <button
            v-if="server.installed"
            class="lsp-icon-btn danger"
            title="卸载"
            :disabled="busyId === server.id || isRunning(server)"
            @click="uninstall(server)"
          >
            <Icon name="trash" :size="13" />
          </button>
        </div>
      </div>

      <p class="lsp-footnote">
        启动时不弹出安装提示；语言服务未安装或调用失败时会自动降级到内置扫描、轻量索引与 javac 诊断，并在工具结果里说明。
        <button class="lsp-link-btn" @click="expandInfo = !expandInfo">
          {{ expandInfo ? '收起说明' : '更多说明' }}
        </button>
      </p>
      <div v-if="expandInfo" class="lsp-info">
        <p>· 内置目录覆盖 TypeScript/JavaScript、Python、Java、Go、Rust；TS/JS 与 Python 支持按需安装，Java/Go/Rust 需本机已有或填写自定义命令。</p>
        <p>· 自定义命令优先级最高，仅使用此处填写的配置；不会读取仓库内命令配置，也不会执行仓库指定的程序。</p>
        <p>· 其他语言可在内置项里填写自定义命令，并把扩展名覆盖为对应后缀；启动参数与扩展名留空时使用内置默认值。</p>
      </div>
    </template>

    <el-dialog
      v-model="dialogVisible"
      title="自定义语言服务命令"
      width="560px"
      :close-on-click-modal="false"
    >
      <div v-if="editing" class="lsp-form">
        <p class="lsp-dialog-desc">
          {{ editing.displayName }} 当前状态：{{ editing.statusLabel }}。自定义命令优先级最高；命令留空则恢复自动探测 / 已安装服务器。
        </p>
        <label class="lsp-field">
          <span>启动命令</span>
          <el-input
            v-model="form.command"
            placeholder="可执行文件绝对路径或 PATH 中的命令名，例如 jdtls 或 /opt/bin/typescript-language-server"
          />
          <small>只填命令本身，参数写到下方；Windows 下 .cmd / .bat 会自动通过 cmd.exe 启动。</small>
        </label>
        <label class="lsp-field">
          <span>启动参数</span>
          <el-input
            v-model="form.argsText"
            type="textarea"
            :rows="3"
            placeholder="每行一个参数；留空使用内置默认参数"
          />
          <small>当前生效扩展名：{{ editing.extensions.join(' ') }}；留空参数时使用内置默认值。</small>
        </label>
        <label class="lsp-field">
          <span>覆盖扩展名（可选）</span>
          <el-input
            v-model="form.extensionsText"
            placeholder="逗号或空格分隔，例如 .rb 或 .ts,.tsx；留空使用内置列表"
          />
          <small>设置后会替换该语言服务处理的文件类型，可用于接入目录外语言的手动配置。</small>
        </label>
        <div class="lsp-warning">
          <Icon name="alert" :size="13" />
          只为可信来源填写命令；语言服务会以当前用户权限在本机执行，但不会读取仓库里的命令配置。
        </div>
      </div>
      <template #footer>
        <div class="lsp-dialog-footer">
          <el-button v-if="editing && hasEditingOverride" link type="danger" :disabled="saving" @click="clearOverride">
            清除自定义配置
          </el-button>
          <span class="lsp-dialog-grow"></span>
          <el-button @click="dialogVisible = false">取消</el-button>
          <el-button type="primary" :loading="saving" @click="saveOverride">保存</el-button>
        </div>
      </template>
    </el-dialog>

    <el-dialog
      v-model="manualVisible"
      :title="manualServer ? `安装 ${manualServer.displayName}` : '安装语言服务器'"
      width="480px"
      :close-on-click-modal="false"
    >
      <div v-if="manualServer" class="lsp-form">
        <p class="lsp-dialog-desc">
          {{ manualServer.installHint || '该语言服务器暂不支持自动下载，请先在本机安装后重新探测，或配置自定义命令。' }}
        </p>
        <p v-if="manualServer.officialSource" class="lsp-dialog-desc">
          官方来源：{{ manualServer.officialSource }}
        </p>
      </div>
      <template #footer>
        <div class="lsp-dialog-footer">
          <span class="lsp-dialog-grow"></span>
          <el-button @click="manualVisible = false">取消</el-button>
          <el-button @click="reprobeFromManual">重新探测</el-button>
          <el-button type="primary" @click="openOverrideFromManual">填写自定义命令</el-button>
        </div>
      </template>
    </el-dialog>
  </div>
</template>

<script setup lang="ts">
import { computed, onBeforeUnmount, onMounted, reactive, ref } from 'vue';
import { ElMessage, ElMessageBox } from 'element-plus';
import * as lspApi from '../api/lsp';
import type { LspJobState, LspServerState, LspServerStatus, LspStatus } from '../api/lsp';
import Icon from './Icon.vue';

const status = ref<LspStatus | null>(null);
const loading = ref(false);
const refreshing = ref(false);
const loadError = ref('');
const busyId = ref<string | null>(null);
const expandInfo = ref(false);

const dialogVisible = ref(false);
const editing = ref<LspServerStatus | null>(null);
const manualVisible = ref(false);
const manualServer = ref<LspServerStatus | null>(null);
const saving = ref(false);
const form = reactive({
  command: '',
  argsText: '',
  extensionsText: ''
});

let pollTimer: number | null = null;
let initialLoadDone = false;
const lastJobStates = new Map<string, LspJobState>();

const servers = computed(() => status.value?.servers || []);
const hasEditingOverride = computed(() => {
  const server = editing.value;
  if (!server) return false;
  return !!(server.override.command || server.override.args.length || server.override.extensions.length);
});

onMounted(() => {
  void load();
});

onBeforeUnmount(() => {
  stopPolling();
});

async function load(silent = false) {
  if (!silent) {
    loading.value = true;
  }
  loadError.value = '';
  try {
    applyStatus(await lspApi.getLspStatus());
  } catch (e) {
    loadError.value = errorText(e);
    if (!silent) {
      ElMessage.error(loadError.value);
    }
  } finally {
    loading.value = false;
  }
}

async function refresh() {
  refreshing.value = true;
  try {
    applyStatus(await lspApi.refreshLsp());
    ElMessage.success('已重新探测语言服务');
  } catch (e) {
    ElMessage.error(errorText(e));
  } finally {
    refreshing.value = false;
  }
}

function applyStatus(next: LspStatus) {
  const previous = new Map(lastJobStates);
  status.value = next;
  const states = new Map<string, LspJobState>();
  for (const server of next.servers) {
    const jobState = server.job?.state;
    if (jobState) {
      states.set(server.id, jobState);
    }
    if (initialLoadDone && previous.get(server.id) === 'RUNNING' && jobState && jobState !== 'RUNNING') {
      if (jobState === 'SUCCEEDED') {
        ElMessage.success(server.job?.message || `${server.displayName} 安装完成`);
      } else if (jobState === 'FAILED') {
        ElMessage.error(server.job?.error || `${server.displayName} 安装失败`);
      } else if (jobState === 'CANCELLED') {
        ElMessage.info(`${server.displayName} 安装已取消`);
      }
    }
  }
  lastJobStates.clear();
  states.forEach((value, key) => lastJobStates.set(key, value));
  initialLoadDone = true;
  managePolling(next.servers.some(server => server.job?.state === 'RUNNING'));
}

function managePolling(needed: boolean) {
  if (needed && pollTimer == null) {
    pollTimer = window.setInterval(() => {
      void load(true);
    }, 1000);
  } else if (!needed) {
    stopPolling();
  }
}

function stopPolling() {
  if (pollTimer != null) {
    window.clearInterval(pollTimer);
    pollTimer = null;
  }
}

function isRunning(server: LspServerStatus) {
  return server.job?.state === 'RUNNING';
}

function canToggle(server: LspServerStatus) {
  return server.status !== 'MISSING';
}

function canShowInstall(server: LspServerStatus) {
  if (server.installed) {
    return server.installSupported && server.updateAvailable;
  }
  return server.status === 'MISSING';
}

function stateClass(state: LspServerState) {
  switch (state) {
    case 'INSTALLED':
    case 'DETECTED':
      return 'ok';
    case 'ERROR':
      return 'error';
    case 'DISABLED':
      return 'off';
    default:
      return 'missing';
  }
}

async function toggle(server: LspServerStatus, enabled: boolean) {
  busyId.value = server.id;
  try {
    applyStatus(await lspApi.setLspEnabled(server.id, enabled));
    ElMessage.success(enabled ? `已启用 ${server.displayName}` : `已停用 ${server.displayName}`);
  } catch (e) {
    ElMessage.error(errorText(e));
  } finally {
    busyId.value = null;
  }
}

async function install(server: LspServerStatus) {
  if (!server.installSupported) {
    manualServer.value = server;
    manualVisible.value = true;
    return;
  }
  busyId.value = server.id;
  try {
    const job = await lspApi.installLspServer(server.id);
    ElMessage.info(`${server.displayName} 开始${server.installed ? '更新' : '安装'}`);
    applyStatus({ ...status.value!, servers: status.value!.servers.map(item => item.id === server.id ? { ...item, job } : item) });
    await load(true);
  } catch (e) {
    ElMessage.error(errorText(e));
  } finally {
    busyId.value = null;
  }
}

async function cancelInstall(server: LspServerStatus) {
  if (!server.job) return;
  busyId.value = server.id;
  try {
    await lspApi.cancelLspJob(server.job.jobId);
    await load(true);
  } catch (e) {
    ElMessage.error(errorText(e));
  } finally {
    busyId.value = null;
  }
}

async function uninstall(server: LspServerStatus) {
  try {
    await ElMessageBox.confirm(
      `将删除应用数据目录中的 ${server.displayName} 语言服务器（不影响其他设置），确定卸载？`,
      '卸载语言服务',
      { type: 'warning', confirmButtonText: '卸载', cancelButtonText: '取消' }
    );
  } catch {
    return;
  }
  busyId.value = server.id;
  try {
    applyStatus(await lspApi.uninstallLspServer(server.id));
    ElMessage.success(`已卸载 ${server.displayName}`);
  } catch (e) {
    ElMessage.error(errorText(e));
  } finally {
    busyId.value = null;
  }
}

function openOverride(server: LspServerStatus) {
  editing.value = server;
  form.command = server.override.command || '';
  form.argsText = server.override.args.join('\n');
  form.extensionsText = server.override.extensions.join(', ');
  dialogVisible.value = true;
}

async function reprobeFromManual() {
  manualVisible.value = false;
  await refresh();
}

function openOverrideFromManual() {
  const server = manualServer.value;
  manualVisible.value = false;
  if (server) {
    openOverride(server);
  }
}

async function saveOverride() {
  const server = editing.value;
  if (!server) return;
  const args = form.argsText.split(/\r?\n/).map(line => line.trim()).filter(Boolean);
  const extensions = form.extensionsText
    .split(/[,，\s]+/)
    .map(item => item.trim())
    .filter(Boolean);
  saving.value = true;
  try {
    applyStatus(await lspApi.saveLspOverride(server.id, {
      command: form.command.trim(),
      args,
      extensions
    }));
    dialogVisible.value = false;
    ElMessage.success('已保存自定义命令');
  } catch (e) {
    ElMessage.error(errorText(e));
  } finally {
    saving.value = false;
  }
}

async function clearOverride() {
  const server = editing.value;
  if (!server) return;
  saving.value = true;
  try {
    applyStatus(await lspApi.clearLspOverride(server.id));
    dialogVisible.value = false;
    ElMessage.success('已清除自定义配置');
  } catch (e) {
    ElMessage.error(errorText(e));
  } finally {
    saving.value = false;
  }
}

function errorText(error: unknown) {
  const anyError = error as { response?: { data?: { message?: string } }; message?: string };
  return anyError?.response?.data?.message || anyError?.message || '操作失败';
}
</script>

<style scoped>
.lsp-panel {
  display: flex;
  flex-direction: column;
  gap: 12px;
}
.lsp-panel-header {
  display: flex;
  flex-wrap: wrap;
  align-items: center;
  justify-content: space-between;
  gap: 8px 16px;
}
.lsp-panel-desc {
  flex: 1 1 220px;
  min-width: 0;
  font-size: 12px;
  line-height: 1.6;
  color: var(--text-muted);
}
.lsp-header-actions {
  flex-shrink: 0;
  margin-left: auto;
}
.lsp-refresh-btn {
  display: inline-flex;
  align-items: center;
  gap: 6px;
  height: 28px;
  padding: 0 10px;
  border: 1px solid var(--border);
  border-radius: 6px;
  background: transparent;
  font-size: 12px;
  color: var(--text-muted);
  cursor: pointer;
}
.lsp-refresh-btn:hover:not(:disabled) {
  background: var(--surface-hover);
  color: var(--text);
}
.lsp-refresh-btn:disabled {
  opacity: 0.6;
  cursor: not-allowed;
}
.spinning {
  animation: lsp-spin 0.9s linear infinite;
}
@keyframes lsp-spin {
  from { transform: rotate(0deg); }
  to { transform: rotate(360deg); }
}
.lsp-runtime {
  display: flex;
  flex-wrap: wrap;
  gap: 6px 16px;
  padding: 8px 12px;
  border: 1px dashed var(--border);
  border-radius: 6px;
  font-size: 11px;
  line-height: 1.5;
  color: var(--text-muted);
  background: var(--surface-2);
}
.lsp-runtime-ok {
  color: var(--text-muted);
}
.lsp-runtime-warn {
  display: inline-flex;
  align-items: center;
  gap: 4px;
  color: #c2410c;
}
.lsp-runtime-ok,
.lsp-runtime-dir {
  word-break: break-word;
  overflow-wrap: anywhere;
}
.lsp-empty {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 12px;
  padding: 18px;
  border: 1px dashed var(--border);
  border-radius: 8px;
  font-size: 12px;
  color: var(--text-muted);
}
.lsp-server {
  display: flex;
  flex-wrap: wrap;
  align-items: flex-start;
  justify-content: space-between;
  gap: 10px 16px;
  padding: 14px 16px;
  border: 1px solid var(--border);
  border-radius: 8px;
  background: var(--surface);
}
.lsp-server-main {
  min-width: 0;
  flex: 1 1 240px;
}
.lsp-server-title {
  display: flex;
  align-items: center;
  gap: 8px;
  flex-wrap: wrap;
}
.lsp-name {
  font-size: 13px;
  font-weight: 600;
  color: var(--text);
}
.lsp-state {
  padding: 1px 7px;
  border-radius: 999px;
  font-size: 11px;
  line-height: 1.5;
  white-space: nowrap;
  border: 1px solid var(--border);
  color: var(--text-muted);
}
.lsp-state.ok {
  color: #1a7f37;
  border-color: #1a7f3755;
  background: #1a7f3712;
}
.lsp-state.error {
  color: #c2410c;
  border-color: #c2410c55;
  background: #c2410c12;
}
.lsp-state.off {
  color: var(--text-muted);
  background: var(--surface-2);
}
.lsp-state.missing {
  color: #b45309;
  border-color: #b4530955;
  background: #b4530912;
}
.lsp-version {
  font-size: 11px;
  font-family: var(--font-mono, ui-monospace, monospace);
  color: var(--text-muted);
}
.lsp-update {
  font-size: 11px;
  color: #b45309;
}
.lsp-custom {
  padding: 1px 7px;
  border-radius: 999px;
  font-size: 11px;
  color: var(--el-color-primary, #409eff);
  border: 1px solid var(--el-color-primary, #409eff55);
}
.lsp-command {
  margin-top: 6px;
  font-family: var(--font-mono, ui-monospace, monospace);
  font-size: 11px;
  line-height: 1.6;
  color: var(--text-muted);
  word-break: break-all;
}
.lsp-error {
  display: flex;
  align-items: flex-start;
  gap: 5px;
  margin-top: 6px;
  font-size: 11px;
  line-height: 1.5;
  color: #c2410c;
  word-break: break-word;
}
.lsp-job {
  margin-top: 10px;
  display: flex;
  flex-direction: column;
  gap: 5px;
}
.lsp-job-row {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 10px;
}
.lsp-job-text {
  font-size: 11px;
  color: var(--text-muted);
}
.lsp-link-btn {
  padding: 0;
  border: none;
  background: none;
  font-family: inherit;
  font-size: 11px;
  color: var(--el-color-primary, #409eff);
  cursor: pointer;
}
.lsp-link-btn:disabled {
  opacity: 0.5;
  cursor: not-allowed;
}
.lsp-server-actions {
  display: flex;
  align-items: center;
  gap: 8px;
  flex-shrink: 0;
  margin-left: auto;
}
.lsp-icon-btn {
  display: inline-flex;
  align-items: center;
  justify-content: center;
  width: 26px;
  height: 26px;
  border: 1px solid var(--border);
  border-radius: 6px;
  background: transparent;
  color: var(--text-muted);
  cursor: pointer;
}
.lsp-icon-btn:hover:not(:disabled) {
  background: var(--surface-hover);
  color: var(--text);
}
.lsp-icon-btn:disabled {
  opacity: 0.5;
  cursor: not-allowed;
}
.lsp-icon-btn.danger:hover:not(:disabled) {
  color: #dc2626;
  border-color: #dc262655;
}
.lsp-footnote {
  margin: 0;
  font-size: 11px;
  line-height: 1.6;
  color: var(--text-muted);
}
.lsp-info {
  padding: 10px 12px;
  border: 1px dashed var(--border);
  border-radius: 6px;
  font-size: 11px;
  line-height: 1.7;
  color: var(--text-muted);
  background: var(--surface-2);
}
.lsp-info p {
  margin: 0;
}
.lsp-form {
  display: flex;
  flex-direction: column;
  gap: 14px;
}
.lsp-dialog-desc {
  margin: 0;
  font-size: 12px;
  line-height: 1.6;
  color: var(--text-muted);
}
.lsp-field {
  display: flex;
  flex-direction: column;
  gap: 6px;
  font-size: 12px;
  color: var(--text);
}
.lsp-field small {
  font-size: 11px;
  line-height: 1.5;
  color: var(--text-muted);
}
.lsp-warning {
  display: flex;
  align-items: flex-start;
  gap: 6px;
  padding: 10px 12px;
  border: 1px solid var(--border);
  border-radius: 6px;
  font-size: 11px;
  line-height: 1.6;
  color: var(--text-muted);
  background: var(--surface-2);
}
.lsp-dialog-footer {
  display: flex;
  align-items: center;
  gap: 8px;
}
.lsp-dialog-grow {
  flex: 1;
}
</style>
