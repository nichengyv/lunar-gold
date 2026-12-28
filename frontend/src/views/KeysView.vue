<template>
  <div class="page">
    <div class="page-container">
      <div class="card">
        <h3><Icon name="globe" :size="16" /> 联网搜索</h3>
        <div class="web-search-row">
          <div>
            <div class="web-search-title">使用 Tavily 检索最新信息</div>
            <div class="web-search-desc">默认关闭。开启后，模型在需要最新信息时会先检索，并在回答中附来源。</div>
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
          <button v-if="!webSearch.keyConfigured" class="btn-small" @click="focusTavily">去配置</button>
        </div>
      </div>

      <div class="card">
        <h3><Icon name="key" :size="16" /> API Key 管理</h3>
        <div v-if="loadError" class="empty-state" style="color: var(--danger)">加载失败: {{ loadError }}</div>
        <div v-else-if="keys.length === 0" class="empty-state">
          <div class="empty-state-icon"><Icon name="lock" :size="32" /></div>
          <div>暂无 API Key</div>
        </div>
        <table v-else class="keys-table">
          <thead>
            <tr>
              <th>提供商</th>
              <th>Base URL</th>
              <th>别名</th>
              <th>创建时间</th>
              <th style="width: 80px">操作</th>
            </tr>
          </thead>
          <tbody>
            <tr v-for="k in keys" :key="k.id">
              <td><span class="key-badge">{{ k.provider }}</span></td>
              <td class="base-url-cell">{{ k.baseUrl || '内置地址' }}</td>
              <td>{{ k.alias || '-' }}</td>
              <td>{{ formatDateTime(k.createTime) }}</td>
              <td>
                <button class="btn-small btn-small-danger delete-key-btn" style="padding: 4px 10px; font-size: 12px" @click="onDelete(k.id)">删除</button>
              </td>
            </tr>
          </tbody>
        </table>
      </div>

      <div class="card">
        <h3><Icon name="plus" :size="15" /> 添加新 Key</h3>
        <div class="form-row">
          <label>提供商</label>
          <input
            ref="providerInput"
            v-model.trim="provider"
            type="text"
            placeholder="DEEPSEEK / SILICONFLOW / TAVILY / 自定义名称"
            list="provider-suggestions"
          >
          <datalist id="provider-suggestions">
            <option v-for="p in providerOptions" :key="p" :value="p"></option>
          </datalist>
          <small style="color: var(--text-muted); display: block; margin-top: 4px">
            可自由输入 provider 名称；保存后在「对话」页可从该 provider 已存 Key 对应的可用模型里选择
          </small>
        </div>
        <div class="form-row">
          <label>Base URL（可选）</label>
          <input
            v-model.trim="baseUrl"
            type="text"
            placeholder="https://.../v1 或 https://.../compatible-mode/v1（留空使用内置地址）"
          >
          <small style="color: var(--text-muted); display: block; margin-top: 4px">
            代理网关 / 私有化部署 / 任意 OpenAI 兼容服务填这里；需包含版本路径前缀（如 https://.../v1 或 https://.../compatible-mode/v1），不要只填域名；DeepSeek 等内置厂商可留空
          </small>
        </div>
        <div class="form-row">
          <label>API Key</label>
          <input v-model.trim="apiKey" type="password" placeholder="sk-...">
        </div>
        <div class="form-row">
          <label>别名（可选）</label>
          <input v-model.trim="alias" type="text" placeholder="默认Key">
        </div>
        <button class="btn-small" style="margin-right: 8px" :disabled="testing" @click="onTest">测试连接</button>
        <button class="btn-small btn-small-primary" :disabled="saving" @click="onSave">保存 Key</button>
        <span class="status-text" :class="{ error: statusIsError }">{{ status }}</span>
      </div>
    </div>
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
import Icon from '../components/Icon.vue';

const keys = ref<KeyInfo[]>([]);
const loadError = ref('');
const providerInput = ref<HTMLInputElement | null>(null);
const provider = ref('DEEPSEEK');
const baseUrl = ref('');
/** provider 建议来自后端内置目录，避免前后端各维护一份名单 */
const providerOptions = ref<string[]>(['DEEPSEEK', 'SILICONFLOW', 'OPENAI', 'ANTHROPIC', 'OLLAMA', 'TAVILY']);
const apiKey = ref('');
const alias = ref('');
const status = ref('');
const statusIsError = ref(false);
const saving = ref(false);
const testing = ref(false);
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
    loadError.value = (e as Error).message;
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
    ElMessage.error((e as Error).message);
  } finally {
    webSearchLoading.value = false;
  }
}

async function focusTavily() {
  provider.value = 'TAVILY';
  await nextTick();
  providerInput.value?.scrollIntoView({ block: 'center', behavior: 'smooth' });
  providerInput.value?.focus();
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
      baseUrl: baseUrl.value || undefined
    });
    setStatus('保存成功');
    apiKey.value = '';
    alias.value = '';
    baseUrl.value = '';
    await Promise.all([loadKeys(), loadWebSearch()]);
  } catch (e) {
    setStatus((e as Error).message, true);
  } finally {
    saving.value = false;
  }
}

async function onTest() {
  if (!apiKey.value) {
    setStatus('Key 不能为空', true);
    return;
  }
  setStatus('正在测试...');
  testing.value = true;
  try {
    await keysApi.testKey({ provider: provider.value, apiKey: apiKey.value, baseUrl: baseUrl.value || undefined });
    setStatus('连接成功，Key 可用');
  } catch (e) {
    setStatus((e as Error).message, true);
  } finally {
    testing.value = false;
  }
}

async function onDelete(id: number) {
  try {
    await ElMessageBox.confirm('确定删除该 Key？', '提示', { type: 'warning' });
  } catch {
    return;
  }
  try {
    await keysApi.deleteKey(id);
    await Promise.all([loadKeys(), loadWebSearch()]);
  } catch (e) {
    ElMessage.error('删除失败: ' + (e as Error).message);
  }
}
</script>

<style scoped>
.web-search-row {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 16px;
}

.web-search-title {
  font-size: 13px;
  color: var(--text-primary);
}

.web-search-desc {
  margin-top: 4px;
  font-size: 12px;
  color: var(--text-muted);
}

.web-search-status {
  margin-top: 12px;
  font-size: 12px;
  color: var(--text-muted);
}

.web-search-status.is-ready {
  color: var(--success, #22c55e);
}

.web-search-actions {
  display: flex;
  align-items: center;
  gap: 12px;
  margin-top: 10px;
  font-size: 12px;
}

.web-search-actions a {
  color: var(--accent, #3b82f6);
  text-decoration: none;
}

.base-url-cell {
  max-width: 260px;
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
  font-size: 12px;
  color: var(--text-muted);
}
</style>
