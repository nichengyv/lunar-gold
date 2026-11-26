# R8d 任务态注入收敛与上下文裁剪调优 - 规格

> 状态：**已完成**。来源：用户反馈「每次对话，智能体都好像在努力联系上之前的对话，哪怕已经换了话题」。
> 用户已确认：执行第一、第二步；第三步「新建会话即全新上下文」属于既有行为，不需要开发。

## Overview

- **问题**：每轮 `buildMessages` 都以 `injectTaskState=true` 投影任务态。`TaskState.isWorthInjecting()` 当前是「有计划就注入」，而 agent 几乎每轮都调用 `update_plan`，导致**每一轮**都插入上一轮的任务快照；同时 `objective` 取历史里最后一条 USER 消息（上一轮问题），等于在上下文里反复强调旧任务。
- **目标**：仅在旧任务确实未完成时注入；目标改为本轮提问；为用户提供显式、可见、可清除的任务目标；上下文裁剪按模型窗口比例；超长工具结果做确定性头尾剪枝。

## 已核实事实

| 事实 | 位置 |
|---|---|
| 每轮注入入口 | `service/ReActAgentService.java:1083-1086`、`:1128-1145` |
| 注入判定 | `agent/context/TaskState.java` 的 `isWorthInjecting()` |
| 目标取值 | `agent/context/TaskStateProjector.java` 的 `objective(...)` |
| 历史装配 | `agent/context/ContextPipeline.java` 的 `assemble(...)`、`HistoryTurnSelector` |
| 会话最近任务查询 | `service/AgentRunService.java:606-630`（`latestSessionTask`，无清除标记） |
| 会话实体 | `entity/ChatSession.java`（无任务态字段） |
| 最新迁移 | 本次新增 `V29__add_task_state_cleared_run_id.sql`（此前为 V28） |
| 工具结果截断/落盘 | `service/ReActAgentService.java` 的 `truncateForContext` / `spillToolResult` |
| 会话接口前缀 | `/api/agent`（`controller/ChatSessionController.java`） |
| 前端会话 API | `frontend/src/api/agent.ts` |
| 计划条 UI | `frontend/src/views/ChatView.vue:126-162`（`currentPlan`） |

## 设计决策

1. **注入条件收紧为「未完成」**：只保留 `pending`/`in_progress` 步骤，或 Run 状态以 `CANCELLED`/`FAILED` 开头。计划全部 `completed`/`aborted` 且成功结束时不再注入（对应「旧计划全部结束时自动丢弃」）。
2. **目标用本轮提问**：`objective` 优先取 `currentPrompt`（压缩空白后非空），其次历史最后一条非空 USER，最后「未记录」。避免把上一轮问题当成当前目标。
3. **显式目标可清除**：会话级持久化「清除游标」`task_state_cleared_run_id`。清除后，`id <= 游标` 的历史 Run 不再参与任务态投影；新 Run 自然重新跟踪。清除是可逆的语义（只影响投影，不删计划/事件）。
4. **目标可见**：新增只读接口返回当前未完成任务的目标/状态/步骤；前端在输入框上方显示紧凑横幅「上一任务未完成：<objective>」，提供「清除」按钮。
5. **窗口比例裁剪**：引入 `agent.context.model-window-tokens`（默认 128000）。判定阈值 = 80% 窗口，保留预算 = 16% 窗口；仅当历史估算 token 超过 80% 时才按 16% 整组裁剪，最新 turn 无条件保留。关闭时保持现有条数 + 字符预算，行为不变。
6. **工具结果头尾剪枝**：落盘路径保留头 4096 字符 + 尾 1024 字符 + 中间占位与落盘路径。现有按档位 `toolContentLimit` 的短截断保持不变。
7. **不做**：不新增 `turn_id`、不重写 ReAct 控制流、不做自动续跑、不改模型协议。第三步（新会话干净）已验证无需开发。

## 功能需求

### FR-1 注入判定（默认生效）

`agent/context/TaskState.java`

```java
public boolean isWorthInjecting() {
    boolean hasActiveStep = steps.stream()
            .anyMatch(s -> "pending".equals(s.status()) || "in_progress".equals(s.status()));
    return hasActiveStep || isUnfinished(status);
}
```

### FR-2 目标来源（默认生效）

`agent/context/TaskStateProjector.java` 的 `objective(history, currentPrompt)`：
1. `normalize(currentPrompt)` 非空 → 直接使用（≤200 字符 + `…`）；
2. 否则回退到历史最后一条非空 USER；
3. 都为空 → `"未记录"`。

### FR-3 会话级清除游标

- `src/main/resources/db/migration/V29__add_task_state_cleared_run_id.sql`
  ```sql
  ALTER TABLE chat_session ADD COLUMN task_state_cleared_run_id BIGINT NULL;
  ```
- `entity/ChatSession.java` 新增 `private Long taskStateClearedRunId;`
- `service/AgentRunService.java` 注入 `ChatSessionRepository sessionRepo`（`@RequiredArgsConstructor`）：
  - `latestSessionTask(userId, sessionId)`：内部读取会话 `taskStateClearedRunId`，跳过 `run.getId() <= cleared` 的 Run；其余分支保持不变。
  - `clearSessionTaskState(userId, sessionId)`：校验会话归属；把游标设为该会话最新顶层 Run 的 id（无 Run 时保持 null）；返回是否命中会话。
  - 会话不存在或不属于该用户时抛 `IllegalArgumentException`（与现有归属校验一致）。
- `controller/ChatSessionController.java`：
  - `GET /api/agent/sessions/{sessionId}/task-state`：用 `chatService.getHistory` + `latestSessionTask` 投影；`isWorthInjecting()` 为 false 时返回 `ApiResponse.success(null)`，否则返回 `{objective,status,steps:[{title,status}],unfinished}`。
  - `DELETE /api/agent/sessions/{sessionId}/task-state`：调用清除，返回成功。

### FR-4 前端可见与清除

- `frontend/src/api/agent.ts`：新增 `getTaskState(sessionId)` 与 `clearTaskState(sessionId)`。
- `frontend/src/views/ChatView.vue`：
  - 本地状态 `pendingTaskState`；监听 `chat.currentSessionId` 与 `chat.isProcessing`，在非处理中且有会话时拉取。
  - 非 `null` 时在输入区上方渲染横幅：`上一任务未完成：<objective>` + 「清除」按钮；点击调用 `clearTaskState` 并置空。
  - 运行中不显示，避免干扰当前任务。
- `frontend/src/styles/style.css`：新增 `.task-state-banner` 系列样式（复用现有配色变量）。

### FR-5 窗口比例裁剪（开关控制，默认关闭）

- `application.yml`：新增
  ```yaml
  agent.context.model-window-tokens: ${AGENT_CONTEXT_MODEL_WINDOW_TOKENS:128000}
  ```
- `agent/context/HistoryTurnSelector.java` 新增：
  ```java
  public static List<ChatMessage> selectByWindow(List<ChatMessage> history, int maxMessages, int windowTokens)
  ```
  规则：`total = tokens(history)`；`total <= 80% window` → 只按 `maxMessages` 裁剪（不按 token）；否则按 `16% window` 调用现有 `selectByTokens`。
- `agent/context/ContextPipeline.java`：
  - 新增重载 `assemble(..., boolean enforceTokenBudget, int windowTokens)`；`windowTokens > 0` 时历史走 `selectByWindow`，否则沿用现有逻辑。旧签名委托新签名并传 0，既有测试不变。
- `service/ReActAgentService.java`：新增字段 `agent.context.model-window-tokens`；调用时传 `enforceTokenBudget ? modelWindowTokens : 0`。

### FR-6 工具结果头尾剪枝

`service/ReActAgentService.java`：
- 常量 `SPILL_HEAD_CHARS = 4096`、`SPILL_TAIL_CHARS = 1024`。
- `truncateForContext` 的落盘分支改为 `头 4096 + 中间占位（含省略字符数与落盘路径）+ 尾 1024`。
- 未落盘分支保持现有 `limit/2 + limit/2` 行为。

## 影响面

| 文件 | 性质 |
|---|---|
| `agent/context/TaskState.java` | 改判定 |
| `agent/context/TaskStateProjector.java` | 改目标来源 |
| `agent/context/HistoryTurnSelector.java` | 新增窗口选择 |
| `agent/context/ContextPipeline.java` | 新增重载 + 窗口分支 |
| `service/ReActAgentService.java` | 窗口参数 + 剪枝常量 |
| `service/AgentRunService.java` | 会话仓库 + 清除游标 + 过滤 |
| `entity/ChatSession.java` | 新字段 |
| `db/migration/V29__add_task_state_cleared_run_id.sql` | 新增 |
| `controller/ChatSessionController.java` | GET/DELETE 任务态 |
| `frontend/src/api/agent.ts`、`views/ChatView.vue`、`styles/style.css` | 横幅 + 清除 |
| `src/main/resources/application.yml` | 新配置 |

## 验证计划

1. `mvn -o -q compile`。
2. `mvn -o test`：0 失败，用例总数不少于基线（709 / 18 skipped）。
3. 新增/更新用例：
   - `TaskStateProjectorTest`：目标取本轮提问；计划全部 completed 且 SUCCEEDED → 不注入；有 in_progress → 注入。
   - `TaskStateTest`（若已有则补充）：只含 completed 步骤不注入。
   - `AgentRunServiceTest`：清除游标后 `latestSessionTask` 返回空；游标之后的新 Run 恢复；`AgentRunService` 构造补 `ChatSessionRepository` mock。
   - `HistoryTurnSelectorTest`：窗口内不裁剪、超 80% 按 16% 整组裁剪、最新 turn 必留。
   - `ContextPipelineTest`：`windowTokens>0` 时走窗口选择；旧签名行为不变。
   - `ChatSessionController` 任务态接口用例（MockMvc 或现有控制器测试风格）。
4. 前端 `npm run type-check`（vue-tsc）通过；浏览器验证横幅出现/清除消失。
5. 更新 `docs/UPDATE_PLAN.md` 14.12.7 与 `tasks.md` 勾选。

## 风险与回滚

- **风险 1**：收紧注入后模型看不到已完成的旧任务 → 已完成任务本就不该影响新话题；未完成任务仍注入。
- **风险 2**：清除游标写入错误导致永久不注入 → 仅影响投影查询；新 Run id 更大，天然恢复。
- **风险 3**：窗口裁剪开关默认关闭 → 线上行为不变，可随时回滚。
- **风险 4**：横幅增加一次会话级请求 → 仅在会话切换/任务结束时触发，失败静默忽略。
