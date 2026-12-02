# 子 Run 预算与恢复一致性修复（已完成）

> 日期：2026-12-01。
> 状态：RS-01 已完成；64 例定向测试与后端全量 `mvn clean test` 均通过。
> 范围：子智能体共享预算、断点续跑、成功结果复用与终态一致性。功能仍默认关闭，不包含并发或真实模型验收。
> 实施规划：[analysis-reasoning-effort-and-subagents.md](../analysis-reasoning-effort-and-subagents.md)。

## 1. 缺陷现象

1. child 模型用量进入共享 `RunBudget` 时被扣两次，实际 15 token 会记成 30，导致任务提前耗尽预算。
2. `StreamPublisher` 用当前 Run 的累计 token 对比共享预算的“剩余量”，多轮或 child 已消耗预算时会提前触发超限。
3. 用户从 checkpoint 续跑时重新创建空预算，历史 token 和已执行时间被重置。
4. child 已成功、父委派断点尚未保存的崩溃窗口中，复用分支只返回“直接复用结果”，原摘要没有交给父 Agent。
5. 标记 child 成功发生持久化异常时，协调器仍返回 `SUCCEEDED`，并可能继续执行后续子任务。

## 2. 根因

### 2.1 预算所有权重复

`AgentOrchestrator` 的统一 `usageSink` 已执行 `budget.addTokens`，`SubtaskStreamCallback.onUsage` 在保存 child 用量后又执行一次。回调同时承担“child 用量落库”和“共享预算扣减”，违反单一所有权。

### 2.2 累计值与剩余值直接比较

`StreamPublisher` 的阈值语义是当前 Run 的累计上限，调用方却直接传入 `budget.remainingTokens()`。正确换算应为：

```text
当前 Run 累计上限 = 当前 Run 已消耗 token + 父子共享剩余 token
```

其他 child 新消耗的 token 已通过共享剩余量缩小该上限，不需要另建限制器。

### 2.3 持久化用量视图不同步

- 父 Run 的 `totalTokens` 保存已汇总用量，但可能尚未包含崩溃时仍在执行的 child。
- checkpoint 保存父自身在最近断点的用量，但可能早于最近一次父模型调用。
- child Run 各自实时保存模型用量。

恢复时不能把三者直接相加。采用：

```text
max(父 Run 已保存汇总用量, checkpoint 父自身用量 + 所有 child 实时用量)
```

时间预算恢复 checkpoint 的 `elapsedMs`，不把进程停止到用户点击续跑之间的停机时间计为执行时间。

### 2.4 成功状态被当成充分结果

child `SUCCEEDED` 只说明终态，不代表父 Agent 已经拿到成果。复用必须读取同一子任务、状态为成功且包含 summary 的 `resultJson`；缺失或损坏时安全失败，不能重跑已成功副作用，也不能伪造摘要。

## 3. 修复内容

| 文件 | 修复 |
|---|---|
| [SubtaskStreamCallback.java](../../src/main/java/com/capsule/agentkey/agent/subtask/SubtaskStreamCallback.java) | 只保存 child usage，不再持有或扣减共享预算 |
| [AgentOrchestrator.java](../../src/main/java/com/capsule/agentkey/service/AgentOrchestrator.java) | 保持共享预算唯一扣减点；把共享剩余量换算成当前 Run 累计上限 |
| [RunBudget.java](../../src/main/java/com/capsule/agentkey/agent/run/RunBudget.java) | 支持从已消耗 token 和已执行时间恢复 |
| [AgentRunService.java](../../src/main/java/com/capsule/agentkey/service/AgentRunService.java) | 从父汇总、父 checkpoint 与 child 实时用量重建续跑预算 |
| [ReActAgentService.java](../../src/main/java/com/capsule/agentkey/service/ReActAgentService.java) | resume 使用恢复后的共享预算 |
| [SubtaskRunCoordinator.java](../../src/main/java/com/capsule/agentkey/agent/subtask/SubtaskRunCoordinator.java) | 成功复用读回原摘要；结果缺失安全失败；成功终态保存失败返回失败并尝试清理活动 child |

未新增数据库表、通用账本框架、并发执行器或第二条事件流。

## 4. 回归证据

### 修复前复现

- 成功复用：返回通用“直接复用结果”，不返回已保存摘要。
- 成功 Run 缺少结果：仍返回成功。
- 成功终态保存失败：父级收到成功并继续启动后续任务。
- 共享预算：实际用量 15，断言观察到 30。
- checkpoint `elapsedMs=2000`、时间上限 1 秒：仍再次调用模型。

### 修复后定向测试

执行：

```powershell
mvn "-Dtest=SubtaskRunCoordinatorTest,ScriptedAgentLoopTest,AgentRunServiceTest,StreamPublisherTest" test
```

结果：**64 tests / 0 failure / 0 error / 0 skipped**。

覆盖：

- 双扣修复与共享累计上限换算；
- child 尚未汇总和父汇总已更新两种恢复视图；
- token 与执行时间续跑；
- 成功结果摘要还原、结果缺失与终态写失败；
- 原有串行、取消、失败快速返回、checkpoint 与用量汇总行为。

### 全量测试

执行：

```powershell
mvn clean test
```

结果：**821 tests / 0 failure / 0 error / 18 skipped**，`BUILD SUCCESS`，完成于 2026-12-01 20:04:27。

## 5. 剩余边界

- 子智能体仍默认关闭，深度 1 和串行执行不变。
- 复用恢复的是 child 已持久化的有界摘要；更完整的结构化报告契约属于 SA-01。
- 本次没有修改审批、询问、前端或推理强度。
- 未进行真实模型 A/B，也不据此宣称子智能体可以默认上线。
- 下一步是 RE-01～RE-03；子智能体角色与并发仍按 SA-01～SA-03 依赖推进。
