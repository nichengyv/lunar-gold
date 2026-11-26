# R8c 统一上下文管线与可观测 - Product Requirements Document

> 状态：**代码与测试已完成（2026-11-24）；真实模型 A/B 待凭据**。范围来源：[docs/UPDATE_PLAN.md 14.12.5](../../../../docs/UPDATE_PLAN.md) 的 R8c（P2）。
> R8a/R8b 已完成，本批次只统一装配与观测，不改 ReAct 控制流、工具协议和 R8a 停止链路。

## Overview

- **Summary**：把初始上下文装配收敛到 `ContextPipeline` 单一入口，用估算 token 统计并固定各段预算比例；每轮模型调用前产出 `CONTEXT_REPORT` 事件，记录各段消息数/字符/估算 token 与裁剪结果；会话摘要改为四字段结构。
- **Purpose**：R8b 之后，system、TaskState、摘要、历史、计划、本轮各自在不同层拼装，字符预算与 condense 窗口又是两套口径，出问题只能靠读代码猜。需要一条可回放、可开关回滚的统一管线。
- **Target Users**：桌面端本地单用户；Web 端共用同一后端。

## 已核实的现状

| 事实 | 位置 |
|---|---|
| 初始装配在 `buildMessages` 内逐段拼装，历史用手写字符循环裁剪 | `service/ReActAgentService.java:898-1070` |
| 每轮装配入口 `assembleContext`，condense 开关关闭时直接返回原列表 | `service/AgentOrchestrator.java:700-715` |
| R8b 已提供按 turn 整组裁剪与轨迹压缩 | `agent/context/HistoryTurnSelector.java`、`ToolTraceCompactor.java` |
| 摘要经 Advisor 追加在 system 内部，标记为「【会话历史摘要】」 | `client/SessionMemoryAdvisor.java:38-40` |
| Run 事件已有读写与查询接口 | `agent/run/RunEventStore.java:42`、`controller/AgentChatController.java:461` |
| 压缩窗口/摘要阈值按字符配置 | `application.yml` 的 `agent.context.condense.*` |

## Goals

1. 初始装配只经 `ContextPipeline`，顺序固定：system → TaskState → 历史 → 计划快照 → 本轮。
2. 用 `TokenEstimator` 估算各段 token，并按固定比例给出预算；默认只观测不改变现有裁剪量，显式开启后才按 token 预算收紧。
3. 每次模型调用前写一条 `CONTEXT_REPORT` 事件：轮次、各段消息数/字符/估算 token/预算/是否超限、历史裁剪 turn 数、condense 移除消息数。
4. 会话摘要输出四字段：目标 / 已完成 / 关键结论 / 待办。
5. 复用现有 `GET /api/chat/runs/{runId}/events` 作为只读诊断入口，不新增敏感内容。

## Non-Goals

- 不改 ReAct 循环、工具协议、审批、停止与续跑。
- 不把完整消息正文写进事件（隐私与体积），只写统计段。
- 不做真实 tokenizer 依赖（会引入模型相关包与大体积资源）。
- 不在本批次跑真实模型 A/B（无凭据），仅保留配置开关与确定性测试。

## 设计决策

1. **默认行为不变，token 预算默认不强制**：`agent.context.pipeline.enforce-token-budget=false`。关闭时历史仍按 R8b 的条数 + 字符预算选择，管线只做统计；打开后才用 `HistoryTurnSelector.selectByTokens` 收紧。这样 R8c 可独立提交、可回滚，A/B 前不改变线上效果。
2. **预算比例固定**：以历史字符预算 H 为基准，window = 2H；各段上限为 system 10%、TaskState 5%、摘要 15%、计划 5%、历史 55%、本轮 10%（合计 100%）。比例是常量，不随档位变化；H 随推理档位变化，因此总量仍按档位伸缩。
3. **token 估算用确定性近似**：CJK/全角按 1 token/字，其余按 3.5 字符/token 向上取整。实现简单、可测试、无外部依赖；报告标注 `estimate=heuristic`。
4. **报告在模型调用前生成**：由 `AgentOrchestrator` 对**实际发送的列表**统计，避免“报告的是装配中间态、发出去的是另一个列表”。第 1 轮的裁剪 turn 数由 `ContextPipeline.Stats` 带入；后续轮次记录 condense 移除消息数。
5. **摘要四字段是提示词约束，不做内容重排**：`ContextSummaryService` 要求模型按四行标签输出；若模型未遵守，保留原文并写 `summaryShape=unstructured` 到报告，不硬塞字段造成误导。
6. **事件复用现有链路**：新增 `EventType.CONTEXT_REPORT`，payload 为统计 Map；查询仍走现有 events 接口，前端无需改动。
7. **报告失败静默降级**：写事件失败只记 debug 日志，不能影响模型调用。

## Functional Requirements

### FR-1 TokenEstimator

新增 `agent/context/TokenEstimator.java`：

```java
public static int estimate(String text);                 // null/空串 -> 0
public static int estimateMessages(List<ObjectNode> messages); // 累加 content
```

规则：码点 ≥ 0x2E80 视为 CJK（含全角标点），每字 1 token；其余字符每 3.5 个 1 token，向上取整；结果最小为 1（非空文本）。

### FR-2 预算与管线

新增 `agent/context/ContextPipeline.java`：

```java
public record SegmentBudget(int windowTokens, int system, int taskState, int summary,
                            int plan, int history, int current) {
    public static SegmentBudget of(int historyCharBudget);
}
public record Stats(int historySelectedMessages, int historyTrimmedTurns,
                    int historyTokens, int totalTokens, boolean historyOverBudget) {}
public record Assembly(List<ObjectNode> messages, Stats stats) {}

public Assembly assemble(String systemContent,
                         TaskState taskState,
                         List<ChatMessage> history,
                         int historyCountLimit,
                         int historyCharBudget,
                         List<ObjectNode> planMessages,
                         List<ObjectNode> currentMessages,
                         boolean enforceTokenBudget);
```

- 顺序固定：system → TaskState（有且 `isWorthInjecting`）→ 历史 → 计划快照 → 当前轮。
- 历史选择：`enforceTokenBudget=false` 用 `HistoryTurnSelector.select(history, countLimit, charBudget)`；`true` 用新增的 `selectByTokens(history, countLimit, budget.history())`。
- `Stats.historyTrimmedTurns` = 原始 turn 组数 − 选中 turn 组数；`historyOverBudget` = 估算 token 超过 `budget.history()`。
- 消息节点构造（含 `cancelled` 标记与 `ToolTraceCompactor`）从 `buildMessages` 移入管线。
- `totalTokens` 为全部输出消息的估算和；不裁剪 system 与当前轮，只报告超限。

### FR-3 历史 token 选择

`HistoryTurnSelector` 新增：

```java
public static List<ChatMessage> selectByTokens(List<ChatMessage> history, int maxMessages, int tokenBudget);
```

- 复用 `group()`，从最新 turn 整组纳入；最新 turn 无条件保留。
- 预算判断用 `TokenEstimator.estimate(content)` 累加。
- 现有 `select(...charBudget)` 保留，R8b 用例不动。

### FR-4 报告与事件

新增 `agent/context/ContextInspector.java`：

```java
public static Map<String, Object> inspect(List<ObjectNode> messages,
                                          int initialMessageCount,
                                          int round,
                                          ContextPipeline.Stats initialStats,
                                          int condensedRemovedMessages,
                                          SegmentBudget budget);
```

分类规则：
- 第 1 条 system 计入 `system`；若含「【会话历史摘要】」，其后的 token 计入 `summary`；
- 紧随其后的 `【任务状态 TaskState】` 计入 `taskState`；
- `【当前计划 Current plan】` 计入 `plan`；
- 下标 < `initialMessageCount - 1` 的消息计入 `history`；
- 其余（初始本轮 user 及其后的 tool/提示）计入 `current`。

payload 字段：
```json
{"round":1,"estimate":"heuristic","totalTokens":1234,
 "segments":[{"name":"system","messages":1,"chars":900,"tokens":430,"capTokens":600,"overBudget":false}],
 "historySelectedMessages":6,"historyTrimmedTurns":2,
 "condensedRemovedMessages":0,
 "planInjected":true,"taskStateInjected":true,
 "summaryShape":"structured|unstructured|absent"}
```

- `EventType` 新增 `CONTEXT_REPORT`。
- `AgentOrchestrator.Invocation` 新增三个字段：`ContextPipeline.Stats initialContextStats`、`int initialMessageCount`、`Consumer<Map<String,Object>> contextReportSink`。
- 每轮模型调用前：先 `assembleContext` 得到实际列表，统计 `before - after` 作为 condense 移除数，再调用 sink；sink 为空或异常时静默跳过。
- `ReActAgentService` 提供 sink：`runEventStore.append(runId, CONTEXT_REPORT, payload)`；`runEventStore` 或 `runId` 为空时返回 null。
- 子任务同样上报（childRunId 存在时）；续跑路径 `initialContextStats=null`、`initialMessageCount=现有消息数`。

### FR-5 四字段摘要

`ContextSummaryService` 的摘要提示词改为要求严格输出：

```text
目标：
已完成：
关键结论：
待办：
```

- 每段 1～3 条短句，总长不超过现有摘要上限。
- 不解析、不重排；仅在 `ContextInspector` 中检测四标签是否齐全，写 `summaryShape`。

## 影响面与兼容性

| 文件 | 改动性质 |
|---|---|
| `agent/context/TokenEstimator.java` | 新增 |
| `agent/context/ContextPipeline.java` | 新增 |
| `agent/context/ContextInspector.java` | 新增 |
| `agent/context/HistoryTurnSelector.java` | 新增 token 重载 |
| `agent/run/AgentRunEvent`/`EventType` | 新增 `CONTEXT_REPORT` |
| `service/AgentOrchestrator.java` | Invocation 字段 + 每轮上报 |
| `service/ReActAgentService.java` | `buildMessages` 走管线；sink 接线 |
| `service/ContextSummaryService.java` | 摘要提示词四字段 |
| `application.yml` | 新增 `agent.context.pipeline.enforce-token-budget=false` |

- 无数据库迁移（事件表已有 payload）。
- 默认 `enforce-token-budget=false`，历史体积与 R8b 一致；报告只新增事件行。
- 回滚：删除事件写入 + 管线调用即可恢复；开关可单独关闭 token 收紧。

## 验证计划

1. `mvn -o -q compile`。
2. `mvn -o test` 全绿；以 675 tests / 18 skipped 为基线，只增不减。
3. 新增用例：
   - `TokenEstimatorTest`：中英混排、空串、全角标点。
   - `ContextPipelineTest`：固定顺序、TaskState 条件注入、历史裁剪 turn 统计、token 强制开关。
   - `HistoryTurnSelectorTest` 增补 token 预算整组裁剪。
   - `ContextInspectorTest`：分段归属、system 内摘要拆分、round 1 裁剪数、summaryShape。
   - `ScriptedAgentLoopTest` 增补：忽略 `/events` 事件写入断言，验证 `CONTEXT_REPORT` payload 含 `segments` 与 `round`。
4. 真实模型 A/B（含 R8b 回归）：本机无凭据不执行，记录为待办。
5. 更新 `docs/UPDATE_PLAN.md` 14.12.7 与本规格 `tasks.md`。

## 风险与回滚

- **风险 1**：报告中字符/token 统计口径与真实 tokenizer 有偏差 → payload 标注 `estimate=heuristic`，只用于相对比较。
- **风险 2**：事件量增加（每轮一条）→ 单条仅统计字段，无正文；随 Run 生命周期清理。
- **风险 3**：管线 refactor 改变历史顺序 → 顺序由单元测试与 scripted 快照双重锁定。
- **风险 4**：摘要四字段降低摘要信息密度 → 保留原文兜底与 `summaryShape` 标记，后续 A/B 再调。
