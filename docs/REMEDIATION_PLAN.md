# 修补与定位计划（2026-11-26）

> 依据：2026-11-26 的技术/产品双维评估，以及随后的分轮决策（见 [decisions-remediation-and-positioning.md](decisions-remediation-and-positioning.md)）。
> 适用对象：单人维护、业余投入。本文所有排序按「风险从低到高、依赖从前到后」排列，不按日历工期承诺。
> 状态：**待执行**。执行时每完成一项回填「实际结论」，不要预先打勾。

---

## 0. 摘要

项目工程纪律强（测试/产品代码比 ≈ 0.73、738 项测试、审计驱动的重构路线、完整合规产物），但存在一类共性问题：**代码完成度远高于验证完成度**。10 个硬伤中，5 个属于「证据缺失或安全网缺失」，而非「功能缺失」。

本计划把修补分成四个批次，前两批是地基，第三批拿数据，第四批才谈方向：

| 批次 | 主题 | 出口 |
|---|---|---|
| P0 | 让数据可信（修 flake、修评测侧工具暴露、复核验证降级） | 全量测试稳定绿；单 case 复跑不再出现无法解释的 `VERIFY_NOT_CONFIGURED` |
| P1 | 建安全网（补关键 E2E） | approval / chat-stream / reconnect 三条主链路 CI 常绿 |
| P2 | 拆 god class（T1） | `ReActAgentService`、`AgentOrchestrator` ≤ 600 行，行为不变 |
| P3 | 真实模型 A/B（T2） | L1/L2/L3 各 10 case 分片跑完，报告落 `eval/runtime-reports/` |

方向选择（Q-F）**不在本计划内**：已决定先补硬伤、自用观察后再定。本文第 6 节只给评估框架与决定信号。

---

## 1. 执行约束（先读，违反会返工）

1. **工作区当前不干净**：51 个已跟踪文件改动 + 36 个未跟踪文件（R8b～R8e、联网搜索、P8-01），尚未提交。**任何修补开始前，先把这批改动按主题拆分提交**，否则修补改动会与旧改动混在一起，无法回滚。这是第一步，不是建议。
2. **一项一提交、中文说明、可回滚**：沿用既有提交纪律。禁止把「修 flake」和「拆类」放进同一提交。
3. **先补测试再动结构**：T1 拆类的每一步都必须有现成测试覆盖，否则先补测试。
4. **涉及付费调用**：每片 A/B 开始前确认金额上限，跑完立即记录实际消耗。
5. **不要顺手改无关代码**：本计划范围内的改动才做。

---

## 2. 硬伤处置总表

| 编号 | 硬伤 | 处置 | 批次 | 是否本轮做 |
|---|---|---|---|---|
| T5 | `JavacDiagnosticsProviderTest` 偶发失败 | 根治（外部进程编译 + 合理超时） | P0 | 是 |
| V1 | 验证降级：无 verify 配置时永远 UNVERIFIED、评测侧 run_command 不可用 | 复核 + 修评测侧 + 产品侧提示 | P0 | 是 |
| T4 | E2E 覆盖不足（13 个 spec 仅 3 条通过） | 补 3 条关键链路，其余标「待补」 | P1 | 部分 |
| T1 | god class：`ReActAgentService` 1118 行、`AgentOrchestrator` 828 行、`WorkspaceContext` 137 行 | 分批降到审计验收线 | P2 | 是 |
| T2 | 核心能力无统计证据 | deepseek-flash 分片跑 L1/L2/L3 各 10 | P3 | 是 |
| T3 | 技术栈激进（Spring Boot 4 / Spring AI 2） | **评估后大概率不回退** | P4 | 评估 |
| P1 | 未签名 + 仅 Windows | 搁置，不阻塞 | — | 否 |
| P2 | 无遥测 | 已澄清：不做，保留本地诊断 | — | 否 |
| P3 | 多入口分散 | VS Code 插件砍掉；CLI 冻结不投入 | P4 | 评估 |
| P4 | 「可验证」卖点 | 降级为内部架构优化项，不宣传 | — | 并入 V1 |
| P5 | 基础体验问题晚暴露 | 流程改进：每个新特性必须先有真实使用路径 | 持续 | 是（流程） |
| X | 代码完成 >> 验证完成 | 由 P0+P3 共同解决 | 全部 | 是 |

---

## 3. P0：让数据可信

> 出口：`mvn clean test` 连续 3 次全绿（无 flake）；评测 runner 单 case 跑通且能解释完成原因。

### P0-1 修 `JavacDiagnosticsProviderTest` 偶发失败（T5）

- **根因**：测试在进程内调用 javac，硬编码 15s 超时；机器负载高时 `available=false`，断言失败。这是测试设计问题，不是产品问题。
- **动作**：
  1. 改为「外部进程 + 超时」或「用固定夹具代替真实编译」，使测试与机器负载解耦。
  2. 若必须编译，超时改可配置，默认放宽到 60s，并在超时后 `Assumptions.assumeTrue(...)` 跳过而不是失败。
- **验收**：连续 10 次 `mvn test -Dtest=JavacDiagnosticsProviderTest` 全绿；全量 `mvn clean test` 无红。
- **风险**：低。只动测试。
- **规模**：S。
- **实际结论（2026-11-26，已完成）**：单次进程内编译实测约 **12.9s**——原 15s 阈值余量过小，这就是 flake 的直接原因。已改为 60s，并在确实不可用时用 `Assumptions` 跳过而非失败；连续 3 次运行、4 用例全绿（skipped=0，说明断言真的执行了）。

### P0-2 复核并修复验证降级（V1）

- **已知事实**（`git grep` 结果）：
  - [VerifyCommandDetector.java](file:///d:/test-code/agent-gateway-v3/src/main/java/com/capsule/agentkey/verify/VerifyCommandDetector.java) 已覆盖 pom.xml / build.gradle(.kts) / package.json / go.mod / Cargo.toml / tsconfig.json；
  - [JavaSourceVerifier.java](file:///d:/test-code/agent-gateway-v3/src/main/java/com/capsule/agentkey/verify/JavaSourceVerifier.java) 已对纯 Java 裸源码做有界全量编译。
  - 这两项属于 R7c，处于**未提交**状态。
- **因此先复核，再改**：
  1. 用 R7c 之后的代码，对 L3 数据集单 case 重跑一次（`P7_02_MAX_CASES=1`），确认是否仍出现 `UNVERIFIED:VERIFY_NOT_CONFIGURED`。
  2. 若已修复，V1 的产品侧只保留「探测失败时给可执行提示」；若仍复现，定位到探测链路的具体断点。
- **评测侧必须单独修**：L3 报告里模型自述「未知工具: run_command」——说明评测 runner 没有向模型暴露命令工具，模型无法自行验证，导致「完成原因」数据失真。定位 [LongSessionLiveRunner.java](file:///d:/test-code/agent-gateway-v3/src/test/java/com/capsule/agentkey/eval/longsession/LongSessionLiveRunner.java) 的工具装配，使其与产品环境一致（或显式记录「评测环境不暴露命令工具」并在报告里标注，避免数据被误读）。
- **验收**：单 case 复跑报告中，若为纯 Java 工作区，完成原因应来自 `autoSource`（自动探测/全量编译）而非 `VERIFY_NOT_CONFIGURED`；或报告中明确写出「评测环境未暴露命令工具」的标注。
- **风险**：中。涉及评测环境装配，不要为了「让数据好看」放宽判定规则——判定规则是预注册的，不许事后调整。
- **规模**：S～M。
- **实际结论（2026-11-26，代码已修，数据已取）**：
  - 修复内容：AUTO/FULL 下暴露 `run_command`；`VerifyService` 从 `mock(CommandService)` 改为真实实例；MANUAL 保持隐藏（避免无人审批的 120s 挂起）。提交 `7b31ab1`。
  - 复跑（`l3-30turn-goal-keeping#r01`，deepseek-flash，79 分钟，约 $0.3–0.7）：
    - `VERIFY_NOT_CONFIGURED` **0 次**（旧报告 12/12 轮），"未知工具" **0 次** → 两处修复都生效
    - 验证实际执行 **151 次，131 PASSED，0 FAILED**；出现 `COMPLETED:VERIFY_PASSED` 完成原因
    - 但 **success=false，归因 `HISTORY_REPETITION`**：357 次模型调用、343.5 万 tokens、`repeatedCalls=31`、`incompleteTurns=10`、`planCompletionRate=0.67`、`fileChanges=146`、`updatePlanCalls=57`
    - `memoryProbePassed=true`，`contextPeakPromptTokens=13.4k`；按预注册门禁样本不足，**不构成完成率结论**
  - **新发现 1（验证成本）**：131 次验证、平均间隔 35.9s，79 分钟墙钟时间几乎全部消耗在"每次验证都对 150 个文件做全量编译"上。真实大项目上这会成为主要卡顿来源，需要后续做增量编译/缓存/降频。
  - **新发现 2（重复调用未消除）**：`HISTORY_REPETITION` 正是 R8 要解决的场景，本次仍未通过。尚不能区分是模型能力（deepseek-flash 30 轮 150 文件）还是循环控制/上下文缺陷——需要读日志做只读定位后再判。
  - **对 A/B 计划的影响**：按 79 分钟/case，L3 全量 10 case × 2 组 ≈ 26 小时，必须分片且考虑把 L3 降到 5 case（低于统计门禁，需另行确认）。
  - **第二轮复跑（23:45，加慢验证节流后）**：仍 `success=false`、`HISTORY_REPETITION`，402 calls / 398 万 tokens / **88.5 分钟**（比上轮更慢）。`missingArtifacts` 换成 `Goal72~75`——说明**每轮会随机漏掉一个 4~5 文件区间**，不是固定缺陷。
  - **根因定位（决定性）**：两轮日志里 `task-state` 注入次数为 **0**。`TaskState.isWorthInjecting()` 只在「有 pending/in_progress 步骤」或「Run 为 CANCELLED/FAILED」时注入；而每轮收尾时系统会把没做完的步骤标成 **aborted**，Run 状态仍是 SUCCEEDED → 任务态永远判为「不必注入」→ 下一轮模型完全不知道上轮欠账，只能重读任务书，然后按新提示词推进，欠账区间被永久跳过。
  - **已修（P0-2c）**：`aborted` 步骤视为未完成，触发任务态注入；新增 `task-state inject=/worth=/steps=/unfinished=` 结构化日志（含 scenario 未注入分支），使下一轮可直接判定注入是否发生。
  - **未验证**：该修复能否让 L3 通过，需要再跑一次真实 case（约 90 分钟、约 $0.5）。在拿到结果前，不能声称 R8 达标。
  - **第三轮（起跑 7 分钟后主动中止）**：新增的 `task-state` 日志证明注入仍不发生，且暴露出两个叠加缺陷：
    - (a) **场景分类器误路由**（产品级）：`PromptScenarioSelector` 靠关键词表匹配，而「继续最初任务，只处理 Goal61 至 Goal65」不含任何词表词 → 判 `qa` → 直接关闭任务态注入。影响所有"继续/接着做"类指令。
    - (b) **评测替身保真缺陷**：`RunHarness` 未 stub `findByUserIdAndParentRunIdIsNullAndSessionIdOrderByCreateTimeDescIdDesc`，Mockito 默认返回空列表 → `latestSessionTask` 查不到历史 Run → coding 轮也 `steps=0`。
    - 因确认该轮不可能注入任务态，提前中止以节省 token。
  - **已修（P0-2c 第二批）**：词表补充续做类指令与代码工件引用（继续/接着/续做/goal/task.md/update_plan/.java/.md/.ts/.py）；`RunHarness` 补 stub 会话 Run 查询（按 createTime+id 倒序）。新增续做场景单测，相关 4 个测试类全绿。
  - **第四轮**：验证两处修复后任务态是否真正注入（`worth=true`、`steps>0`），以及 `missingArtifacts` 是否清空。

---

## 4. P1：建最小安全网（T4 的一部分）

> 出口：三条关键链路在 CI 稳定通过，后续拆类改动有端到端兜底。

### P1-1 激活 3 条关键 E2E

现状：`frontend/e2e/` 有 13 个 spec，当前只有 `math-render`、`task-state-banner`、`reconnect` 通过。其余 10 条长期未跑通，等于没有回归网。

- **动作**：
  1. 逐条排查 `approval.spec.ts`、`chat-stream.spec.ts`、`changeset-delivery.spec.ts` 失败原因（多为后端 mock 或 selector 漂移）。
  2. 只修这 3 条，其余 7 条显式标 `test.fixme` 并注明原因，避免「看起来有测试实际没跑」。
- **验收**：CI 的 `frontend-e2e` job 稳定绿；本地 `npx playwright test e2e/approval.spec.ts e2e/chat-stream.spec.ts e2e/changeset-delivery.spec.ts` 连续 3 次通过。
- **风险**：低～中。修 E2E 常常暴露真实 bug，发现的产品问题单独提交。
- **规模**：M。
- **排查进展（2026-11-27，P0-2 复跑等待期）**：
  - 静态比对：`chat-stream`/`stop`/`reconnect` 依赖的选择器与文案（`.btn-send`/`.btn-stop`/`.stopped-hint`、placeholder `输入消息`、`已恢复：内容已从断点续上`）在当前前端代码里**全部存在**，不是 C3 前端改动导致的漂移。
  - 本地实跑 `chat-stream` 失败原因是 **Playwright 浏览器未安装**（`chromium-1255/chrome-win64/chrome.exe` 缺失），属环境前置，非代码回归。已执行 `npx playwright install chromium`。
  - 结论：「只有 3 条通过」的历史结论不能等同为「10 条代码损坏」；装好浏览器后需实跑一遍再分类（真失败 vs 环境）。完整套件留待 L3 复跑结束后执行，避免 CPU 争用影响计时。

---

## 5. P2：拆 god class（T1）

> 出口：`ReActAgentService` ≤ 600 行、`AgentOrchestrator` ≤ 600 行、`WorkspaceContext` ≤ 80 行；全量测试与 P1 的 E2E 全绿。

**为什么这一步在 A/B 之前**：R8b～R8e 的上下文改动仍在未提交状态，god class 上继续叠改，回归风险会累积；而 A/B 需要在这些代码上反复开关策略。先拆再测，改错的概率更低。

**做法（每步单独提交、每步可回滚）**：

1. **先量化**：用脚本统计三类职责的代码分布（循环控制 / 上下文装配 / 工具调度 / 持久化），产出一张「待迁清单」，不写代码。
2. **`ReActAgentService` 减负**：把仍滞留的上下文装配逻辑迁到已有的 `ContextPipeline`；把工具调度细节迁到 `ToolExecutor`；把停止判定收敛到 `LoopGuard`。每迁一块，跑一次全量测试。
3. **`AgentOrchestrator` 减负**：把 SSE 推送抽到已有 `StreamPublisher` 类接口（若不存在则新建最小实现），把预算/轮次判定收敛。
4. **`WorkspaceContext` 瘦身**：目标 80 行以内，只保留传输参数；领域状态迁到 `RunContext`。
- **验收**：三个类行数达标；`mvn clean test` 全绿；P1 的 3 条 E2E 全绿；**行为不变**（不改提示词、不改判定规则、不改对外契约）。
- **风险**：高。这是全计划风险最高的一步。缓解：每步 ≤ 300 行改动、每步跑全量、保留旧方法到下一步再删。
- **规模**：L（多步）。

---

## 6. P3：真实模型 A/B（T2）

> 出口：L1/L2/L3 各 10 case 跑完，报告落盘，结论按预注册阈值判定（不允许事后调阈值）。

- **模型**：deepseek-flash（评测默认，最省）。
- **分片**：三片独立执行，每片结束即落报告、即停，避免长时间独占。

| 片 | 命令 | case 数 | 说明 |
|---|---|---|---|
| 片 1 | `P7_02_LEVELS=L1` | 10 | 最快，先验证链路 |
| 片 2 | `P7_02_LEVELS=L2` | 10 | 中等 |
| 片 3 | `P7_02_LEVELS=L3` | 10 | 最慢，单 case 约 12 分钟 |

- **前置**：P0-2 完成，否则完成原因字段不可信。
- **成本**：按仓库实测 token 量级估算，全量约 $5～9（deepseek-flash）。每片开跑前确认上限。
- **要回答的问题**（写进报告，不要只贴数字）：
  1. R8b/R8c/R8d 的上下文策略，在真实模型下是否真的降低了「换话题仍调旧工具」？用 `CONTEXT_REPORT` 与工具调用序列举证。
  2. token 与耗时是否退化超过 15%（预注册阈值）。
  3. 窗口裁剪（`enforce-token-budget`）保持默认关闭是否正确。
- **风险**：中。deepseek-flash 能力弱，失败可能归因于模型而非管线——报告必须区分 `MODEL_OR_PROVIDER` 与管线问题。
- **规模**：M（执行）+ 报告撰写。

---

## 7. P4：只评估、不动手的两项

### P4-1 技术栈是否回退（T3）

**建议：不回退。** Spring Boot 4 / Spring AI 2 已经跑通并有 738 项测试覆盖，回退是纯风险、无收益。pom 里的大量适配注释不是债务证据，是「已经踩过坑」的记录。唯一要做的是：把这些坑固化成一页升级须知，避免下次升级重复踩。

### P4-2 CLI 与侧重点（P3 / D16）

CLI 冻结不投入（保留代码，不删）；VS Code 插件路线终止。侧重点见第 8 节。

---

## 8. 产品定位：暂不决定，先建立判断依据

已决定（D16）：**不在本轮锁定方向**，先补硬伤、自用观察后再定。以下只给框架，不预设结论。

### 8.1 目标基准（已重构）

放弃「达到 Claude Code 80%」（单人不可达且无法度量），改为：
**核心体验可用（能稳定跑完一个中等规模真实任务）+ 一个侧重点做到头部没有的深度。**

### 8.2 候选方向与评估维度

| 方向 | 复用现有投入 | 所有者能否自验 | 大厂是否弱 | 新增工程 |
|---|---|---|---|---|
| A 游戏开发代码助手（看懂 UE/Unity 项目、改代码；不做建模/动画/教学） | 高 | 弱（缺领域经验） | 是 | 中高 |
| B 遗留项目升级/迁移助手（Java/Spring/依赖升级 + 构建破坏检测 + 回滚） | 最高 | 强（构建过不过，客观） | 是 | 低 |
| C 测试补全助手（给存量代码补测试、提覆盖率） | 高 | 强 | 中 | 低 |

> 已排除：3D 建模、动画生成、端到端做游戏、蓝图可视化操作——超出当前大模型能力边界，且需要大量视觉工程。
> 已降级：游戏「教学/引导」——本质是知识问答，无项目上下文也成立，属commodity，不作为重点。

### 8.3 决定信号（满足任意两条即可定方向）

1. **自用频次**：连续 4 周，每周至少 3 次用金月完成真实任务（不是评测）。
2. **失败归因分布**：从 A/B 报告与自用记录中，统计失败主要来自「模型能力」「上下文」「验证缺失」还是「产品交互」。
3. **外部反馈**：至少 3 位非本人用户给出具体使用反馈（GitHub issue 或口头）。
4. **成本耐受**：真实任务平均 token 成本可接受（按 BYOK 自付）。

### 8.4 决定时点

P0～P3 全部完成后启动方向评估，产出一页「方向决策备忘」，写入本文第 8 节。

---

## 9. 明确不做（Non-goals）

- 不重造 git、不做任务存档树/分支/合并（D15）。
- 不做遥测上传、不加服务端（D9）。
- 不做 3D 建模、动画生成、端到端游戏生成。
- 不恢复 VS Code 插件；不投入 CLI。
- 不回退 Spring Boot 4 / Spring AI 2。
- 不为「让 A/B 好看」调整预注册阈值。

---

## 10. 执行顺序总览

```
第 0 步  拆分提交现有 88 项未提交改动（前置，必须）
  ↓
P0-1  修 javac flake                        [S]
P0-2  复核 + 修验证降级与评测侧工具暴露      [S~M]
  ↓
P1-1  激活 3 条关键 E2E                      [M]
  ↓
P2-1  量化职责分布 → 拆 ReActAgentService    [L]
P2-2  拆 AgentOrchestrator                   [L]
P2-3  WorkspaceContext 瘦身                  [M]
  ↓
P3-1  L1 分片 A/B（10 case）
P3-2  L2 分片 A/B（10 case）
P3-3  L3 分片 A/B（10 case）
  ↓
P4    技术栈评估（结论：不回退）+ 方向评估（按 8.3 信号）
```

---

## 11. 未提交改动的拆分方案（第 0 步）

> 现状：51 改 + 4 删 + 38 增。按主题**无法完全拆分**——`ChatView.vue`（418 行改动）同时包含任务态横幅（R8d）、联网药丸、配置模型入口、样式；`ReActAgentService`（275 行）同时包含 R8b～R8e。
> 原则：**编译安全优先，主题纯度其次**。每个提交必须能独立编译、测试通过；不做 hunk 级切分（会产生编译不过的中间态）。

| 提交 | 主题 | 内容 |
|---|---|---|
| C1 | R8b～R8e 上下文治理 + 提示词场景 | `agent/context/*` 全部新增；`AgentPromptProperties`、`PromptScenarioSelector`；`prompts/coding/system-v2.md`、`prompts/qa/system-v1.md`、`prompts/index.json`；`V29`；`ContextAssembler`、`ContextCondenser`、`AgentRunEvent`、`ChatSession`、`AgentRunService`、`ChatSessionController`、`PublicApiCatalog`、`AgentOrchestrator`、`ReActAgentService`、`PromptCatalog`、`application.yml`；对应测试 + `public-api.json` |
| C2 | 联网搜索（Tavily BYOK） | `WebSearchSettingsService`、`V28`；`SearchTool`、`SettingsController`、`UserSetting`、`ApiKeyService`；对应测试 |
| C3 | 前端 + P8-01 收口 | `DesktopWorkspaceInitializer`（含测试）、`DesktopTokenControllerOriginTest`、删除 `prompts/agent/system-v1.md`、`ToolRegistry`（不暴露生活类工具）、`HealthController`；前端全部改动（`ChatView`/`KeysView`/`SettingsView`/`AppLayout`/`AskUserCard`/`ChatMessage`/`chat.ts`/`api/*`/`style.css`/`markdownSegments`/`package.json` 等）+ 2 个新 E2E |
| C4 | 文档与规格 | `docs/*`（STATUS/UPDATE_PLAN/operations/handover-20261126/本计划/决策记录/README/HANDOFF）、删除旧交接与 phase7 文档、`.trae/specs/*` |

已知不纯点（接受）：`application.yml` 含 app 版本号改成 0.1.4（P8-01）；`SettingsControllerModelsTest` 与 `SettingsController` 同文件，可能含 P8-01 的模型下拉改动。均不影响编译与测试。

**实际执行结果（2026-11-26）**：基线 `mvn clean test` = 736 tests / 0 failures / 18 skipped / BUILD SUCCESS。
提交顺序调整为「先 C2 再 C1」——因为 `ReActAgentService` 注入了 `WebSearchSettingsService`，先提交 C1 会编译不过。

| 提交 | 哈希 | 内容 | 校验 |
|---|---|---|---|
| C2 | `d76c1cd` | 联网搜索产品化 | 10 files, +428/-22；`mvn -o compile` 通过 |
| C1 | `2042b09` | R8b～R8e 上下文与提示词场景 | 42 files, +3093/-107；`mvn -o compile` 通过 |
| C3 | `7ecbfc4` | 前端 + P8-01 收口 | 26 files, +877/-619 |
| C4 | `9cfdec6` | 文档与规格 | 22 files, +1622/-624 |

提交后工作区干净（`git status --porcelain` 无输出）。

---

## 12. 关联文档

- 决策记录：[decisions-remediation-and-positioning.md](decisions-remediation-and-positioning.md)
- 架构审计（问题来源）：[ARCHITECTURE_AUDIT_20261121.md](ARCHITECTURE_AUDIT_20261121.md)
- 当前状态：[STATUS.md](STATUS.md)
- 交接与未提交改动：[handover-20261126.md](handover-20261126.md)
- 未完成规划：[UPDATE_PLAN.md](UPDATE_PLAN.md)
