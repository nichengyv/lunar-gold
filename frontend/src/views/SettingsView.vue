<template>
  <div class="page settings-page">
    <div class="settings-layout">
      <!-- 左侧 tab 导航 -->
      <nav class="settings-nav">
        <button
          v-for="tab in tabs"
          :key="tab.id"
          class="nav-item"
          :class="{ active: activeTab === tab.id }"
          @click="activeTab = tab.id"
        >
          <Icon :name="tab.icon" :size="15" />
          <span>{{ tab.label }}</span>
        </button>
        <div class="nav-spacer"></div>
        <div class="nav-version">Lunar Gold {{ displayVersion }}</div>
      </nav>

      <!-- 右侧内容区 -->
      <div class="settings-content">

        <!-- ============ tab: 对话默认 ============ -->
        <template v-if="activeTab === 'chat'">
          <div class="section">
            <h2 class="section-title">对话默认</h2>
            <p class="section-desc">新会话启动时使用的默认参数，不影响已有会话</p>

            <div class="card">
              <h3><Icon name="cpu" :size="15" /> 默认模型</h3>
              <el-select
                v-model="local.defaultModel"
                class="full-width"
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

            <div class="card">
              <h3><Icon name="sparkles" :size="15" /> 默认推理强度</h3>
              <el-radio-group v-model="local.defaultReasoningEffort" @change="saveChatDefaults">
                <el-radio
                  v-for="opt in REASONING_EFFORT_OPTIONS"
                  :key="opt.value"
                  :value="opt.value"
                >{{ opt.label }}</el-radio>
              </el-radio-group>
              <p class="hint">
                推理强度会作为模型原生参数随请求发送；模型不支持时只能使用「自动」。
                该选项只表示请求模型使用相应强度，不保证高档一定得到更好结果。
              </p>
            </div>

            <div class="card">
              <h3><Icon name="shield" :size="15" /> 默认工作权限</h3>
              <el-radio-group v-model="local.defaultPermission" @change="saveChatDefaults">
                <el-radio value="MANUAL">手动审批</el-radio>
                <el-radio value="AUTO">自动审批</el-radio>
                <el-radio value="FULL">完全权限</el-radio>
              </el-radio-group>
              <p class="hint">项目级默认权限优先于此处——如果在某个工作区设置过默认权限，新项目还是会继承那个值</p>
            </div>

            <div class="card">
              <h3><Icon name="terminal" :size="15" /> 命令执行</h3>
              <p class="hint">
                允许列表决定 Agent 能执行哪些命令，留空使用内置默认；拒绝列表始终优先，内置拒绝项不可删除。
                {{ commandSettings.shellMode ? '当前由系统 shell 解释命令，管道、串联与内联脚本可用。' : '' }}
              </p>
              <p class="hint">允许列表（每行一条）</p>
              <el-input
                v-model="commandSettings.allow"
                type="textarea"
                :rows="5"
                placeholder="例如：&#10;npm *&#10;git status"
              />
              <p class="hint" style="margin-top:10px">拒绝列表（每行一条，优先级高于允许列表）</p>
              <el-input
                v-model="commandSettings.deny"
                type="textarea"
                :rows="3"
                placeholder="例如：npm publish"
              />
              <p class="hint">
                内置拒绝项：{{ commandSettings.builtinDeny.join('、') || '加载中…' }}
              </p>
              <el-button type="primary" :loading="commandSaving" @click="saveCommandSettings">
                保存命令规则
              </el-button>
            </div>

            <div class="card">
              <h3><Icon name="keyboard" :size="15" /> 快捷键</h3>
              <table class="shortcuts">
                <tbody>
                  <tr><td><kbd>Ctrl</kbd>/<kbd>Cmd</kbd> + <kbd>K</kbd></td><td>聚焦输入框</td></tr>
                  <tr><td><kbd>Esc</kbd> × 2</td><td>停止生成（500ms 内连按两次）</td></tr>
                  <tr><td><kbd>/</kbd></td><td>打开命令面板</td></tr>
                  <tr><td><kbd>@</kbd></td><td>打开引用面板（文件/资料/会话）</td></tr>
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
          <div class="section keys-section">
            <h2 class="section-title">模型服务</h2>
            <p class="section-desc">配置 API Key，保存后新对话即可使用对应模型</p>
            <KeysView />
          </div>
        </template>

        <!-- ============ tab: Agent 指令 ============ -->
        <template v-else-if="activeTab === 'rules'">
          <div class="section">
            <h2 class="section-title">Agent 指令</h2>
            <div class="card">
              <RulesPanel />
            </div>
          </div>
        </template>

        <!-- ============ tab: MCP / 扩展工具 ============ -->
        <template v-else-if="activeTab === 'mcp'">
          <div class="section">
            <h2 class="section-title">扩展工具</h2>
            <p class="section-desc">
              Lunar Gold 内置了文件读写、命令执行、代码编辑等工具链。扩展工具可以接入更多外部能力，
              让 Agent 能做普通聊天机器人做不到的事。
            </p>

            <div class="card">
              <div class="mcp-header">
                <h3><Icon name="plug" :size="15" /> 启用扩展工具</h3>
                <el-switch
                  v-model="local.mcpEnabled"
                  @change="saveMcpEnabled"
                  :disabled="mcpLoading"
                />
              </div>
              <p class="hint">
                关掉后 Agent 只能使用内置工具（读写文件、跑命令、编辑代码、搜索）。
                打开后会根据可用的扩展工具增加更多能力——通常保持开启即可。
              </p>
              <div v-if="mcpLoading" class="loading">加载中…</div>
            </div>

            <div class="card">
              <McpServersPanel v-if="meta.has('MCP_READ')" />
              <p v-else class="hint">当前部署模式不支持 MCP server 管理。</p>
            </div>
          </div>
        </template>

        <!-- ============ tab: 外观 ============ -->
        <template v-else-if="activeTab === 'appearance'">
          <div class="section">
            <h2 class="section-title">外观</h2>
            <p class="section-desc">自定义界面主题和字体大小</p>

            <div class="card">
              <h3><Icon name="palette" :size="15" /> 主题</h3>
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

            <div class="card">
              <h3><Icon name="type" :size="15" /> 字体大小</h3>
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
              <p class="hint">仅作用于会话内容（用户提问与模型回答），界面其余部分不受影响；范围 12–18px，默认 14px</p>
            </div>

            <div class="card">
              <h3><Icon name="menu" :size="15" /> 消息密度</h3>
              <el-radio-group
                v-model="theme.density"
                aria-label="消息密度"
                @change="theme.setDensity(theme.density)"
              >
                <el-radio value="comfortable">舒适</el-radio>
                <el-radio value="compact">紧凑</el-radio>
              </el-radio-group>
              <p class="hint">紧凑档缩小工具调用行与表格内边距，一屏能看到更多步骤</p>
            </div>

            <div class="card">
              <h3><Icon name="sparkles" :size="15" /> 减少动效</h3>
              <el-switch
                v-model="theme.reduceMotion"
                aria-label="减少动效"
                active-text="开启"
                inactive-text="关闭"
                @change="theme.setReduceMotion(theme.reduceMotion)"
              />
              <p class="hint">默认跟随系统设置；开启后关闭过渡动画与平滑滚动，减少视觉干扰</p>
            </div>
          </div>
        </template>

        <!-- ============ tab: 账号安全（内嵌，不跳路由） ============ -->
        <template v-else-if="activeTab === 'account'">
          <div class="section">
            <h2 class="section-title">账号安全</h2>
            <p class="section-desc">管理个人信息和登录密码</p>

            <div class="card">
              <h3><Icon name="user" :size="15" /> 个人信息</h3>
              <div class="form-row">
                <label>用户名</label>
                <input v-model="account.username" type="text" readonly>
              </div>
              <div class="form-row">
                <label>邮箱</label>
                <input v-model="account.email" type="email">
              </div>
              <button class="btn-small btn-small-primary" @click="onAccountUpdate">保存修改</button>
            </div>

            <div class="card">
              <h3><Icon name="lock" :size="15" /> 修改密码</h3>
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
              <button class="btn-small btn-small-primary" :disabled="account.changing" @click="onPasswordChange">
                更新密码
              </button>
              <span class="status-text" :class="{ error: account.statusIsError }">{{ account.status }}</span>
            </div>
          </div>
        </template>

        <!-- ============ tab: 应用信息 ============ -->
        <template v-else-if="activeTab === 'about'">
          <div class="section">
            <h2 class="section-title">应用信息</h2>
            <p class="section-desc">查看当前应用版本</p>

            <div class="card">
              <h3><Icon name="info" :size="15" /> Lunar Gold</h3>
              <div class="about-row">
                <span class="about-label">应用版本</span>
                <span class="about-value">{{ displayVersion }}</span>
              </div>
            </div>

            <div class="card advanced-card">
              <button class="advanced-toggle" :aria-expanded="advancedOpen" @click="advancedOpen = !advancedOpen">
                <Icon name="alert" :size="15" />
                <span>高级诊断</span>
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
  </div>
</template>

<script setup lang="ts">
import { computed, onMounted, reactive, ref, watch } from 'vue';
import { useRouter } from 'vue-router';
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
import McpServersPanel from '../components/McpServersPanel.vue';
import ExperienceDiagnosticsPanel from '../components/ExperienceDiagnosticsPanel.vue';
import MetricsPanel from '../components/MetricsPanel.vue';
import KeysView from './KeysView.vue';
import Icon from '../components/Icon.vue';
import type { ModelInfo, ChatDefaults } from '../api/settings';
import { REASONING_EFFORT_OPTIONS } from '../types/chat';
import type { McpStatusResponse } from '../api/mcp';

const router = useRouter();
const chat = useChatStore();
const theme = useThemeStore();
const auth = useAuthStore();
const meta = useMetaStore();

const displayVersion = computed(() => {
  if (meta.mode === 'DESKTOP') return meta.desktopAppVersion || meta.info?.version || '—';
  return meta.info?.version || '—';
});

const BASE_TABS = [
  { id: 'chat', label: '对话默认', icon: 'cpu' },
  { id: 'models', label: '模型服务', icon: 'key' },
  { id: 'rules', label: 'Agent 指令', icon: 'file-text' },
  { id: 'mcp', label: '插件管理', icon: 'cpu' },
  { id: 'appearance', label: '外观', icon: 'palette' },
  { id: 'account', label: '账号安全', icon: 'user' },
  { id: 'about', label: '应用信息', icon: 'info' },
] as const;

/**
 * 能力决定 tab 可见性：
 * - MCP 只在桌面端注册，网页端不展示；
 * - 桌面端是本地单用户，没有账号/密码概念，隐藏账号安全。
 */
const tabs = computed(() =>
  BASE_TABS.filter((tab) => {
    if (tab.id === 'mcp') return meta.has('MCP_READ');
    if (tab.id === 'account') return meta.mode !== 'DESKTOP';
    return true;
  })
);

type TabId = typeof BASE_TABS[number]['id'];
const activeTab = ref<TabId>('chat');

// meta 晚于首次渲染返回时 tab 会变少，避免停在被隐藏的 tab 上出现空白
watch(tabs, (list) => {
  if (!list.some((tab) => tab.id === activeTab.value)) {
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

// 命令执行规则：允许/拒绝列表（docs/COMMAND_SHELL_MODE_PLAN.md P1-4）
const commandSaving = ref(false);
const commandSettings = reactive({
  allow: '',
  deny: '',
  shellMode: false,
  mode: '',
  shellType: '',
  defaultAllow: [] as string[],
  builtinDeny: [] as string[],
});

function applyCommandState(state: settingsApi.CommandSettings) {
  commandSettings.allow = state.allow ?? '';
  commandSettings.deny = state.deny ?? '';
  commandSettings.shellMode = state.shellMode;
  commandSettings.mode = state.mode;
  commandSettings.shellType = state.shellType;
  commandSettings.defaultAllow = state.defaultAllow ?? [];
  commandSettings.builtinDeny = state.builtinDeny ?? [];
}

async function loadCommandSettings() {
  try {
    applyCommandState(await settingsApi.getCommandSettings());
  } catch { /* 静默：后端未就绪时保持空列表 */ }
}

async function saveCommandSettings() {
  commandSaving.value = true;
  try {
    applyCommandState(await settingsApi.updateCommandSettings({
      allow: commandSettings.allow,
      deny: commandSettings.deny,
    }));
    ElMessage.success('命令执行规则已保存，下一轮对话生效');
  } catch (e) {
    ElMessage.error(e instanceof Error && e.message ? e.message : '命令规则保存失败');
  } finally {
    commandSaving.value = false;
  }
}

// 初始化
onMounted(async () => {
  if (meta.has('MCP_READ')) loadMcp();
  await loadAccount();
  await Promise.all([loadDefaults(), loadModels(), loadCommandSettings()]);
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
.settings-page { padding: 0; }

.settings-layout {
  display: flex;
  min-height: 100%;
  max-width: 1000px;
}

/* 左侧 tab 导航 */
.settings-nav {
  width: 200px;
  flex-shrink: 0;
  border-right: 1px solid var(--border);
  padding: 16px 8px;
  display: flex;
  flex-direction: column;
  gap: 2px;
  background: var(--surface);
}

.nav-item {
  display: flex;
  align-items: center;
  gap: 10px;
  padding: 8px 12px;
  border-radius: 8px;
  border: none;
  background: transparent;
  color: var(--text-secondary);
  font-size: 13px;
  font-family: inherit;
  cursor: pointer;
  text-align: left;
  transition: all 0.15s;
}

.nav-item:hover {
  background: var(--surface-hover);
  color: var(--text);
}

.nav-item.active {
  background: color-mix(in srgb, var(--primary) 12%, transparent);
  color: var(--primary);
  font-weight: 600;
}

.nav-spacer { flex: 1; }

.nav-version {
  font-size: 11px;
  color: var(--text-tertiary);
  padding: 4px 12px;
}

/* 右侧内容区 */
.settings-content {
  flex: 1;
  padding: 24px 28px;
  overflow-y: auto;
}

.section {
  max-width: 720px;
}

/* 模型服务直接复用 KeysView：去掉它页面级的内边距/滚动，避免在设置页里出现双层容器 */
.keys-section {
  max-width: none;
}
.keys-section :deep(.page) {
  padding: 0;
  overflow: visible;
  min-height: auto;
  animation: none;
}

.section-title {
  font-size: 18px;
  font-weight: 700;
  margin: 0 0 4px;
}

.section-desc {
  font-size: 13px;
  color: var(--text-secondary);
  margin: 0 0 20px;
  line-height: 1.6;
}

.card {
  background: var(--surface);
  border: 1px solid var(--border);
  border-radius: 10px;
  padding: 18px 20px;
  margin-bottom: 14px;
}

.card h3 {
  display: flex;
  align-items: center;
  gap: 8px;
  font-size: 13px;
  font-weight: 600;
  margin: 0 0 12px;
  color: var(--text-primary);
}

.card-head {
  display: flex;
  justify-content: space-between;
  align-items: center;
  margin-bottom: 12px;
}

/* 高级诊断：默认收起，避免把排障数据摊给普通用户 */
.advanced-card { padding: 0; overflow: hidden; }
.advanced-toggle {
  display: flex;
  align-items: center;
  gap: 8px;
  width: 100%;
  padding: 14px 20px;
  border: none;
  background: none;
  color: var(--text-primary);
  font-size: 13px;
  font-weight: 600;
  text-align: left;
  cursor: pointer;
}
.advanced-toggle:hover { background: var(--surface-2); }
.advanced-desc { font-size: 12px; font-weight: 400; color: var(--text-tertiary); }
.advanced-action { margin-left: auto; font-size: 12px; font-weight: 400; color: var(--text-secondary); }
.advanced-body { padding: 0 20px 18px; border-top: 1px solid var(--border); }
.advanced-checkbox {
  display: flex;
  align-items: center;
  gap: 6px;
  padding: 12px 0;
  font-size: 12px;
  color: var(--text-secondary);
  cursor: pointer;
}

.card-head h3 { margin: 0; }

.full-width { width: 100%; }

.hint {
  font-size: 11px;
  color: var(--text-tertiary);
  margin: 8px 0 0;
  line-height: 1.5;
}

/* 快捷键表格 */
.shortcuts {
  width: 100%;
  border-collapse: collapse;
}

.shortcuts td {
  padding: 6px 0;
  font-size: 12px;
  color: var(--text-secondary);
}

.shortcuts td:first-child {
  width: 180px;
  font-family: monospace;
}

kbd {
  display: inline-block;
  padding: 1px 6px;
  font-size: 11px;
  font-family: inherit;
  background: var(--surface-2);
  border: 1px solid var(--border);
  border-radius: 4px;
  color: var(--text-primary);
  margin: 0 1px;
}

.option-sub {
  color: var(--text-tertiary);
  margin-left: 8px;
  font-size: 11px;
}

/* MCP */
.mcp-header {
  display: flex;
  justify-content: space-between;
  align-items: center;
}

.mcp-header h3 { margin: 0; }

.refresh-btn {
  display: flex;
  align-items: center;
  gap: 4px;
  padding: 4px 10px;
  border: 1px solid var(--border);
  border-radius: 6px;
  background: transparent;
  color: var(--text-secondary);
  font-size: 12px;
  cursor: pointer;
}
.refresh-btn:hover { background: var(--surface-hover); color: var(--text); }

.mcp-list { display: flex; flex-direction: column; gap: 10px; }

.mcp-item {
  display: flex;
  align-items: flex-start;
  gap: 10px;
  padding: 10px 12px;
  border-radius: 8px;
  background: var(--surface-2);
}

.mcp-info { flex: 1; min-width: 0; }
.mcp-name { font-weight: 600; font-size: 13px; }
.mcp-status-text { font-size: 11px; color: var(--text-secondary); margin-top: 2px; }
.fail-count { color: var(--warning); }
.mcp-error { font-size: 11px; color: var(--danger); margin-top: 4px; width: 100%; }

.mcp-dot {
  width: 8px; height: 8px; border-radius: 50%; margin-top: 6px; flex-shrink: 0;
}
.mcp-dot.mcp-up { background: var(--success); }
.mcp-dot.mcp-down { background: var(--danger); }
.mcp-dot.mcp-unknown { background: var(--warning); }

.loading, .empty {
  text-align: center;
  padding: 24px;
  color: var(--text-tertiary);
}
.empty p { margin: 6px 0 0; font-size: 13px; color: var(--text-secondary); }
.empty .hint { margin-top: 4px; }

/* 外观：主题预览 */
.theme-options {
  display: flex;
  gap: 12px;
}

/* 字号滑块：拖动即时生效，右侧显示当前 px 值 */
.font-size-row {
  display: flex;
  align-items: center;
  gap: 14px;
}

.font-size-slider {
  flex: 1;
  max-width: 320px;
}

.font-size-value {
  min-width: 44px;
  font-size: 13px;
  color: var(--text-secondary);
  font-variant-numeric: tabular-nums;
}

.theme-preview {
  display: flex;
  flex-direction: column;
  align-items: center;
  gap: 6px;
  padding: 12px;
  border: 2px solid transparent;
  border-radius: 10px;
  background: transparent;
  cursor: pointer;
  font-size: 12px;
  color: var(--text-secondary);
  transition: all 0.15s;
}

.theme-preview:hover { background: var(--surface-hover); }
.theme-preview.active { border-color: var(--primary); color: var(--primary); }

.preview-light {
  width: 48px; height: 32px; border-radius: 6px;
  background: linear-gradient(135deg, #fff, #e5e7eb);
  border: 1px solid #d1d5db;
}
.preview-dark {
  width: 48px; height: 32px; border-radius: 6px;
  background: linear-gradient(135deg, #1f2937, #111827);
  border: 1px solid #374151;
}

/* 关于 */
.about-row {
  display: flex;
  justify-content: space-between;
  padding: 6px 0;
  font-size: 13px;
}
.about-label { color: var(--text-secondary); }
.about-value { color: var(--text-primary); }

.status-dot {
  display: inline-block;
  width: 8px; height: 8px; border-radius: 50%;
  margin-right: 4px;
  vertical-align: middle;
}
.status-dot.up { background: var(--success); }
.status-dot.down { background: var(--danger); }
</style>
