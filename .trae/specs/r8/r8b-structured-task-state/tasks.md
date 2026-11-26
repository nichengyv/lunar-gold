# R8b 任务清单

> 详情与验收标准见 [spec.md](spec.md)。状态：**已实现（2026-11-24）**，仅真实模型 A/B 待跑。

## 实现

- [x] T1 新增 `agent/context/TaskState.java`：只读投影记录 + `isWorthInjecting()`。
- [x] T2 新增 `agent/context/TaskStateProjector.java`：从历史、计划、Run 状态/停止原因投影 objective/status/steps/filesTouched/decisions/openQuestions；trace 解析失败降级。
- [x] T3 新增 `agent/context/TaskStateMessage.java`：固定文案与 `toNode`，含「只读快照」与「无关则忽略旧任务」约束。
- [x] T4 新增 `agent/context/HistoryTurnSelector.java`：按 USER 分组的整组裁剪，最新 turn 必留。
- [x] T5 新增 `agent/context/ToolTraceCompactor.java`：历史 assistant 的 `trace.tools` 压缩为动作 + 结果摘要，8 项 / 400 字上限。
- [x] T6 `service/AgentRunService.java`：新增 `SessionTaskSnapshot` 与只读 `latestSessionTask(userId, sessionId)`（最新非空计划优先；无计划仅 `CANCELLED/FAILED`）。
- [x] T7 `service/ReActAgentService.java`：`buildMessages` 增加 `injectTaskState` 参数；system 后注入 TaskState；历史块改用 `HistoryTurnSelector` + `ToolTraceCompactor`；新增 `projectTaskState`。
- [x] T8 `agent/context/ContextCondenser.java`：pinned 段保护（摘要起点、滑窗下限）；现有行为在无 TaskState 时不变。
- [x] T9 `agent/context/ContextAssembler.java`：`SYNTHETIC_PREFIXES` 增加 TaskState 头；计划软注入插到 pinned 段之后。

## 测试

- [x] T10 新增 `TaskStateProjectorTest`：字段投影、`CANCELLED` 空计划仍注入、非法 trace 降级。
- [x] T11 新增 `TaskStateMessageTest`：段落完整、空列表省略、执行约束存在。
- [x] T12 新增 `HistoryTurnSelectorTest`：整组丢弃、最新 turn 必留、首条为 USER。
- [x] T13 新增 `ToolTraceCompactorTest`：动作/结果、失败原因、超限截断、非法 trace 原样返回。
- [x] T14 `ContextCondenserTest` 增补：TaskState 不被摘要/滑窗吞掉。
- [x] T15 `ScriptedAgentLoopTest` 增补：上一轮已停止 + 新话题时，首个模型快照 `index 1` 为 TaskState，含「已停止」与旧文件路径，历史 assistant 含「本轮工具动作」。
- [x] T16 `AgentRunServiceTest` 增补：`latestSessionTask` 两种分支。

## 验证

- [x] T17 `mvn -o -q compile` 通过。
- [x] T18 `mvn -o test` 全绿：**675 tests / 0 failures / 18 skipped，BUILD SUCCESS**（新增 23 个用例）。
- [x] T19 真实模型 R7 L2/L3 A/B：本机无凭据，已并入 R8c 统一管线验证，不伪造结论。

## 文档

- [x] T20 `docs/UPDATE_PLAN.md` 14.12.7 追加 R8b 落地记录（改动文件、测试结论、A/B 待办）。
- [x] T21 勾选本文件全部完成项。
