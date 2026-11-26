# 联网搜索产品化任务清单

> 详情见 [spec.md](spec.md)。状态：**已实现并验证**（2026-11-25 用真实 Tavily Key 走通四条路径）。

## 后端

- [x] T1 `V28__add_web_search_enabled.sql` + `UserSetting.webSearchEnabled`（默认 false）。
- [x] T2 `ApiKeyService.hasKey` + 新增 `WebSearchSettingsService`（state / setEnabled / resolveKey）。
- [x] T3 `SettingsController` 新增 `GET/PUT /api/settings/web-search`，无 Key 开启返回 400。
- [x] T4 `SearchTool` 改用 `WebSearchSettingsService` 解析用户 Key，保留配置兜底，更新无 Key 文案。
- [x] T5 `ReActAgentService` 统一 `buildTools`：未 ready 时移除 `web_search` / `fetch_webpage`；主执行、子任务、续跑三处复用。
- [x] T6 `ReActAgentService.buildMessages` 按 ready 状态追加联网系统提示（先检索/附来源/知识截止）。

## 前端

- [x] T7 `KeysView.vue`：provider 建议加 TAVILY；新增联网开关卡片、状态、申请链接、去配置。
- [x] T8 `api/settings.ts`：`WebSearchState` 类型与 GET/PUT 封装。
- [x] T9 `ChatView.vue` 底部新增「联网/未联网」药丸，读取并切换全局开关；无 Key 引导到设置页。

## 测试与验证

- [x] T10 `WebSearchSettingsServiceTest`：默认关闭、无 Key 拒绝开启、有 Key 可开启、Key 优先级。
- [x] T11 `SearchToolTest`：用户 Key、配置兜底、无 Key 文案。
- [x] T12 `ScriptedAgentLoopTest`：未 ready 不暴露联网工具且系统提示含“未开启”；ready 暴露且含“先调用 web_search”。
- [x] T13 `SettingsController` 测试：GET/PUT 与错误码。
- [x] T14 `mvn -o -q compile` 与 `mvn -o test` 全绿（本次 709 tests / 0 failures / 18 skipped）。
- [x] T15 浏览器手工验证四条路径：未配 Key 时开关禁用与「未联网」引导；有效 Key 时开关可开启、药丸「联网」；提问先走 `web_search` 并引用检索结果；关闭开关后不再调用联网工具并说明知识可能过时；无效 Key 返回 HTTP 401 时明确说明无法联网确认且不编造来源。

## 文档

- [x] T16 更新 `docs/UPDATE_PLAN.md` 与 `docs/operations.md`（Key 入口与开关说明）。
- [x] T17 勾选本文件完成项。
