# R8c 任务清单

> 详情与验收标准见 [spec.md](spec.md)。状态：**代码与测试已完成（2026-11-24）；真实模型 A/B 待凭据**。

## 实现

- [x] T1 新增 `agent/context/TokenEstimator.java`：CJK 1 token/字、其余 3.5 字符/token。
- [x] T2 新增 `agent/context/ContextPipeline.java`：固定顺序装配、固定段预算、`Stats`。
- [x] T3 `agent/context/HistoryTurnSelector.java`：新增 `selectByTokens` 整组裁剪。
- [x] T4 新增 `agent/context/ContextInspector.java`：按段分类统计并生成 `CONTEXT_REPORT` payload。
- [x] T5 `EventType` 新增 `CONTEXT_REPORT`。
- [x] T6 `service/AgentOrchestrator.java`：Invocation 增加 stats/initialMessageCount/sink；每轮模型调用前上报。
- [x] T7 `service/ReActAgentService.java`：`buildMessages` 改走 `ContextPipeline`；接通 sink；子任务与续跑路径补齐参数。
- [x] T8 `service/ContextSummaryService.java`：摘要提示词改为四字段。
- [x] T9 `application.yml`：新增 `agent.context.pipeline.enforce-token-budget=false`。

## 测试

- [x] T10 新增 `TokenEstimatorTest`。
- [x] T11 新增 `ContextPipelineTest`：顺序、TaskState 条件注入、裁剪统计、token 开关。
- [x] T12 `HistoryTurnSelectorTest` 增补 token 预算用例。
- [x] T13 新增 `ContextInspectorTest`：分段、摘要拆分、summaryShape。
- [x] T14 `ScriptedAgentLoopTest` 增补：`CONTEXT_REPORT` payload 断言。

## 验证

- [x] T15 `mvn -o -q compile` 通过。
- [x] T16 `mvn -o test` 全绿（693 tests / 0 failures / 18 skipped）。
- [ ] T17 真实模型 R7 L2/L3 A/B（含 R8b 回归）：本机无凭据，已记录待办，不以 scripted/单测替代结论。

## 文档

- [x] T18 `docs/UPDATE_PLAN.md` 14.12.7 追加 R8c 落地记录。
- [x] T19 勾选本文件全部完成项。
