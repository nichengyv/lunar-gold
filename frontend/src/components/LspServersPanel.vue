<template>
  <div class="lsp-panel">
    <div class="lsp-toolbar">
      <div v-if="status" class="lsp-runtime">
        <span v-if="status.node.available" class="lsp-runtime-ok">
          Node 运行时：{{ status.node.version || '已找到' }}（{{ status.node.path }}）
        </span>
        <span v-else class="lsp-runtime-warn">
          <Icon name="alert" :size="12" /> {{ status.node.error || '未找到 Node.js 运行时' }}
        </span>
        <span class="lsp-runtime-dir">数据目录：{{ status.dataDir }}</span>
      </div>
      <div class="lsp-header-actions">
        <el-button size="small" :loading="refreshing" @click="refresh">
          {{ refreshing ? '探测中…' : '重新探测' }}
        </el-button>
      </div>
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
              <el-button
                link
                type="primary"
                size="small"
                :disabled="busyId === server.id"
                @click="cancelInstall(server)"
              >取消</el-button>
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
            size="small"
            :loading="busyId === server.id"
            :disabled="isRunning(server)"
            @click="install(server)"
          >{{ server.installed ? '更新' : '安装' }}</el-button>
          <el-button
            size="small"
            text
            title="自定义命令"
            :disabled="busyId === server.id"
            @click="openOverride(server)"
          >自定义</el-button>
          <el-button
            v-if="server.installed"
            size="small"
            text
            type="danger"
            :disabled="busyId === server.id || isRunning(server)"
            @click="uninstall(server)"
          >卸载</el-button>
        </div>
      </div>

      <p class="lsp-footnote">
        启动时不弹出安装提示；语言服务未安装或调用失败时会自动降级到内置扫描、轻量索引与 javac 诊断，并在工具结果里说明。
        <el-button link type="primary" size="small" @click="expandInfo = !expandInfo">
          {{ expandInfo ? '收起说明' : '更多说明' }}
        </el-button>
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
          <el-button v-if="editing && hasEditingOverride" text type="danger" :disabled="saving" @click="clearOverride">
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
  gap: var(--space-3);
}

.lsp-toolbar {
  display: flex;
  align-items: flex-start;
  gap: var(--space-3);
}

.lsp-header-actions {
  flex-shrink: 0;
  margin-left: auto;
}

.lsp-runtime {
  flex: 1;
  min-width: 0;
  display: flex;
  flex-wrap: wrap;
  gap: 4px 16px;
  padding-top: 4px;
  font-size: var(--fs-xs);
  line-height: 1.5;
  color: var(--text-secondary);
}

.lsp-runtime-ok {
  color: var(--text-secondary);
}

.lsp-runtime-warn {
  display: inline-flex;
  align-items: center;
  gap: 4px;
  color: var(--warning);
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
  gap: var(--space-3);
  padding: var(--space-3) 0;
  font-size: var(--fs-xs);
  color: var(--text-secondary);
}

/* 语言服务列表改分隔线列表，每项不再套独立边框 */
.lsp-server {
  display: flex;
  flex-wrap: wrap;
  align-items: flex-start;
  justify-content: space-between;
  gap: var(--space-2) var(--space-3);
  padding: 14px 0;
  border-top: 1px solid var(--border-subtle);
}

.lsp-server-main {
  min-width: 0;
  flex: 1 1 240px;
}

.lsp-server-title {
  display: flex;
  align-items: center;
  gap: var(--space-2);
  flex-wrap: wrap;
}

.lsp-name {
  font-size: var(--fs-sm);
  font-weight: 600;
  color: var(--text);
}

.lsp-state {
  padding: 1px var(--space-2);
  border-radius: var(--radius-pill);
  font-size: var(--fs-xs);
  line-height: 1.5;
  white-space: nowrap;
  color: var(--text-secondary);
  background: var(--surface-2);
}

.lsp-state.ok {
  color: var(--success);
  background: var(--success-bg);
}

.lsp-state.error {
  color: var(--danger);
  background: var(--danger-bg);
}

.lsp-state.off {
  color: var(--text-secondary);
  background: var(--surface-2);
}

.lsp-state.missing {
  color: var(--warning);
  background: color-mix(in srgb, var(--warning) 14%, transparent);
}

.lsp-version {
  font-family: var(--font-mono);
  font-size: var(--fs-xs);
  color: var(--text-secondary);
}

.lsp-update {
  font-size: var(--fs-xs);
  color: var(--warning);
}

.lsp-custom {
  padding: 1px var(--space-2);
  border-radius: var(--radius-pill);
  font-size: var(--fs-xs);
  line-height: 1.5;
  color: var(--primary);
  background: var(--primary-light);
}

.lsp-command {
  margin-top: 6px;
  font-family: var(--font-mono);
  font-size: var(--fs-xs);
  line-height: 1.5;
  color: var(--text-secondary);
  word-break: break-all;
}

.lsp-error {
  display: flex;
  align-items: flex-start;
  gap: 6px;
  margin-top: 6px;
  font-size: var(--fs-xs);
  line-height: 1.5;
  color: var(--danger);
  word-break: break-word;
}

.lsp-job {
  margin-top: var(--space-2);
  display: flex;
  flex-direction: column;
  gap: 6px;
}

.lsp-job-row {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: var(--space-2);
}

.lsp-job-text {
  font-size: var(--fs-xs);
  color: var(--text-secondary);
}

.lsp-server-actions {
  display: flex;
  align-items: center;
  gap: 4px;
  flex-shrink: 0;
  margin-left: auto;
}

.lsp-server-actions .el-switch {
  margin-right: var(--space-2);
}

.lsp-footnote {
  margin: 0;
  padding-top: var(--space-2);
  border-top: 1px solid var(--border-subtle);
  font-size: var(--fs-xs);
  line-height: 1.7;
  color: var(--text-secondary);
}

.lsp-info {
  padding: var(--space-2) var(--space-3);
  border-radius: var(--radius-sm);
  font-size: var(--fs-xs);
  line-height: 1.7;
  color: var(--text-secondary);
  background: var(--surface-2);
}

.lsp-info p {
  margin: 0;
}

.lsp-form {
  display: flex;
  flex-direction: column;
  gap: var(--space-3);
}

.lsp-dialog-desc {
  margin: 0;
  font-size: var(--fs-xs);
  line-height: 1.6;
  color: var(--text-secondary);
}

.lsp-field {
  display: flex;
  flex-direction: column;
  gap: 6px;
  font-size: var(--fs-sm);
  color: var(--text);
}

.lsp-field small {
  font-size: var(--fs-xs);
  line-height: 1.5;
  color: var(--text-secondary);
}

.lsp-warning {
  display: flex;
  align-items: flex-start;
  gap: 6px;
  padding: var(--space-2) var(--space-3);
  border-radius: var(--radius-sm);
  font-size: var(--fs-xs);
  line-height: 1.6;
  color: var(--text-secondary);
  background: var(--surface-2);
}

.lsp-dialog-footer {
  display: flex;
  align-items: center;
  gap: var(--space-2);
}

.lsp-dialog-grow {
  flex: 1;
}
</style>
