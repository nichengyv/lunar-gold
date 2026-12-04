# G6 交互修复包 · 任务清单

状态图例：`[ ]` 未开始 / `[x]` 完成 / `[~]` 进行中
约束：不提交代码；`agent.subtasks.enabled` 默认保持 `false`；不改本包范围外的文件。

## 阶段 1：实现

- [x] T1 重试可见性
  - `SubtaskRunCoordinator.java` 重试分支状态 `RUNNING → RETRYING`。
  - `frontend/src/types/chat.ts` 的 `SubtaskStatus` 增加 `RETRYING`。
  - `frontend/src/utils/executionTimeline.ts` 的 `isSubtaskActive` / `SUBTASK_STATUS_LABELS` / `subtaskTone`。
  - 验收：`mvn -o test` 相关用例通过；前端 `RETRYING` 显示「重试中」且计时继续。

- [x] T2 child 计划标题
  - `ReActAgentService.buildSubtaskPrompt` 增加「步骤标题 ≤20 字」约束。
  - `UpdatePlanTool.execute` 超长标题截断到 80 字 + 返回提示 + `log.warn`。
  - 验收：`UpdatePlanToolTest` 新用例通过；空标题仍拒绝。

- [x] T3 默认权限
  - `frontend/src/stores/chat.ts`：`projectDefaultPermission` 返回 `PermissionLevel | null`，三处调用改 `??`。
  - 验收：项目无默认值时新会话权限 = 用户默认（`READ_ONLY`）；项目有默认值时优先项目值。

- [x] T4 窄窗路径标题
  - `ExecutionTimeline.vue`：子任务 objective 窄窗两行 clamp；工具 `step-label` 加 `title` 并在窄窗换行。
  - 验收：380px 下路径不再被裁到不可读。

## 阶段 2：验证

- [x] T5 单元测试与类型检查
  - 后端 `mvn.cmd -o test`：**950 例**，0 失败 / 0 error / 18 skipped，BUILD SUCCESS（基线 948 + 重试状态与标题截断各 1 例）。
  - 前端 `npm run test`：18 个文件 / **143 例**全通过（新增 `RETRYING` 与默认权限 3 例）；`vue-tsc --noEmit` 无报错。

- [x] T6 真实 UI 复验
  - 环境：desktop profile + 内嵌 PG（`.tmp/g5/desktop-data`，`DESKTOP_PG_RUNTIME=build/pg-runtime/...txz`），临时 `AGENT_SUBTASKS_ENABLED=true`、`AGENT_SUBTASKS_EXPOSURE=plan-driven`；前端 5173。
  - 权限：`/api/settings/defaults` 返回 `permission=READ_ONLY`，项目 `defaultPermission=null`；380px 会话头标签实测为 **「只读」**（修复前为「手动审批」）。
  - 窄窗：复用 G5 历史会话（2 个子任务），380px 下两个目标均 **2 行完整显示**（宽 310px、`-webkit-line-clamp: 2`、`clipped=false`），`src/inventory/ReorderPolicy.java` / `StockLedger.java` 路径不再被裁；工具标题带 `title` 悬浮全量。
  - 重试：后端单测断言事件序列 `RUNNING → RETRYING（第 2 次）→ SUCCEEDED`；真实链路瞬时中断仍无法稳定注入，该项保持 **BLOCKED**（与 G5 同口径）。
  - 证据：`.tmp/g6/ui-evidence/g6-permission-380.png`、`g6-narrow-380.png`。
  - **真实模型补跑（2026-12-04）**：`SubtaskDelegationLiveRunner#runLiveG1`，`G1_ARMS=parallel`、`G1_MAX_CASES=1`、模型 `deepseek-v4.1-flash`。结果：`success=true quality=true evidence=true children=2 maxActive=2 calls=11 tokens=48071 wall=35158ms`，两 child 均 `SUCCEEDED`，`factsParsed=5 / failures=0`；两个 child 的 `update_plan` 均为短标题、`success=true`，**未再出现「标题超过 80 字」**。报告归档 `.tmp/g6/live/g1-subtask-delegation-20261204-145752-243.json`；因是单用例样本，决策仍为 `KEEP_DEFAULT_OFF_COMPLETE_SAMPLE`。

## 阶段 3：收尾

- [x] T7 回写
  - 本文件勾选状态；`docs/STATUS.md` 的 R7c 行、能力边界、子智能体边界三处更新。
  - G5 tasks「执行结果」的 P1/P2 三行标注为 G6 已修。

## 依赖

```
T1 ─┐
T2 ─┼→ T5 → T6 → T7
T3 ─┤
T4 ─┘
```
