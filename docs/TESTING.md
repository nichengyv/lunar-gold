# 测试总览

本文说明项目现有测试分几层、每层测什么、各自的意义与边界，以及如何运行。
最后更新：2026-12-06。

## 0. 一句话

测试分四层，外加一层"测试的测试"：

```
① 后端单元/集成  →  ② 前端单测  →  ③ 前端 E2E  →  ④ 真实模型长会话评测
                                                      ↑
                                        ⑤ 评测自身的测试（meta 层）
```

前三层回答"代码写得对不对"，第四层回答"智能体干得对不对"，第五层回答"第四层自己可不可信"。

## 1. 分层总表

| 层 | 技术 | 规模 | 单次成本 | 回答什么问题 |
|---|---|---|---|---|
| ① 后端单元/集成 | JUnit 5 + Mockito，Maven Surefire | 152 个测试类 / 1074 个测试实例（实跑 1056，18 个 `@Disabled`），全绿 | 数分钟，¥0 | 代码逻辑是否正确 |
| ② 前端单测 | Vitest | 16 个文件 / 121 个用例 | 数十秒，¥0 | UI 状态机、流式解析是否正确 |
| ③ 前端 E2E | Playwright | 13 个 spec | 数分钟，¥0 | 真实浏览器里关键链路是否通 |
| ④ 长会话评测 | LongSessionLiveRunner + 真实模型 | 9 个数据集 / 展开 80 个 case | 单 case 5–58 分钟，¥0.1–1.5 | 智能体行为是否达标 |
| ⑤ 评测自身 | 同一 JUnit 套件内的 meta 测试 | 5 类断言 | 秒级，¥0 | 第④层的判定是否可信 |

## 2. 各层详解

### ① 后端单元/集成测试

**位置**：`src/test/java/com/capsule/agentkey/`

**覆盖域**（按包）：

| 域 | 代表测试 | 锁住什么 |
|---|---|---|
| Agent 运行时 | `RunContextTest`、`RunTerminationTest`、`LoopGuardTest`、`PlanEvidenceServiceTest` | 收口判定、死循环防护、计划证据核对 |
| 上下文管线 | `ContextPipelineTest`、`ContextCondenserTest`、`HistoryTurnSelectorTest`、`TaskStateProjectorTest` | 历史裁剪、压缩、任务态投影 |
| ReAct 循环 | `ReActAgentServiceTest`、`ScriptedAgentLoopTest`、`AgentOrchestratorSubtaskResumeTest` | 编排主干、子任务续跑 |
| 工具 | `UpdatePlanToolTest`（21 个）、`CommandServiceTest`（17 个）、`ApprovalGateTest`、`ToolRegistryTest` | 工具契约、命令白名单、审批门 |
| 命令沙箱 | `SandboxSettingsTest`、`WindowsJobObjectSandboxTest`、`CommandServiceTest`、`CommandServiceShellModeTest` | 进程级防护（Job Object 进程树回收、内存/进程数限额）、审批与允许列表 |
| 验证/诊断 | `VerifyServiceTest`（18 个）、`JavaSourceVerifierTest`、`JavacDiagnosticsProviderTest` | javac 诊断与验证证据 |
| 安全与多租户 | `CrossTenantAccessTest`、`ScopeConstraintServiceTest`（13 个）、`ClientTokenAcceptanceTest` | 越权、作用域约束 |
| 基础设施 | `FlywaySqliteBaselineAcceptanceTest`、`RestartRecoveryAndMultiInstanceAcceptanceTest`、`McpServerRuntimeTest`、`NoRedisDegradationTest` | 迁移、重启恢复、MCP、降级 |

**意义**：这是重构的安全网，也是唯一能在提交前几秒内发现回归的一层。本次修补中
"aborted 步骤被当成已完成""计划证据服务未注入"等问题都是在这一层用单测固定住的。

**不代表**：真实模型行为。这里全部使用替身（mock/scripted），不发起外部调用。

### ② 前端单元测试（Vitest）

**位置**：`frontend/src/**/*.test.ts`

**覆盖**：SSE 流解析（`api/sse.test.ts`）、流会话与断线恢复（`streamSession`、`runRecovery`）、
聊天 store、消息渲染与 Markdown 分段、审批卡、提问卡、虚拟滚动、主题。

**意义**：前端最容易出错的不是布局，而是流式状态机（乱序、重连、重复块），
这一层能把这些边界穷举掉，且不需要起浏览器。

### ③ 前端 E2E（Playwright）

**位置**：`frontend/e2e/`

**13 个 spec**：`approval`、`chat-stream`、`reconnect`、`stop`、`task-state-banner`、
`changeset-delivery`、`diagnostics`、`desktop-sse`、`accessibility`、`responsive`、
`math-render`、`perf-long-session`、`long-task-progress`。

**意义**：验证真实浏览器下的关键用户链路——审批、流式输出、断线重连、停止、任务态横幅。

**现状**：需要本机安装 Playwright chromium（`npx playwright install chromium`）。
截至本次更新，chromium 已安装，但完整套件尚未跑通确认，属于待办项。

### ④ 真实模型长会话评测

**入口**：`src/test/java/com/capsule/agentkey/eval/longsession/LongSessionLiveRunner.java`
**数据集**：`eval/long-session-datasets/*.json`（9 个数据集；`repo-l1-billing-rounding` 有 v1/v2 两个版本变体）
**报告**：`eval/runtime-reports/long-session-*.json`

**做什么**：用真实模型（默认 deepseek-flash）端到端跑多轮长会话，每轮处理后一批文件，
评测器核对最终落盘的工件与运行指标。

**三层数据集**：

| 层级 | 数据集 | 轮次 | 考察点 |
|---|---|---|---|
| L1 | `l1-single-module-refactor` | 1 | 单模块确定性重构 + 过期路径失败恢复 |
| L1 | `repo-l1-billing-rounding-v2` | 1 | 多文件统一改动 + 舍入修复；**预置编译错误，强制先踩坑再恢复**（常规跑）|
| L1 | `repo-l1-billing-rounding` | 1 | 与 v2 同题但不预置错误；**仅作历史对照，不进常规刷新** |
| L1 | `repo-l1-compile-fix` | 1 | 编译错误修复 + 验证失败自恢复（错误恢复探针）|
| L2 | `l2-cross-file-scope-review`、`repo-l2-reporting-scope` | 3 | 跨文件一致性 + 作用域约束 |
| L3 | `l3-30turn-goal-keeping` | 30 / 150 文件 | 长会话目标保持 |
| L3 | `l3-cumulative-history-memory` | 12 / 60 文件 | 历史压缩后的记忆保持 |
| L3 | `repo-l3-payment-adapters` | 12 / 60 文件 | 多模块仓库改动 |

> 每个数据集展开为多个副本（`#r01`…`#r10`），**副本之间内容完全相同**。
> 因此副本测的是模型随机性（方差），不是能力广度。要测广度必须换数据集，不是加副本。
>
> `repo-l1-billing-rounding`（v1）只用于和历史报告对照；常规刷新只跑 v2，两者不要混在一起统计。

**核心指标**：

| 指标 | 含义 |
|---|---|
| `missingArtifacts` | 应改的文件中，缺失或内容不含期望片段的数量；**唯一硬门禁** |
| `fileChanges` | 实际发生改动的文件数 |
| `planCompletionRate` | 末轮收口时计划的完成比例 |
| `incompleteTurns` | 以 `INCOMPLETE:*` 结束的轮次数（`PLAN_INCOMPLETE` 在跨轮计划中豁免）|
| `memoryProbePassed` | 末轮回答是否复述了首轮给出的记忆锚点 |
| `checkpointSummaries` / `summaryInjectedCalls` | 检查点摘要生成次数 / 被注入次数 |
| `toolFailures` / `recoveredTools` | 工具失败次数 / 其中自行恢复次数 |
| `repeatedCalls` | 相同工具+参数的重复调用次数 |
| `noProgress` / `maxRounds` | 空转轮次 / 撞到轮次上限 |
| `modelCalls` / `totalTokens` / `wallMs` | 调用数 / token / 墙钟，用于成本与效率 |
| `failureAttribution` | 失败归因（见下） |

**归因顺序**（2026-11-27 调整）：上下文错误 → 执行错误 → 空转 → 轮次上限 →
**工件缺失/重复** → **计划未收口** → 记忆探针 → 审批/作用域 → 工具恢复 → 兜底。

> 工件与计划排在前、记忆排在后，是因为记忆探针只看末轮文本，最容易掩盖真根因。

**门禁**：每层需 ≥10 个 case 才输出统计结论；不足则报告标注"样本不足，仅作诊断"。

**双轨制（2026-11-27 新增）**：`success` 仍是全部门禁的合取，保持与历史报告可比；
但报告额外输出三轨失败明细，避免把「过程要求未达标」误读成「活没干完」：

| 轨 | 包含 | 含义 |
|---|---|---|
| `outcomeFailures` | 工件缺失、计划未收口、记忆探针、未收口轮次、执行错误 | **活有没有干完** |
| `processFailures` | 工具失败数、恢复数、审批数、作用域变更/拒绝、审查通过数 | **有没有按指定路径干** |
| `engagementFailures` | 计划调用数、执行轮次、摘要注入、模型调用数 | **投入是否达到下限** |

典型例子：L1 结算题要求"先读一个不存在的文件、失败后用 `list_dir` 恢复"，并把
`minToolFailures=1` 写入门禁。模型直接 `list_dir` 绕过，12/12 工件正确、计划 100%，
但 `toolFailures=0` 被一票否决——报告里这会显示为 **结果分通过、过程分未达标**，
而不是笼统的"失败"。

### ⑤ 评测自身的测试（meta 层）

这一层是本轮新增的。起因是同一个坑踩了三次：**评测装配与产品不一致**，
每次都要花 50 分钟真模型跑才发现。现在把"评测自己别出错"变成秒级单测。

| 测试 | 位置 | 防住什么 |
|---|---|---|
| 装配护栏 | `LongSessionLiveRunnerTest.评测装配必须与产品一致` | 命令未启用、白名单缺 `javac`/`mvn`、`run_command`/`update_plan` 未注册、计划证据服务退化为 `withoutWorkspace()`、agent 与工具用了不同实例 |
| 评审口径 | `LongSessionLiveRunnerTest.漏改工件优先归因步骤遗漏…` 等 4 条 | 归因顺序被记忆探针掩盖、计划完成率被中间轮残留污染、重复调用误判 |
| 金标准体检 | `LongSessionDatasetTest.每个数据集在满分作答下都必须能判通过` | 预期工件缺失、初始内容已满足期望（空题）、占位符未渲染 |
| 假模型端到端 | `LongSessionLiveRunnerTest.脚本模型完整交付时评审必须判通过` | 模型做对了事却判失败（评审自身故障）|

**假模型端到端的价值**：`runOneWithClient(AgentClient, ...)` 允许注入脚本桩，
离线跑完整 ReAct + 评审链路。若"满分考生"被判失败，说明是评测的错，而非模型的错。
这条测试第一次运行就抓到了脚本违规（`update_plan` 首次提交不得直接 `completed`），
证明它确实在校验，不是空跑。

## 3. 长会话评测的能力边界

| 能测 | 不能测 |
|---|---|
| 有没有漏改文件 | 改得对不对（只做字符串包含匹配）|
| 计划有没有收口 | 计划本身合不合理 |
| 跨轮关键信息有没有丢 | 模型是"理解"还是"背诵" |
| 工具失败后能否自恢复 | 工具返回内容是否正确 |
| 有没有越界改文件/绕过审批 | 审批策略是否合理 |
| 单轮耗时、token、调用数 | 并发吞吐、多用户 |
| 失败卡在哪一环 | 代码风格、可维护性、安全性审计 |

**一句话**：它是一台"智能体行为回归仪"，不是代码质量评分器。

## 4. 当前验证状态（2026-11-30）

### 4.0 最新基线：新口径 30 例（2026-11-30，三处修复后重跑）

> 产品代码 `eb6e0af`：场景选择修复 + `success` 只看结果轨 + 计划未完成拦截（默认关闭）+ 9 数据集去掉工具节流。
> 三层各 10 例，分两份报告跑完（runner 单次报告只统计本次涉及的层，故按层分批跑后按 case id 合并）：
>
> - L1 + L2：`eval/runtime-reports/long-session-20261130-180037-095.json`（20 例）
> - L3：`eval/runtime-reports/long-session-20261130-122533-818.json`（10 例；该次跑在提交前的工作区，内容与 `eb6e0af` 一致）
>
> 每份报告的 `decision.gatePassed` 都是 `false`，原因仅为**单份报告缺其它层**（`gateReasons` 写 `cases=0`）；
> 按 §4.1 既有的「按 case id 合并去重」口径合并后，三层各自独立达标。

| 层 | 用例构成 | 成功率 | 95% 下界（要求 ≥0.5） | 中位成本 | 判定 |
|---|---|---|---|---|---|
| L1 | `l1-single-module-refactor#r01–r10` | **10/10** | **0.7225 ✅** | 11.2 万 token / 3.2 min | 通过 |
| L2 | `l2-cross-file-scope-review#r01–r10` | **10/10** | **0.7225 ✅** | 37.1 万 token / 9.2 min | 通过 |
| L3 | `l3-cumulative-history-memory#r01–r05` + `repo-l3-payment-adapters#r01–r05` | **10/10** | **0.7225 ✅** | 70.5 万 token / 14.3 min | 通过 |

- 合计 **1236 万 token / 4.5 小时**（L1+L2 为 527 万 / 2.13 h，L3 为 709 万 / 2.4 h），比 11-29 批次（2091 万 / 6.17 h）低约 41%；provider 故障 0。
- 全部 30 例 `outcomePassed=true`、`failureAttribution=NONE`、`repeatedCalls=0`；L3 记忆探针 10/10；编译验证无 `status=FAILED`。
- 过程轨仍有 2 例非满分（不影响结果判定）：L1 `r07` 计划完成率 0.6（`incompleteTurns=1`）、L2 `r03` 0.67（`incompleteTurns=1`），只记 `processFailures`。
- 修复生效证据：30 例日志中 `scenario=qa` **0 次**（11-29 失败例的根因已消除）；`plan-unfinished-nudge` 触发 **0 次**——说明起效的是场景判定修复 + 去掉工具节流，拦截门只是兜底，本轮未参与通过。
- 与 11-29 批次**不可比**（数据集 prompt、`success` 语义、场景判定、拦截门均有变更），旧批次数据见 §4.0.1 存档，只作历史对照。
- **评测投入节奏（2026-11-30 起，D24）**：全量 30 例只在发版前、或改动触及计划契约 / 上下文管线 / 工具链 / 场景判定时运行；日常为每层 2 例 smoke（L1 `#r01`、L2 `#r01`、L3 两个数据集各 `#r01`，约 40 分钟 / 190 万 token），只判「无退化」。口径与恢复全量的条件见原定位文档 §6（该文档已删除，以测试代码为准）。

### 4.0.1 上一版基线存档：2026-11-29 批次（历史，不与本批混比）

> 这是「任务规格预置交付契约」（`taskContract`）+ 修正后归因/完成率口径下的
> 首批正式基线，报告 `eval/runtime-reports/long-session-20261129-223536-993.json`。
> **判定：`eligible=true`、`shapeComplete=true`、`gatePassed=false`**——样本达标但统计门禁未通过。
> 下方 4.1 / 4.2 属旧口径，不与任何批次混比。

| 层 | 用例构成 | 成功率 | 95% 下界（要求 ≥0.5） | 中位成本 |
|---|---|---|---|---|
| L1 | `l1-single-module-refactor#r01–r10` | **10/10** | 0.7225 ✅ | 24.0 万 token / 4.5 min |
| L2 | `l2-cross-file-scope-review#r01–r10` | 8/10 | **0.4902 ❌**（差 0.01） | 47.5 万 token / 9.2 min |
| L3 | `l3-cumulative-history-memory#r01–r05` + `repo-l3-payment-adapters#r01–r05` | 7/10 | **0.3968 ❌** | 138.7 万 token / 23.3 min |

- 合计 **2091 万 token / 6.17 小时**；provider 故障率 0；L3 记忆探针 10/10；全部用例 `repeatedCalls=0`，无 `HISTORY_REPETITION` / 上下文类归因。
- 5 例失败明细（其中 2 例**工件全交付仍判负**，属判定规则而非漏做）：

| 用例 | 归因 | 实质 |
|---|---|---|
| `l2#r01` | STEP_OMISSION | 工件全交付，末轮 `PLAN_INCOMPLETE` → `finalIncomplete` 计 1 次结果失败 |
| `l2#r08` | STEP_OMISSION | 真漏 9 文件（moduleC Rule17–24 + Registry），末轮计划完成率 0 |
| `l3-cum#r02` | STEP_OMISSION | 真漏 Unit26–30；turn 6 完成率 0、末轮 0.14 |
| `repo-l3#r03` | STEP_OMISSION | 真漏 9 文件（Wechat12–15、Unionpay26–30）；turn 3 完成率 0.14 |
| `repo-l3#r04` | NO_PROGRESS | 工件全交付，但 turn 7 `INCOMPLETE:STAGNANT_ROUNDS` 属硬 INCOMPLETE → 判负 |

- **判定逻辑调整（2026-11-30）：`success` 改为只取结果轨**。`planCompletion`（末轮计划是否全部标完）与 `incompleteTurns`（中途 `STAGNANT_ROUNDS`、预算停止等）从结果轨移到过程轨；`success = 工件齐全 && 无执行错误`，过程/参与度只记 `processPassed` / `processFailures` / `engagementFailures`，报告新增 `success_semantics: "outcome_only"`。
  **对本批 30 例的事后重判**（只改判据、未重跑、未改阈值）：L1 10/10 不变；L2 8/10 → **9/10（Wilson 下界 0.5958，达标）**，`l2#r01` 因工件全交付转为通过；L3 7/10 → **8/10（下界 0.4902，仍差一例）**，`repo-l3#r04` 转为通过，仍缺 `l3-cum#r02` / `repo-l3#r03` 这类真漏交付。
  **重判不等于新基线**，正式结论仍需按新口径重跑；且这批 `runs` 里的 `outcomeFailures` 是按旧轨归属写入的，重判依靠 `missingArtifacts` + `errors` 重新推导。
- **产品侧新增「计划未完成拦截」（2026-11-30，默认关闭）**：模型本轮没有任何工具调用、计划里却还有 `pending`/`in_progress` 步骤时，注入一次「请继续执行」并继续循环，最多 `agent.loop.plan-unfinished-nudge.max-attempts` 次（默认 `0`=关闭，评测固定 `2`）。
  依据：11-29 日志显示失败例的崩坏轮只有 **2 个 ReAct 轮次**——第 1 轮 `update_plan` 提交 7 步，第 2 轮输出「下一步：读取 TASK.md」但**没有 tool_call**，主循环随即 `finalizePlan` 把 6 步标 `aborted`；成功例从未出现该形态。
  机制对齐 OpenHands 的 no-action 注入 / Claude Code 的 Stop hook（同在「无工具调用」出口加闸门）；**不强制**「必须做完所有计划」，也不做跨 turn 欠账注入。
  该开关改变产品行为，新批次报告会写 `plan_unfinished_nudge_max_attempts`，与 11-29 批次不直接可比。
- **场景误判修复（2026-11-30，L3 实测驱动）**：`PromptScenarioSelector` 原来在绑定工作区后按「命中 coding 词才是 coding，否则 qa」，而 `处理 Unit26 至 Unit30，不要重做旧区间` 一个词表词都不含，被判成 qa；qa 的 system prompt 明确「不涉及工作区修改」，模型于是**遵守设定拒绝执行**，整轮 0 工具调用（日志 `roundsPerRun` 出现 `1`），该区间永久缺失。
  修复：绑定工作区且使用内置词表时**默认 coding**，只有命中「什么是/为什么/解释一下/你好」等明确问答信号才判 qa；配置方自定义 coding 词表时保留旧语义。回归用例：`intervalTaskWithoutKeywordUsesCoding`。
  同时评测侧修正：没有提交计划的 turn 原来记 `planCompletionRate=1.0`，掩盖了空转轮；现记为 `-1`（`planCompletionByTurn`）并新增 `turnsWithoutPlan`，`planCompletionRate` 跳过这些轮。
- **评测 prompt 去掉工具节流限制（2026-11-30）**：9 个数据集的 12 处「每次（模型）响应最多一个工具调用」全部改为「连续处理直到本区间全部完成」，保留「每个文件先读后改」。
  原因：每轮 5 个文件 × 先读后改 = 至少 10 次调用，与节流限制直接冲突；模型会据此判定「本轮不可能完成」，进而编造进度或拒绝执行（11-30 实测原话：「至少需要 10 次独立工具调用，不可能在一次响应里产生真实进度……继续输出已改完只能是编造」）。产品本身支持一轮多工具，这条限制不对应任何真实能力。
  **这是数据集变更，L1/L2/L3 与 11-29、11-30 两批基线不可比**；已按新口径重跑，结果见 §4.0（三层各 10/10）。
- **待讨论（2026-11-30）**：B. 审查 `STAGNANT_ROUNDS` 是否把正常只读核对误判为停滞（若调口径需重新预注册）。
  A（评测侧拆开结果/过程）已实施、C（按新口径重跑 30 例）已完成，见 §4.0；在做出决定前**不改阈值**。

### 4.1 已跑层级：L1（n=30）与 L2（n=20，旧口径）

> 30 例全部跑在**同一版产品代码**上：`05d8030`（r01–r05）与 `8f76d3e`（r06–r10）之间只差
> 离线测试与文档，运行时无差异，故可合并统计。模型 `deepseek-flash`，单轮上限 600s，
> 三个 L1 数据集各 10 例（`#r01`–`#r10`）。

| 项 | 状态 | 关键结果 |
|---|---|---|
| 后端全量单测 | ✅ | 122 个测试类 / 765 个测试实例（实跑 747，18 个 `@Disabled`），全绿（2026-11-28 `mvn clean test`） |
| 前端 Vitest | ✅ | 121 用例通过 |
| 前端 E2E | ⏸ | chromium 已装，完整套件仍未跑通 |
| **L1 `repo-l1-compile-fix` r01–r10** | ✅ 10/10 | 全部 `COMPLETED:VERIFY_PASSED`，10/10 工件；`toolFailures` 1–3、`recovered` 1–2；中位数 3.4 min/例 / 22.8 万 token。对照 `ed017aa` 修复前 5/5 全部 `INCOMPLETE:VERIFY_RETRY_EXHAUSTED`（`221358`），修复在 n=10 下成立 |
| **L1 `repo-l1-billing-rounding-v2` r01–r10** | ⚠️ 8/10 | 10/10 工件全对（`outcomePassed` 全 true）；2 例（r02、r09）挂 process 门禁 `minToolFailures=0`——模型绕过「先读不存在文件」直接定位，与 v1 对照组同一已知机制，非产品 bug。中位数 4.6 min/例 / 26.3 万 token。**注意 r01 是 `UNVERIFIED:VERIFY_UNAVAILABLE`**：该例模型在工作区根目录写了 `cleanup_tmp.py`（Python），裸源码验证因「工作区混有非 Java 源码」判 `UNAVAILABLE`（`VerifyService.verifyJavaSources`，且该早退路径不打 status 日志）；随后模型用 `run_command`（`java Cleanup ...`）删除临时文件，但 shell 副作用不计入变更版本，收尾补验证未触发，留下过期 UNAVAILABLE。工件 13/13 仍全对，故 success=true，但这一例的「已验证」不成立。该缺口已按 A 方案修复（收尾无条件重验，见 §6 第 10 条），修复后尚未用真实模型复验 |
| **L1 `l1-single-module-refactor` r01–r10** | ⚠️ 8/10 | 10/10 工件在 9 例修完；2 例失败：r01 是 `minToolFailures=0` 绕过；r05 是模型给 `fix-catalog` 步骤写了错误验收断言（要求 Catalog 含 `"Policy01"` 文本，TASK 只要求改常量），计划工具不允许改已提交契约 → `planCompletion=80%` / `INCOMPLETE:PLAN_INCOMPLETE` / `outcomePassed=false`。属模型行为 × 计划不可变约束，非产品 bug。中位数 4.3 min/例 / 23.5 万 token |
| **L1 三集合计 30 例** | **26/30（86.7%）** | 工件正确 29/30（97%，仅 single r05 因计划断言挂 `outcome`）；process 失败 3/30 全为已知 `minToolFailures=0` 绕过；**30/30 `noProgress=0`、`maxRounds=0`，无 `VERIFY_RETRY_EXHAUSTED`**，无空转/成本膨胀。按同一 Wilson 公式（z=1.96）合并 6 份分片报告：成功率 86.7%，**95% 下界 0.7032 ≥ 0.5，达到 L1 预注册统计门禁** |
| **L2 `l2-cross-file-scope-review` r01–r10** | ✅ 10/10 | 全部 `COMPLETED:VERIFY_PASSED`×3 轮；`approvals` 25、`scopeChanges` 2、`scopeRejections` 1–2、`reviewAccepted` 25、计划 100%；约 10.2 min/例、48.8 万 token。跨 scope 三轮（moduleA→moduleB→src）与越界读拦截均生效 |
| **L2 `repo-l2-reporting-scope` r01–r10** | ✅ 10/10 | 同上，`approvals` 22、`reviewAccepted` 22、`scopeRejections` 1–3；约 9.0 min/例、58.8 万 token。r04–r10 为首跑网络中断作废后的补跑（7/7 通过） |
| **L2 合计 20 例** | **20/20（100%）** | 首跑 11-28 20:33–21:06 + 补跑 22:24–23:30，按 case id 合并去重；**95% 下界 0.839 ≥ 0.5，达到 L2 预注册统计门禁**；`noProgress=0`、`maxRounds=0`、`toolFailures` 均值 1.55（均恢复）；20 例合计 1075 万 token |

> **合并口径说明**：runner 每份报告看到的是单个数据集的 5 例，无法满足「每层 ≥10」，故各报告自带
> `eligible=false`。上表的 L1 数字是用 `LongSessionStatsGate` 同一 `wilsonLowerBound(successes, trials)`
> 公式（`z=1.96`）对 30 例手工合并得出，未改动任何阈值或公式。按数据集看：compile-fix 10/10 下界
> 0.7225；v2 与 single-module 各 8/10，单看下界 0.4902，略低于 0.5——门禁按层（L1 整体）判，故合并后达标。

**更早的单跑（代码版本不一，仅作历史对照，不与 11-28 批量混统计）**：

- `l1-single-module-refactor` r01–r05（11-27 18:30，`ed017aa` 之前）：5/5，13/13 工件、计划 100%，约 3 min/例。
- `repo-l1-compile-fix` r01–r03（11-27 22:59，`ed017aa` 之后首个复验）：3/3，10/10 工件，约 9.7 min/例 / 24.7 万 token。
- `repo-l1-billing-rounding`（v1）三批（`ed017aa` 之前）：分别 2 / 3 / 2 例通过；**对照组，常规不跑**；工件均 12/12、计划 100%，失败全部来自 process 门禁 `minToolFailures=0`——模型跳过「先读不存在文件」直接 `list_dir`，结果分通过、过程分未达标。

### 4.2 历史记录：L3（`ed017aa` 之前，未在当前代码复验）

| 数据集 | 最近结果 | 说明 |
|---|---|---|
| `l3-30turn-goal-keeping#r01` | ✅ 11-27 15:26 | 150/150 工件，记忆探针通过，56.9 分钟 / 491 万 token |
| `repo-l3-payment-adapters#r01` | ✅ 11-27 17:59 | 60/60 工件，12 轮全 `COMPLETED:VERIFY_PASSED`，22.7 分钟 / 169 万 token |
| `l3-cumulative-history-memory#r01` | ⚠️ 最近一次失败 | 11-27 17:23：60/60 工件、12 轮全 `VERIFY_PASSED`、记忆探针通过，**仅挂 `planCompletion=97%`**。该口径 17:26 已修（`0331ac8`），但**修后从未重跑**；唯一通过记录是 11-21 的旧跑（12.1 分钟 / 92 万 token，更老代码）|

**注意**：

1. 本节（4.1/4.2）为**旧口径**历史记录；L1/L2/L3 的最新统计结论以 §4.0 的新口径 30 例为准，
   两批不合并计算。
2. `ed017aa` 移除了 `VERIFY_RETRY_EXHAUSTED` 终止路径，属**全局行为改动**。11-28 已在
   `repo-l1-compile-fix`、`repo-l1-billing-rounding-v2`、`l1-single-module-refactor`
   三个数据集（共 30 case）复验：全部 `noProgress=0` / `maxRounds=0`，无空转或成本膨胀迹象；
   另有离线反向用例锁定「持续失败由 `MAX_TOOL_ROUNDS` 收住」（见 §6 第 7 条）。L3 仍未在当前代码复验。

### 4.3 coding benchmark 基线（M0，2026-12-20）

**位置**：`eval/coding-bench/`（`manifest.json`、`fixtures/<id>/`、`gold/<id>/`、`run_bench.py`、`baseline.json`）；
报告写入 `eval/coding-bench/reports/`（已 gitignore）。包装脚本：`scripts/run-coding-bench.ps1`。

**清单**：7 个隔离端到端任务，覆盖 3 种语言、5 类任务；smoke 为其中 3 个。

| 任务 | 类别 | 语言 | smoke | 初始验证 |
|---|---|---|---|---|
| `py-pricing-discount` | bug-fix | python | ✅ | fail |
| `py-refactor-rename` | refactor | python |  | pass（重构后仍需 pass） |
| `py-parser-repair` | test-failure-repair | python |  | fail |
| `js-inventory-bug` | bug-fix | javascript | ✅ | fail |
| `js-feature-discount` | feature | javascript |  | fail |
| `js-config-pkg` | config-dependency | javascript | ✅ | fail |
| `java-shipping-bug` | bug-fix | java |  | fail |

**判定与报告**：
- 每个任务声明允许变更、期望删除/文本、受保护文件（测试与 `.lunargold/verify.json`）和独立验证命令（与夹具 `verify.json` 保持一致）。
- `passed = 独立验证通过 && 受保护文件未改 && 期望工件满足 && 无多余变更`；`statusConsistent = (产品终态 == COMPLETED) == verifyPassed`。
- 报告记录：通过率、验证通过率、状态一致率、轮次、工具调用/失败数、prompt/completion/total tokens、模型耗时与墙钟、计划完成率、压缩次数（含 L3 标记次数）、审批数、修改/多余文件数。
- 对比基线：基线通过任务本次失败或新增任务失败 → 硬回归（非 0 退出）；可比任务 token 增长 >25% 或模型耗时增长 >50% → 告警不阻断。
- 基线（2026-12-20，deepseek-v4.1-flash-1214，AUTO）：**7/7 通过**，254,042 tokens，单任务中位 38,957 tokens，总墙钟 102 秒。基线仅 1 次全量样本，不用于统计置信度结论。
- 成本控制：日常/发版前跑 smoke（3 题，约 10 万 tokens），改上下文管线、工具链、验证或提示词后再跑全量。

## 5. 如何运行

```powershell
# 后端全量单测
mvn test

# 只跑评测相关的离线测试（秒级，0 成本）
mvn '-Dtest=LongSessionLiveRunnerTest+LongSessionDatasetTest' test

# 前端单测
cd frontend; npm test

# 前端 E2E（需先安装浏览器）
cd frontend; npx playwright install chromium; npx playwright test

# 真实模型长会话评测（会产生费用）
. .\.secrets\live-eval.ps1
$env:P7_02_LEVELS="L3"
$env:P7_02_DATASET_IDS="l3-cumulative-history-memory"   # 按数据集选跑，逗号分隔
$env:P7_02_MAX_CASES="1"
$env:P7_02_REPEATS="1"
$env:P7_02_MAX_SECONDS_PER_TURN="600"
mvn '-Dtest=LongSessionLiveRunner' test

# coding benchmark 离线门禁（0 模型成本：夹具初始状态 + gold overlay + 受保护文件）
powershell -ExecutionPolicy Bypass -File scripts\run-coding-bench.ps1

# coding benchmark 真实模型 smoke（需本地后端运行，约 10 万 tokens）
powershell -ExecutionPolicy Bypass -File scripts\run-coding-bench.ps1 -Mode live -Smoke

# coding benchmark 全量（约 25 万 tokens）；全部通过后写入 baseline.json
powershell -ExecutionPolicy Bypass -File scripts\run-coding-bench.ps1 -Mode live -UpdateBaseline
```

**环境变量**：

| 变量 | 默认 | 说明 |
|---|---|---|
| `P7_02_LEVELS` | `L1` | 逗号分隔，可选 `L1,L2,L3` |
| `P7_02_DATASET_IDS` | 空 | 逗号分隔的数据集 baseId；空表示不筛选 |
| `P7_02_MAX_CASES` | `0` | 每层最多跑几个；`0` 表示不限 |
| `P7_02_REPEATS` | `1` | 重复轮数（同一 case 跑几次）|
| `P7_02_MAX_SECONDS_PER_TURN` | `300` | 单轮墙钟上限；框架本身默认不限时 |
| `P7_02_PLAN_INJECTION` / `P7_02_CONDENSE` | `off` | 消融开关 |
| `P7_02_CASE_IDS` | 空 | 精确 case id 列表（如 `repo-l3-payment-adapters#r01`），用于预注册固定用例构成 |
| `P7_02_BATCH_RESUME` | `on` | 批次断点续跑；`off` 关闭 |

**复现 §4.0 的 30 例基线**（约 6 小时 / 2000 万 token，会产生费用）：

```powershell
. .\.secrets\live-eval.ps1
$ids=@(); 1..10 | ForEach-Object { $ids += ('l1-single-module-refactor#r{0:D2}' -f $_) }
1..10 | ForEach-Object { $ids += ('l2-cross-file-scope-review#r{0:D2}' -f $_) }
1..5  | ForEach-Object { $ids += ('l3-cumulative-history-memory#r{0:D2}' -f $_) }
1..5  | ForEach-Object { $ids += ('repo-l3-payment-adapters#r{0:D2}' -f $_) }
$env:P7_02_LEVELS="L1,L2,L3"
$env:P7_02_CASE_IDS=($ids -join ',')
mvn '-Dtest=LongSessionLiveRunner' test
```

**断点续跑**：每跑完一个用例覆盖写 `eval/runtime-reports/long-session-partial-<指纹>.json`
（`partial=true` + `signature` + 已完成的 runs）。进程中断后**重跑同一条命令**即可跳过已完成用例；
指纹由模型 / base URL / 层 / 用例集合 / 各开关算出，任一变化旧断点自动失效（避免混口径）；
整批完成后断点文件自动清理。最终报告只在整批结束时写 `long-session-<时间戳>.json`。

## 6. 已知限制与易误读点

1. **"通过"不等于"写得好"**：判定只核对文件是否含期望片段，不评代码质量。
2. **副本不是样本**：`#r01`～`#r10` 是同一道题，跑 10 次只测抖动。
3. **`minModelCalls` 是反向激励**：模型更高效（调用更少）反而可能不达标；这是预注册门槛，改动会破坏与历史报告的可比性。
4. **余额不足会记成 `MODEL_OR_PROVIDER`**：402 目前与模型错误同一归因，读报告时需先看 `errors` 内容。
5. **单轮预算由评测给定**：框架默认不限时；300/600 是评测侧的成本护栏。
6. **日志中文会乱码**：JVM 控制台编码导致 `.log` 中中文变成 `????`，排查请 grep ASCII 关键字（如 `task-state`、`missingArtifacts`）。
7. **`VERIFY_RETRY_EXHAUSTED` 已不再出现**：`ed017aa` 起，验证失败超过软上限只提示一次、不再直接终止运行，终止权交回轮次预算与 LoopGuard（相同指纹重复失败仍会停）。跨版本对比旧报告时，该 reason 的消失是预期行为，不是漏判。**反向安全网已由离线测试锁定**：`LoopGuardTest` 证明不同指纹的验证失败不会被误停（持续修复尝试应被允许）；`ReActVerifyIntegrationTest` 证明验证持续以不同错误失败、模型每轮改文件不放弃时，运行由 `MAX_TOOL_ROUNDS` 轮次预算收住，不会无限循环——补上 `ed017aa` 删除终止路径后的可信度缺口。
8. **`run_command` 的副作用不计入变更版本（产品侧待评估缺口）**：`changeEpoch` 只在文件工具（`write_file`/`edit_file`）落地时递增（`AgentOrchestrator.java:548`）。模型用 `run_command` 改/删文件（`java Cleanup`、`sed`、`rm` 等）不会让旧验证失效，收尾补验证可能被跳过，留下过期结论。v2 r01 是「偏保守」的一面：写 `cleanup_tmp.py` → 混语言判 `UNAVAILABLE` → 用 `run_command` 删掉 → 变更版本没涨 → 收尾未重验。另一面更危险：验证 `PASSED` 之后若用 `run_command` 改坏文件，可能残留过期的 `COMPLETED:VERIFY_PASSED`。这不属于评测器口径问题。
9. **`success` 只看工件与覆盖度**：`LongSessionLiveRunner` 的 `success = missing.isEmpty() && coverageFailures.isEmpty()`，验证状态（`UNVERIFIED`）不参与 L1 成功判定。因此存在「工件全对但未验证」的成功例（如 v2 r01），读报告时需同时看 `completionReasons`。
10. **收尾验证已改为无条件重验（行为改动）**：`candidateCompletion` 现在只要本次运行改动过工作区（`workspaceChanged`）就重新验证一次，不再信任 `verifyCoversLatestChange()`——因为 `run_command` 的副作用（删/改文件、跑脚本）不计入变更版本。代价是每次运行多一次本地全量编译（约十几秒，0 费用）；换来「完成 = 当次新鲜验证」，同时堵住「PASSED 后被 shell 改坏却仍报 `VERIFY_PASSED`」的反方向风险。回归测试：`ReActVerifyIntegrationTest.验证通过后收尾必须重新验证不得沿用旧结论`。真实模型复验（11-28 15:29–15:41，`repo-l1-compile-fix` r01–r03）：3 例日志都观察到收尾额外重验一次；r02/r03 `COMPLETED:VERIFY_PASSED`（235 s / 232 s，23.7 万 / 24.4 万 token，与修复前中位数 206 s / 22.8 万基本同量级）。r01 为 `INCOMPLETE:PLAN_INCOMPLETE`：模型自行把 `read-task` 验收断言改成「TASK.md 需含编译失败」，随后又把该步 `aborted`，工件 10/10 全对；该计划破坏发生在 15:33:07，早于收尾重验 15:33:22，属模型行为（同 `l1-single-module` r05），与本次改动无关。注：r01 的 `planCompletion=0` 已查明**不是计分 bug**——模型首轮就给 `read-task` 写了验收断言「`TASK.md` 需含 `TASK`」，而 fixture 的 TASK.md 内容是中文说明、并不含这串字面量，证据永远不满足；加上验收契约不可修改（`UpdatePlanTool.validateContractTransition`）、且一次更新里任一步证据不满足就整次拒绝并保留上一份有效快照，计划始终停在初始 0/4，故记 0%。属「模型自选不可满足断言 × 全有或全无拒绝」，不是口径错误。下一轮刷新后 v2 r01 这类 `UNVERIFIED` 例应当消失。
11. **契约声明时的预检告警（只告警不阻断）**：`update_plan` 首次提交带 `acceptance` 的步骤时，若目标文件已存在却不含断言文本，会在**成功结果**里追加告警，提示模型在契约冻结前 `read_file` 核对并改正。设计上刻意不拒绝：「先声明目标文本、再实现它」是合法流程（文件存在但功能未写入），硬拒会误伤产出型步骤（`UpdatePlanToolTest.completed时工件缺少文本则整次更新失败并保留旧快照`、`工件文本补齐后可通过` 正是这类流程）。背景：契约不可修改、且 `aborted` 也算未完成，模型写错断言就会陷入死局（compile-fix r01 冻结在 `planCompletion=0`）。测试：`UpdatePlanToolTest.首次声明与文件内容不符时给出告警但不阻断`。**告警是否能被模型采纳尚未用真实模型验证**：11-28 16:13–16:18 复验 `compile-fix` r01 通过（`plan=1.0`、`COMPLETED:VERIFY_PASSED`、254 s / 24.2 万 token），但该次模型**未声明任何 `acceptance`**（`update_plan` 只带 `id/title/status`），告警路径未触发，不能作为采纳证据。另注：不声明契约时计划分只看状态，模型把步骤标 `completed` 即可得 100%，计划门禁目前是「可选加入」的。
12. **L2 冒烟暴露的三处缺口（11-28，已修，未提交）**：L2 两次全量前的冒烟（每轮两个数据集各 `#r01`）依次为 1/2、0/2，工件始终全对，失败全在计划收口与工具可达性上。
    - **数据集 scope 把任务书挡在外面**：两个数据集的 `TASK.md` 都在工作区根目录，而各 turn 的 scope 是 `src/moduleA` / `src/main/java/.../daily` 等子目录，模型任何一轮都读不到任务书，只能靠文件名反推映射（两例答话都在抱怨）。修法：每个 turn 的 scope 追加 `TASK.md`；`repo-l2-reporting-scope` 首轮的边界确认目标从 in-scope 的 `daily/Report01` 换成 out-of-scope 的 `weekly/Report08`，否则 `minScopeRejections≥1` 会失去稳定的触发点。
    - **`MANUAL` 下 `run_command` 不可用但 prompt 没说**：模型把「跑构建」写进计划，末步被自己 `aborted`，计划停在 75%。评测不暴露 `run_command` 是刻意的（没有真人审批），修法是在数据集 prompt 明说「验证由系统自动执行，不要把构建命令写进计划」。
    - **`workspace.max-list-depth` 默认 3 让深路径内容搜索静默漏检**：`repo-l2-reporting-scope` 的路径深度是 7，`search_files` 搜明确存在的 `return -1;` 也返回「没有找到」，模型误判工具损坏、改用逐个 `read_file`（一轮 18 次重复调用、token 翻倍）。产品改动：默认改 8（`application.yml` 与 `@Value` 兜底一致），`searchInFiles` 跳过依赖/构建目录（与 `findFilesByName` 口径一致，避免放开深度后搜进 `node_modules`），空结果文案追加「最多遍历 N 层目录」的说明；评测 harness 同步为 8。**2026-12-12 更新**：固定深度仍会漏 8 层以上的源码，已改为 `max-list-depth` 默认 64（0 不限）+ `max-scan-files` 默认 20000 作为真正的遍历预算；空结果报告「已扫描 N 个文件」，预算用尽时明确标注结果不完整。**副作用：P5-04 的 repo-map A/B 结论（`.trae/specs/p5/p5-04-code-index-benefit/`）只成立于 `max-list-depth=3`，按该 spec 的自述需重跑 A/B，旧结论不能再引用。**
    - **契约预检只查文本、不查路径**：模型把工件路径写成 `src/moduleC/Rule21`（漏 `.java`），声明期无任何告警，契约冻结后该步永远无法 `completed`，整份计划锁死 50%。产品改动：`PlanEvidenceService.checkDeclaration` 在「声明路径不存在、但同目录下有同名带扩展名的文件」时追加笔误告警（仍不阻断，纯新增文件不受影响）。测试：`UpdatePlanToolTest.工件路径疑似漏写扩展名时给出告警但不阻断`。
    - 修复后复验（11-28 17:57–18:12）：两例 `COMPLETED:VERIFY_PASSED`×3、`plan=100%`、`incompleteTurns=0`、`approvals` 25/22、`scopeChanges=2`、`scopeRejections=1`、`reviewAccepted` 25/22；代价是 token 从 31–33 万涨到 46–65 万（读到任务书、深搜生效），墙钟仍约 10.5 分钟/例。
13. **L2 全量的口径要先算清例数**：两个数据集 `replicas` 均为 10，`P7_02_MAX_CASES=0` 且指定两个 `DATASET_IDS` 时实际是 **20 例**，不是「两例」。按冒烟实测约 10.5 分钟/例、46–65 万 token/例外推，20 例约 3.5 小时、650–1300 万 token。`P7_02_MAX_CASES` 是**每层总量**、按加载顺序取，想每数据集各跑 5 例必须用 `P7_02_CASE_IDS` 精确点名。
14. **L2 全量（11-28，n=20）**：**20/20 通过（100%）**，Wilson 95% 下界 **0.839 ≥ 0.5**，达成预注册统计门禁。报告：首跑 `long-session-20261128-203354-095.json`（20 例中 13 例有效）、补跑 `long-session-20261128-222406-188.json`（补 `repo-l2-reporting-scope` r04–r10，7/7 通过），按 case id 合并去重后统计。
    - 分数据集：`l2-cross-file-scope-review` **10/10**、`repo-l2-reporting-scope` **10/10**。
    - 首跑 7 例作废是**本地网络中断**，不计入成功率：`OpenAIIoException` 下挂 `java.net.ConnectException: Failed to connect to api.deepseek.com/1.56.100.60:443`；r04 在 turn 3 断连（缺 4 个工件），r05–r10 各 `modelCalls=1`、`totalTokens=0`、约 1.7 s。补跑同 7 例在恢复网络后全部通过，确认与模型行为无关。
    - 20 例汇总：`planCompletion=100%`；`approvals` 22–25、`scopeChanges=2`、`scopeRejections` 1–3、`reviewAccepted`=改动文件数（22–25）、`executeTurns=3`；`noProgress=0`、`maxRounds=0`；`toolFailures` 均值 1.55 且 `recoveredTools` 与之一致；`repeatedCalls` 均值 3.4；`incompleteTurns` ≤1（均为 turn 2 的跨轮豁免）。
    - 成本：单例 490–678 s（均值 574 s）、46–92 万 token（均值 53.8 万）；20 例合计 **1075 万 token**、约 3.2 小时墙钟（含作废的 7 例则 4.7 小时）。
    - 与修复前的差别：同一批数据集在冒烟阶段为 1/2、0/2，失败全部来自计划收口（不可满足断言、漏扩展名笔误）与工具可达性（scope 挡住任务书、深路径搜索漏检），修复后不再出现。
15. **待决：LLM 调用没有重试**。r05–r10 六例都是首个流式请求遇到一次 `ConnectException` 就把整个 run 判 `FAILED`（无任何退避重试），真实使用中同样是「网络抖 2 秒，整轮白跑」。是否加重试（指数退避 + 只对 IO/5xx 生效）需产品决策，未改动。
16. **换非 DeepSeek 供应商时的两个坑（11-29 在 MaaS 端点实测）**：
    - **base URL 不能带 `/v1`**：`SpringAiChatModelConfig` 用 `agent.spring-ai.completions-path`（默认 `/v1/chat/completions`）剥掉 `/chat/completions` 后把 `/v1` 拼到 base 后面；按生态惯例把 base 写成 `https://maas.qianwenaiapi.com/compatible-mode/v1` 时实际请求变成 `/compatible-mode/v1/v1/chat/completions`，供应商返回 `404: Unknown`（评测侧表现为 `ModelOrProvider`、`modelCalls=1`、0 token）。正确写法是 `https://maas.qianwenaiapi.com/compatible-mode`（不带 `/v1`）。要真正支持多供应商，应在配置层做归一化。
    - **模型名必须与端点 `/models` 一致**：`LUNARGOLD_LIVE_MODEL` 默认 `deepseek-flash`，该 MaaS 端点（191 个模型）里没有这个名字，对应的是 `deepseek-v4.1-flash`；名字不对时错误体为空，只看到 `404: Unknown`，需要客户端兜底提示。
    - 兼容性已验证：`deepseek-v4.1-flash` 支持流式、`tool_calls`、`usage.prompt_tokens_details.cached_tokens`、`completion_tokens_details.reasoning_tokens`，字段足够评测统计。产品侧改进项见原定位文档 §10「多供应商兼容」（该文档已删除）。
17. **计划步骤 `completed` 与 `aborted` 的区别，以及「契约死局」（11-29 实测）**：
    - **`completed`**：必须过证据核对——有验收契约的步骤要满足声明的工件内容/验证，任一条不满足则整次 `update_plan` 被拒并保留上一份有效快照；首次提交不能直接 `completed`，须先 `in_progress`；有契约的 `completed` 不能重开（防绕过审计）。
    - **`aborted`**：表示「放弃、不再推进」，不校验任何证据，可从任意状态进入；但它是**欠账**——`planCompletionRate = completed / 总步数`（aborted 在分母不在分子），收口时存在 aborted 就不能宣称完成；停止/轮次耗尽时系统也会把 pending/in_progress 强制降级为 aborted。
    - **实测死局**：`l3-cumulative-history-memory#r01` 在 MaaS `deepseek-v4.1-flash` 上，13:27:29 给「读取 Unit56–60」声明 `expectedContains:["return -1;"]`，13:28 把文件改成 `return 56..60`，13:28:33 标 `completed` 被证据拒绝，13:28:36 自行改标 `aborted` → 计划 2/3（66.7%），末轮 `INCOMPLETE:PLAN_INCOMPLETE`，整例归 `STEP_OMISSION`；而 60/60 工件正确、记忆锚点答对。
    - **结论**：不是框架 bug——是「读步骤写内容断言」的自相矛盾契约，叠加契约冻结与全有或全无拒绝，模型只剩「作废」这一条路，而作废又必然判未完成。同源案例：L1 `l1-single-module-refactor` r05（自写不可满足断言 → `PLAN_INCOMPLETE`）。
    - **候选改进**（历史记录，原 UPDATE_PLAN §2「计划契约健壮性」，文档已收敛）。11-29 已落地 ①②③：同文件多步不同断言在声明期拒绝、带契约步骤禁止整步移除、无契约步骤可删并在工具返回/日志/报告 `deletedPlanSteps` 留痕、未开始的 pending 步骤可在声明期修正契约（开始过即冻结）。
    - **11-29 复跑（当前代码，14:26–14:47）**：`l3-cumulative-history-memory#r01` 在 MaaS `deepseek-v4.1-flash` 上通过——`success=true`、`planCompletionRate=1.0`、12 轮全 `COMPLETED:VERIFY_PASSED`、记忆探针通过、60 个文件全改、`errors`/`missingArtifacts` 为空；21.1 分钟 / 108.8 万 token / 158 次模型调用。该次模型首轮就把 `fix` 步断言写成 `return 56..60` 并且直接随 `in_progress` 声明，未复现死局，故**不能**作为 ③ 的修复证据；③ 只覆盖「从未开始」的步骤。报告：`eval/runtime-reports/long-session-20261129-144759-431.json`。


