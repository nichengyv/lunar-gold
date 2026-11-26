# R8b 结构化任务态与按 turn 裁剪 - Product Requirements Document

> 状态：**已完成（2026-11-24）**；真实模型 A/B 并入 R8c 统一验证。范围来源：[docs/UPDATE_PLAN.md 14.12.5](../../../../docs/UPDATE_PLAN.md) 的 R8b（P1）。
> R8a 已完成，本批次只在其上扩展，不重做停止链路与边界提示。

## Overview

- **Summary**：把「会话当前/上一任务是什么、做到哪、改了哪些文件、是否已停止」投影成一段只读的 `TaskState`，固定插在 system 之后；历史不再按字符硬切，而是按 turn 整组保留，并把工具轨迹压成「动作 + 结果摘要」。
- **Purpose**：R8a 已解决「停止后仍续跑」的显式提示，但模型仍看不到任务结构：计划在 `plan_json`、文件改动在 trace、停止原因在 `agent_run.stop_reason`，三者没有进入同一段上下文。历史裁剪还可能从 assistant 中间开始，导致任务被截断。
- **Target Users**：桌面端本地单用户；Web 端共用同一后端行为。

## 已核实的事实（避免重复调查）

| 事实 | 位置 |
|---|---|
| 每轮上下文唯一装配入口 | `service/AgentOrchestrator.java:709-711`（`assembleContext`）、`service/ReActAgentService.java:560-565`（初始 `buildMessages`） |
| 当前历史裁剪：条数 + 字符预算，从末尾硬切 | `service/ReActAgentService.java:999-1021` |
| 计划快照注入为 user 消息，位置在历史之后、本轮之前 | `service/ReActAgentService.java:1024-1028`、`:1057-1070` |
| 摘要由 Advisor 追加到 system 内部 | `client/SessionMemoryAdvisor.java:38-66` |
| 计划权威源 `agent_run.plan_json` | `agent/run/RunEventStore.java:62-85`、`service/AgentRunService.java:533-536` |
| 停止原因 `agent_run.stop_reason`（R8a） | `entity/AgentRun.java:107-109`、`service/AgentRunService.java:401-423` |
| 会话最近终态 Run 查询（R8a 已实现） | `service/AgentRunService.java:577-584` |
| 历史消息无 `turn_id` 列；assistant 的 `trace` 内含 `turnId/tools/changes` | `entity/ChatMessage.java:34-46`、`controller/support/ChatStreamBridge.java:552-569` |
| 压缩摘要从下标 1 开始覆盖，滑窗从下标 1 开始淘汰 | `agent/context/ContextCondenser.java:212-260`、`:305-333` |
| 压缩器已识别合成消息前缀 | `agent/context/ContextAssembler.java:44-46`、`:214-220` |
| 子任务复用 `buildMessages`，不能注入会话任务态 | `service/ReActAgentService.java:664-671` |

## Goals

1. 新增 `TaskState{objective,status,steps,filesTouched,decisions,openQuestions}`，只读投影，写入事实源仍是 `plan_json` + 事件流。
2. 拼装顺序固定：system → TaskState → 历史 → 计划快照 → 本轮 user；其中 Advisor 摘要在 system 内部，天然位于 TaskState 之前。
3. 历史按 turn 整组裁剪，绝不从 assistant/tool 中间开始；工具轨迹回放为「动作 + 结果摘要」。
4. 上一轮 `CANCELLED/FAILED` 时，TaskState 必须显式给出未完成状态与「不要继续旧任务」约束。
5. 任务态与轨迹摘要都有字符上限，整体不抬高现有历史预算。

## Non-Goals

- 不新增 `chat_message.turn_id` 列或数据库迁移（见决策 2）。
- 不重写 ReAct 控制流、工具协议、审批链路。
- 不引入 `ContextPipeline`、token 估算、`CONTEXT_REPORT` 事件（R8c）。
- 不改摘要为四字段结构，不移动 Advisor 的注入位置。
- 不做启动自动续跑；真实模型 A/B 不在本机执行（见验证计划）。

## 设计决策

1. **TaskState 只读投影，不双写**：`TaskState` 每次请求从 `plan_json`、`agent_run.state/stop_reason`、历史 `trace` 现算；不落库、不参与状态迁移，避免与计划快照不一致。
2. **不新增 `turn_id` 列，turn 由历史结构推导**：数据库里只有 assistant 的 `trace.turnId`，user 消息没有；为裁剪新增列需要迁移 + 改所有保存路径。历史天然以 USER 消息分界，按「USER 开始一组，后续 assistant/tool/system 归入该组」分组，结果与 `turn_id` 等价且确定可测。`trace.turnId` 仅用于 R8c 若需精确归因时再持久化。
3. **TaskState 在 `buildMessages` 注入，而不是每轮重算**：任务态在本轮开始时快照；运行中的计划变化仍由现有 `update_plan` + 计划快照承担，不引入第二条 live 更新链路。
4. **压缩器把 TaskState 视为 pinned 段**：摘要/滑窗从 pinned 段之后开始，避免刚注入的任务态被第一轮压缩就吃掉；无 TaskState 时行为与现在完全一致（pinnedEnd=1）。
5. **计划软注入插到 pinned 段之后**：`ContextAssembler.injectPlan` 的插入下标改为 `pinnedEnd`，保证 TaskState 永远紧跟 system。
6. **工具轨迹压缩只作用于历史回放**：当前 run 的工具消息由主循环权威持有，不做二次加工；历史 assistant 的 `trace.tools` 是唯一可回放的轨迹来源。
7. **子任务不注入会话任务态**：`buildMessages` 增加 `injectTaskState` 开关，子任务传 `false`。
8. **状态文案中性**：`CANCELLED` 只写「已停止（任务未完成）」并追加「不要继续旧任务」，不提供错误码、不进入失败分级，避免模型误判需要重试。

## Functional Requirements

### FR-1 TaskState 数据结构与投影

新增 `src/main/java/com/capsule/agentkey/agent/context/TaskState.java`：

```java
public record TaskState(String objective, String status, List<Step> steps,
                        List<String> filesTouched, List<String> decisions,
                        List<String> openQuestions) {
    public record Step(String title, String status) {}
    public boolean isWorthInjecting(); // steps 非空，或 status 以 CANCELLED/FAILED 开头
}
```

新增 `agent/context/TaskStateProjector.java`：

```java
public static TaskState project(List<ChatMessage> history, List<PlanStep> plan,
                                String state, String stopReason, String currentPrompt)
```

| 字段 | 来源与规则 | 上限 |
|---|---|---|
| `objective` | 历史中最后一条非空 USER 消息（压缩空白）；没有则用 `currentPrompt` | 200 字符 + `…` |
| `status` | `state` 原样；`CANCELLED` 且有 `stopReason` 时为 `CANCELLED:USER_STOP`；缺失为 `UNKNOWN` | — |
| `steps` | `plan` 的 `title/status` | 12 步 |
| `filesTouched` | 最近 5 条 assistant 的 `trace.changes[].path`，按出现顺序去重 | 10 个 |
| `decisions` | 状态为 `completed` 的步骤 → `已完成：<title>` | 6 条 |
| `openQuestions` | 最近 5 条 assistant 的 `trace.tools[]` 中 `ask_user_question` 且 `status=running`，取 `args.question` | 3 条 |

- 所有 `trace` 解析失败均跳过该消息，不抛异常。
- `history` 为 `null` 时按空历史处理。

### FR-2 TaskState 文案

新增 `agent/context/TaskStateMessage.java`：

```java
public static final String HEADER = "【任务状态 TaskState】";
public static String format(TaskState state);
public static ObjectNode toNode(TaskState state, ObjectMapper mapper); // role=user
```

固定结构：

```text
【任务状态 TaskState】
说明：这是系统根据上一轮计划、工具结果与运行状态生成的只读快照，不是新的用户指令。
目标：<objective 或 未记录>
状态：<进行中 | 已停止（用户主动停止，任务未完成）| 失败（任务未完成）| 已完成>
计划：
1. [completed] <title>
已改动文件：a.java、b.java
关键决策：
- 已完成：<title>
待确认问题：
- <question>
执行约束：先判断用户本轮消息是否属于该任务；若无关，忽略上述任务态直接回答，不要调用旧任务的工具。
```

- `steps` 为空时计划段写「（上一轮未建立计划）」。
- 空列表段落整段省略，不输出空标题。

### FR-3 历史按 turn 裁剪

新增 `agent/context/HistoryTurnSelector.java`：

```java
public static List<ChatMessage> select(List<ChatMessage> history, int maxMessages, int charBudget);
static List<List<ChatMessage>> group(List<ChatMessage> history); // 包级可见，供测试
```

分组规则：
- USER 消息开启新 turn；
- ASSISTANT/TOOL/SYSTEM 追加到当前 turn；
- 首个 USER 之前的 SYSTEM 消息（如 R8a 边界提示被追加在末尾，不受影响）单独成组。

选择规则：
- 从最新 turn 往前整组纳入；
- 最新 turn 无条件保留（即使超出预算）；
- 加入下一组会超过 `maxMessages` 或 `charBudget` 时停止；
- 结果按原顺序展平，首条必须是该组的 USER（preamble SYSTEM 组除外）。

### FR-4 工具轨迹压缩

新增 `agent/context/ToolTraceCompactor.java`：

```java
public static final String MARKER = "（本轮工具动作：";
public static String append(String content, String traceJson);
```

- 仅 assistant 消息调用；`trace.tools` 为空或非法时原样返回。
- 每项输出 `<tool>(<关键参数>) → 成功/失败/未完成`，失败时追加 `：<error 前 60 字>`。
- 关键参数从 `args` JSON 依次取 `path/file_path/pattern/query/command/dir`，再退化为参数原文；单项截断 60 字。
- 最多 8 项、整体摘要 400 字；超出时追加「…（其余动作略）」。

### FR-5 服务层接入

`service/AgentRunService.java` 新增：

```java
public record SessionTaskSnapshot(String state, String stopReason, List<PlanStep> plan) {}

@Transactional(readOnly = true)
public Optional<SessionTaskSnapshot> latestSessionTask(Long userId, Long sessionId);
```

查询规则（只读，最多扫 5 条顶层 Run）：
1. 按 `findByUserIdAndParentRunIdIsNullAndSessionIdOrderByCreateTimeDescIdDesc` 倒序；
2. 取最新一条 `plan_json` 非空的 Run，返回它的 `state/stopReason/plan`；
3. 若都没有计划，取最近一条终态 Run；仅当为 `CANCELLED/FAILED` 时返回 `state/stopReason` + 空计划；
4. 其它情况返回 `Optional.empty()`。

`service/ReActAgentService.java`：

- `buildMessages(...)` 增加最后一个参数 `boolean injectTaskState`。
- 主 `execute` 传 `true`；`runSubtask` 传 `false`。
- 新增 `private TaskState projectTaskState(Long userId, Long sessionId, List<ChatMessage> history, String currentPrompt)`：
  - `agentRunService == null` 或查询异常 → `TaskStateProjector.project(history, List.of(), null, null, currentPrompt)`；
  - 正常路径用 `latestSessionTask` 的返回值。
- 在 system 消息之后：
  ```java
  TaskState taskState = projectTaskState(userId, sessionId, history, userPrompt);
  if (taskState.isWorthInjecting()) messages.add(TaskStateMessage.toNode(taskState, mapper));
  ```
- 历史块改为：
  ```java
  int countLimit = policy.reasoning().historyCount(!ragContext.isEmpty());
  int charBudget = policy.reasoning().historyCharBudget();
  for (ChatMessage msg : HistoryTurnSelector.select(history, countLimit, charBudget)) {
      String content = ...cancelled 标记不变...;
      if (msg.getRole() == ChatMessage.MessageRole.ASSISTANT) {
          content = ToolTraceCompactor.append(content, msg.getTrace());
      }
      ...
  }
  ```

### FR-6 压缩器保护 pinned 段

`agent/context/ContextCondenser.java`：

- 新增 `private static final List<String> PINNED_PREFIXES = List.of(TaskStateMessage.HEADER);`
- 新增 `private int pinnedEnd(List<ObjectNode> messages)`：从下标 1 起连续匹配 pinned 前缀的终点（无 TaskState 时为 1）。
- `applySummaryIfNeeded`：摘要起始下标与 `protectedStart` 下限都改用 `pinnedEnd`；`summaryEnd` 初始化取 `max(summaryEnd, pinnedEnd)`。
- `applyWindow`：`cut` 的下限从 1 改为 `pinnedEnd`，清理区间改为 `subList(pinnedEnd, cut)`。
- 无 TaskState 的既有输入结果不变（现有 8 个用例必须保持通过）。

`agent/context/ContextAssembler.java`：

- `SYNTHETIC_PREFIXES` 追加 `TaskStateMessage.HEADER`，避免检索查询把任务态当用户输入。
- `injectPlan` 的插入下标改为 pinned 段之后（有 TaskState 时为 2，否则仍为 1）。

## 影响面与兼容性

| 文件 | 改动性质 |
|---|---|
| `agent/context/TaskState.java` | 新增 |
| `agent/context/TaskStateProjector.java` | 新增 |
| `agent/context/TaskStateMessage.java` | 新增 |
| `agent/context/HistoryTurnSelector.java` | 新增 |
| `agent/context/ToolTraceCompactor.java` | 新增 |
| `service/AgentRunService.java` | 新增 `SessionTaskSnapshot` 与只读查询 |
| `service/ReActAgentService.java` | `buildMessages` 签名与历史块；新增投影方法 |
| `agent/context/ContextCondenser.java` | pinned 段保护 |
| `agent/context/ContextAssembler.java` | 合成前缀与计划插入位 |

- 无数据库迁移、无接口协议变化、无前端改动。
- 默认路径新增一段 ≤ 约 800 字的 TaskState；历史条数/字符预算沿用推理档位，不放大。
- 回滚：新类全部为增量；行为变化集中在 `buildMessages` 历史块与压缩器下限，回滚提交即恢复旧裁剪。

## 验证计划

1. `mvn -o -q compile`。
2. `mvn -o -q test`：0 失败；记录报告数与跳过数（基线 109 报告 / 652 用例 / 18 跳过）。
3. 新增确定性用例：
   - `TaskStateProjectorTest`：计划步骤/决策/文件轨迹/待确认问题、`CANCELLED` 空计划仍注入、非法 trace 降级。
   - `TaskStateMessageTest`：段落完整、空列表省略、执行约束存在。
   - `HistoryTurnSelectorTest`：预算不足时整组丢弃、最新 turn 必留、结果首条为 USER、preamble 处理。
   - `ToolTraceCompactorTest`：动作+结果摘要、失败原因、超限截断、非法 trace 原样返回。
   - `ContextCondenserTest` 增补：TaskState 位于下标 1 时摘要/滑窗都不吞掉它。
   - `ScriptedAgentLoopTest` 增补：历史含上一轮 `cancelled` assistant 与 `trace.changes` 时，首个模型快照满足 `index 1 = TaskState`、含「已停止」与旧文件路径、历史 assistant 内容含「本轮工具动作」。
   - `AgentRunServiceTest` 增补：`latestSessionTask` 取最新非空计划；无计划时只对 `CANCELLED/FAILED` 返回。
4. 真实模型 A/B（R7 L2/L3）：本机无可用模型凭据，**不在本批次执行**；如实记录为待办，不以 scripted 结果替代。
5. 更新 `docs/UPDATE_PLAN.md` 14.12.7 的 R8b 落地记录与本规格 `tasks.md` 勾选。

## 风险与回滚

- **风险 1**：TaskState 增加固定上下文开销 → 全段字符上限 + 仅在有计划或未完成状态时注入。
- **风险 2**：pinned 段改变压缩下标，可能影响既有摘要复用 → `pinnedEnd` 在无 TaskState 时恒为 1，现有用例回归兜底。
- **风险 3**：历史整组裁剪使极端长 turn 挤占预算 → 最新 turn 必留 + 单 turn 内仍由现有压缩器做语义折叠/摘要。
- **风险 4**：`trace` 结构变化 → 解析全部 try/catch 降级，缺字段只跳过对应条目。
