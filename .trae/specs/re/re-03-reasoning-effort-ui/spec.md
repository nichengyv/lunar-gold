# RE-03 单一推理强度 UI 与观测 - 产品需求文档

> 状态：**已实施**（2026-12-02）。
> 上游：[analysis-reasoning-effort-and-subagents.md](../../../docs/analysis-reasoning-effort-and-subagents.md) 第 3 节 RE-03。
> 前置：RE-01（数据结构与 V30 迁移）、RE-02（能力注册表与原生参数透传）已完成。

## Overview

- **Summary**：把聊天页的「快速 / 标准 / 深度」换成唯一的「推理强度：自动 / 低 / 中 / 高」，彻底删除旧 `reasoning` 字段链路（前后端 + 设置页 + 会话列表），并把这轮实际请求的推理强度与线路参数记进会话诊断信息。
- **Purpose**：RE-01/RE-02 已经把「用户可见推理强度」和「服务端内部执行预算」拆开，但界面上仍是旧执行预算选择器；旧 `reasoning` 字段同时存在于请求、设置、会话列表三处，会让「档位」语义继续分裂。
- **Target Users**：Web 工作台里的日常用户，以及在设置页配置默认对话参数的同一批用户。

## Goals

1. 聊天页只保留一个推理强度控件，四档文案为「自动 / 低 / 中 / 高」，不再出现「执行预算」「推理轮次」等第二入口。
2. 模型不支持原生推理参数时，控件只显示「自动」并给出简短说明；不得假装可选、不得静默改发别的档位。
3. 切换模型 / 切换会话 / 应用重启后，界面恢复该会话当时的推理强度；模型能力按会话当前模型判定，不跨模型混用。
4. 文案只承诺「请求模型使用相应推理强度」，不承诺高档必然更好。
5. 本地观测记录本次请求的 `requestedEffort` 与实际线路参数名/值，未发参数时明确为空，不伪造。
6. 旧 `reasoning`（FAST/STANDARD/DEEP）字段在本批前后端同批删除，不保留长期双字段兼容。

## Non-Goals

- 不改 `AgentPolicy.Reasoning`（内部执行预算 FAST/STANDARD/DEEP）及其所有 `maxToolRounds()` / `historyCount()` / `toolContentLimit()` 调用点。
- 不改 `ChatSessionStats.Overview.reasoningPolicy`（内部执行档位观测），也不改 `ChatStreamBridge` 的 `maxRounds`。
- 不新增 `agent_run` 列，因此本批**不落库** `providerAccepted` 与 reasoning token；`reasoningTokens` 保持「未知」，在 spec 与文档中如实说明。
- 不展示、不采集模型私有思维链；不做子智能体相关改动（SA-0x）。
- 不跑真实模型 smoke（属 G1）。

## Design Decisions

1. **设置页默认值改名而非并存**
   `user_setting.default_reasoning`（V12 建，值 FAST/STANDARD/DEEP）重命名为 `default_reasoning_effort`，历史值按 `FAST→LOW / STANDARD→MEDIUM / DEEP→HIGH` 映射，其余落 `AUTO`。映射保持既有行为：`LOW→Reasoning.FAST`、`MEDIUM→STANDARD`、`HIGH→DEEP`。

2. **删除旧请求字段 `ChatRequest.reasoning`**
   `AgentPolicyResolver` 收敛为三参 `resolve(model, reasoningEffort, permission)`，不再接受 `executionProfile`。内部执行预算一律由服务端按「档位 → 预算」表推导（`AUTO` 回落 `STANDARD`），客户端无法再指定轮次或执行档位。

3. **非法/未知 effort 回落 AUTO 并告警，不抛异常**
   与 `AgentPolicyResolver` 既有「不打断对话」的契约一致；但服务端不会把它当作用户选择的档位去发参数（AUTO 不发原生参数）。

4. **能力查询扩展 `/api/settings/models`，不新增端点**
   `addModel()` 增加 `supportsReasoningEffort: boolean` 与 `reasoningEfforts: string[]`（不支持时仅 `["AUTO"]`），由 `ModelCapabilityRegistry.lookup(id)` 决定。前端据此渲染可选项。

5. **线路参数只在同一处推导，保证「显示 = 实发」**
   `ModelCapabilityRegistry` 新增 `reasoningEffortWire(modelId, effort)`，内部复用既有 `lookup()` + `nativeEffort()`，返回 `Optional<EffortWire(parameter, value)>`；AUTO / 不支持 / 无映射 → empty。`SpringAiAgentClient.applyEffort` 与观测侧都基于同一套 `lookup/nativeEffort`，不复制映射表。

6. **观测落点选会话诊断信息（`ChatSessionStats.Overview`）**
   新增 `reasoningEffort`（请求值）、`reasoningWireParameter`、`reasoningWireValue`（实发参数与值，未发时为 null），由 `ChatService.buildStats` 填充。`reasoningPolicy`（内部执行档位）保留。

7. **前端单一真相**
   `stores/chat.ts` 用 `reasoningEffort: ReasoningEffort` 替代 `reasoning: ReasoningLevel`；`defaultReasoningEffort` 替代 `defaultReasoning`。`SessionInfo.reasoning` 删除，恢复只用 `reasoningEffort`；后端返回空按 AUTO 处理。

8. **模型切换即降级**
   模型列表加载后维护 `modelCapability(modelId)`；切到不支持推理强度的模型时，若当前档位非 AUTO → `ElMessage.warning` 提示并复位 AUTO；下拉仅渲染「自动」且 `disabled`，附说明文案。

## Background & Context

| 项 | 现行事实 | 位置 |
|---|---|---|
| 请求字段 | `reasoning`（FAST/STANDARD/DEEP）与 `reasoningEffort` 并存 | `src/main/java/com/capsule/agentkey/dto/ChatRequest.java` L27-L35 |
| 解析器 | 三参重载 + 四参含 `executionProfile` 分支 | `service/AgentPolicyResolver.java` L48-L82 |
| 控制器 | `baseReasoning` 取 `session.getExecutionProfile()` | `controller/AgentChatController.java` L148、L157 |
| 会话列表 | 同时返回 `reasoning` 与 `reasoningEffort` | `controller/ChatSessionController.java` L67-L68 |
| 用户默认值 | `defaultReasoning = "STANDARD"` | `entity/UserSetting.java` L36；`SettingsController` L50/L67-68/L78 |
| 迁移现状 | 最新为 `V30__split_reasoning_effort_and_execution_profile.sql` | `src/main/resources/db/migration/` |
| 能力接口 | `listModels()` → `addModel()` | `controller/SettingsController.java` L116-L150 |
| 诊断聚合 | `ov.setReasoningPolicy(...)` | `service/ChatService.java` L487 |
| 前端控件 | 「快速/标准/深度」下拉 | `frontend/src/views/ChatView.vue` L336-L347 |
| 设置页 | 默认档位 radio | `frontend/src/views/SettingsView.vue` L53、L365-L479 |
| 发送载荷 | 传 `reasoning` | `frontend/src/services/sendMessageService.ts` L18/L28/L59 |

## Acceptance

- 聊天页只有一个推理强度控件，四档为「自动 / 低 / 中 / 高」；不存在「执行预算」「推理轮次」入口。
- 选中不支持推理强度的模型时，控件只剩「自动」且禁用，并显示「当前模型不支持推理强度」类说明；切换模型导致档位失效时弹出提示并复位自动。
- 切换会话、刷新/重启后，推理强度从 `reasoningEffort` 正确恢复；无值时为自动。
- 发送请求体只含 `reasoningEffort`，不再含 `reasoning`；后端代码中不再存在 `ChatRequest.getReasoning()`。
- `GET /api/settings/defaults` 返回 `reasoningEffort`；`PUT` 接受 `AUTO/LOW/MEDIUM/HIGH`，非法值返回参数错误。
- `GET /api/settings/models` 每项含 `supportsReasoningEffort` 与 `reasoningEfforts`。
- `GET /api/chat/sessions/{id}/stats` 的 `overview` 含 `reasoningEffort`，支持时含 `reasoningWireParameter` / `reasoningWireValue`，AUTO 时二者为 null。
- `mvn -o test` 无新增失败（如实记录既有 `ReActDiagnosticsIntegrationTest` 抖动）；`npx vue-tsc --noEmit`、`npm test -- --run` 通过；至少 1 条 Playwright 通过。

## 变更清单（决策已完成）

### 后端

| # | 文件 | 变更 |
|---|---|---|
| B1 | `src/main/resources/db/migration/V31__rename_user_setting_reasoning_to_reasoning_effort.sql`（新建） | 重命名列 + 值映射 + 默认值改 `AUTO` + `COMMENT ON COLUMN` |
| B2 | `entity/UserSetting.java` | 字段 `defaultReasoning` → `defaultReasoningEffort = "AUTO"`，`@Column(length = 20)`；类注释同步 |
| B3 | `controller/SettingsController.java` | `getDefaults`/`updateDefaults` 键改 `reasoningEffort`（非法值抛 `BusinessException(ErrorCode.PARAM_INVALID)`）；注入 `ModelCapabilityRegistry`；`addModel` 增加两个能力字段 |
| B4 | `dto/ChatRequest.java` | 删除 `reasoning` 字段与注释 |
| B5 | `controller/AgentChatController.java` | 删除 `baseReasoning`；`policyResolver.resolve` 改三参 |
| B6 | `service/AgentPolicyResolver.java` | 删除旧三参重载与 `executionProfile` 分支，收敛为 `resolve(model, reasoningEffort, permission)`；未知值回 AUTO + `log.warn` |
| B7 | `controller/ChatSessionController.java` | 删除 `item.put("reasoning", s.getExecutionProfile())` |
| B8 | `client/ModelCapabilityRegistry.java` | 新增 `record EffortWire(String parameter, String value)` 与 `reasoningEffortWire(modelId, effort)` |
| B9 | `dto/ChatSessionStats.java` + `service/ChatService.java` | `Overview` 增加 `reasoningEffort` / `reasoningWireParameter` / `reasoningWireValue`；`buildStats` 按会话 model + effort 填充 |

### 前端

| # | 文件 | 变更 |
|---|---|---|
| F1 | `src/types/chat.ts` | `ReasoningLevel` → `ReasoningEffort = 'AUTO'\|'LOW'\|'MEDIUM'\|'HIGH'`；新增 `REASONING_EFFORT_OPTIONS`（label + hint）；`SessionInfo.reasoning` → `reasoningEffort` |
| F2 | `src/types/api.ts` | `SessionInfo.reasoning` 删除；`ModelInfo` 增 `supportsReasoningEffort?` / `reasoningEfforts?`；`SessionStats.overview` 增三个可选字段 |
| F3 | `src/api/settings.ts` | `ChatDefaults.reasoning` → `reasoningEffort`；`updateDefaults` 载荷同步 |
| F4 | `src/stores/chat.ts` | `reasoning` → `reasoningEffort`；`defaultReasoning` → `defaultReasoningEffort`；会话恢复改读 `reasoningEffort`；新增 `modelEffortOptions` 与 `onModelChange` 降级逻辑 |
| F5 | `src/services/sendMessageService.ts` | 发送载荷 `reasoning` → `reasoningEffort`（含 resume 分支） |
| F6 | `src/views/ChatView.vue` | 下拉改四档 + 不支持时禁用仅自动 + 说明；模型切换时提示并复位 |
| F7 | `src/views/SettingsView.vue` | 默认档位 radio 改四档文案与字段名，保存载荷 `reasoningEffort` |
| F8 | `src/components/WorkbenchDock.vue` | 追踪面板新增一枚推理强度诊断 pill（有 wire 参数时显示 `参数=值`） |

### 测试

| # | 范围 | 内容 |
|---|---|---|
| T1 | 后端单测 | `AgentPolicyResolverTest`：effort 优先级、AUTO 回落 STANDARD、未知值回 AUTO |
| T2 | 后端单测 | `SettingsControllerTest`：defaults 读写 `reasoningEffort`、非法值报错、`listModels` 能力字段（支持/不支持两例） |
| T3 | 后端单测 | `ModelCapabilityRegistryTest` 增补 `reasoningEffortWire`：AUTO → empty、支持 → 参数/值、不支持 → empty |
| T4 | 后端单测 | `ChatService` 统计：支持模型写入 wire 字段、AUTO 时为空 |
| T5 | 前端 Vitest | `chat` store：从 `reasoningEffort` 恢复、空值回落 AUTO、切不支持模型复位 AUTO + 警告 |
| T6 | E2E | 新增 `frontend/e2e/reasoning-effort.spec.ts`：设置页保存「中」后重新加载仍为「中」；聊天页下拉只出现四档文案 |
| T7 | 全量 | `mvn -o test`、`npx vue-tsc --noEmit`、`npm test -- --run`，失败如实记录 |
| T8 | 文档 | 回写 `analysis-reasoning-effort-and-subagents.md`、`STATUS.md`、`architecture/02-model-gateway.md`、`architecture/06-frontend.md` |

## Verification Steps

1. `mvn -o test -Dtest=AgentPolicyResolverTest,ModelCapabilityRegistryTest,SettingsControllerTest`（定向）
2. `mvn -o test`（全量，记录 failure/skip 真实数字）
3. `cd frontend; npx vue-tsc --noEmit`
4. `cd frontend; npm test -- --run`
5. `cd frontend; $env:E2E_BASE_URL="http://localhost:5173"; $env:E2E_CHANNEL="msedge"; npx playwright test e2e/reasoning-effort.spec.ts`
6. 全局 grep 复核：`getReasoning\b`、`ReasoningLevel`、`defaultReasoning\b`、`"reasoning"` 在前后端均无残留（`execution_profile` / `reasoningPolicy` 保留）

## Required Approval

本 spec 覆盖 17 个源文件改动 + 1 个新迁移 + 6 组测试，且包含**破坏性删除**（`ChatRequest.reasoning`、`UserSetting.default_reasoning` 列名）。需用户确认后再进入编码；确认前不修改任何源码。
