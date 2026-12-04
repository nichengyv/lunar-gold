# G6 交互修复包（子智能体收口前的小瑕疵）

日期：2026-12-04
状态：待批准
上游：`.trae/specs/g5/release-gates/tasks.md` 的「执行结果」P1/P2 三项 + 窄窗裁剪观察。

## 1. 背景

G5 发布门槛（真实 UI 验收）7/8 PASS，剩余问题都属"不影响主链路、但用户能感知"的交互瑕疵：

| 编号 | 问题 | 证据 |
|---|---|---|
| G6-1 | 重试对用户不可见：前端无独立状态，后端重试只发 `RUNNING` + 消息「子任务中断后重试（第 N 次）」 | G5 验收项 5 FAIL |
| G6-2 | 子任务 child 调 `update_plan` 因「第 1 步标题超过 80 字」失败，child 多耗一轮 | 两次 child 事件均出现，`UpdatePlanTool.java` L188-190 |
| G6-3 | 用户默认权限 `READ_ONLY` 未落到会话，UI 仍显示「手动审批」 | `/api/settings/defaults` 返回 `permission=READ_ONLY`，界面显示手动审批 |
| G6-4 | 380px 窄窗下文件路径标题被裁（最多 21px） | G5 验收项 7「PASS（有轻微裁剪）」 |

## 2. 目标

1. 重试有独立、可持久化、可回看的状态 `RETRYING`。
2. child 的计划标题不再因超长整次失败；提示词从源头约束长度。
3. 项目未设置默认权限时，用户默认权限真正生效。
4. 380px 下路径类标题不丢信息（省略号 + 悬浮提示，或窄窗换行）。

## 3. 非目标

- **不改**「思考链臃肿 / 子智能体自建卡片」的视觉设计（用户已明确：子智能体功能收口后再单独讨论）。
- 不改 `agent.subtasks.enabled` 默认值（保持 `false`）。
- 不改 G5 已完成的状态语义、账本口径、审批/询问链路。
- 不做 IMPLEMENT 角色真实评测、child 流式回灌等 G5 未决项。
- 不提交代码（工作区保留全部未提交改动）。

## 4. 设计

### 4.1 G6-1 重试可见性（后端 + 前端）

后端：
- `SubtaskRunCoordinator.delegate` 的重试分支（L519-531）把 `notifyStatus(..., "RUNNING", "子任务中断后重试（第 N 次）", ...)` 改为 `"RETRYING"`，消息文案保持不变（含第几次）。
- `SubtaskUpdate` 是 `status` 字符串载荷，`record` 结构不变，无需 DDL；`agent_run_event` 里的 `SUBTASK` 事件天然带上新状态，断线重连后仍可恢复。
- 兼容性：新增状态值，旧前端会落入默认 tone（`is-running`）与默认文案（原样显示 `RETRYING`），不会崩。

前端：
- `types/chat.ts`：`SubtaskStatus` 联合类型增加 `'RETRYING'`。
- `utils/executionTimeline.ts`：
  - `isSubtaskActive` 增加 `RETRYING`（重试期间计时继续走、摘要显示"子任务执行中"）。
  - `SUBTASK_STATUS_LABELS` 增加 `RETRYING: '重试中'`。
  - `subtaskTone`：`RETRYING → is-running`（与执行中同色，避免误判为失败/等待）。
- `ExecutionTimeline.vue`、`ChatMessage.vue` 无需改模板（tone 默认分支已覆盖）。

### 4.2 G6-2 child 计划标题

- `ReActAgentService.buildSubtaskPrompt`（L892-937）：在 update_plan 指引处加一句「步骤标题不超过 20 字，只写这一步做什么，不要抄整段目标或文件清单」。
- `UpdatePlanTool.execute`（L188-190）：超长标题不再整次失败，截断到 `MAX_TITLE_LENGTH=80` 字符，并在返回值追加一行提示（"第 N 步标题超过 80 字，已截断"），同步 `log.warn`。
- 截断的副作用：`removedWithoutContract` 按标题匹配历史步骤时，超长标题的历史步骤可能匹配不上。超长标题本身是异常数据，接受该影响；日志会记录截断。
- 空标题、步骤数、状态、id、契约等其余校验全部保持原行为。

### 4.3 G6-3 默认权限

根因：`stores/chat.ts` 的 `projectDefaultPermission()` 返回 `normalizePermission(undefined)` → `'MANUAL'`，永远为真，导致 `projectDefaultPermission() || this.defaultPermission` 永远短路到 `MANUAL`。

修复：
- `projectDefaultPermission(): PermissionLevel | null`：项目 `defaultPermission` 为空/缺失时返回 `null`；有值时仍走 `normalizePermission`（历史值 `EXECUTE/WRITE → MANUAL`）。
- `fetchDefaults`（L277）、`startNewSession`（L425）、`syncDefaultPermission`（L431）改为 `projectDefaultPermission() ?? this.defaultPermission`（`syncDefaultPermission` 同样回落到用户默认，而不是硬编码）。
- `switchSession` 的 `normalizePermission(info.permission)` 保持不变：会话已存值优先。

### 4.4 G6-4 窄窗路径标题

- `ExecutionTimeline.vue`：
  - `.exec-subtask-head` 允许换行（`flex-wrap: wrap`），`.exec-subtask-objective` 保留单行省略 + 已有 `:title`。
  - `@media (max-width: 420px)`：`.exec-subtask-objective` 改为两行截断（`-webkit-line-clamp: 2` + `white-space: normal`），保证 `src/inventory/xxx.java` 这类路径可见；`.exec-subtask-meta` 仍 `flex-shrink: 0`。
  - 工具行 `.step-label` 增加 `:title="stepLabel(tool)"`，窄窗下允许两行（`white-space: normal; word-break: break-all`），避免长路径被卡片裁掉。
- 不改全局 `.progress-toggle` 的换行行为（G5 已加 `flex-wrap: wrap`）。

## 5. 验证

1. 后端：`mvn.cmd -o test`，基线 948 例；新增用例：
   - `SubtaskRunCoordinatorTest`：重试分支事件状态为 `RETRYING`，消息含「第 2 次」。
   - `UpdatePlanToolTest`：超长标题被截断且 `success`，返回值含截断提示；空标题仍失败。
2. 前端：`npm run test`（vitest）新增：
   - `executionTimeline.test.ts`：`RETRYING` 的 label / tone / active。
   - `stores/chat.test.ts`：项目无默认权限时新会话取用户默认 `READ_ONLY`；项目有默认时优先项目值。
   - `npm run type-check`（vue-tsc）通过。
3. 真实 UI 复验（desktop + 内嵌 PG，沿用 `.tmp/g5` 环境，`AGENT_SUBTASKS_ENABLED=true`）：
   - 权限：会话头显示「只读」。
   - 窄窗：380px 下子任务路径标题完整或带省略号 + 悬浮可见。
   - 重试：优先用后端单测与事件断言覆盖；如可稳定注入中断（临时调小 `agent.subtasks.child-idle-timeout-seconds`），补一次真实链路截图。无法稳定注入则记 BLOCKED，但单测与事件契约必须 PASS。
   - 证据存 `.tmp/g6/ui-evidence/`。
4. 不提交代码；回写本 spec 的 tasks 状态与 `docs/STATUS.md` 对应行。

## 6. 风险与回退

- `RETRYING` 属新增状态值：后端只新增一个字符串，前端为联合类型新增分支；回退只需改回 `RUNNING`。
- 标题截断属行为放宽：若担心掩盖模型问题，日志 + 返回值双留痕；回退恢复为直接拒绝。
- 权限修复只影响"项目未显式设置"的场景；项目显式设置的值行为不变。
