# 联网搜索产品化（Tavily BYOK）

> 状态：**已实现并验证**（2026-11-25，真实 Tavily Key 走通未配 Key / 有效 Key / 关闭开关 / 无效 Key 四条路径）。前置：R8c 已完成。路线：用户自配 Tavily Key（A 路线）。

## 1. 背景与问题

后端已有 `web_search`（Tavily）和 `fetch_webpage`，但存在三个产品问题：

1. **Key 入口不完整**：`SearchTool` 只读 `tavily.api.key` / `TAVILY_API_KEY`，用户在设置页保存的 `TAVILY` Key 不会生效；设置页 provider 建议里也没有 TAVILY。
2. **没有联网开关**：工具始终注册给模型，即使未配置 Key，模型仍可能调用并得到“暂不可用”。
3. **提示词缺约束**：模型不知道当前是否联网，也不会被要求“先检索、附来源、检索失败说明知识截止”。

## 2. 目标

- 用户可在设置页保存/测试 Tavily Key，并用一个开关显式开启联网。
- 聊天页可见联网状态，默认关闭。
- 开启且 Key 可用时，模型获得 `web_search` / `fetch_webpage`，并被要求对时效性信息先检索、回答附来源。
- 关闭或 Key 缺失时，两个联网工具不暴露给模型；系统提示明确“当前未联网，知识可能过时”。
- 不改变 ReAct 控制流、审批、工具协议和模型调用方式。

## 3. 非目标

- 不做平台共享 Key、代理或默认免费搜索通道。
- 不做每会话独立开关/单条消息临时覆盖；开关是用户级全局设置。
- 不新增 Bing/Google/Serper 等多 provider。
- 不做搜索结果缓存、引用面板或来源卡片 UI。
- 不改 `fetch_webpage` 的 SSRF 防护与正文提取逻辑。

## 4. 关键决策

| 决策 | 选择 | 理由 |
|---|---|---|
| 开关粒度 | 用户级全局开关，默认关闭 | 本地单用户；实现简单、行为可预期 |
| 开关位置 | 设置页「模型服务」+ 聊天页底部药丸 | 设置页负责配置，聊天页负责可见与快捷切换 |
| Key 优先级 | 用户 `TAVILY` Key > `tavily.api.key`/环境变量 | 保留运维兜底，同时让 UI 配置生效 |
| 未配 Key 时能否开启 | 不能；接口拒绝并给可操作提示 | 避免“开了但不能用”的假状态 |
| 工具不可用时的处理 | 从模型工具列表移除，而不是执行时返回错误 | 不浪费模型轮次，不诱导无效调用 |
| 系统提示 | 按运行时 `ready` 状态追加一段固定文案 | 不新增控制流，只影响模型行为 |
| 来源展示 | 提示词要求 Markdown 链接，沿用现有渲染 | 不新增前端组件 |

## 5. 数据与接口

### 5.1 数据迁移 `V28__add_web_search_enabled.sql`

```sql
ALTER TABLE user_setting ADD COLUMN web_search_enabled BOOLEAN NOT NULL DEFAULT FALSE;
```

`UserSetting` 增加 `Boolean webSearchEnabled = false`（防御旧数据 null）。

### 5.2 设置接口

`GET /api/settings/web-search` →

```json
{ "enabled": false, "keyConfigured": false, "ready": false }
```

`PUT /api/settings/web-search`，body `{ "enabled": true }` →

- 有可用 Key：保存并返回最新状态。
- 无可用 Key：`400`，提示「请先在 设置 → 模型服务 添加 TAVILY API Key」。

`keyConfigured` 口径：用户已保存 `TAVILY` Key，或 `tavily.api.key` / `TAVILY_API_KEY` 非空。
`ready = enabled && keyConfigured`。

## 6. 后端实现

### 6.1 `WebSearchSettingsService`

新增 `service/WebSearchSettingsService.java`：

```java
public record State(boolean enabled, boolean keyConfigured, boolean ready) {}

State state(Long userId);
void setEnabled(Long userId, boolean enabled); // 无 Key 开启时抛 BusinessException
String resolveKey(Long userId);                // 用户 Key 解密优先，回落配置 Key
```

- `ApiKeyService` 增加 `boolean hasKey(Long userId, String provider)`。
- 日志只记录 userId/provider 与是否配置，不记录 Key 明文。

### 6.2 `SearchTool`

- 构造注入 `WebSearchSettingsService`。
- 执行时用 `WorkspaceContext.get().userId()` 解析 Key；无用户上下文时回落配置 Key。
- 无 Key 时返回可操作文案：「联网搜索未配置 Tavily Key，请在 设置 → 模型服务 添加 TAVILY Key 并开启联网搜索」。
- `getDescription()` 保持通用，不再暴露具体配置项。
- 请求体、结果格式（标题/摘要/来源 URL）不变。

### 6.3 工具暴露

`ReActAgentService` 增加统一工具构建方法，主执行、子任务、续跑三条路径复用：

```java
private List<ToolCallback> buildTools(String prompt, AgentPolicy policy, Long userId) {
    List<ToolCallback> tools = new ArrayList<>(
            toolRegistry.buildRankedToolCallbacks(prompt, policy.permission()));
    if (!webSearchSettingsService.isReady(userId)) {
        tools.removeIf(cb -> Set.of("web_search", "fetch_webpage")
                .contains(cb.getToolDefinition().name()));
    }
    return tools;
}
```

`webSearchSettingsService` 用可选注入，测试环境为 null 时按“未就绪”处理。

### 6.4 系统提示

`ReActAgentService.buildMessages` 在 system 末尾追加一段（仅追加，不改既有结构）：

- **ready**：
  「【联网搜索】当前已开启联网搜索。对于可能超出训练数据时效、需要最新事实或你不确定的信息，先调用 web_search；需要读原文时再调用 fetch_webpage。回答中使用 Markdown 链接标注来源。若检索失败或结果不足，明确说明无法联网确认，并说明你的知识可能过时，不要编造来源。」
- **未 ready**：
  「【联网搜索】当前未开启联网搜索。不要声称已联网，也不要引用不存在的链接。涉及最新信息、实时数据或你不确定的事实时，明确说明你的知识可能过时，并提示用户可在 设置 → 模型服务 配置 Tavily Key 并开启联网搜索。」

## 7. 前端实现

### 7.1 设置页「模型服务」

`KeysView.vue`：

- provider 建议增加 `TAVILY`，文案提示「联网搜索使用 Tavily Key」。
- 顶部新增「联网搜索」卡片：
  - `el-switch` 绑定 `enabled`；未配置 Key 时禁用。
  - 状态文案：未配置 Key / 已配置可开启 / 已开启。
  - 「获取 Tavily Key」外链 `https://app.tavily.com`，`target="_blank" rel="noopener"`。
  - 「去配置」按钮把下方 provider 设为 `TAVILY` 并聚焦 Key 输入框。
  - 保存/删除 Key 后刷新开关状态。

`api/settings.ts` 增加 `getWebSearch()` / `updateWebSearch(enabled)` 与类型 `WebSearchState`。

### 7.2 聊天页

`ChatView.vue` 底部参数行新增「联网」药丸：

- 打开会话时读取 `/api/settings/web-search`。
- 已开启：高亮显示「联网」；未开启：灰色显示「未联网」。
- 点击切换全局设置；未配置 Key 时提示并引导到设置页。
- 切换只影响后续消息，不打断进行中的 Run。

## 8. 错误与降级

- Tavily 网络失败：沿用现有「国内网络可能无法访问 Tavily」提示，由模型向用户说明。
- Key 解密失败：按未配置处理，不抛到主循环。
- 设置接口失败：前端保留旧状态并提示，不阻断聊天。
- 事件/日志不得包含 Key 明文或完整请求体。

## 9. 验证计划

### 9.1 自动化

- `WebSearchSettingsServiceTest`：默认关闭；无 Key 开启被拒；有 Key 可开启；用户 Key 优先于配置 Key。
- `SearchToolTest`：有用户 Key 时使用用户 Key；无用户 Key 回落配置；都没有时返回可操作文案。
- `ReActAgentService` / `ScriptedAgentLoopTest`：未 ready 时工具列表不含 `web_search`/`fetch_webpage` 且 system 含“未开启联网”；ready 时包含且 system 含“先调用 web_search”。
- `SettingsController` 测试：GET/PUT 状态与错误码。
- `mvn -o test` 全绿。

### 9.2 手工（UI 改动，需浏览器验证）

1. 未配 Key：设置页开关禁用，聊天页显示「未联网」；发时效性问题，回答说明未联网/知识可能过时。
2. 配置一个有效 Tavily Key：开关可开启，状态变为已开启；聊天页显示「联网」。
3. 发「最近一周 AI 领域有什么重要新闻」：模型先调用 `web_search`，回答含来源链接。
4. 关闭开关：再发同类问题，模型不再调用联网工具，并说明知识截止。
5. 配置无效 Key：调用失败时回答说明无法联网确认，不编造来源。

### 9.3 明确不伪造

真实搜索结论依赖用户有效 Tavily Key；无 Key 时只验证拒绝/降级路径，不声称联网成功。

## 10. 回滚

- 关闭开关即回到无联网行为；工具不暴露。
- 代码回滚只需移除 `web_search_enabled` 读取与工具过滤；数据库新增列可保留（默认 false）。
- 环境变量 `TAVILY_API_KEY` 仍可作为兜底，不影响旧部署。

## 11. 风险

| 风险 | 缓解 |
|---|---|
| 用户以为“开启=免费联网” | 开关旁明示使用自己的 Tavily Key 与免费额度 |
| Tavily 国内网络不稳定 | 保留现有错误文案，提示可更换网络/代理 |
| 系统提示增加 token | 单段约 100–200 字，可接受；不参与历史裁剪 |
| 用户 Key 在工具线程不可见 | `WorkspaceContext` 已透传 userId；无上下文时回落环境变量 |
| `fetch_webpage` 被误当联网搜索 | 提示词明确“先 web_search，读原文再 fetch_webpage” |
