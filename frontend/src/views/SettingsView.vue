<template>
  <div class="page settings-page">
    <div class="settings-content">

      <!-- ============ tab: 对话默认 ============ -->
      <template v-if="activeTab === 'chat'">
        <header class="page-head">
          <h1 class="page-title">对话默认</h1>
          <p class="page-desc">新会话启动时使用的默认参数，不影响已有会话</p>
        </header>

        <div class="settings-group">
          <div class="settings-row">
            <div class="row-info">
              <h3 class="row-label">默认模型</h3>
              <p class="row-desc">新会话默认选中的模型，开始对话后仍可在会话顶部切换</p>
            </div>
            <div class="row-control">
              <el-select
                v-model="local.defaultModel"
                class="control-select"
                placeholder="尚未配置模型"
                :loading="modelsLoading"
                @change="saveChatDefaults"
              >
                <el-option
                  v-for="m in models"
                  :key="m.id"
                  :label="m.name"
                  :value="m.id"
                  :disabled="!m.available"
                >
                  <span>{{ m.name }}</span>
                  <span class="option-sub">{{ m.provider }}{{ m.available ? '' : '（未配置 API Key）' }}</span>
                </el-option>
              </el-select>
            </div>
          </div>

          <!-- 推理强度默认值卡片已隐藏（2026-12-17）：统一由后端默认 AUTO -->

          <div class="settings-row">
            <div class="row-info">
              <h3 class="row-label">默认工作权限</h3>
              <p class="row-desc">项目级默认权限优先于此处，工作区设置过的权限会覆盖这里</p>
            </div>
            <div class="row-control">
              <el-radio-group v-model="local.defaultPermission" @change="saveChatDefaults">
                <el-radio value="MANUAL">手动审批</el-radio>
                <el-radio value="AUTO">自动审批</el-radio>
                <el-radio value="FULL">完全权限</el-radio>
              </el-radio-group>
            </div>
          </div>

          <CommandRulesSection />

          <div class="settings-row settings-row-stack">
            <div class="row-info">
              <h3 class="row-label">快捷键</h3>
              <p class="row-desc">常用键盘操作速查</p>
            </div>
            <table class="shortcuts">
              <tbody>
                <tr><td><kbd>Ctrl</kbd>/<kbd>Cmd</kbd> + <kbd>K</kbd></td><td>聚焦输入框</td></tr>
                <tr><td><kbd>Esc</kbd> × 2</td><td>停止生成（500ms 内连按两次）</td></tr>
                <tr><td><kbd>/</kbd></td><td>打开命令面板</td></tr>
                <tr><td><kbd>@</kbd></td><td>打开引用面板（文件/会话）</td></tr>
                <tr><td><kbd>Enter</kbd></td><td>发送消息</td></tr>
                <tr><td><kbd>Shift</kbd> + <kbd>Enter</kbd></td><td>输入换行</td></tr>
                <tr><td><kbd>↑</kbd>/<kbd>↓</kbd></td><td>面板内选择上/下一个候选</td></tr>
              </tbody>
            </table>
          </div>
        </div>
      </template>

      <!-- ============ tab: 模型服务（API Key 配置） ============ -->
      <template v-else-if="activeTab === 'models'">
        <header class="page-head">
          <h1 class="page-title">模型服务</h1>
          <p class="page-desc">配置 API Key，保存后新对话即可使用对应模型</p>
        </header>
        <KeysView />
      </template>

      <!-- ============ tab: Agent 指令 ============ -->
      <template v-else-if="activeTab === 'rules'">
        <header class="page-head">
          <h1 class="page-title">Agent 指令</h1>
          <p class="page-desc">为所有会话或单个工作区补充项目约定与行为约束</p>
        </header>
        <RulesPanel />
      </template>

      <!-- ============ tab: MCP / 扩展工具 ============ -->
      <template v-else-if="activeTab === 'mcp'">
        <header class="page-head">
          <h1 class="page-title">扩展工具 (MCP)</h1>
          <p class="page-desc">内置文件读写、命令执行、代码编辑等工具链；扩展工具可接入更多外部能力。</p>
        </header>
        <div class="settings-group">
          <div class="settings-row">
            <div class="row-info">
              <h3 class="row-label">启用扩展工具</h3>
              <p class="row-desc">关掉后仅使用内置工具；通常保持开启即可</p>
            </div>
            <div class="row-control row-control-end">
              <el-switch
                v-model="local.mcpEnabled"
                @change="saveMcpEnabled"
                :disabled="mcpLoading"
              />
            </div>
          </div>
        </div>
        <div v-if="mcpLoading" class="page-loading">加载中…</div>
        <McpServersPanel v-if="meta.has('MCP_READ')" />
        <p v-else class="page-empty">当前部署模式不支持 MCP server 管理。</p>
      </template>

      <!-- ============ tab: 语言服务（LSP） ============ -->
      <template v-else-if="activeTab === 'lsp'">
        <header class="page-head">
          <h1 class="page-title">语言服务</h1>
          <p class="page-desc">符号、引用与诊断优先走本地 LSP，不可用时自动降级到内置索引。</p>
        </header>
        <LspServersPanel v-if="meta.has('LSP')" />
        <p v-else class="page-empty">当前部署模式不支持本地语言服务管理。</p>
      </template>

      <!-- ============ tab: 外观 ============ -->
      <template v-else-if="activeTab === 'appearance'">
        <header class="page-head">
          <h1 class="page-title">外观</h1>
          <p class="page-desc">自定义界面主题和字体大小</p>
        </header>

        <div class="settings-group">
          <div class="settings-row">
            <div class="row-info">
              <h3 class="row-label">主题</h3>
              <p class="row-desc">暗色与浅色即时切换</p>
            </div>
            <div class="row-control">
              <div class="theme-options">
                <button
                  class="theme-preview"
                  :class="{ active: !theme.isDark }"
                  @click="theme.set(false)"
                >
                  <div class="preview-light"></div>
                  <span>浅色</span>
                </button>
                <button
                  class="theme-preview"
                  :class="{ active: theme.isDark }"
                  @click="theme.set(true)"
                >
                  <div class="preview-dark"></div>
                  <span>深色</span>
                </button>
              </div>
            </div>
          </div>

          <div class="settings-row">
            <div class="row-info">
              <h3 class="row-label">字体大小</h3>
              <p class="row-desc">仅作用于会话内容，范围 12–18px，默认 14px</p>
            </div>
            <div class="row-control">
              <div class="font-size-row">
                <el-slider
                  v-model="theme.fontSize"
                  class="font-size-slider"
                  :min="12"
                  :max="18"
                  :step="1"
                  :show-tooltip="false"
                  aria-label="字体大小"
                  @input="theme.setFont(theme.fontSize)"
                />
                <span class="font-size-value">{{ theme.fontSize }}px</span>
              </div>
            </div>
          </div>

          <div class="settings-row">
            <div class="row-info">
              <h3 class="row-label">消息密度</h3>
              <p class="row-desc">紧凑档缩小工具调用行与表格内边距</p>
            </div>
            <div class="row-control">
              <el-radio-group
                v-model="theme.density"
                aria-label="消息密度"
                @change="theme.setDensity(theme.density)"
              >
                <el-radio value="comfortable">舒适</el-radio>
                <el-radio value="compact">紧凑</el-radio>
              </el-radio-group>
            </div>
          </div>

          <div class="settings-row">
            <div class="row-info">
              <h3 class="row-label">减少动效</h3>
              <p class="row-desc">默认跟随系统设置；开启后关闭过渡动画与平滑滚动</p>
            </div>
            <div class="row-control">
              <el-switch
                v-model="theme.reduceMotion"
                aria-label="减少动效"
                active-text="开启"
                inactive-text="关闭"
                @change="theme.setReduceMotion(theme.reduceMotion)"
              />
            </div>
          </div>
        </div>
      </template>

      <!-- ============ tab: 账号安全（网页端内嵌，不跳路由） ============ -->
      <template v-else-if="activeTab === 'account'">
        <header class="page-head">
          <h1 class="page-title">账号安全</h1>
          <p class="page-desc">管理个人信息和登录密码</p>
        </header>

        <div class="settings-group">
          <div class="settings-row settings-row-stack">
            <div class="row-info">
              <h3 class="row-label">个人信息</h3>
            </div>
            <div class="form-row">
              <label>用户名</label>
              <input v-model="account.username" type="text" readonly>
            </div>
            <div class="form-row">
              <label>邮箱</label>
              <input v-model="account.email" type="email">
            </div>
            <div class="form-actions">
              <button class="btn-small btn-small-primary" @click="onAccountUpdate">保存修改</button>
            </div>
          </div>

          <div class="settings-row settings-row-stack">
            <div class="row-info">
              <h3 class="row-label">修改密码</h3>
            </div>
            <div class="form-row">
              <label>原密码</label>
              <input v-model="account.oldPwd" type="password">
            </div>
            <div class="form-row">
              <label>新密码</label>
              <input v-model="account.newPwd" type="password" placeholder="至少8位，含大小写+数字+特殊字符">
            </div>
            <div class="form-row">
              <label>确认新密码</label>
              <input v-model="account.confirmPwd" type="password">
            </div>
            <div class="form-actions">
              <button class="btn-small btn-small-primary" :disabled="account.changing" @click="onPasswordChange">
                更新密码
              </button>
              <span class="status-text" :class="{ error: account.statusIsError }">{{ account.status }}</span>
            </div>
          </div>
        </div>
      </template>

      <!-- ============ tab: 应用信息 ============ -->
      <template v-else-if="activeTab === 'about'">
        <header class="page-head">
          <h1 class="page-title">应用信息</h1>
          <p class="page-desc">查看当前应用版本</p>
        </header>

        <div class="settings-group">
          <div class="about-row">
            <span class="about-label">Lunar Gold 应用版本</span>
            <span class="about-value">{{ displayVersion }}</span>
          </div>

          <div class="advanced">
            <button class="advanced-toggle" :aria-expanded="advancedOpen" @click="advancedOpen = !advancedOpen">
              <Icon name="alert" :size="15" />
              <span class="advanced-title">高级诊断</span>
              <span class="advanced-desc">连接、页面性能与本地排查记录</span>
              <span class="advanced-action">{{ advancedOpen ? '收起' : '展开' }}</span>
            </button>
            <div v-if="advancedOpen" class="advanced-body">
              <label class="advanced-checkbox">
                <input v-model="showAcceptanceMetrics" type="checkbox" />
                <span>显示验收指标（首字时延、工具失败率、审批分布）</span>
              </label>
              <ExperienceDiagnosticsPanel :show-acceptance="showAcceptanceMetrics" />
              <MetricsPanel />
            </div>
          </div>
        </div>
      </template>

    </div>
  </div>
</template>

<script setup lang="ts">
import { computed, onMounted, reactive, ref, watch } from 'vue';
import { useRoute, useRouter } from 'vue-router';
import { ElMessage } from 'element-plus';
import { useChatStore } from '../stores/chat';
import { useThemeStore } from '../stores/theme';
import { confirmFullPermission } from '../utils/fullPermission';
import { useAuthStore } from '../stores/auth';
import { useMetaStore } from '../stores/meta';
import * as authApi from '../api/auth';
import * as settingsApi from '../api/settings';
import * as mcpApi from '../api/mcp';
import { encryptPassword } from '../utils/crypto';
import RulesPanel from '../components/RulesPanel.vue';
import CommandRulesSection from '../components/CommandRulesSection.vue';
import McpServersPanel from '../components/McpServersPanel.vue';
import LspServersPanel from '../components/LspServersPanel.vue';
import ExperienceDiagnosticsPanel from '../components/ExperienceDiagnosticsPanel.vue';
import MetricsPanel from '../components/MetricsPanel.vue';
import KeysView from './KeysView.vue';
import Icon from '../components/Icon.vue';
import type { ModelInfo, ChatDefaults } from '../api/settings';
import type { McpStatusResponse } from '../api/mcp';

const router = useRouter();
const route = useRoute();
const chat = useChatStore();
const theme = useThemeStore();
const auth = useAuthStore();
const meta = useMetaStore();

const displayVersion = computed(() => {
  if (meta.mode === 'DESKTOP') return meta.desktopAppVersion || meta.info?.version || '—';
  return meta.info?.version || '—';
});

const SETTINGS_TAB_IDS = [
  'chat', 'models', 'rules', 'mcp', 'lsp', 'appearance', 'account', 'about'
] as const;
type TabId = typeof SETTINGS_TAB_IDS[number];

/**
 * 能力决定分类可见性（与 AppLayout 侧栏导航一致）：
 * - MCP 只在桌面端注册，网页端不展示；
 * - 桌面端是本地单用户，没有账号/密码概念，隐藏账号安全。
 */
const visibleTabs = computed(() =>
  SETTINGS_TAB_IDS.filter((id) => {
    if (id === 'mcp') return meta.has('MCP_READ');
    if (id === 'lsp') return meta.has('LSP');
    if (id === 'account') return meta.mode !== 'DESKTOP';
    return true;
  })
);

/** 支持 /settings?tab=models 直达指定分类（侧栏导航与首启配置引导共用 URL） */
function tabFromQuery(): TabId {
  const value = route.query.tab;
  return typeof value === 'string' && (SETTINGS_TAB_IDS as readonly string[]).includes(value)
    ? value as TabId
    : 'chat';
}

const activeTab = ref<TabId>(tabFromQuery());

// 侧栏点击分类只改 URL，这里同步到当前内容
watch(() => route.query.tab, () => {
  activeTab.value = tabFromQuery();
});

// meta 晚于首次渲染返回时分类会变少，避免停在被隐藏的分类上出现空白
watch(visibleTabs, (list) => {
  if (!list.includes(activeTab.value)) {
    activeTab.value = 'chat';
  }
});

/** 高级诊断：默认收起；验收指标面向研发，默认不展示，选择结果记在本地 */
const ACCEPTANCE_KEY = 'agent.diagnostics.show-acceptance.v1';
const advancedOpen = ref(false);
const showAcceptanceMetrics = ref(localStorage.getItem(ACCEPTANCE_KEY) === '1');
watch(showAcceptanceMetrics, (val) => localStorage.setItem(ACCEPTANCE_KEY, val ? '1' : '0'));

// 对话默认 —— 本地副本避免写一半错乱
/** 切换前的权限值：完全权限确认被取消时用它回滚单选 */
let lastPermission: ChatDefaults['permission'] = 'MANUAL';
const local = reactive<{
  defaultModel: string;
  defaultProvider: string;
  defaultReasoningEffort: ChatDefaults['reasoningEffort'];
  defaultPermission: ChatDefaults['permission'];
  mcpEnabled: boolean;
}>({
  defaultModel: chat.defaultModel,
  defaultProvider: chat.defaultProvider,
  defaultReasoningEffort: chat.defaultReasoningEffort,
  defaultPermission: chat.defaultPermission,
  mcpEnabled: true
});

watch(
  () => [chat.defaultModel, chat.defaultProvider, chat.defaultReasoningEffort, chat.defaultPermission] as const,
  () => {
    local.defaultModel = chat.defaultModel;
    local.defaultProvider = chat.defaultProvider;
    local.defaultReasoningEffort = chat.defaultReasoningEffort;
    local.defaultPermission = chat.defaultPermission;
    lastPermission = chat.defaultPermission;
  }
);

// 账号信息（内嵌 ProfileView 的逻辑，不跳路由）
const account = reactive({
  username: '',
  email: '',
  oldPwd: '',
  newPwd: '',
  confirmPwd: '',
  status: '',
  statusIsError: false,
  changing: false,
});

// 模型列表：后端 /api/models（available 取决于是否配了 provider 的 API Key）
// 后端没跑时返回空 → 前端兜底硬编码
const models = ref<ModelInfo[]>([]);
const modelsLoading = ref(false);

async function loadModels() {
  modelsLoading.value = true;
  try {
    models.value = await settingsApi.listModels();
  } catch {
    // 后端未就绪：保持空列表，界面会提示用户先添加 API Key
    models.value = [];
  } finally {
    modelsLoading.value = false;
  }
}

/** 旧版持久化的权限值（EXECUTE/WRITE）映射到新的「手动审批」档 */
function normalizePermission(p: string | undefined): ChatDefaults['permission'] {
  if (p === 'AUTO' || p === 'FULL' || p === 'READ_ONLY') return p;
  return 'MANUAL';
}

/** 默认模型为空或已失效时，自动选中第一个可用模型（只在界面与当前会话生效，不回写后端） */
function applyModelFallback() {
  const exists = models.value.some((m) => m.id === local.defaultModel);
  if (exists) return;
  const first = models.value.find((m) => m.available);
  if (!first) return;
  local.defaultModel = first.id;
  local.defaultProvider = first.provider;
  chat.defaultModel = first.id;
  chat.defaultProvider = first.provider;
}

/** 默认模型不支持推理强度时把默认档位收回「自动」，不给一个实际发不出去的默认值 */
function clampDefaultEffort() {
  const info = models.value.find((m) => m.id === local.defaultModel);
  if (info?.supportsReasoningEffort === false && local.defaultReasoningEffort !== 'AUTO') {
    local.defaultReasoningEffort = 'AUTO';
    chat.defaultReasoningEffort = 'AUTO';
  }
}

async function loadDefaults() {
  try {
    const d = await settingsApi.getDefaults();
    local.defaultModel = d.model;
    local.defaultProvider = d.provider ?? '';
    local.defaultReasoningEffort = d.reasoningEffort ?? 'AUTO';
    local.defaultPermission = normalizePermission(d.permission);
    lastPermission = local.defaultPermission;
    // 同步到 chatStore（新会话启动用 store 的 default 字段）
    chat.defaultModel = d.model;
    chat.defaultProvider = local.defaultProvider;
    chat.defaultReasoningEffort = local.defaultReasoningEffort;
    chat.defaultPermission = normalizePermission(d.permission);
  } catch { /* 静默，store 里的默认值已经够了 */ }
}

// MCP
const mcpStatus = ref<McpStatusResponse | null>(null);
const mcpLoading = ref(false);

// 初始化
onMounted(async () => {
  if (meta.has('MCP_READ')) loadMcp();
  await loadAccount();
  await Promise.all([loadDefaults(), loadModels()]);
  applyModelFallback();
  clampDefaultEffort();
});

async function loadMcp() {
  mcpLoading.value = true;
  try {
    const status = await mcpApi.getMcpStatus();
    mcpStatus.value = status;
    local.mcpEnabled = status.enabled;
  } catch { /* 静默 */ }
  finally { mcpLoading.value = false; }
}

async function loadAccount() {
  try {
    const me = await authApi.getMe();
    account.username = me.username || '';
    account.email = me.email || '';
  } catch { /* 静默 */ }
}

async function saveChatDefaults() {
  // 完全权限会跳过命令与写文件的审批；取消时把单选回滚到切换前的值
  if (local.defaultPermission === 'FULL' && lastPermission !== 'FULL'
      && !(await confirmFullPermission())) {
    local.defaultPermission = lastPermission;
    return;
  }
  // provider 以模型列表为准：用户换了默认模型，默认服务也应跟着换
  const provider = models.value.find((m) => m.id === local.defaultModel)?.provider
    ?? local.defaultProvider;
  local.defaultProvider = provider;
  chat.defaultModel = local.defaultModel;
  chat.defaultProvider = provider;
  chat.defaultReasoningEffort = local.defaultReasoningEffort;
  chat.defaultPermission = local.defaultPermission;
  lastPermission = local.defaultPermission;
  try {
    await settingsApi.updateDefaults({
      model: local.defaultModel,
      provider,
      reasoningEffort: local.defaultReasoningEffort,
      permission: local.defaultPermission,
    });
    ElMessage.success('默认值已保存');
  } catch {
    // 后端未就绪也不阻塞——store 里的值在当前会话已经生效
    ElMessage.success('默认值已保存（后端未就绪，当前会话已生效）');
  }
}

async function saveMcpEnabled() {
  try {
    await mcpApi.setMcpEnabled(local.mcpEnabled);
    ElMessage.success(local.mcpEnabled ? 'MCP 已启用' : 'MCP 已禁用');
  } catch {
    ElMessage.warning('保存失败，后端接口暂未就绪');
  }
}

function onAccountUpdate() {
  ElMessage.success('保存成功（演示）');
}

async function onPasswordChange() {
  if (!account.oldPwd || !account.newPwd) {
    account.status = '密码不能为空';
    account.statusIsError = true;
    return;
  }
  if (account.newPwd !== account.confirmPwd) {
    account.status = '两次输入不一致';
    account.statusIsError = true;
    return;
  }
  account.changing = true;
  try {
    const oldEnc = await encryptPassword(account.oldPwd);
    const newEnc = await encryptPassword(account.newPwd);
    await authApi.changePassword({ oldPassword: oldEnc, newPassword: newEnc });
    account.status = '修改成功，请重新登录';
    account.statusIsError = false;
    account.oldPwd = '';
    account.newPwd = '';
    account.confirmPwd = '';
    setTimeout(async () => {
      await auth.clearLocal();
      router.push('/login');
    }, 1500);
  } catch (e) {
    account.status = (e as Error).message;
    account.statusIsError = true;
  } finally {
    account.changing = false;
  }
}
</script>

<style scoped>
.settings-page {
  padding: 0;
  overflow-y: auto;
}

/* 内容区统一规范：最大宽度 720px、靠左对齐、内边距 32px */
.settings-content {
  width: 100%;
  max-width: 720px;
  padding: 32px;
  box-sizing: border-box;
}

.page-head { margin-bottom: 24px; }

.page-title {
  margin: 0 0 6px;
  font-size: var(--fs-xl);
  font-weight: 600;
  color: var(--text);
}

.page-desc {
  margin: 0;
  font-size: var(--fs-sm);
  color: var(--text-secondary);
  line-height: 1.6;
}

/* 简单设置项：左标签 + 说明，右控件（宽 ≥ 240px） */
.settings-group {
  display: flex;
  flex-direction: column;
}

.settings-row {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: var(--space-3);
  padding: 16px 0;
  border-top: 1px solid var(--border-subtle);
}

.settings-row:first-child { border-top: none; }

.settings-row-stack {
  flex-direction: column;
  align-items: stretch;
  gap: 10px;
}

.row-info { flex: 1; min-width: 0; }

.row-label {
  margin: 0;
  font-size: var(--fs-sm);
  font-weight: 600;
  color: var(--text);
}

.row-desc {
  margin: 4px 0 0;
  font-size: var(--fs-xs);
  color: var(--text-secondary);
  line-height: 1.5;
}

.row-control {
  flex-shrink: 0;
  width: 280px;
  min-width: 240px;
  max-width: 100%;
  display: flex;
  justify-content: flex-end;
}

.control-select { width: 100%; }

.option-sub {
  margin-left: 8px;
  font-size: var(--fs-xs);
  color: var(--text-tertiary);
}

/* 快捷键表格：只用分隔线，不套卡片边框 */
.shortcuts {
  width: 100%;
  border-collapse: collapse;
}

.shortcuts td {
  padding: 8px 0;
  border-top: 1px solid var(--border-subtle);
  font-size: var(--fs-sm);
  color: var(--text-secondary);
}

.shortcuts tr:first-child td { border-top: none; }

.shortcuts td:first-child {
  width: 200px;
  font-family: var(--font-mono);
}

kbd {
  display: inline-block;
  padding: 1px 6px;
  margin: 0 1px;
  font-family: inherit;
  font-size: var(--fs-xs);
  color: var(--text);
  background: var(--surface-2);
  border: 1px solid var(--border);
  border-radius: var(--radius-xs);
}

.page-loading {
  padding: 24px 0;
  text-align: center;
  color: var(--text-tertiary);
  font-size: var(--fs-sm);
}

.page-empty {
  margin: 12px 0 0;
  font-size: var(--fs-sm);
  color: var(--text-secondary);
}

/* 外观：主题预览 */
.theme-options {
  display: flex;
  gap: var(--space-3);
}

.theme-preview {
  display: flex;
  flex-direction: column;
  align-items: center;
  gap: 6px;
  padding: 8px;
  border: 2px solid transparent;
  border-radius: var(--radius-md);
  background: transparent;
  cursor: pointer;
  font-family: inherit;
  font-size: var(--fs-xs);
  color: var(--text-secondary);
  transition: background var(--dur-fast), border-color var(--dur-fast), color var(--dur-fast);
}

.theme-preview:hover { background: var(--surface-hover); }
.theme-preview.active { border-color: var(--primary); color: var(--primary); }

/* 主题缩略图是固定配色的示意图，不随当前主题变化 */
.preview-light {
  width: 48px;
  height: 32px;
  border-radius: var(--radius-sm);
  background: linear-gradient(135deg, #fff, #e5e7eb);
  border: 1px solid #d1d5db;
}

.preview-dark {
  width: 48px;
  height: 32px;
  border-radius: var(--radius-sm);
  background: linear-gradient(135deg, #1f2937, #111827);
  border: 1px solid #374151;
}

/* 字号滑块：拖动即时生效，右侧显示当前 px 值 */
.font-size-row {
  display: flex;
  align-items: center;
  gap: var(--space-3);
  width: 100%;
}

.font-size-slider { flex: 1; min-width: 0; }

.font-size-value {
  min-width: 44px;
  text-align: right;
  font-size: var(--fs-sm);
  color: var(--text-secondary);
  font-variant-numeric: tabular-nums;
}

/* 关于 */
.about-row {
  display: flex;
  align-items: center;
  justify-content: space-between;
  padding: 16px 0;
  border-top: 1px solid var(--border-subtle);
  font-size: var(--fs-sm);
}

.about-row:first-child { border-top: none; }
.about-label { color: var(--text-secondary); }
.about-value { color: var(--text); font-variant-numeric: tabular-nums; }

/* 高级诊断：默认收起，避免把排障数据摊给普通用户 */
.advanced { border-top: 1px solid var(--border-subtle); }

.advanced-toggle {
  display: flex;
  align-items: center;
  gap: 8px;
  width: 100%;
  padding: 16px 0;
  border: none;
  background: none;
  color: var(--text);
  font-family: inherit;
  font-size: var(--fs-sm);
  font-weight: 600;
  text-align: left;
  cursor: pointer;
}

.advanced-title { flex-shrink: 0; }

.advanced-desc {
  font-size: var(--fs-xs);
  font-weight: 400;
  color: var(--text-tertiary);
}

.advanced-action {
  margin-left: auto;
  font-size: var(--fs-xs);
  font-weight: 400;
  color: var(--text-secondary);
}

.advanced-body { padding: 0 0 16px; }

.advanced-checkbox {
  display: flex;
  align-items: center;
  gap: 6px;
  padding: 8px 0 12px;
  font-size: var(--fs-xs);
  color: var(--text-secondary);
  cursor: pointer;
}

@media (max-width: 767px) {
  .settings-content { padding: 20px 16px; }
  .settings-row { flex-direction: column; align-items: stretch; }
  .row-control { width: 100%; min-width: 0; justify-content: flex-start; }
  .shortcuts td:first-child { width: 150px; }
}
</style>
