# 02 模型接入与韧性（部分完成）

> 更新日期：2026-12-01
> 状态：多提供商接入、流式调用、超时/重试/熔断、token 计量已落地；推理强度原生参数透传与单一 UI/观测已落地（RE-02、RE-03）；真实模型评测未接入
> 关联：[总架构](README.md)、[Agent Runtime](01-agent-runtime.md)、[安全](09-security.md)

---

## 1. 定位

模型接入层把“具体模型服务商”隔离在一个接口之后，让 Runtime 只依赖抽象：

```text
ReActAgentService / ContextSummaryService
        │
        ▼
   AgentClient（接口）
        │
        ▼
SpringAiAgentClient ──► Spring AI ChatModel ──► 服务商 HTTPS
        │
        ├── ProviderCircuitBreaker（熔断）
        └── 超时 / 退避重试 / fallback
```

核心文件：

| 文件 | 职责 |
|---|---|
| `client/AgentClient.java` | 统一接口：流式、同步、视觉（均带强类型 `ModelCallOptions`） |
| `client/SpringAiAgentClient.java` | 生产实现，封装 Spring AI，按能力注册表透传原生参数 |
| `client/ModelCapabilityRegistry.java` | 模型原生能力查表：内置已知模型 + 配置覆盖，未知只允许 AUTO |
| `client/ModelCallOptions.java` | 一次调用的强类型附加选项（推理强度、目标 base-url），避免 `Map` 扩散到编排层 |
| `client/ProviderCatalog.java` | 内置厂商目录：聊天地址、模型列表地址、鉴权方式；支持自定义 OpenAI 兼容 base-url |
| `client/AgentStreamCallback.java` | 文本增量、思考、工具调用、usage、错误回调 |
| `client/ProviderCircuitBreaker.java` | 按 Provider 隔离的熔断 |
| `service/ApiKeyService.java` | BYOK 密钥存取与 provider/base-url 路由解析 |
| `config/SpringAiChatModelConfig.java` | ChatModel 构建与配置 |

---

## 2. 接口设计

`AgentClient` 提供三类能力：

| 方法 | 用途 |
|---|---|
| `streamChat(...)` | 主对话流式调用，回调文本/工具/usage |
| `callSync(...)` | 需要完整结果的内部调用（如摘要、抽取） |
| `callVision(...)` | 图片理解 |

抽象的目的有三个：

1. Runtime 与具体 SDK 解耦，便于替换或测试；
2. 评测可以注入 `ScriptedAgentClient`，不依赖外部模型；
3. 韧性策略集中在实现层，不污染业务循环。

### 2.1 推理强度原生参数透传（RE-02）

用户选的推理强度（AUTO / LOW / MEDIUM / HIGH）不能再用「增加工具轮次」冒充，必须落到模型原生参数：

- `ModelCallOptions` 把 effort 从编排层带到 `AgentClient`；`AgentOrchestrator` 主循环与最大轮次收尾两处都传 `policy.reasoningEffort()`，子 Run 继承父策略，父子一致。
- `ModelCapabilityRegistry` 回答「这个模型吃什么参数」：内置已知模型用官方文档确认的元数据（DeepSeek → 顶层参数 `reasoning_effort`，值 low/medium/high），未内置也未配置的模型只允许 AUTO；可用 `agent.model-capability.overrides.<model>` 配置新增第三方模型能力，或用空参数显式禁用。
- `SpringAiAgentClient` 查表后：AUTO / 未指定不发参数；支持则经 `OpenAiChatOptions.extraBody` 写入原生字段透传；指定了但模型不支持或档位无映射则抛 `BusinessException`，绝不静默降级成 AUTO。

注意与工具注册的区别：**工具注册表描述 Agent 能调用什么操作，能力注册表描述模型本身接受什么参数**，两者不混用。

### 2.2 推理强度能力查询与观测（RE-03）

- `ModelCapabilityRegistry.reasoningEffortWire(model, effort)` 用与发送侧完全相同的 `lookup()` + `nativeEffort()` 推导「实际会发的参数名与值」，AUTO / 不支持 / 无映射返回 empty。观测与发送共用一套规则，避免「显示的发法和实际发法不一致」。
- `GET /api/settings/models` 每个模型条目带 `supportsReasoningEffort` 与 `reasoningEfforts`（不支持时只有 `AUTO`），前端据此决定下拉可选项；未知模型不猜能力。
- `ChatSessionStats.Overview` 记录 `reasoningEffort`（请求值）、`reasoningWireParameter` / `reasoningWireValue`（实发参数与值，未发时为 null）；`reasoningPolicy` 仍是内部执行预算，两者不可混谈。
- 本批未落库 `providerAccepted` 与 reasoning token：前者只能表达「请求被接受」，后者需要 provider 返回 usage 明细并新增 `agent_run` 列，因此保持「未知」。

### 2.3 多厂商适配与模型自动发现（B28）

**目标**：用户配置任意 OpenAI 兼容服务（代理网关、私有化部署、硅基流动等）后，模型列表、聊天与辅助调用都按该服务路由。

- **地址目录**：`ProviderCatalog` 内置 DEEPSEEK / OPENAI / ZHIPU / MOONSHOT / SILICONFLOW / OLLAMA / ANTHROPIC / TAVILY 的聊天地址、模型列表地址与鉴权方式；新增厂商只改这一个类。`user_api_key.base_url` 存用户自定义地址（为空用内置），落库前归一化（去尾部 `/`、兼容整段 `/chat/completions`）。
- **模型列表**：`ApiKeyService.listRemoteModels` 用「Key 上的 base-url 优先，其次内置地址」请求 `/models`，不再 switch 硬编码；Anthropic 走 `x-api-key` + `anthropic-version`。`GET /api/settings/models` 排除 TAVILY，拉取失败按 provider 记 warn 并跳过，不伪造模型。
- **请求路由**：`ChatRequest.provider` → `ApiKeyService.resolveProvider`（请求值 → 有 DeepSeek Key 用 DeepSeek → 唯一已配置 provider → DeepSeek）→ `chatBaseUrl`。`chat_session.provider` 与 `user_setting.default_provider` 持久化选择，旧会话 provider 为空时按上述规则回落。
- **地址下发**：`ModelCallOptions.baseUrl` 随调用传到 `SpringAiChatModelConfig.create(apiKey, model, baseUrl)`；熔断维度按目标地址隔离。`RunContext.modelBaseUrl` 承载本轮地址，子 Run 继承父 Run，摘要 / 截图转写 / 记忆提炼与主对话打到同一家服务。
- **配置键修正**：模型白名单统一读 `deepseek.model` / `deepseek.allowed-models`；白名单留空 = 不限制（多厂商下无法预知模型名），非空时仍严格回落默认模型并告警。
- **能力边界**：`/models` 只保证返回模型 id，不提供推理参数、视觉、工具调用或上下文窗口元数据；这些仍由 `ModelCapabilityRegistry` 启发式 + 手动覆盖决定，未知模型只开放 AUTO。Anthropic 原生 `/v1/messages` 不在本批聊天路由内，选择它且未填兼容 base-url 时返回明确错误。

---

## 3. 韧性与成本

| 机制 | 行为 | 边界 |
|---|---|---|
| 流式空闲超时 | 长时间无 chunk 判定超时 | 与总时长兜底配合 |
| 非流式总时长兜底 | 防止请求永久挂起 | 以配置为准 |
| 指数退避重试 | 瞬时错误重试；**已输出内容不重试** | 避免重复输出 |
| Provider 级熔断 | 连续失败后短路，按 Provider 隔离 | 不影响其他提供商 |
| fallback | 显式配置的备用模型 | 默认不隐式切换 |
| token 预算 | 单 Run 超限硬中断并映射 `TOKEN_BUDGET_EXCEEDED` | 仅统计模型 usage |
| 大结果落盘 | 超大工具结果写文件，只回填预览与路径 | 控制上下文体积 |

已知观察：Spring AI SDK 自身带内部重试，原始 HTTP 请求数可能明显高于外层尝试次数，形成“重试放大”。这是已知行为，未在 SDK 内关闭。

---

## 4. BYOK 与密钥

- 用户自带密钥（BYOK），按用户存储，接口层不返回明文。
- 云端模型调用需要登录；桌面端仍使用用户配置的密钥。
- 密钥不写入仓库、不进入诊断包；诊断导出按白名单脱敏。
- 相关管理端点：`ApiKeyController`、`SettingsController`。

---

## 5. 与 Runtime 的边界

| 属于模型层 | 属于 Runtime |
|---|---|
| 请求构造、鉴权、超时重试、熔断 | 轮次、工具分发、审批、完成判定 |
| usage 上报 | token 累加、预算中断与落库 |
| 流式分片 | 把分片转成 SSE 事件与消息 |

这样划分后，更换模型或提供商不需要改 ReAct 循环。

---

## 6. 现状边界

- 未接入外部真实模型的自动化评测；真实模型只保留本地/定时抽样路径。
- Runtime 的 token 指标在脚本评测中是确定性口径，不代表计费口径。
- 熔断参数按 Provider 配置，缺少真实故障注入的长期观测数据。
- 视觉能力仅覆盖图片输入，未做多模态工具调用。

---

## 7. 面试要点

1. **为什么抽 `AgentClient`？** 解耦 SDK、可测试、可替换；评测用脚本客户端驱动真实循环。
2. **重试为什么不能无脑做？** 已输出内容重试会导致重复文本与重复工具调用，因此只对未输出阶段重试。
3. **熔断为什么按 Provider？** 单提供商故障不应拖垮全部模型选择。
4. **如何控制成本？** token 计量 + 单 Run 预算 + 大结果落盘 + 推理档位控制上下文规模。
