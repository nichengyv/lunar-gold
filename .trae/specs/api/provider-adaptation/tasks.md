# API 多厂商适配与模型自动发现 - 任务清单

> 对应 [spec.md](./spec.md)。按顺序执行，每步完成后勾选。

## 1. 数据层

- [x] T1.1 新建 `V32__add_provider_and_base_url.sql`：`user_api_key.base_url`、`chat_session.provider`、`user_setting.default_provider`
- [x] T1.2 `UserApiKey` 增加 `baseUrl`
- [x] T1.3 `ChatSession` 增加 `provider`
- [x] T1.4 `UserSetting` 增加 `defaultProvider`

## 2. ProviderCatalog 与 Key 服务

- [x] T2.1 新建 `ProviderCatalog`（内置 8 家 + base-url 归一化 + chatEndpoint 校验）
- [x] T2.2 `ApiKeyService` 注入 catalog；`saveApiKey(..., baseUrl)`；`resolveProvider` / `chatBaseUrl`
- [x] T2.3 `listRemoteModels` 走 catalog（Bearer / x-api-key），移除 switch 硬编码
- [x] T2.4 `testConnection(provider, key, baseUrl)` 走 catalog；TAVILY 保留专用探活
- [x] T2.5 `ApiKeyController` 接收/返回 `baseUrl`

## 3. 请求路由

- [x] T3.1 `ChatRequest` 增加 `provider`
- [x] T3.2 `AgentPolicyResolver` 改读 `deepseek.*`，空白名单放行
- [x] T3.3 `ChatService` 写入/恢复 `ChatSession.provider`（保留旧重载）
- [x] T3.4 `ModelCallOptions` 增加 `baseUrl`（兼容旧构造）
- [x] T3.5 `SpringAiChatModelConfig.create(apiKey, model, baseUrl)` + `providerId(baseUrl)`
- [x] T3.6 `SpringAiAgentClient` 三个调用方法使用 `options.baseUrl()`
- [x] T3.7 `ReActAgentService.execute/resume` 与 `AgentOrchestrator` 透传 baseUrl（经 `RunContext.modelBaseUrl`）
- [x] T3.8 `ChatStreamBridge` 透传 baseUrl 给记忆提炼
- [x] T3.9 `ContextSummaryService` / `VisionService` / `SessionMemoryExtractionService` 增加 baseUrl；`ChatAttachmentService` 仅做 embedding，不在本批范围

## 4. 控制器与设置

- [x] T4.1 `AgentChatController` 解析 provider → Key → baseUrl，主链路与 resume 均生效
- [x] T4.2 `ChatSessionController` 返回 provider
- [x] T4.3 `SettingsController` defaults 读写 provider、列表排除 TAVILY、新增 `GET /api/settings/providers`
- [x] T4.4 `application.yml` 调整 `deepseek.allowed-models` 默认值与注释

## 5. 前端

- [x] T5.1 类型：`KeyInfo.baseUrl`、`SessionInfo.provider`、`ChatDefaults.provider`、`ProviderInfo`
- [x] T5.2 `api/keys.ts`、`api/settings.ts` 载荷与 `listProviders()`
- [x] T5.3 `KeysView.vue` base-url 输入/表格/建议/datalist
- [x] T5.4 `stores/chat.ts` provider 状态与初始化/恢复/选择
- [x] T5.5 `sendMessageService.ts` 请求体带 provider
- [x] T5.6 `ChatView.vue` 模型切换同步 provider，模型不在可用列表时自动切第一个
- [x] T5.7 `SettingsView.vue` 默认 provider 读写

## 6. 测试与验证

- [x] T6.1 新增 `ProviderCatalogTest`（7 例）
- [x] T6.2 新增 `ApiKeyServiceTest`（8 例）
- [x] T6.3 更新 `AgentPolicyResolver` 相关测试语义
- [x] T6.4 适配 `SpringAiAgentClientEffortTest` 与评测 Runner 的 `create` 重载
- [x] T6.5 前端 Vitest：provider 恢复与发送载荷（126 例通过）
- [x] T6.6 `mvn -o test` 全量：860 tests / 0 failure / 0 error / 18 skipped
- [x] T6.7 `npx vue-tsc --noEmit`、`npm test -- --run`（126 例通过）
- [x] T6.8 真实模型 smoke：代理 base-url 下 193 个实时模型、会话 `provider=DEEPSEEK` 落库、助手回复「路由成功」

## 7. 文档

- [x] T7.1 `docs/architecture/02-model-gateway.md`
- [x] T7.2 `docs/architecture/06-frontend.md`
- [x] T7.3 `docs/STATUS.md`
