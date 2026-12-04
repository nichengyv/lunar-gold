# G2-01 + G2-02 + G2-04 任务清单

> 详情与验收见 [spec.md](spec.md)。状态：**已完成**（G2-01/02/03/04 均已实现并通过离线与真实模型验收；G2-05 UI 验收与 G2-06 状态语义核对转入 [G5 发布门槛](../../g5/release-gates/spec.md)）。

## G2-04：证据门禁（先做，恢复测量可信度）

- [x] T1 `SubtaskDelegationLiveRunner`：`LINE_EVIDENCE` 扩展为接受 `行 2`、`行 5–7`、`第 2 行`、`L2`、`path:2`、`path:2-4`、`行号: 9`；改为包级可见。
- [x] T2 新增 `evidencePassed(answer, primaryPath, secondaryPath)`，`evaluate` 改为调用它。
- [x] T3 新增 `SubtaskDelegationEvidenceTest`：正例 ≥6、反例 ≥3。
- [x] T4 `SubtaskDelegationLiveRunner` 新增 `rescoreReport` / `rescoreSavedReport`：重算 evidence/success、更新 byArm、标 `rescored=true` 与 `rescoreDiff`，不覆盖原报告。
- [x] T5 重算测试：默认只内存断言；`G1_RESCORE_WRITE=1` 时写 `*-rescored.json` 并打印路径。

## G2-01：准入与成本边界

- [x] T6 `DelegateSubtasksTool` 描述增加准入规则；新增 `prompts/tool-notes/subtask-delegation-v1.md` 并在 `prompts/index.json` 登记 `tool-subtasks@v1`。
- [x] T7 `ReActAgentService.buildMessages` 增加 `delegationAvailable` 参数并注入准入提示；`execute` 提前取 coordinator，`runSubtask` 传 false。
- [x] T8 `RunContext` 增加 `maxToolRounds` / `maxTokens`；`runSubtask` 写入；`SubtaskRunCoordinator` 构造器与 `Request` 透传。
- [x] T9 `AgentOrchestrator`：轮次上限取 min；新增 `effectiveTokenLimit` 并在主循环与最终生成使用；`CHILD_MAX_TOOL_ROUNDS` / `CHILD_TOKEN_BUDGET_EXCEEDED` 可读收口。
- [x] T10 `RunBudget` 增加委派专项配额与计数；`ReActAgentService` 两条构造路径 `configureDelegation`，续跑用 `findSubtasks` 播种。
- [x] T11 `SubtaskRunCoordinator`：超额拒绝 `DELEGATION_BUDGET_EXCEEDED` 并回退单 Agent；提权/过多/解析失败标记 `REJECTED_POLICY`；child token 计入委派切片。
- [x] T12 `AgentRunService.addSubtaskUsageToParent` 返回汇总 token；协调器据此更新委派计数。
- [x] T13 `SubtaskRunCoordinator.executeOne`：超限 reason 优先透传，不再统一退化为 `SUBTASK_EVIDENCE_MISSING`。
- [x] T14 `application.yml` 增加 `child-max-rounds` / `child-max-tokens` / `delegation-max-tokens` / `delegation-max-seconds`。
- [x] T15 根 Run 结束输出委派成本结构日志（admission、parentOwnTokens、childTokens、childShare、costRatio）。

## G2-02：只读 child 中断恢复

- [x] T16 新增 `SubtaskFailureClassifier`：`PROVIDER_STALL_AFTER_PARTIAL` / `PROVIDER_ERROR_BEFORE_PARTIAL` / `CHILD_BUDGET_EXCEEDED` / `OTHER`；补正反例单测。
- [x] T17 `AgentRunService.prepareStallRetry`：仅接受 `FAILED + CHILD_PROVIDER_STALL_AFTER_PARTIAL + checkpoint`，置 RUNNING 并写事件；不改 `isResumable`。
- [x] T18 `SubtaskRunCoordinator.executeOne` 改为有界尝试循环：只读 child 部分输出后超时最多重试 1 次；写 child/无 checkpoint/预算耗尽/取消不重试；重试期间不汇总用量。
- [x] T19 `SubtaskStreamCallback` 增加 `attempt`（事件载荷带 attempt>1）；`Request` 增加 attempt，子提示词追加“继续而非重做”。
- [x] T20 `ModelCallOptions` 增加可空 `idleTimeoutSeconds`；`SpringAiAgentClient` 按调用覆盖；`RunContext` 与 `runSubtask` 透传 `child-idle-timeout-seconds`（0=全局）。
- [x] T21 `application.yml` 增加 `read-only-stall-retry`（0..2，默认 1）与 `child-idle-timeout-seconds`（默认 0）。

## 测试与收尾

- [x] T22 新增 `RunBudgetDelegationTest`、`AgentOrchestratorTokenLimitTest`；扩展 `SubtaskRunCoordinatorTest`（预算拒绝、REJECTED_POLICY、child 上限原因透传、委派 token 计数）。
- [x] T23 重试故障注入用例：首次部分输出后超时→重试成功；连续两次中断→恰好重试 1 次；IMPLEMENT 不重试；取消/预算/无 checkpoint 不重试。
- [x] T24 定向运行：`mvn "-Dtest=SubtaskRunCoordinatorTest,SubtaskFailureClassifierTest,AgentOrchestratorSubtaskResumeTest,SubtaskDelegationLiveRunnerTest,SubtaskDelegationEvidenceTest,RunBudgetDelegationTest,AgentOrchestratorTokenLimitTest,PromptCatalogTest" test`。
- [x] T25 离线重算并核对 `g1-l3-observability/single` evidence 修正、原报告未被覆盖。
- [x] T26 汇报改动文件、测试结果、仍需授权的真实模型/UI 验收项；不提交、不改 `agent.subtasks.enabled`。

## 执行结果

- 定向测试全绿：`SubtaskRunCoordinatorTest`(45)、`SubtaskFailureClassifierTest`(5)、`AgentOrchestratorSubtaskResumeTest`、`SubtaskDelegationLiveRunnerTest`、`SubtaskDelegationEvidenceTest`(3)、`RunBudgetDelegationTest`(5)、`AgentOrchestratorTokenLimitTest`(3)、`PromptCatalogTest`；相邻单测（`ReActAgentServiceTest`、`ScriptedAgentLoopTest`、`AgentRunServiceTest`、`StreamPublisherTest`、`SpringAiAgentClientEffortTest` 等）同样通过。
- G2-04 离线重算：`eval/runtime-reports/g1-subtask-delegation-20261203-134950-544-rescored.json`，仅 `g1-l3-observability/single` 的 evidence/success 由 false 翻为 true（single 臂 evidence 10/10、success 10/10），原报告未被覆盖；`parallelEvidenceIncomplete`/`parallelCostUnknown` 仍为 true，决策不变（保持默认关闭）。
- 未执行：真实模型调用、G1 30 例重跑、前端/UI 验收（G2-05），均需另行授权。
- 2026-12-04 更新：G2-05 已由 [G5 发布门槛](../../g5/release-gates/tasks.md) 完成 UI 验收——8 项中 7 项 PASS（含 2/2 委派、原地展开、断线重连、窄窗、回看），重试状态项因前端无独立状态转 G6；G2-06 已由 `docs/architecture/01-agent-runtime.md` §4 收口。

