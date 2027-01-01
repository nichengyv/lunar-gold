<template>
  <div class="keys-page">
    <section class="keys-block">
      <div class="block-head">
        <h3 class="block-title">已配置的 Key</h3>
        <span v-if="keys.length" class="count-badge">{{ keys.length }} 个</span>
      </div>

      <div v-if="loadError" class="inline-alert is-error">加载失败：{{ loadError }}</div>
      <div v-else-if="keys.length === 0" class="keys-empty">
        <p class="keys-empty-title">还没有配置 API Key</p>
        <p class="keys-empty-desc">在下方添加第一个模型服务。DeepSeek、硅基流动等内置服务只需粘贴 Key。</p>
      </div>
      <ul v-else class="key-list">
        <li v-for="k in keys" :key="k.id" class="key-item">
          <div class="key-row">
            <span class="key-provider">{{ k.provider }}</span>
            <div class="key-meta">
              <div class="key-meta-main">
                <span class="key-alias">{{ k.alias || k.provider }}</span>
                <span
                  v-if="customModelList(k.customModels).length"
                  class="key-custom-tag"
                  :title="customModelList(k.customModels).join('\n')"
                >自定义 {{ customModelList(k.customModels).length }} 个</span>
              </div>
              <span class="key-url" :title="k.baseUrl || '内置地址'">{{ k.baseUrl || '内置地址' }}</span>
            </div>
            <span class="key-time">{{ formatDateTime(k.createTime) }}</span>
            <div class="key-actions">
              <el-button
                size="small"
                :loading="testingId === k.id"
                :disabled="testingId !== null || deletingId !== null"
                @click="onTestSaved(k)"
              >测试连接</el-button>
              <el-button
                size="small"
                type="danger"
                text
                :loading="deletingId === k.id"
                :disabled="testingId !== null || deletingId !== null"
                @click="onDelete(k.id)"
              >删除</el-button>
            </div>
          </div>
          <div
            v-if="rowFeedback && rowFeedback.id === k.id"
            class="inline-alert key-feedback"
            :class="rowFeedback.error ? 'is-error' : 'is-success'"
          >{{ rowFeedback.text }}</div>
        </li>
      </ul>
    </section>

    <section ref="formEl" class="keys-block">
      <h3 class="block-title">添加新 Key</h3>
      <div class="key-form">
        <div class="key-row-field">
          <div class="field-info">
            <label class="field-label" for="key-provider">服务商</label>
          </div>
          <div class="field-control field-control-short">
            <el-select
              id="key-provider"
              v-model="provider"
              filterable
              allow-create
              default-first-option
              class="full-width"
              placeholder="选择服务商"
            >
              <el-option v-for="p in providerOptions" :key="p" :label="p" :value="p" />
            </el-select>
          </div>
        </div>

        <div class="key-row-field">
          <div class="field-info">
            <label class="field-label" for="key-api-key">API Key</label>
          </div>
          <div class="field-control">
            <el-input
              id="key-api-key"
              v-model.trim="apiKey"
              type="password"
              show-password
              placeholder="sk-..."
              autocomplete="off"
            />
          </div>
        </div>

        <div class="key-row-field">
          <div class="field-info">
            <label class="field-label" for="key-base-url">
              Base URL <span class="optional">可选</span>
              <span
                class="info-tip"
                title="代理网关 / 私有化部署 / 任意 OpenAI 兼容服务填这里；必须包含版本路径前缀（如 /v1 或 /api/paas/v4），不会自动补全；DeepSeek 等内置厂商可留空。"
              >?</span>
            </label>
            <p class="field-hint">必须包含 /v1 等版本前缀，不会自动补全</p>
          </div>
          <div class="field-control">
            <el-input
              id="key-base-url"
              v-model.trim="baseUrl"
              type="text"
              placeholder="https://api.example.com/v1"
            />
          </div>
        </div>

        <div class="key-row-field">
          <div class="field-info">
            <label class="field-label" for="key-custom-models">自定义模型 ID <span class="optional">可选</span></label>
            <p class="field-hint">上游不提供 /models 时手动填写，会与自动拉取的列表合并去重</p>
          </div>
          <div class="field-control">
            <el-select
              id="key-custom-models"
              v-model="customModels"
              multiple
              filterable
              allow-create
              default-first-option
              class="full-width"
              placeholder="输入模型 ID 后回车"
            />
          </div>
        </div>

        <div class="key-row-field">
          <div class="field-info">
            <label class="field-label" for="key-alias">别名 <span class="optional">可选</span></label>
          </div>
          <div class="field-control field-control-short">
            <el-input v-model.trim="alias" id="key-alias" type="text" placeholder="例如：个人账号 / 公司代理" />
          </div>
        </div>

        <div class="form-actions">
          <el-button :loading="testing" :disabled="saving" @click="onTest">测试连接</el-button>
          <el-button type="primary" :loading="saving" :disabled="testing" @click="onSave">保存 Key</el-button>
          <span v-if="status" class="form-status" :class="{ 'is-error': statusIsError }">{{ status }}</span>
        </div>
      </div>
    </section>

    <section class="keys-block">
      <div class="block-head">
        <div>
          <h3 class="block-title">联网搜索</h3>
          <p class="block-desc">使用 Tavily 检索最新信息，默认关闭</p>
        </div>
        <el-switch
          v-model="webSearchEnabled"
          :disabled="!webSearch.keyConfigured || webSearchLoading"
          :loading="webSearchLoading"
          @change="onToggleWebSearch"
        />
      </div>
      <div class="web-search-status" :class="{ 'is-ready': webSearch.ready }">{{ webSearchStatus }}</div>
      <div class="web-search-actions">
        <a href="https://app.tavily.com" target="_blank" rel="noopener">获取 Tavily Key</a>
        <button v-if="!webSearch.keyConfigured" class="link-btn" @click="focusTavily">去添加</button>
      </div>
    </section>
  </div>
</template>

<script setup lang="ts">
import { computed, nextTick, onMounted, ref } from 'vue';
import { ElMessage, ElMessageBox } from 'element-plus';
import * as keysApi from '../api/keys';
import * as settingsApi from '../api/settings';
import type { WebSearchState } from '../api/settings';
import type { KeyInfo } from '../types/api';
import { formatDateTime } from '../utils/format';

const keys = ref<KeyInfo[]>([]);
const loadError = ref('');
const formEl = ref<HTMLElement | null>(null);
const provider = ref('DEEPSEEK');
const baseUrl = ref('');
const customModels = ref<string[]>([]);
/** provider 建议来自后端内置目录，避免前后端各维护一份名单 */
const providerOptions = ref<string[]>(['DEEPSEEK', 'SILICONFLOW', 'OPENAI', 'ANTHROPIC', 'OLLAMA', 'TAVILY']);
const apiKey = ref('');
const alias = ref('');
const status = ref('');
const statusIsError = ref(false);
const saving = ref(false);
const testing = ref(false);
const testingId = ref<number | null>(null);
const deletingId = ref<number | null>(null);
const rowFeedback = ref<{ id: number; text: string; error: boolean } | null>(null);
const webSearch = ref<WebSearchState>({ enabled: false, keyConfigured: false, ready: false });
const webSearchEnabled = ref(false);
const webSearchLoading = ref(false);

const webSearchStatus = computed(() => {
  if (!webSearch.value.keyConfigured) {
    return '未配置 Tavily Key，联网不可用';
  }
  if (webSearch.value.ready) {
    return '已开启：模型可在需要时联网检索';
  }
  return '已配置 Key，开启后生效';
});

onMounted(async () => {
  await Promise.all([loadKeys(), loadWebSearch(), loadProviders()]);
});

async function loadProviders() {
  try {
    const list = await settingsApi.listProviders();
    if (list.length > 0) providerOptions.value = list.map((p) => p.provider);
  } catch {
    // 目录接口不可用时沿用内置名单，不阻塞 Key 管理
  }
}

async function loadKeys() {
  try {
    keys.value = await keysApi.listKeys();
    loadError.value = '';
  } catch (e) {
    loadError.value = describeError(e);
  }
}

async function loadWebSearch() {
  try {
    webSearch.value = await settingsApi.getWebSearch();
    webSearchEnabled.value = webSearch.value.enabled && webSearch.value.keyConfigured;
  } catch {
    // 设置接口不可用时不阻塞 Key 管理
  }
}

async function onToggleWebSearch(value: string | number | boolean) {
  const enabled = Boolean(value);
  webSearchLoading.value = true;
  try {
    webSearch.value = await settingsApi.updateWebSearch(enabled);
    webSearchEnabled.value = webSearch.value.enabled && webSearch.value.keyConfigured;
    ElMessage.success(webSearch.value.ready ? '已开启联网搜索' : '已关闭联网搜索');
  } catch (e) {
    webSearchEnabled.value = !enabled;
    ElMessage.error(describeError(e));
  } finally {
    webSearchLoading.value = false;
  }
}

async function focusTavily() {
  provider.value = 'TAVILY';
  await nextTick();
  formEl.value?.scrollIntoView({ block: 'center', behavior: 'smooth' });
  document.getElementById('key-api-key')?.focus();
}

/** 解析列表行的自定义模型字段；缺省/空值按未配置处理 */
function customModelList(raw?: string | null): string[] {
  if (!raw) return [];
  return raw
    .split(/[,，\r\n]+/)
    .map((item) => item.trim())
    .filter(Boolean);
}

/** 把后端/网络错误整理成用户能直接照做的说明 */
function describeError(e: unknown): string {
  const msg = e instanceof Error ? e.message : String(e);
  if (/Network Error|Failed to fetch|ECONNREFUSED/i.test(msg)) {
    return '连接失败：无法访问该服务，请检查网络与 Base URL 是否正确';
  }
  if (/timeout/i.test(msg)) {
    return '连接超时：请检查网络或稍后重试';
  }
  return msg || '请求失败，请稍后重试';
}

function setStatus(msg: string, isError = false) {
  status.value = msg;
  statusIsError.value = isError;
}

async function onSave() {
  if (!apiKey.value) {
    setStatus('Key 不能为空', true);
    return;
  }
  saving.value = true;
  try {
    await keysApi.saveKey({
      provider: provider.value,
      apiKey: apiKey.value,
      alias: alias.value || provider.value,
      baseUrl: baseUrl.value || undefined,
      customModels: customModels.value.length ? customModels.value.join(',') : undefined
    });
    setStatus('保存成功，已加入上方列表');
    apiKey.value = '';
    alias.value = '';
    baseUrl.value = '';
    customModels.value = [];
    await Promise.all([loadKeys(), loadWebSearch()]);
  } catch (e) {
    setStatus(describeError(e), true);
  } finally {
    saving.value = false;
  }
}

async function onTest() {
  if (!apiKey.value) {
    setStatus('Key 不能为空', true);
    return;
  }
  setStatus('正在测试连接…');
  testing.value = true;
  try {
    await keysApi.testKey({ provider: provider.value, apiKey: apiKey.value, baseUrl: baseUrl.value || undefined });
    setStatus('连接成功，Key 可用');
  } catch (e) {
    setStatus(describeError(e), true);
  } finally {
    testing.value = false;
  }
}

async function onTestSaved(k: KeyInfo) {
  testingId.value = k.id;
  rowFeedback.value = null;
  try {
    await keysApi.testSavedKey(k.id);
    rowFeedback.value = { id: k.id, text: '连接成功，Key 可用', error: false };
  } catch (e) {
    rowFeedback.value = { id: k.id, text: describeError(e), error: true };
  } finally {
    testingId.value = null;
  }
}

async function onDelete(id: number) {
  try {
    await ElMessageBox.confirm('确定删除该 Key？', '提示', { type: 'warning' });
  } catch {
    return;
  }
  deletingId.value = id;
  if (rowFeedback.value?.id === id) rowFeedback.value = null;
  try {
    await keysApi.deleteKey(id);
    await Promise.all([loadKeys(), loadWebSearch()]);
  } catch (e) {
    ElMessage.error('删除失败: ' + describeError(e));
  } finally {
    deletingId.value = null;
  }
}
</script>

<style scoped>
.keys-page {
  width: 100%;
  display: flex;
  flex-direction: column;
}

/* 分区之间只用分隔线，不套卡片边框 */
.keys-block {
  padding: 20px 0;
  border-top: 1px solid var(--border-subtle);
}

.keys-block:first-child {
  padding-top: 0;
  border-top: none;
}

.block-head {
  display: flex;
  align-items: flex-start;
  justify-content: space-between;
  gap: var(--space-3);
  margin-bottom: 12px;
}

.block-title {
  margin: 0;
  font-size: var(--fs-sm);
  font-weight: 600;
  color: var(--text);
}

.block-desc {
  margin: 4px 0 0;
  font-size: var(--fs-xs);
  color: var(--text-secondary);
  line-height: 1.5;
}

.count-badge {
  flex-shrink: 0;
  padding: 1px 8px;
  border-radius: var(--radius-pill);
  background: var(--surface-2);
  border: 1px solid var(--border-subtle);
  color: var(--text-secondary);
  font-size: var(--fs-xs);
}

.keys-empty { padding: 4px 0; }

.keys-empty-title {
  margin: 0;
  font-size: var(--fs-sm);
  font-weight: 600;
  color: var(--text);
}

.keys-empty-desc {
  margin: 4px 0 0;
  font-size: var(--fs-xs);
  color: var(--text-secondary);
  line-height: 1.5;
}

/* API Key 分隔线列表：行间只用细线分隔，不再每项套一个框 */
.key-list {
  list-style: none;
  margin: 0;
  padding: 0;
}

.key-item {
  border-top: 1px solid var(--border-subtle);
}

.key-item:first-child { border-top: none; }

.key-row {
  display: flex;
  align-items: center;
  gap: 12px;
  padding: 10px 0;
}

.key-provider {
  flex-shrink: 0;
  padding: 2px 8px;
  border-radius: var(--radius-sm);
  background: var(--primary-light);
  color: var(--primary);
  font-size: var(--fs-xs);
  font-weight: 600;
  letter-spacing: .02em;
}

.key-meta {
  flex: 1;
  min-width: 0;
  display: flex;
  flex-direction: column;
  gap: 2px;
}

.key-meta-main {
  display: flex;
  align-items: center;
  gap: 6px;
  min-width: 0;
}

.key-alias {
  min-width: 0;
  font-size: var(--fs-sm);
  font-weight: 600;
  color: var(--text);
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
}

.key-custom-tag {
  flex-shrink: 0;
  padding: 1px 6px;
  border-radius: var(--radius-xs);
  background: var(--surface-3);
  color: var(--text-secondary);
  font-size: var(--fs-xs);
  line-height: 1.5;
  white-space: nowrap;
}

.key-url {
  font-size: var(--fs-xs);
  color: var(--text-secondary);
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
}

.key-time {
  flex-shrink: 0;
  font-size: var(--fs-xs);
  color: var(--text-tertiary);
  font-variant-numeric: tabular-nums;
}

.key-actions {
  flex-shrink: 0;
  display: flex;
  align-items: center;
  gap: 4px;
}

.key-feedback { margin: 0 0 10px; }

.inline-alert {
  padding: 8px 10px;
  border-radius: var(--radius-sm);
  font-size: var(--fs-xs);
  line-height: 1.5;
  word-break: break-word;
}

.inline-alert.is-error {
  background: var(--danger-bg);
  color: var(--danger);
}

.inline-alert.is-success {
  background: var(--success-bg);
  color: var(--success);
}

/* 表单：左标签 + 单行说明，右控件；短字段限宽 */
.key-form {
  display: flex;
  flex-direction: column;
  gap: 14px;
}

.key-row-field {
  display: flex;
  align-items: flex-start;
  justify-content: space-between;
  gap: var(--space-3);
}

.field-info { flex: 1; min-width: 0; }

.field-label {
  display: inline-flex;
  align-items: center;
  gap: 4px;
  font-size: var(--fs-sm);
  font-weight: 500;
  color: var(--text);
}

.field-hint {
  margin: 4px 0 0;
  font-size: var(--fs-xs);
  color: var(--text-tertiary);
  line-height: 1.5;
}

.optional {
  font-size: var(--fs-xs);
  font-weight: 400;
  color: var(--text-tertiary);
}

.info-tip {
  display: inline-flex;
  align-items: center;
  justify-content: center;
  width: 16px;
  height: 16px;
  border-radius: var(--radius-pill);
  background: var(--surface-3);
  color: var(--text-secondary);
  font-size: var(--fs-xs);
  line-height: 1;
  cursor: help;
}

.field-control {
  flex-shrink: 0;
  width: 320px;
  min-width: 240px;
  max-width: 100%;
}

.field-control-short { width: 240px; }
.full-width { width: 100%; }

.form-actions {
  display: flex;
  align-items: center;
  flex-wrap: wrap;
  gap: 8px;
}

.form-status {
  font-size: var(--fs-xs);
  color: var(--success);
  line-height: 1.5;
  word-break: break-word;
}

.form-status.is-error {
  flex-basis: 100%;
  padding: 8px 10px;
  border-radius: var(--radius-sm);
  background: var(--danger-bg);
  color: var(--danger);
}

.web-search-status {
  font-size: var(--fs-xs);
  color: var(--text-secondary);
  line-height: 1.5;
}

.web-search-status.is-ready { color: var(--success); }

.web-search-actions {
  display: flex;
  align-items: center;
  gap: 12px;
  margin-top: 8px;
  font-size: var(--fs-xs);
}

.web-search-actions a {
  color: var(--primary);
  text-decoration: none;
}

.web-search-actions a:hover { text-decoration: underline; }

.link-btn {
  padding: 0;
  border: none;
  background: transparent;
  color: var(--primary);
  font-family: inherit;
  font-size: var(--fs-xs);
  cursor: pointer;
}

.link-btn:hover { text-decoration: underline; }

@media (max-width: 720px) {
  .key-row-field {
    flex-direction: column;
    gap: 6px;
  }

  .field-control,
  .field-control-short {
    width: 100%;
    min-width: 0;
  }

  .key-row { flex-wrap: wrap; }
  .key-time { margin-left: auto; }
  .key-actions {
    width: 100%;
    justify-content: flex-end;
  }
}
</style>
