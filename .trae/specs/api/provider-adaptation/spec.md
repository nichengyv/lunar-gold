# API 多厂商适配与模型自动发现 - 产品需求文档

> 状态：**已实施并验证**（2026-12-02）。用户已确认「完整适配」方案。
> 触发：用户要求「金月的 api 配置功能要做到适配各家 api，自动读取模型信息，如果有做不到的，可以给我说明」。
> 前置：RE-02（能力注册表）、RE-03（推理强度 UI）已完成。

## Overview

- **Summary**：把「Key 管理」从「只认识 5 家内置 provider、聊天永远打 DeepSeek」升级为「任意 OpenAI 兼容服务的 base-url + Key 配置」；模型列表按用户实际配置实时拉取；聊天、截图转写、会话摘要、会话记忆全部按所选 provider 的 Key 与 base-url 路由。
- **Purpose**：现状下用户在 Key 页配置 SILICONFLOW / 自建代理 / 私有网关后，设置页拉不到模型，聊天仍用全局 `agent.spring-ai.base-url` + `provider='DEEPSEEK'` 的 Key，必然 401/404。P0 级配置键错位（`llm.chat.*` ≠ `deepseek.*`）导致模型白名单永不生效。
- **Target Users**：在 Web 工作台「模型服务」里配置自有 API Key 的用户（含公司代理网关、硅基流动、OpenAI、智谱等）。

## Goals

1. 任意 provider 可保存「名称 + base-url + Key」；base-url 留空时使用内置厂商地址。
2. 模型列表从该 provider 的 `/models` 实时读取；读不到时如实提示，不硬编码兜底。
3. 聊天请求按「本次选择模型所属 provider」取 Key 与 base-url；不再固定 DeepSeek。
4. 截图转写、会话摘要、会话记忆提炼复用同一 provider/Key/base-url。
5. 会话与用户默认值记住 provider，切回旧会话/重启后仍能正确路由。
6. 内置厂商地址与鉴权方式集中在一处（ProviderCatalog），新增厂商只改一处。
7. 修正 `deepseek.model` / `deepseek.allowed-models` 配置键，白名单真正生效。

## Non-Goals（做不到 / 本批不做，需向用户说明）

1. **不自动识别推理参数能力**：OpenAI 兼容规范只保证 `/models` 返回 `id`，不返回参数名。继续用 `ModelCapabilityRegistry`（内置规则 + 模型名启发式）+ `agent.model-capability.overrides.<model>` 手动覆盖；未知模型只开放 `AUTO`，不猜测。
2. **不自动识别视觉 / 工具调用 / 上下文窗口**：`/models` 不提供这些元数据；视觉仍走独立配置的 `deepseek.vision-model`。
3. **不支持 Anthropic 原生 `/v1/messages` 聊天协议**：该协议与 OpenAI 兼容层不同；本批仅支持其模型列表读取（`x-api-key`），聊天需用户填 OpenAI 兼容网关地址。选择 ANTHROPIC 且未提供 base-url 时给出明确报错，不静默失败。
4. 改造 embedding 链路（仍独立使用 SILICONFLOW / `embedding.*`）。
5. 不做模型价格、限流、余额查询。

## Design Decisions

1. **ProviderCatalog 单点定义**
   新增 `com.capsule.agentkey.client.ProviderCatalog`（`@Component`）：
   - `record Endpoint(String provider, String chatBaseUrl, String modelsUrl, AuthStyle authStyle, boolean chatCompatible)`
   - 内置：DEEPSEEK / OPENAI / ZHIPU / MOONSHOT / SILICONFLOW / OLLAMA / ANTHROPIC / TAVILY。
   - `resolve(provider, customBaseUrl)`：有 base-url 时以其为准（去尾部 `/`、去尾部 `/chat/completions`，`modelsUrl = base + "/models"`）；否则取内置；未知且无 base-url → `BusinessException(PARAM_INVALID)`。
   - `chatEndpoint(provider, customBaseUrl)`：`chatCompatible=false`（ANTHROPIC）直接抛可读异常。
   - `list()` 暴露内置清单给设置页展示。

2. **base-url 只存用户覆盖值**
   `user_api_key.base_url` 为空表示「使用内置地址」；不把内置地址写进库，避免厂商改域名后旧数据失效。

3. **模型列表不再 switch 硬编码**
   `ApiKeyService.listRemoteModels` 改为 `providerCatalog.resolve(provider, key.getBaseUrl())` 取 `modelsUrl` + 鉴权头（Bearer / x-api-key + `anthropic-version`）；仍解析 `data[].id`。

4. **请求路由：provider 作为运行参数一路透传**
   - `ChatRequest.provider`；`ChatSession.provider` 持久化；`user_setting.default_provider` 保存默认。
   - `ApiKeyService.resolveProvider(userId, requested)`：有值用值 → 否则有 DEEPSEEK Key 用 DEEPSEEK → 否则唯一已配置的聊天 provider → 否则 DEEPSEEK（由后续取 Key 报「未配置」）。
   - `ApiKeyService.chatBaseUrl(userId, provider)`：Key 上 base_url 优先，其次内置；不可用抛可读异常。

5. **模型客户端按调用传 base-url**
   `ModelCallOptions` 增加可选分量 `baseUrl`，保留 1 参构造与 `none()/ofEffort()` 兼容；新增 `ofEffort(effort, baseUrl)`。
   `SpringAiChatModelConfig.create(apiKey, model, baseUrl)` 新增重载（null 时用全局默认）；`providerId(baseUrl)` 让熔断按目标地址隔离。
   `SpringAiAgentClient.streamChat/callSync/callVision` 统一从 `options.baseUrl()` 取地址，不改 `AgentClient` 接口签名。

6. **辅助模型调用同步透传**
   `ReActAgentService.execute/resume`、`AgentOrchestrator`、`ChatStreamBridge`、`ContextSummaryService.refresh`、`VisionService.describeImages`、`SessionMemoryExtractionService.onAssistantMessage`、`ChatAttachmentService` 增加 `baseUrl`（或 `provider`）参数；均保留旧签名重载以兼容测试与旧调用方。

7. **配置键修正**
   `AgentPolicyResolver` 改读 `${deepseek.model:deepseek-chat}` / `${deepseek.allowed-models:}`；白名单为空 = 不限制（多厂商下无法预知模型名）。非空时仍严格回落到默认模型并 `log.warn`。

8. **默认模型带 provider**
   设置页保存默认模型时一并保存 provider；`GET/PUT /api/settings/defaults` 增加 `provider` 字段。新会话按「默认模型 + 默认 provider」初始化。

9. **模型能力仍按模型 id 判定**
   `/api/settings/models` 继续返回 `supportsReasoningEffort` / `reasoningEfforts`；不新增猜测字段。

## Background & Context

| 项 | 现行事实 | 位置 |
|---|---|---|
| 模型列表 | switch 只认 5 家，URL 写死 | `service/ApiKeyService.java` L65-L105 |
| Key 实体 | 无 base_url | `entity/UserApiKey.java` |
| 会话实体 | 无 provider | `entity/ChatSession.java` |
| 聊天入口 | 固定 `getDecryptedKey(userId, "DEEPSEEK")` | `controller/AgentChatController.java` L249、L399 |
| 模型工厂 | 构造期固定 baseUrl | `config/SpringAiChatModelConfig.java` L47-L64、L108-L118 |
| 配置键 | 读 `llm.chat.*`，yml 只有 `deepseek.*` | `service/AgentPolicyResolver.java` L23-L24；`application.yml` L262-L266 |
| 设置页模型 | 已返回 provider + 能力字段 | `controller/SettingsController.java` L126-L173 |
| Key 页 | provider 自由文本，无 base-url | `frontend/src/views/KeysView.vue` |
| 发送载荷 | 只传 model | `frontend/src/services/sendMessageService.ts` L48-L66 |

## Acceptance

- Key 页可填写 base-url；留空保存后显示「内置地址」，填写后列表展示该地址。
- `POST /api/keys` 与 `POST /api/keys/test` 接受 `baseUrl`；测试连接打到该地址的 `/models`。
- `GET /api/settings/models` 返回所有已配置聊天 provider 的实时模型；自定义 provider 只要 base-url 正确即可出现，TAVILY 被排除。
- 选择 provider=X 的模型发送聊天，后端日志与请求实际打到 X 的 base-url（可用代理地址验证），不再出现 DeepSeek 401。
- `chat_session.provider` 落库；会话列表返回 provider；切回会话后模型选择与路由一致。
- `deepseek.allowed-models` 配置后，非白名单模型回落到默认模型并告警；留空时不拦截任何模型。
- 旧会话（provider 为空）仍可正常聊天：回落规则见 Design 4。
- 截图转写、摘要、记忆提炼使用会话所选 provider 的 Key/base-url（可通过同一次真实 smoke 的日志确认）。
- ANTHROPIC 无 base-url 时聊天返回可读错误：「Anthropic 原生协议暂不支持，请填写 OpenAI 兼容 base-url」。
- `mvn -o test` 无新增失败；`npx vue-tsc --noEmit` 与 `npm test -- --run` 通过；真实模型 smoke 通过。

## 变更清单（决策已完成）

### 后端

| # | 文件 | 变更 |
|---|---|---|
| B1 | `src/main/resources/db/migration/V32__add_provider_and_base_url.sql`（新建） | `user_api_key.base_url varchar(500)`、`chat_session.provider varchar(32)`、`user_setting.default_provider varchar(32)`（均 nullable + `IF NOT EXISTS`） |
| B2 | `entity/UserApiKey.java` | 新增 `baseUrl`（`@Column(length = 500)`） |
| B3 | `entity/ChatSession.java` | 新增 `provider`（`@Column(length = 32)`） |
| B4 | `entity/UserSetting.java` | 新增 `defaultProvider`（`@Column(length = 32)`） |
| B5 | `client/ProviderCatalog.java`（新建） | 内置 Endpoint 表、`resolve/chatEndpoint/list`、base-url 归一化 |
| B6 | `service/ApiKeyService.java` | 构造注入 ProviderCatalog；`saveApiKey(..., baseUrl)` 重载；`resolveProvider`、`chatBaseUrl`；`listRemoteModels`/`testConnection` 走 catalog（含 Anthropic 头） |
| B7 | `dto/ChatRequest.java` | 新增 `provider` |
| B8 | `service/ChatService.java` | `createSession/applyAgentPolicy` 增加 provider 参数（保留旧重载）；写入/比较 `ChatSession.provider` |
| B9 | `service/AgentPolicyResolver.java` | 改读 `deepseek.*`；白名单为空 = 不限制 |
| B10 | `controller/AgentChatController.java` | 解析 provider → 取 Key/base-url；透传 bridge/vision/summary/execute；resume 路径按 run 所属会话的 provider 解析 |
| B11 | `client/ModelCallOptions.java` | 增加 `baseUrl` 分量 + `ofEffort(effort, baseUrl)`，保留旧构造 |
| B12 | `client/SpringAiAgentClient.java` | 三个调用方法使用 `options.baseUrl()`，`create(apiKey, model, baseUrl)` |
| B13 | `config/SpringAiChatModelConfig.java` | `create` 重载、`providerId(baseUrl)`、base-url 归一化 |
| B14 | `agent/stream/StreamPublisher.java` | 已透传 options，仅复核无需改签名 |
| B15 | `service/AgentOrchestrator.java` | 构造 `ModelCallOptions` 时带 baseUrl（两处） |
| B16 | `service/ReActAgentService.java` | `execute/resume` 增加 baseUrl 重载；`buildContextAssembler/summarizeWithModel` 透传 |
| B17 | `controller/support/ChatStreamBridge.java` | 增加 baseUrl 字段；记忆提炼调用透传 |
| B18 | `service/ContextSummaryService.java` | `refresh/summarize` 增加 baseUrl 重载 |
| B19 | `service/VisionService.java` | `describeImages` 增加 baseUrl 重载 |
| B20 | `service/SessionMemoryExtractionService.java` | `onAssistantMessage/extractAndStore` 增加 baseUrl |
| B21 | `service/ChatAttachmentService.java` | 内部模型调用按 provider 解析 base-url（新增可选参数重载） |
| B22 | `controller/ApiKeyController.java` | 保存/测试接收 `baseUrl`；列表返回 `baseUrl` |
| B23 | `controller/ChatSessionController.java` | 会话列表返回 `provider` |
| B24 | `controller/SettingsController.java` | defaults 读写 `provider`；`listModels` 排除 TAVILY；新增 `GET /api/settings/providers` |
| B25 | `src/main/resources/application.yml` | `deepseek.allowed-models` 默认改为空（不限制）；注释说明多厂商语义 |

### 前端

| # | 文件 | 变更 |
|---|---|---|
| F1 | `src/types/api.ts` | `KeyInfo.baseUrl?`、`SessionInfo.provider?` |
| F2 | `src/api/keys.ts` | `saveKey/testKey` 载荷增加 `baseUrl?` |
| F3 | `src/api/settings.ts` | `ChatDefaults.provider`；新增 `ProviderInfo` 与 `listProviders()` |
| F4 | `src/views/KeysView.vue` | 新增 base-url 输入、表格列、provider 建议来自 `/api/settings/providers`；测试/保存带 baseUrl |
| F5 | `src/stores/chat.ts` | 新增 `provider` / `defaultProvider`；新会话初始化、切会话恢复、选模型时同步 provider |
| F6 | `src/services/sendMessageService.ts` | 请求体增加 `provider` |
| F7 | `src/views/ChatView.vue` | 模型选择回调同步 `chat.provider`（复用 `currentModelInfo`） |
| F8 | `src/views/SettingsView.vue` | 保存/读取默认 provider |

### 测试

| # | 范围 | 内容 |
|---|---|---|
| T1 | 后端 | 新增 `ProviderCatalogTest`：内置解析、base-url 归一化、未知 provider 报错、ANTHROPIC 不可聊天 |
| T2 | 后端 | 新增 `ApiKeyServiceTest`：base_url upsert、resolveProvider 回落、chatBaseUrl 优先级 |
| T3 | 后端 | 更新 `AgentPolicyResolverTest`：空白名单放行、非空白名单回落、`deepseek.*` 键生效 |
| T4 | 后端 | 更新模型客户端相关测试（`SpringAiAgentClientEffortTest` 等）适配 `create` 重载 |
| T5 | 后端 | 定向：`mvn -o test -Dtest=ProviderCatalogTest,ApiKeyServiceTest,AgentPolicyResolverTest,SpringAiAgentClientEffortTest` |
| T6 | 前端 | Vitest：chat store provider 恢复/发送载荷含 provider |
| T7 | 全量 | `mvn -o test`、`npx vue-tsc --noEmit`、`npm test -- --run`，如实记录失败 |
| T8 | 真实 smoke | 用现有 testuser1 与代理 Key（provider=DEEPSEEK，base_url=`https://maas.qianwenaiapi.com/compatible-mode/v1`）：Key 测试 → 模型列表 → 流式聊天 → 校验 `chat_session.provider` 与请求目标地址 |
| T9 | 文档 | 回写 `docs/architecture/02-model-gateway.md`、`docs/architecture/06-frontend.md`、`STATUS.md` |

## Verification Steps

1. 建表检查：启动后确认三列存在（`\d user_api_key` / `\d chat_session` / `\d user_setting`）。
2. 定向单测：`mvn -o test -Dtest=ProviderCatalogTest,ApiKeyServiceTest,AgentPolicyResolverTest,SpringAiAgentClientEffortTest`
3. 全量：`mvn -o test`，记录 failure/error/skip 真实数字。
4. 前端：`cd frontend; npx vue-tsc --noEmit; npm test -- --run`
5. 真实 smoke（见 T8），检查日志中出现 `base-url=<代理地址>` 或实际模型名，且无 401。
6. 全局 grep：`getDecryptedKey(userId, "DEEPSEEK")` 不得再出现在聊天主链路；`llm.chat` 不得再被读取。

## Risks

- `ModelCallOptions` 增加分量会改变 `equals/hashCode/toString`，若有测试依赖 record 相等需同步更新。
- `ChatSession.provider` 新列在 dev（ddl-auto=update）自动创建；生产需执行 V32。
- 多 provider 同名模型（如 `deepseek-chat` 同时存在于 DeepSeek 与代理）以请求携带的 provider 为准，前端必须随模型一起提交 provider。
- 辅助调用（摘要/记忆）失败已降级，不会影响主回答。

## Required Approval

本 spec 覆盖后端 25 个文件（含 2 个新建）、前端 8 个文件、1 个迁移脚本与 9 组测试/验证，涉及数据库加列与请求协议新增字段。**需用户确认后进入编码；确认前不修改任何源码。**
