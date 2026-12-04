# G2-01 委派准入与成本边界 + G2-02 只读 child 中断恢复 + G2-04 证据门禁修正 - 规格

> 状态：**待执行**。来源：`docs/analysis-reasoning-effort-and-subagents.md` §4 G2（L361-L502），本文件只把该规划落成可执行规格，不新增产品口径。
> 硬约束：`agent.subtasks.enabled` 保持 `false`；不提交代码、不回滚工作区其他改动；不追加真实模型调用；不新建产品文档（本 spec/tasks 为执行流程产物）。

## Overview

- **G2-01（P0）**：G1 证明委派“能跑、质量不回归”，但强制委派 token 是单 Agent 的 3.85 倍，child 占 64%～66%，父自身用量反而高 30%～38%。本批只做四件事：准入引导、每个 child 的硬上限、父 Run 委派专项预算、可观测字段；不引入复杂度评分器。
- **G2-02（P0/P1，用户要求补入本批）**：只读 child 在已输出部分内容后流中断（G1 的 `review_secondary` 60 秒空闲超时）没有恢复路径。本批只做有界重试：`PROVIDER_STALL_AFTER_PARTIAL` 最多 1 次（可配置，上限 2），写操作 child 一律不重试；不做 checkpoint 之外的续跑扩展。
- **G2-04（P2）**：评测脚本把 `行 2`、`行 5–7` 判为无证据，是假阴性。扩展证据规则并对已保存的 30 条 `finalAnswer` 离线重算，不调用模型、不覆盖原报告。
- **不在本批**：G2-03 失败用量估算、G2-05 UI 验收、G2-06 状态机重写。

## 已核实事实

| 事实 | 位置 |
|---|---|
| 委派拦截点与 tool 结果回灌 | `service/AgentOrchestrator.java` 的 `delegate_subtasks` 分支 |
| 子 Run 协调与验收 | `agent/subtask/SubtaskRunCoordinator.java` 的 `delegate` / `executeOne` |
| 子 Run 执行入口 | `service/ReActAgentService.java` 的 `runSubtask` |
| 轮次上限来源 | `AgentPolicy.Reasoning.maxToolRounds()`；循环在 `AgentOrchestrator.run` |
| token 上限换算 | `AgentOrchestrator.turnTokenLimit`；超限抛 `TokenBudgetExceededException` |
| 父子共享预算 | `agent/run/RunBudget.java`；子 Run 与父共用同一实例 |
| 子用量汇总 | `AgentRunService.addSubtaskUsageToParent`（当前返回 void） |
| 子任务完成判定可读 | `SubtaskStreamCallback.completion()`（已保存 `Completion`） |
| 系统提示装配 | `ReActAgentService.buildMessages`；提示词由 `PromptCatalog` 读取 `prompts/index.json` |
| 证据规则 | `SubtaskDelegationLiveRunner` 的 `LINE_EVIDENCE`（约 L82-L83） |
| G1 原始报告 | `eval/runtime-reports/g1-subtask-delegation-20261203-134950-544.json` |
| 现有测试 | `SubtaskRunCoordinatorTest`、`AgentOrchestratorSubtaskResumeTest`、`SubtaskDelegationLiveRunnerTest` |
| child 中断形态 | `SpringAiAgentClient` 用 Reactor `.timeout(idleTimeout)`；超时以 `TimeoutException` 出现在 cause 链 |
| 部分输出可判定 | `SubtaskStreamCallback.summary()` 累积已输出 chunk；非空即“已输出部分内容” |
| 现有续跑限制 | `AgentRunService.isResumable` 只认 `FAILED + PROCESS_RESTARTED + checkpoint` |
| 模型调用选项 | `ModelCallOptions` 为 record（effort、baseUrl），空闲超时当前取全局 `modelConfig.idleTimeoutSeconds()` |

## 设计决策

1. **准入靠提示词，不靠评分器**：`DelegateSubtasksTool` 描述 + 新增 tool-note 系统提示，明确“单文件/单问题/无需交叉核对不委派；≥2 个独立读取目标或 Explore+Review 交叉验证才委派”。
2. **child 硬上限走 RunContext**：`RunContext` 增加 `maxToolRounds` / `maxTokens`（0=未设置）。`runSubtask` 写入上限，`AgentOrchestrator` 取 `min(档位上限, child 上限)`，不改 `Invocation` 签名、不影响父 Run。
3. **父委派预算复用 RunBudget**：`RunBudget` 增加委派专项配额与计数（`configureDelegation` / `delegationAllowed` / `addDelegationTokens` / `markDelegationRejected`），不新建第二套账本；child 真实 token 仍由 `addTokens` 唯一扣减，委派计数只做切片统计。
4. **超预算拒绝新委派并回退单 Agent**：`SubtaskRunCoordinator.delegate` 在启动前检查配额，超额直接返回 `DELEGATION_BUDGET_EXCEEDED` 失败结果，父循环继续，模型自己完成剩余工作。
5. **可观测落结构日志**：根 Run 结束时输出 `admission / parentOwnTokens / childTokens / childShare / costRatio`；委派被拒时输出 `delegationAdmission=REJECTED_*`。不改 SSE 契约、不加 RunEvent 类型。
6. **超限必须有可读原因**：child 轮次超限返回 `CHILD_MAX_TOOL_ROUNDS`；token 超限返回 `CHILD_TOKEN_BUDGET_EXCEEDED`；协调器优先把这个原因写进 `SubtaskResult`，不再一律退化为 `SUBTASK_EVIDENCE_MISSING`。
7. **只读 child 有界重试**：只有 `READ_ONLY` child、错误 cause 链含 `TimeoutException`、且 `SubtaskStreamCallback.summary()` 非空时，判为 `PROVIDER_STALL_AFTER_PARTIAL`；最多重试 1 次（配置 `read-only-stall-retry`，上限 2）。`IMPLEMENT`、无部分输出、预算耗尽、取消均不重试。
8. **复用同一 child Run，不新建 attempt Run**：重试前把 child 标为 `CHILD_PROVIDER_STALL_AFTER_PARTIAL`，由新增 `prepareStallRetry` 在“有 checkpoint”前提下把同一 Run 置回 RUNNING 并沿用原 `delegationId`；没有 checkpoint 则明确不重试，避免重复副作用与唯一键冲突。
9. **用量只汇总一次**：重试期间不调用 `addSubtaskUsageToParent`；最终终态才汇总一次，child 累计 token 天然包含两次尝试；共享预算在每次 usage 回调时已实时扣减。attempt 只用于 child 事件/状态展示，不复制成功事件。
10. **per-child 空闲超时可选**：`ModelCallOptions` 增加可空 `idleTimeoutSeconds`，child 设置后覆盖全局值；默认 0 表示沿用现有 60 秒，不盲目调大。
11. **证据规则扩展但仍需路径**：只有路径与行号同时存在才算证据；补正例 ≥6、反例 ≥3。
12. **重算不覆盖原报告**：输出 `<原文件名>-rescored.json`，标 `rescored=true`，附 `rescoreDiff` 清单；默认测试不写文件，仅在 `G1_RESCORE_WRITE=1` 时落盘。

## 功能需求

### FR-1 委派准入文案（G2-01）

- `agent/subtask/DelegateSubtasksTool.getDescription()` 增加一段：
  - “准入：只有存在至少两个相互独立的读取目标，或需要 EXPLORE 与 REVIEW 交叉验证时才委派；单文件、单问题、无需交叉核对的只读调查请自己直接完成。委派会创建独立 child Run，简单任务委派是负收益。”
- 新增 `src/main/resources/prompts/tool-notes/subtask-delegation-v1.md`，内容包含上述准入规则与“子任务只接收 objective + contextBrief，不继承完整会话历史”。
- `src/main/resources/prompts/index.json` 登记 `tool-subtasks@v1`（`scenario=tool-subtasks`、`path=prompts/tool-notes/subtask-delegation-v1.md`、`default=true`），SHA-256 按实际文件计算。
- `ReActAgentService.buildMessages(...)` 增加最后一个参数 `boolean delegationAvailable`；为 true 时在权限说明之后追加 `promptCatalog.text("tool-subtasks")`。
  - 调用点 1（`execute`）：先取 `coordinator = subtaskCoordinator()`，再传 `coordinator != null && runId != null`。
  - 调用点 2（`runSubtask`）：传 `false`（child 没有委派工具）。

### FR-2 child 轮次/token 上限（G2-01）

- `agent/run/RunContext.java` 新增：
  ```java
  private volatile int maxToolRounds;   // <=0 未设置
  private volatile long maxTokens;      // <=0 未设置
  ```
  以及同名 getter/setter（setter 对负值归零）。
- `ReActAgentService` 新增配置字段：
  ```java
  @Value("${agent.subtasks.child-max-rounds:8}") private int childMaxRounds = 8;
  @Value("${agent.subtasks.child-max-tokens:40000}") private long childMaxTokens = 40000;
  ```
- `runSubtask` 在创建 child `RunContext` 后写入 `setMaxToolRounds` / `setMaxTokens`。
- `SubtaskRunCoordinator` 构造器新增 `childMaxRounds`、`childMaxTokens`；保留现有 5 参构造器（委托为 0/0）保证既有测试不变；`Request` 增加 `maxToolRounds`、`maxTokens` 并以配置值填充。
- `AgentOrchestrator.run`：
  ```java
  int roundLimit = runContext.maxToolRounds() > 0
          ? Math.min(policy.reasoning().maxToolRounds(), runContext.maxToolRounds())
          : policy.reasoning().maxToolRounds();
  ```
  `while (round < roundLimit)`；`remainingRounds = roundLimit - round`。
- token 上限：新增静态方法
  ```java
  static long effectiveTokenLimit(RunBudget budget, long fallbackMax, long localUsedTokens,
                                  long runTokenCap)
  ```
  `runTokenCap <= 0` 时等价 `turnTokenLimit`；否则取两者中较小的正值。主循环与轮次耗尽后的最终生成都使用它。
- 主循环 `streamPublisher.stream(...)` 外层捕获 `TokenBudgetExceededException`：若 `runContext.maxTokens() > 0`，调用 `termination.stopWithCompletion(..., "CHILD_TOKEN_BUDGET_EXCEEDED", "子任务超出 token 上限…可调高 agent.subtasks.child-max-tokens")` 并返回；否则原样抛出，保持父 Run 现有行为。
- 轮次耗尽收尾：当 `runContext.maxToolRounds() > 0 && roundLimit < policy.reasoning().maxToolRounds()` 时，完成原因用 `CHILD_MAX_TOOL_ROUNDS`，文案指向 `agent.subtasks.child-max-rounds`；否则保持 `MAX_TOOL_ROUNDS`。

### FR-3 父委派专项预算（G2-01）

- `agent/run/RunBudget.java` 新增：
  ```java
  private volatile long delegationMaxTokens;   // <=0 不限
  private volatile long delegationMaxSeconds;  // <=0 不限
  private final AtomicLong delegationUsedTokens = new AtomicLong();
  private final AtomicLong delegationStartedAt = new AtomicLong(); // 0=尚未委派
  private volatile String delegationAdmission;  // DELEGATED / REJECTED_BUDGET / REJECTED_POLICY

  public void configureDelegation(long maxTokens, long maxSeconds)
  public void seedDelegationTokens(long tokens)
  public boolean delegationAllowed()
  public void beginDelegation()                 // 首次委派记录起点，不重复重置
  public void addDelegationTokens(long tokens)  // 只累加切片计数，不重复扣 usedTokens
  public void markDelegationRejected(String reason) // BUDGET / POLICY
  // getters: delegationUsedTokens(), delegationAdmission(), delegationElapsedMillis()
  ```
  `configureDelegation` 在两种构造路径都可调用，避免新增构造重载与恢复路径分叉。
- `ReActAgentService` 新增配置：
  ```java
  @Value("${agent.subtasks.delegation-max-tokens:0}") private long delegationMaxTokens = 0;
  @Value("${agent.subtasks.delegation-max-seconds:0}") private long delegationMaxSeconds = 0;
  ```
- `execute`：把内联 `new RunBudget(...)` 提为本地变量，创建后 `configureDelegation(...)`；`finally` 中在 `subtasksEnabled` 时输出结构日志。
- 续跑路径（构造 `new RunBudget(maxTokensPerRun, maxSecondsPerRun, ...)` 的位置）：同样 `configureDelegation(...)`，并用 `agentRunService.findSubtasks(runId)` 汇总已有 child token 调用 `seedDelegationTokens(...)`。
- `SubtaskRunCoordinator.delegate`：
  - 空规格 / `TOO_MANY_SUBTASKS` 之后，若 `budget != null && !budget.delegationAllowed()`：`markDelegationRejected("BUDGET")`，对剩余 spec 生成 `FAILED + DELEGATION_BUDGET_EXCEEDED`（消息“委派预算已用尽，回退单 Agent 处理”），逐个通知状态后返回。
  - 通过准入后 `beginDelegation()`。
  - 提权拒绝 / 子任务过多 / 参数解析失败时 `markDelegationRejected("POLICY")`（参数解析失败在 `AgentOrchestrator` 的拦截分支调用）。
  - `recordChildUsage` 改为返回本次汇总 token，并 `budget.addDelegationTokens(n)`。
  - `delegate` 结束（DELEGATED 路径）输出：`delegationAdmission=DELEGATED, delegationChildTokens=..., delegationElapsedMs=..., sharedUsedTokens=...`。
- `AgentRunService.addSubtaskUsageToParent` 返回 `long`（本次实际汇总的 prompt+completion；无可汇总时为 0），现有调用方忽略返回值不受影响。

### FR-4 child 超限原因透传（G2-01）

- `SubtaskRunCoordinator.executeOne`：
  - `execution.error() instanceof TokenBudgetExceededException` 时，结果 reason=`CHILD_TOKEN_BUDGET_EXCEEDED`，消息指向 `agent.subtasks.child-max-tokens`。
  - runner 正常返回后、证据核对之前，读取 `childCallback.completion()`；若 `status=INCOMPLETE` 且 `reason` 为 `CHILD_MAX_TOOL_ROUNDS` / `CHILD_TOKEN_BUDGET_EXCEEDED`，直接以该 reason/message 失败收口并记录用量。
  - 其他失败路径与现有 reason 保持不变。

### FR-5 配置项

`src/main/resources/application.yml` 的 `agent.subtasks` 下新增：

```yaml
    child-max-rounds: ${AGENT_SUBTASKS_CHILD_MAX_ROUNDS:8}
    child-max-tokens: ${AGENT_SUBTASKS_CHILD_MAX_TOKENS:40000}
    delegation-max-tokens: ${AGENT_SUBTASKS_DELEGATION_MAX_TOKENS:0}
    delegation-max-seconds: ${AGENT_SUBTASKS_DELEGATION_MAX_SECONDS:0}
    read-only-stall-retry: ${AGENT_SUBTASKS_READ_ONLY_STALL_RETRY:1}
    child-idle-timeout-seconds: ${AGENT_SUBTASKS_CHILD_IDLE_TIMEOUT_SECONDS:0}
```

说明：`enabled` 仍默认 false；委派专项预算默认 0=不额外限制，child 上限默认生效，作为启用后的安全边界。`read-only-stall-retry` 夹在 0..2；`child-idle-timeout-seconds=0` 表示沿用全局空闲超时。1.5×/2.5× 仍是待产品确认的观察线，不写入硬编码。

### FR-6 只读 child 中断分类与有界重试（G2-02）

- 新增 `agent/subtask/SubtaskFailureClassifier.java`（包内静态工具，纯函数便于单测）：
  ```java
  enum Kind { PROVIDER_STALL_AFTER_PARTIAL, PROVIDER_ERROR_BEFORE_PARTIAL,
              CHILD_BUDGET_EXCEEDED, OTHER }
  static Kind classify(Throwable error, boolean partialOutput);
  ```
  规则：cause 链含 `java.util.concurrent.TimeoutException` 且 `partialOutput=true` → `PROVIDER_STALL_AFTER_PARTIAL`；同一超时但无输出 → `PROVIDER_ERROR_BEFORE_PARTIAL`；`TokenBudgetExceededException` → `CHILD_BUDGET_EXCEEDED`；其余 `OTHER`。
- `SubtaskRunCoordinator` 构造器新增 `stallRetry`（0..2，默认 1）；保留现有 5 参构造器（child 上限与重试均取 0），新增 7 参（child 上限）与 8 参（再加重试）重载，保证既有测试不变。
- `executeOne` 改为“单次尝试 + 有界重试”循环（最多 `1 + stallRetry` 次，`IMPLEMENT` 固定 1 次）：
  1. 首次尝试沿用现有创建/复用/启动逻辑；重试不新建 child Run，不重复 `createSubtask`。
  2. runner 返回 `Execution.error != null` 或抛异常后，用 `SubtaskStreamCallback.summary()` 判断部分输出，调用 `SubtaskFailureClassifier`。
  3. 满足 `PROVIDER_STALL_AFTER_PARTIAL`、`budget.delegationAllowed()`、未取消、未超时、child 存在 checkpoint、且仍有重试次数时：
     - `failQuietly(childRunId, "CHILD_PROVIDER_STALL_AFTER_PARTIAL", ...)`；
     - `runService.prepareStallRetry(childRunId)`（新增）；
     - `runService.loadCheckpoint(childRunId)` 作为下一轮 `resumeFrom`；
     - 发 `SubtaskUpdate.status(..., "RETRYING", "子任务流中断（已输出部分内容），正在重试 n/m")`；
     - 进入下一次尝试；不调用 `recordChildUsage`（最终终态统一汇总一次）。
  4. 不满足重试条件时按现有失败路径收口，失败消息注明未重试原因（如 `NO_CHECKPOINT`、`WRITE_CHILD`、`BUDGET_EXHAUSTED`）。
- `AgentRunService` 新增：
  ```java
  @Transactional public AgentRun prepareStallRetry(Long childRunId)
  ```
  仅接受 `FAILED + CHILD_PROVIDER_STALL_AFTER_PARTIAL + 非空 checkpoint`，置 RUNNING、清 error、保留 checkpoint，并写 `STATE_CHANGED` 事件；不改变 `isResumable` / 用户续跑语义。
- `SubtaskStreamCallback` 构造器增加 `attempt`（旧构造器固定 1）；`appendEvent` 在 `attempt > 1` 时附加 `"attempt"` 字段；不改 `SubtaskEventRef` / SSE 契约。
- `SubtaskRunCoordinator.Request` 增加 `attempt`，供 `runSubtask` 在子提示词末尾追加“上一次输出在流中断前已产生，请基于已有结论继续完成，不要重复已完成步骤”。

### FR-7 per-child 空闲超时（G2-02）

- `ModelCallOptions` record 增加 `Integer idleTimeoutSeconds`；保留 2 参构造器/`ofEffort(effort, baseUrl)` 并新增 `ofEffort(effort, baseUrl, Integer idleTimeoutSeconds)`；`none()` / `ofEffort(effort)` 传 null。
- `SpringAiAgentClient` 流式调用：
  ```java
  int seconds = options != null && options.idleTimeoutSeconds() != null
          && options.idleTimeoutSeconds() > 0
          ? options.idleTimeoutSeconds() : modelConfig.idleTimeoutSeconds();
  Duration idleTimeout = Duration.ofSeconds(seconds);
  ```
- `RunContext` 增加 `childIdleTimeoutSeconds`；`runSubtask` 按 `agent.subtasks.child-idle-timeout-seconds` 写入；`AgentOrchestrator` 构造 `ModelCallOptions` 时传入该值（0 则传 null）。
- 默认 0 表示完全沿用现有 60 秒；本批不调整全局默认。

### FR-8 证据规则扩展（G2-04）

- `SubtaskDelegationLiveRunner`：
  ```java
  static final Pattern LINE_EVIDENCE = Pattern.compile(
          "(?i)(:\\s*\\d+(?:\\s*[-–—~]\\s*\\d+)?"
          + "|\\bL\\d+(?:\\s*[-–—~]\\s*L?\\d+)?\\b"
          + "|第\\s*\\d+(?:\\s*[-–—~]\\s*\\d+)?\\s*行"
          + "|行号\\s*[:：]?\\s*\\d+"
          + "|行\\s*\\d+(?:\\s*[-–—~]\\s*\\d+)?"
          + "|\\d+\\s*行)");

  static boolean evidencePassed(String answer, String primaryPath, String secondaryPath) {
      return answer != null && primaryPath != null && secondaryPath != null
              && answer.contains(primaryPath) && answer.contains(secondaryPath)
              && LINE_EVIDENCE.matcher(answer).find();
  }
  ```
  `evaluate` 改为调用 `evidencePassed(...)`，规则单点维护。
- 新增 `SubtaskDelegationEvidenceTest`：
  - 正例 ≥6：`a.md:12`、`a.md:12-14`、`a.md L12`、`a.md 第 12 行`、`a.md 行 2`、`a.md 行 5–7`、`a.md 行号: 9`（每条都同时含两个路径）。
  - 反例 ≥3：只有数字无路径、有路径但无行号、只有单个路径。
- 重算：
  - `SubtaskDelegationLiveRunner.rescoreReport(ObjectNode original, Path source)`：按 `SubtaskDelegationDataset.loadAll()` 的 `primaryPath`/`secondaryPath` 重算每条 `evidencePassed` 与 `success`；更新 `byArm` 的 `successes/evidencePasses/successRate`；写 `rescored=true`、`rescoredFrom`、`rescoredAt`、`evidenceRule=LINE_EVIDENCE_V2`、`rescoreDiff[]`；`decision.defaultOpeningRecommended` 保持 false，`decision` 只加 `rescoreNote`，不改变原推荐动作。
  - `static Path rescoreSavedReport()`：取 `eval/runtime-reports/` 下最新 `g1-subtask-delegation-*.json`（排除 `*-rescored.json`），输出同目录 `<原名>-rescored.json`。
  - `SubtaskDelegationEvidenceTest` 中新增 `@Test`：报告存在时内存重算并断言 `g1-l3-observability/single` 的 evidence 变为 true；仅当环境变量 `G1_RESCORE_WRITE=1` 时落盘并打印路径。无 Key、无网络调用。

## 影响面

| 文件 | 性质 |
|---|---|
| `agent/subtask/DelegateSubtasksTool.java` | 准入文案 |
| `src/main/resources/prompts/tool-notes/subtask-delegation-v1.md` | 新增提示词 |
| `src/main/resources/prompts/index.json` | 登记新提示词与哈希 |
| `service/ReActAgentService.java` | 提示词开关、child 上限、委派预算配置、成本日志 |
| `agent/run/RunContext.java` | child 上限字段 |
| `agent/run/RunBudget.java` | 委派专项预算 |
| `service/AgentOrchestrator.java` | 轮次/token 上限、超限原因、POLICY 拒绝 |
| `service/AgentRunService.java` | 子用量汇总返回 token；新增 `prepareStallRetry` |
| `agent/subtask/SubtaskRunCoordinator.java` | 准入检查、child 上限透传、拒绝与成本记录、有界重试 |
| `agent/subtask/SubtaskFailureClassifier.java` | 新增中断分类 |
| `agent/subtask/SubtaskStreamCallback.java` | attempt 事件字段 |
| `client/ModelCallOptions.java` | 可空 idleTimeoutSeconds |
| `client/SpringAiAgentClient.java` | 按调用覆盖空闲超时 |
| `src/main/resources/application.yml` | 6 个配置项 |
| `src/test/.../SubtaskDelegationLiveRunner.java` | 证据规则 + 重算 |
| `src/test/.../SubtaskDelegationEvidenceTest.java` | 新增正反例与重算测试 |
| `src/test/.../SubtaskRunCoordinatorTest.java` | 新增预算/上限/重试用例 |
| `src/test/.../SubtaskFailureClassifierTest.java` | 新增分类正反例 |
| `src/test/.../RunBudgetDelegationTest.java` | 新增预算单测 |
| `src/test/.../AgentOrchestratorTokenLimitTest.java` | 新增 `effectiveTokenLimit` 单测 |

## 验证计划

1. `mvn "-Dtest=SubtaskRunCoordinatorTest,SubtaskFailureClassifierTest,AgentOrchestratorSubtaskResumeTest,SubtaskDelegationLiveRunnerTest,SubtaskDelegationEvidenceTest,RunBudgetDelegationTest,AgentOrchestratorTokenLimitTest,PromptCatalogTest" test`（PowerShell 5 加引号；新增符号先 `clean`）。
2. G2-02 故障注入（全离线）：
   - 首次 runner 调用 `request.childCallback().onChunk("partial")` 后返回 `Execution(..., new TimeoutException())`，第二次成功：runner 调用 2 次、最终 1 条 SUCCEEDED、`prepareStallRetry` 1 次、`addSubtaskUsageToParent` 仅 1 次。
   - 连续两次中断：重试恰好 1 次后 FAILED，父结果 reason 为 `PROVIDER_STALL_AFTER_PARTIAL`，不无限重试。
   - `IMPLEMENT` 相同错误：runner 仅 1 次，不重试。
   - 取消 / 预算耗尽 / 无 checkpoint：不重试，失败原因可读。
3. 离线重算：`$env:G1_RESCORE_WRITE='1'` 后单跑 `SubtaskDelegationEvidenceTest`，确认生成 `eval/runtime-reports/g1-subtask-delegation-*-rescored.json`，报告中 `g1-l3-observability/single` evidence 通过、`rescored=true`、`rescoreDiff` 可追溯。
4. 不跑真实模型；`agent.subtasks.enabled` 保持 false；不重跑 G1 的 30 例。
5. 编译与全量测试仅在定向用例通过后由用户决定是否执行，避免与工作区其他未提交改动互相干扰。

## 需单独授权

- 2.5× 成本线验收：需要“模型自选是否委派”数据集上的真实模型小样本，本批只落地测量字段与数据集能力，不产生费用。
- G2-05 UI 验收与默认开放：不属于本批。

## 风险与回滚

| 风险 | 处理 |
|---|---|
| 准入文案过硬误伤合理委派 | 文案只做引导，硬拦截仅预算/上限兜底 |
| child 默认上限过紧导致正常调查失败 | 8 轮 / 40000 token 可在配置中调高；超限原因可读 |
| 委派预算默认 0 看似未生效 | child 上限已是硬边界；委派专项预算为产品确认前的可选外层护栏 |
| 证据正则放宽产生假阳性 | 必须同时命中两个路径；反例覆盖“只有数字/无行号/单路径” |
| 重算改动历史报告 | 只写 `-rescored.json`，原文件不动，差异清单可追溯 |
| 重试放大成本 | 只读 child、最多 1 次、计入父预算、预算/取消/无 checkpoint 均不重试 |
| 重试重复汇总用量 | 重试期间不汇总，最终终态只调用一次 `addSubtaskUsageToParent` |
| 重试污染成功事件 | 失败尝试只发 `RETRYING`，成功只在最终状态发一次 |
| 放宽 `isResumable` 影响用户续跑 | 不修改 `isResumable`，另设 `prepareStallRetry` 仅接受本次专用错误码 |
