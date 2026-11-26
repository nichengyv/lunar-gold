# R8d 任务清单

> 详情与验收见 [spec.md](spec.md)。状态：**已完成**。

## 第一步：任务态注入收敛（默认生效）

- [x] T1 `agent/context/TaskState.java`：`isWorthInjecting()` 改为「存在 pending/in_progress 步骤，或状态以 CANCELLED/FAILED 开头」。
- [x] T2 `agent/context/TaskStateProjector.java`：`objective` 优先本轮 `currentPrompt`，其次历史最后一条 USER，最后「未记录」。
- [x] T3 更新 `TaskStateProjectorTest`：目标取本轮提问；全部完成且成功不注入；有进行中步骤仍注入。

## 第二步①：显式任务目标（可见/可清除）

- [x] T4 新增 `V29__add_task_state_cleared_run_id.sql`：`chat_session.task_state_cleared_run_id BIGINT NULL`。
- [x] T5 `entity/ChatSession.java` 新增 `taskStateClearedRunId`。
- [x] T6 `service/AgentRunService.java`：注入 `ChatSessionRepository`；`latestSessionTask` 过滤 `id <= 游标`；新增 `clearSessionTaskState(userId, sessionId)`（校验归属，游标=最新顶层 Run id）。
- [x] T7 `controller/ChatSessionController.java`：`GET /api/agent/sessions/{id}/task-state`（未完成才返回目标/状态/步骤）与 `DELETE /api/agent/sessions/{id}/task-state`。
- [x] T8 `frontend/src/api/agent.ts` 新增 `getTaskState` / `clearTaskState`。
- [x] T9 `frontend/src/views/ChatView.vue` 输入区上方横幅「上一任务未完成：<objective>」+「清除」；会话切换/任务结束刷新，运行中不显示。
- [x] T10 `frontend/src/styles/style.css` 新增 `.task-state-banner` 样式。

## 第二步②：历史按模型窗口比例裁剪（开关控制）

- [x] T11 `HistoryTurnSelector.selectByWindow(history, maxMessages, windowTokens)`：≤80% 窗口只按条数；超阈值按 16% 窗口整组裁剪，最新 turn 必留。
- [x] T12 `ContextPipeline` 新增带 `windowTokens` 的 `assemble` 重载；旧签名委托并传 0。
- [x] T13 `ReActAgentService` 新增 `agent.context.model-window-tokens`（默认 128000），`enforceTokenBudget=true` 时传窗口值。
- [x] T14 `application.yml` 增加配置项。

## 第二步③：工具结果头尾剪枝

- [x] T15 `ReActAgentService.truncateForContext` 落盘分支改为头 4096 + 尾 1024 + 中间占位（含省略字符数与路径）。

## 测试与验证

- [x] T16 `AgentRunServiceTest`：清除后无投影、之后新 Run 恢复；构造补 `ChatSessionRepository` mock。
- [x] T17 `HistoryTurnSelectorTest` / `ContextPipelineTest`：窗口内不裁剪、超阈值按 16% 裁剪、旧签名不变。
- [x] T18 `mvn -o -q compile` 通过；`mvn -o test` = 724 tests / 18 skipped，仅 `JavacDiagnosticsProviderTest.validJavaHasNoErrors` 因本机进程内 javac 超时失败（与本次改动无关，单跑仍复现）。
- [x] T19 前端 `npx vue-tsc --noEmit` 通过；横幅交互待真机点验。
- [x] T20 更新 `docs/UPDATE_PLAN.md` 14.12.7 与勾选本文件。
