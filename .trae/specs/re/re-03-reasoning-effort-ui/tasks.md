# RE-03 单一推理强度 UI 与观测 - 任务拆分

> 状态：已实施（2026-12-02）。
> 依据：[spec.md](spec.md)。严格按顺序执行，每步完成后再进入下一步。

## [x] T1 迁移与实体

- 新建 `src/main/resources/db/migration/V31__rename_user_setting_reasoning_to_reasoning_effort.sql`：
  - `ALTER TABLE user_setting RENAME COLUMN default_reasoning TO default_reasoning_effort;`
  - `UPDATE`：`FAST→LOW`、`STANDARD→MEDIUM`、`DEEP→HIGH`，其余 `AUTO`（用 `CASE UPPER(...)`）。
  - `ALTER COLUMN ... SET DEFAULT 'AUTO';`
  - `COMMENT ON COLUMN user_setting.default_reasoning_effort IS ...`（说明是模型原生推理强度，不是工具轮次）。
- `entity/UserSetting.java`：`defaultReasoning` → `defaultReasoningEffort`，默认 `"AUTO"`，`@Column(length = 20)`；类注释里「推理档位」改「推理强度」。
- 复核点：`application.yml` 若有 `ddl-auto=validate`，列名必须与迁移一致。

## [x] T2 删除旧 reasoning 链路（后端）

- `dto/ChatRequest.java`：删除 `private String reasoning;` 与其注释块，保留 `reasoningEffort`。
- `controller/AgentChatController.java` L147-L158：删除 `baseReasoning`；`policyResolver.resolve(model, effort, permission)` 三参。
- `service/AgentPolicyResolver.java`：删除 `resolve(model, reasoning, permission)`；四参方法改为三参 `resolve(model, reasoningEffort, permission)`；内部 `AgentPolicy.Reasoning reasoning = effort.executionProfile() == null ? STANDARD : effort.executionProfile();`；未知非空值 `log.warn` 后按 AUTO。
- `controller/ChatSessionController.java` L67：删除 `item.put("reasoning", ...)`，只留 `reasoningEffort`。
- 复核：`grep "getReasoning\b"`、`grep "policyResolver.resolve"`、`grep "applyAgentPolicy"` 全部调用点编译通过。

## [x] T3 设置默认值与模型能力接口

- `controller/SettingsController.java`：
  - 构造注入 `ModelCapabilityRegistry`（`@RequiredArgsConstructor` 加 `private final`）。
  - `getDefaults` / `updateDefaults` 的键改 `reasoningEffort`；新增私有 `normalizeEffort(String)`：trim + 大写，非法抛 `BusinessException(ErrorCode.PARAM_INVALID, "推理强度只能是 AUTO/LOW/MEDIUM/HIGH")`。
  - `addModel(...)` 增加：`supportsReasoningEffort`（能力布尔）与 `reasoningEfforts`（支持时 `["AUTO","LOW","MEDIUM","HIGH"]`，否则 `["AUTO"]`）。
  - 类注释中「默认模型/推理档位/权限」改「默认模型/推理强度/权限」。
- 复核：`listRemoteModels` 返回的 id 直接用于能力查表（与 `SpringAiAgentClient` 收到的 model 同名）。

## [x] T4 线路参数统一推导 + 观测落库

- `client/ModelCapabilityRegistry.java`：新增
  - `public record EffortWire(String parameter, String value) {}`
  - `public Optional<EffortWire> reasoningEffortWire(String modelId, String effort)`：effort 为空或 `AUTO` → empty；`lookup(modelId)` 不支持 → empty；`nativeEffort` 空 → empty；否则返回 `(reasoningEffortParam, nativeValue)`。
- `dto/ChatSessionStats.java`：`Overview` 增加 `reasoningEffort`、`reasoningWireParameter`、`reasoningWireValue`，注释写明「请求值 / 实发线路参数 / 实发值；AUTO 或模型不支持时为 null」。
- `service/ChatService.java` L479-L491：字段注入 `ModelCapabilityRegistry`；`ov.setReasoningPolicy(...)` 保留不动；新增读取 `session.getReasoningEffort()`（空按 `AUTO`）写入 `reasoningEffort`，再 `reasoningEffortWire(session.getModel(), effort).ifPresent(...)` 写 wire 两字段。
- 明确不做：不新增 `agent_run` 列，`providerAccepted` 与 reasoning token 保持「未知」，写进文档。
- 复核：`SpringAiAgentClient.applyEffort` 不改逻辑（仍用 `supportsReasoningEffort` + `nativeEffort`），只是与观测共用同一查表规则。

## [x] T5 前端类型与数据源

- `src/types/chat.ts`：
  - 删 `ReasoningLevel`，加 `export type ReasoningEffort = 'AUTO' | 'LOW' | 'MEDIUM' | 'HIGH';`
  - 加 `export const REASONING_EFFORT_OPTIONS: { value: ReasoningEffort; label: string; hint: string }[]`：自动/低/中/高，hint 说明「请求模型使用相应推理强度」。
  - `SessionInfo.reasoning` → `reasoningEffort?: ReasoningEffort`（`reasoning` 删除）。
- `src/types/api.ts`：删除 `SessionInfo.reasoning`；`ModelInfo` 增可选 `supportsReasoningEffort` / `reasoningEfforts`；`SessionStats.overview` 增三个可选字段。
- `src/api/settings.ts`：`ChatDefaults.reasoning` → `reasoningEffort`；`updateDefaults` 载荷同步。
- 复核：`grep ReasoningLevel` 与 `grep "reasoning\b"` 清理干净。

## [x] T6 前端 store 与发送链路

- `src/stores/chat.ts`：
  - state：`reasoning` → `reasoningEffort: ReasoningEffort = 'AUTO'`；`defaultReasoning` → `defaultReasoningEffort: ReasoningEffort = 'AUTO'`。
  - `loadDefaults()`：读 `d.reasoningEffort`。
  - 会话切换/恢复：`session.reasoningEffort ?? this.defaultReasoningEffort`（空 → AUTO）。
  - 新增 `modelEffortOptions(modelId)`（依赖已加载的模型列表能力字段）与 `onModelChange(model)`：无能力字段视为未知 → 不支持；当前档位非 AUTO 时 `ElMessage.warning('当前模型不支持推理强度，已切换为自动')` 并复位 AUTO。
- `src/services/sendMessageService.ts`：`reasoning` → `reasoningEffort`（首发与 resume 两处）。
- 复核：`api/agent.ts` 若对 `reasoning` 有类型约束一并改。

## [x] T7 前端界面

- `src/views/ChatView.vue` L336-L347：下拉改 `REASONING_EFFORT_OPTIONS`；`disabled` 当当前模型不支持；下方（或 tooltip）说明「当前模型不支持推理强度，使用自动」；模型切换处调用 store 的 `onModelChange`。
- `src/views/SettingsView.vue` L53 / L365-L479：radio group 改四档（自动/低/中/高），字段与保存载荷改 `reasoningEffort`；文案不出现「轮次」「预算」。
- `src/components/WorkbenchDock.vue` L298 附近：新增一枚 pill，`overview.reasoningEffort` 存在时显示 `推理强度 {label}`，`reasoningWireParameter` 非空时叠加 `参数=值`；保留原 `reasoningPolicy` pill。
- 复核：文案只承诺「请求模型使用相应推理强度」。

## [x] T8 测试

- 后端：
  - `AgentPolicyResolverTest`：LOW/MEDIUM/HIGH/AUTO/未知值；AUTO → `Reasoning.STANDARD`；LOW → `FAST`；三参签名。
  - `ModelCapabilityRegistryTest`：`reasoningEffortWire` 三条。
  - `SettingsControllerTest`（无则新建）：defaults 读写、非法值、`listModels` 能力字段。
  - `ChatService` 统计单测（若已有测试类则补充）：wire 字段。
- 前端 Vitest：`stores/chat` 的 effort 恢复 / 空值回落 / 模型降级。
- 全局 grep mock 桩：`session.reasoning`、`ChatDefaults`、`reasoning:` 在 `frontend/src/**` 与 `src/test/**` 内全部修正。

## [x] T9 E2E

- 新增 `frontend/e2e/reasoning-effort.spec.ts`：
  - 设置页把默认推理强度设为「中」，刷新后仍为「中」；
  - 聊天页推理强度下拉只出现「自动/低/中/高」四项，且页面无「深度」「执行预算」文案。
- 运行命令见 spec 第 Verification Steps 第 5 条。

## [x] T10 全量验证与文档

- 依次执行 spec 的 5 条验证命令，如实记录 tests / failure / skipped 数字；不宣称全绿。
- 回写：
  - `docs/analysis-reasoning-effort-and-subagents.md`：RE-03 标已完成并补「完成记录」，写明 `providerAccepted`/reasoning token 未落库。
  - `docs/STATUS.md`：能力边界补一句「推理强度为模型原生参数，不支持时只有自动」。
  - `docs/architecture/02-model-gateway.md`：补 `reasoningEffortWire` 与观测字段。
  - `docs/architecture/06-frontend.md`：补单一推理强度控件与降级规则。
