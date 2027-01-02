# HANDOFF（交接文档）

> 用途：只保留接手必需的**当前状态、近期完成、下一步待办、运行环境、仍生效的约束与设计结论**。  
> 历史流水账见 [docs/worklog.md](docs/worklog.md)，详细方案/排障见 `docs/lessons/`，整理前的完整 HANDOFF 快照见 [docs/archive/handoff-pre-2026-12-24.md](docs/archive/handoff-pre-2026-12-24.md)。  
> 原则：证据先于结论；一次只改一项；只做被要求的事；UI 改动必须浏览器验证；不改 Flyway 迁移文件内容（会破坏校验和）。

## 0. 当前状态速览（2027-01-02）

- 产品定位：**桌面端优先的通用 coding agent**（网页端暂缓、不走 B 端 SaaS）；文档知识库 + 向量板块已剥离，保留代码索引。阶段规划见 [docs/plans/2026-12-20-general-coding-agent-plan.md](docs/plans/2026-12-20-general-coding-agent-plan.md)，prompt/coding-bench 计划见 [docs/plans/2026-12-28-prompt-cost-and-bench-ablation-plan.md](docs/plans/2026-12-28-prompt-cost-and-bench-ablation-plan.md)。
- 规划主线 **M0–M4 已完成**，验收项全部勾选；**P2 增强项未开始**（不阻塞核心）。
- **UI 重设计（分支 `feat/ui-redesign`）**：**B0–B6b 全部完成并提交**（B0 基线与清债、B1 设计系统与 Element Plus 皮肤、B2 外壳 + 侧栏、B3 资源管理器并入侧栏、B4a 设置页框架 + 基础设置、B4b Agent 指令 / 扩展工具 / 语言服务、B5a 工作台重塑 + 单文件保留/撤回闭环、B5a 收尾 `df52547`、B5b `56a5cc5`、B5c `11a6f99`、B5d `93a3090` shell 三级命令策略与审批卡打磨、B5e `9273edd` 时间线扁平化 / 设置页去噪 / 提示词微调、B6a `1c67412` 自定义模型 ID + SQLite V2 + KeysView 联调、B6b 工作区只读 Git 摘要 + 只读 Git 工具 + 标题栏分支微标）。B6b 之后完成 0.2.0 版本准备（`8fcd900`、`935f438`）及大仓库压测 4 项生产级修复；本轮已按用户要求以 `--no-ff` 合并回 `master`，暂不推送远程，详见 [docs/plans/2026-12-31-b6-backend-execution-plan.md](docs/plans/2026-12-31-b6-backend-execution-plan.md)、[docs/plans/2026-12-29-ui-redesign-execution-plan.md](docs/plans/2026-12-29-ui-redesign-execution-plan.md) 与 [docs/plans/2026-12-30-b5-frontend-execution-plan.md](docs/plans/2026-12-30-b5-frontend-execution-plan.md)。
- **本轮最新（2026-12-28）**：完成固定 prompt 开销 v1、coding-bench 缓存指标、coding-bench 扩题至 11 题、全量真实运行与 3 次重复 A/B、中英文 README 重写，并新增产品评审与改进建议文档 [docs/plans/2026-12-28-product-review-and-recommendations.md](docs/plans/2026-12-28-product-review-and-recommendations.md)（仅分析，未实施）。
- **v0.2.1 真机 dogfooding 精修**：已从 `master`（`52d5065`）切出 `fix/v0.2.1-dogfooding` 完成 9 项修复并封箱合入 `master`（暂不 push）。覆盖 MCP 全局开关与 ApiResponse 统一、`requireVerify` 命令验证死锁、上下文水位 `lastPromptTokens`、`.lua` 等文本源码识别、工作台状态胶囊迁至回答底部用量 tooltip + 标签栏滚轮横滚、AskUserCard 瘦身与双标去重、时间线工具中文名与内部计划重试静默、宽表格容器内横滚、导出 Markdown Toast；版本号升至 `0.2.1`，README 评测计数同步为后端 1,373 / Vitest 253 / Playwright 73，`docs/images/workbench-review.png` 替换为新版暗色 V14 截图。详见 §1「2027-01-02」。
- 最近验证（2027-01-02 v0.2.1 封箱门禁）：
  - 后端完整 `mvn test`：**1373 tests / 0 failures / 0 errors / 14 skipped**（含新增 `McpGlobalSwitchTest` 与 MCP 控制器、命令验证、`lastPromptTokens`、WorkspaceFileService 文本识别用例）；另显式执行 `mvn -B "-Dtest=EvalGate,RuntimeEvalGate" test`：**2/2 通过**（EvalGate 1 + RuntimeEvalGate 1）；
  - 前端 `npm run build`：通过；Vitest：**34 files / 253 passed**；Playwright 全量：**73 passed / 1 skipped**（`E2E_CHANNEL=chrome`；新增多文件标签滚轮用例后 `workbench-review.spec.ts` 复跑 6/6 通过）；暗/浅视觉基线已重生成（V17 更名 `V17-usage-tooltip`）；`styleGuard.baseline.json` 仅移除已删除组件 `WorkbenchStatusCapsule.vue` 的全零条目，无计数上升；
  - 历史验证（2027-01-01 压测修复合入）：后端完整 `mvn test`：**1360 tests / 0 failures / 0 errors / 14 skipped**（`BUILD SUCCESS`；含新增 `SqliteConcurrentWriteTest` 双线程并发写 0 次 `SQLITE_BUSY`、`WorkspaceFileServiceTest` 4 条 CRLF/LF 兼容用例、`VerifyServiceTest` 自动探测 `maxAttempts=3` 断言；以及 `WorkspaceGitServiceTest` 9、`GitToolsTest` 5、`FlywaySqliteBaselineAcceptanceTest` 3、`ApiKeyServiceTest` 18、`SettingsControllerModelsTest` 9、`PromptCatalogTest` 7 等）；另显式执行 `mvn -q "-Dtest=EvalGate,RuntimeEvalGate" test`：**EvalGate 1/1、RuntimeEvalGate 1/1 通过**（Surefire 默认 `*Test` 不匹配 `*Gate`；RuntimeEvalGate 16 cases PASS）；
  - 前端 Vitest：**35 files / 247 passed**（B6b 门禁，含对比度 18、styleGuard 2、KeysView 3 等）；styleGuard 基线总计 **hex 32 / radius 27 / font-size 44**（`AppLayout.vue`、`Icon.vue`、`KeysView.vue` 均 **0 / 0 / 0**；`Icon.vue` hex 1→0 为把 logo 金色星形改为 `--brand-gold` 样式类）；
  - Playwright：**73 passed / 1 skipped / 0 failed / 0 flaky**（B6b 全量 `--retries=0`，`E2E_CHANNEL=chrome`；新增 `git-badge.spec.ts` 8 例；暗/浅 V1–V24 视觉基线全部重生成，V1/V3/V4 标题栏微标人工核验通过）；
  - `coding-bench` 离线 gate：**11/11 通过**；
  - `coding-bench` 全量真实运行（11 题，模型 `deepseek-v4.1-flash-1214`）：**11/11 PASS**，promptTokens 461,135 / completionTokens 17,860 / totalTokens 478,995，cacheReadTokens 366,208（cacheHitRate **79.41%**），平均 4.82 轮、7.18 工具调用，墙钟 145.4s；基线门禁 PASS（common=7, regressions=0），但 1 条 warning：7 道旧题总 token 254,042→320,165（+26%，由轮次波动主导；同轮次单轮 token 约降 11%~12%），**baseline 未更新**；
  - 重复 A/B（旧 `a723826` vs v1 `1e109ee`，7 题 × 每边 3 次）：两边 21/21 PASS；首轮固定 prompt 每任务均下降 **1,018 tokens（均值 8,587→7,569，-11.85%）**，prompt/轮 9,625.6→8,732.9（-9.27%），total tokens/轮 9,902.7→9,012.0（-9.0%），总 token 均值 326,789→306,407（-6.2%，轮次方差大）；cacheHitRate 78.4%→79.7%。
- 版本/发布：**0.2.1** 已完成封箱（`desktop/package.json`、`desktop/package-lock.json`、`application.yml` APP_VERSION 均为 `0.2.1`），`fix/v0.2.1-dogfooding` 已提交并以 `--no-ff` 合并到 `master`；安装包与便携包在 `master` 上用官方脚本构建到 `release/installer/`，旧 `0.2.0` 产物已清理，`SHA256SUMS.txt` 仅含 `0.2.1` 两项并恢复 Medium 完整性。**尚未推送远程**。历史 0.2.0 产物记录：`LunarGold-Setup-0.2.0.exe`（329,464,489 bytes / 314.2 MiB，未签名）、`LunarGold-0.2.0-win-portable.zip`（382,816,444 bytes），exe `5ef458efdc745d36c05608d9b73e7791248419133b5c25bc3ebbf83cd196812c`、zip `80cb828805731b1b3a7df06e2521c33403a982b3b8cd465030d404e24bdc16e5`；新私有 JRE 含 `jdk.compiler@21.0.11`。
- 环境：后端 8080、前端 5173 当前均已停止；临时 live 后端（18080/18081 等）也已停止。
- Git：已切回 `master` 并合并 `fix/v0.2.1-dogfooding`（`--no-ff`，合并信息 `merge: Lunar Gold v0.2.1 dogfooding fixes and UX polish`）；暂不推送远程。近期主要提交：
  - `fix(release): v0.2.1 dogfooding fixes (MCP switch, verify deadlock, context watermark, UX polish)`（v0.2.1 九项真机精修）
  - 历史：已合并 `feat/ui-redesign`（`--no-ff`，合并信息 `merge: Lunar Gold v0.2.0 UI redesign, review loop, command policy, custom models, git integration and stress-test hardening`）
  - `fix(agent): harden packaged JRE jdk.compiler, CRLF edit, SQLite IMMEDIATE and verify retries`（0.2.0 压测 4 项修复）
  - `935f438` chore(release): fix installer test isolation and desktop sse smoke baseUrl
  - `8fcd900` chore(release): bump version to 0.2.0 and update README screenshots
  - `1e109ee` perf: trim repeated fixed prompt context for agent loop
  - `737c498` feat(eval): record prompt cache metrics in coding-bench reports
  - `361bf2f` fix(eval): filter zero-delta usage events in bench history
  - `62c1e95` feat(eval): add four offline coding-bench tasks
  - `860ef57` / `141f95b` / `037a35d` docs: 记录新 4 题实测、全量 11 题、重复 A/B 结果
  - `7c62c67` docs: rewrite README for desktop coding agent
- 本分支提交：`593c112` feat(ui): polish first-screen, pet composer, settings and approval flow；`7731189` chore(ui): B0 baseline cleanup, style guard and visual baseline；`2d4cedd` feat(ui): B1 design tokens and Element Plus skin；`4862585` feat(ui): B2 shell, titlebar and sidebar；`c79e46b` feat(ui): B3 merge project explorer into sidebar；`efe35e2` style(ui): dark shell gray and content panel near-black；`c1d40e3` feat(ui): B4a settings shell with sidebar navigation；B4b 设置面板重排与桌宠气泡底色随本笔提交落盘；`56a5cc5` B5b、`11a6f99` B5c、`93a3090` B5d、`9273edd` B5e、`1c67412` B6a；B6b（工作区只读 Git 摘要 + 只读 Git 工具 + 标题栏分支微标）完成后，由 `8fcd900`、`935f438` 完成 0.2.0 版本与安装器隔离修正，再由本次压测修复提交封箱。

## 1. 近期完成（不要重做）

### 2027-01-02：v0.2.1 真机 dogfooding 9 项精修（分支 fix/v0.2.1-dogfooding，已提交并 no-ff 合入 master）

- **【P0】MCP 全局开关与响应包装**：`McpGlobalSwitch` 默认启用（`true`），仅显式配置关闭时为 `false`，不再依赖静态 `spring.ai.mcp.client.enabled:false`；`McpController` 的 `GET /api/mcp/status` 与 `PUT /api/mcp/enabled` 统一返回 `ApiResponse.success(...)`；`McpToolBridge` 禁用文案改为「扩展工具 (MCP) 已被禁用，请到设置页「扩展工具 (MCP)」重新启用。」；新增 `McpGlobalSwitchTest` 并更新 `CapabilityGuardControllerTest`。
- **【P0】`requireVerify` 死锁**：`RunContext` 新增 `commandVerifiedEpoch` / `commandVerifiedAt`、`markCommandVerified`、`commandVerifyCoversLatestChange`、`isBuildOrTestCommand`；`AgentOrchestrator` 在 `run_command` 成功执行构建/测试命令后记录命令验证；`PlanEvidenceService` 认可覆盖最新变更的命令验证（收口后置 `VerifyService` 继续兜底），命令验证后再改文件仍报告过期拦截。`UpdatePlanToolTest` / `PlanEvidenceServiceTest` / `RunContextTest` 补正反用例。
- **【P1】上下文水位 `lastPromptTokens`**：`ChatStreamBridge` 的 SSE `usage` 事件新增 `lastPromptTokens`（最近一次单次 LLM 请求输入 token，区别于整轮累计 `promptTokens`），`trace.usage` 持久化并透传到前端 `UiMessage.usage`；`ChatStreamBridgeTest` 验证多轮 ReAct 累计与最后一次输入 token 的区分。
- **【P1】文本源码识别**：`WorkspaceFileService` 改为二进制黑名单直接拒绝、文本白名单放行（补充 `lua/ps1/bat/cmd/cjs/mjs/ftl/vm/jsp/graphql/prisma/tf/svg/kts/groovy/dart/swift/r`），未知扩展名读前 8KB 检查 NUL 字节；`assertReadableText` 与 `isLikelyText` 共用该策略；`WorkspaceFileServiceTest` 覆盖 `.lua` 读取/搜索与含 NUL 伪造二进制被拒绝。
- **【P1】工作台胶囊迁移与滚轮横滚**：`WorkbenchDock` 顶栏移除 `WorkbenchStatusCapsule`（删除组件与旧测试，断言迁入 `ChatMessage.test.ts`）；回答底部 token 用量以 `el-tooltip` 展示本轮累计输入/输出、缓存命中率与最近单次上下文水位，仅当 `lastPromptTokens > 0 && contextWindowTokens > 0` 时计算水位百分比，杜绝累计值算出 1511%；`.wb-tabs` 支持鼠标滚轮横向滚动，`workbench-review.spec.ts` 新增多文件标签滚轮用例。
- **【P1】AskUserCard 瘦身与双标去重**：选项标题自动剥离 `(Recommended)` / `（推荐）`，补充说明默认收起为「+ 补充说明」点击展开，收紧卡片垂直间距；`AskUserQuestionSchemaTool` / `AskUserQuestionTool` 描述与 `system-v2.md` 增加提问精炼约束（问题 ≤ 2 句、选项标题 ≤ 15 字、说明 ≤ 1 句），`index.json` SHA-256 已更新；`AskUserCard.test.ts` 补齐。
- **【P2】时间线、表格滚动与导出 Toast**：`ExecutionTimeline` 补全 `git_status/git_diff/git_log/update_plan/ask_user_question` 中文名，静默 `update_plan` 内部「计划完成证据不满足」重试（未知系统异常仍展示）；`markdownSegments` 以 `.md-table-wrap` 包裹表格，样式确保仅表格自身横向滚动；`AppLayout` 导出 Markdown 成功/失败弹出 `ElMessage`；对应 Vitest 与 Playwright 用例同步。
- **验证**：后端完整 `mvn test` **1373 tests / 0 failures / 0 errors / 14 skipped**；`EvalGate`、`RuntimeEvalGate` 均通过；前端 `npm run build` 通过；Vitest **34 files / 253 passed**；Playwright 全量 **73 passed / 1 skipped**；`styleGuard` 基线仅移除已删组件全零条目（无上升）；暗/浅视觉基线重生成（V17 改名 `V17-usage-tooltip`）；`docs/images/workbench-review.png` 替换为新版暗色 V14 截图。

### 2027-01-01：大仓库压测 4 项生产级修复与 0.2.0 复验（分支 feat/ui-redesign，已提交并 no-ff 合入 master）

- **打包 JRE 补齐 `jdk.compiler`**：`scripts/build-desktop-runtime.ps1` 的 `$Modules` 新增 `jdk.compiler`，第 4 步自检解析 `java --list-modules` 并断言包含 `jdk.compiler`、`java.sql`、`jdk.crypto.ec`、`jdk.localedata`；修复打包版 `find_references`/`javac` 诊断因缺 `com.sun.source.tree` 报 `NoClassDefFoundError`。新 JRE 实测含 `jdk.compiler@21.0.11`。
- **CRLF 编辑兼容**：`WorkspaceFileService` 的 `editFileInternal`/`editFilesInternal` 在原样扫描 0 匹配时自动检测文件换行风格，CRLF 文件收到纯 LF 入参（及反向 LF 文件收到 CRLF 入参）时转换 `oldText`/`newText` 后重扫，替换文本保持原文件换行风格；多处匹配拒绝与唯一匹配语义不变。`WorkspaceFileServiceTest` 新增 4 条 CRLF/LF 兼容测试。
- **SQLite 并发写 `SQLITE_BUSY` 根治**：`DbLifecycleManager`、`application.yml`（及 gitignored 的 `application-dev.yml`）SQLite URL 改为 `?journal_mode=WAL&busy_timeout=10000&foreign_keys=on&transaction_mode=IMMEDIATE`，规避 WAL 下 DEFERRED 事务先读后升级写锁忽略 `busy_timeout` 立即 `SQLITE_BUSY`；Hikari 连接池保持 4/1（≥2，不因降为 1 饿死 `REQUIRES_NEW`）。新增 `SqliteConcurrentWriteTest` 双线程各 120 次 `tool_approval` 更新 + `agent_run_event` 插入，0 次 `SQLITE_BUSY`。
- **自动探测验证重试预算**：`VerifyService` 自动探测分支 `new VerifyConfig(Boolean.TRUE, null, ...)` 继承全局 `properties.getMaxRetries()=2`，`maxAttempts=3`（1 次初验 + 2 次自修复重试），与显式 `verify.json` / `verifyJavaSources` 对齐；`VerifyServiceTest` 补充断言。
- **压测题 C 口径核查**：`ContextCondenser` 对纯 L0 重复工具结果折叠会打印「上下文压缩」日志，但 `realCompression=false` 时不写 `pendingEvents`、不累计 `totalCompactions`、不发 SSE `context_compacted`；属于设计口径，不是漏发事件，未改代码。
- **测试**：完整 `mvn test` 1360 tests / 0 failures / 0 errors / 14 skipped；`EvalGate`、`RuntimeEvalGate`（16 cases）通过；Vitest 247 passed；Playwright 73 passed / 1 skipped。
- **0.2.0 重打包与产物**：官方 `scripts/build-desktop-installer.ps1` 无需手动传 `GIT_CEILING_DIRECTORIES` 一次构建 exit 0；`LunarGold-Setup-0.2.0.exe` 329,464,489 bytes（314.2 MiB，未签名）、`LunarGold-0.2.0-win-portable.zip` 382,816,444 bytes，`SHA256SUMS.txt` 已刷新（见 §0）。
- **打包产物定点复验（独立临时目录、临时 DESKTOP_DATA_DIR/AGENT_BLOB_DIR，事后已清理且未污染正式 AppData）**：① 打包版 `find_references` 查 `resolveInWorkspace` 返回 20 处真实引用，无 `NoClassDefFoundError`；② `approval_required` 后 0ms 立即 POST APPROVE，压缩日志/后端日志 0 次 `SQLITE_BUSY`；③ CRLF 文件 `ShellCommandPolicy.java` 首次 `edit_file` 即成功，文件仍为纯 CRLF、无 python/字节绕路，5 轮 / 61,698 tokens（原 14 轮 / 约 321k，token 下降约 80.8%）；④ 临时 Maven 仓库复现 `ShellCommandPolicy.java` Bug，真模型修复后 `COMPLETED / VERIFY_PASSED`，自动探测验证 `maxAttempts=3`，独立离线复验 `ShellCommandPolicyTest` 20/20 通过，测试与 pom 未改。

### 2027-01-01：B6b 工作区只读 Git 摘要 + 只读 Git 工具 + 标题栏分支微标（分支 feat/ui-redesign，已提交）

- **后端只读 Git 服务**：新增 `WorkspaceGitService`（`summary/status/diff/log`），统一 `ProcessBuilder("git", ...)` 无 shell 调用；工作目录与相对路径经 `WorkspaceFileService.resolveInWorkspace` 校验，路径参数置于 `--` 之后；强制 `GIT_OPTIONAL_LOCKS=0`、`GIT_TERMINAL_PROMPT=0`、5 秒超时、UTF-8、64KB 输出硬截断；非 Git 目录、缺 git、超时、空仓库均优雅降级（`summary` 返回 `{ isGitRepo:false, branch:null, dirtyCount:0 }`）；`WorkspaceController` 新增 `GET /api/projects/{projectId}/workspace/git-summary` 且不返回 500；空仓库按本次红线降级为 `isGitRepo=false`。
- **Agent 只读 Git 工具**：新增 `GitStatusTool` / `GitDiffTool` / `GitLogTool`（均 `readOnly()=true`、`Capability.GIT`、描述严格 1 句、`ToolApprovalRegistry.riskOf` 返回 `null` 免审批）；`AgentPolicy.Reasoning.toolContentLimit` 将 `git_status/git_diff/git_log` 纳入 `LONG_OUTPUT_TOOL_LIMIT`（4096）。
- **标题栏分支微标**：`AppLayout.vue` 在面包屑工作区名后渲染只读微标（`Icon.vue` 新增 `git-branch`；`dirtyCount=0` 不显示 `· 0`；`<1024px` 隐藏计数只留图标和分支名；带 `-webkit-app-region: no-drag` 与 tooltip）；仅在切换工作区、`chat.isProcessing` true→false（`chat.ts` 新增 `reviewRevision` 信号）、保留/撤回完成三个时机刷新，不轮询；非 Git/404/网络错误静默隐藏且不弹提示；`Icon.vue` logo 星形改用 `--brand-gold` 样式类以保持 styleGuard `0/0/0`。
- **测试**：新增 `WorkspaceGitServiceTest`（9 例，真实临时仓库，缺 git 时 Assumptions 跳过）覆盖降级/分支与 dirtyCount/暂存与未跟踪/diff/log/越界与 `-` 参数注入/64KB 截断/空仓库/游离 HEAD；新增 `GitToolsTest`（5 例）；扩展 `AgentPolicyTest`；新增 `e2e/git-badge.spec.ts`（8 例）覆盖显示、零改动、非 Git/404 静默、`<1024px` 隐藏计数及三种刷新时机；`e2e/fixtures/api.ts` 与 `visual-baseline.spec.ts` 补充 Git mock/断言。
- **验证**：后端完整 `mvn test` **1355 tests / 0 failures / 0 errors / 14 skipped**；`EvalGate` 1/1、`RuntimeEvalGate` 1/1 通过；前端 `npm run build` 通过；Vitest **35 files / 247 passed**；Playwright 全量 **73 passed / 1 skipped / 0 failed**；暗/浅 V1–V24 基线全部重生成，V1/V3/V4 标题栏微标人工核验；`styleGuard.baseline.json` 下调 `Icon.vue` hex 1→0，总基线 hex 32 / radius 27 / fontSize 44，`AppLayout.vue` 与 `Icon.vue` 均 `0/0/0`。

### 2026-12-31：B6a 第三方网关自定义模型 ID（分支 feat/ui-redesign，已提交）

- **SQLite V2 增量**：新增 `src/main/resources/db/migration/V2__add_custom_models.sql`，仅执行 `ALTER TABLE user_api_key ADD COLUMN custom_models TEXT;`，`V1__init.sql` 未改动；`FlywaySqliteBaselineAcceptanceTest` 更新为版本 2、共 2 条迁移并校验可空 `TEXT` 列。
- **后端**：`UserApiKey` 新增 `customModels`；`ApiKeyService.saveApiKey` 保留旧 5 参重载并新增 6 参重载，`normalizeCustomModels` 支持中英文逗号/换行分隔、trim、去重保序、单 ID ≤ 128 字符、上限 50 个、拒绝内部空白控制字符、全空归一为 `null`，`parseCustomModels` 解析回读；`ApiKeyController` 的 POST 接收可选 `customModels`、GET 返回 `customModels`（空为 `null`）；`SettingsController` 对非 `TAVILY` provider 使用 `LinkedHashSet` 合并远端 `/models` 与自定义模型，远端失败/为空仍返回自定义模型且保序去重。
- **前端**：`api/keys.ts` / `types/api.ts` 补充 `customModels`；`KeysView.vue` 在 Base URL 后新增「自定义模型 ID 可选」多选标签输入（说明：`上游不提供 /models 时手动填写，会与自动拉取的列表合并去重`），Key 列表显示 `自定义 N 个` 标签并支持悬停查看 ID，缺字段优雅降级；`KeysView.test.ts` 3 条单测覆盖标签、表单与保存请求体；`e2e/fixtures/api.ts` 与 `visual-baseline.spec.ts` 同步 V8 断言。
- **验证**：后端完整 `mvn test` **1341 tests / 0 failures / 0 errors / 14 skipped**；前端 `npm run build` 通过；Vitest **35 files / 247 passed**；Playwright 全量 **65 passed / 1 skipped / 0 failed**；V8 暗/浅视觉基线已重生成并核验对齐；`styleGuard.baseline.json` 未改动，`KeysView.vue` 保持 `0 / 0 / 0`。

### 2026-12-31：UI 重设计 B5e（分支 feat/ui-redesign，已提交）

- **执行时间线精简扁平化**：`ExecutionTimeline.vue` 顶栏去掉「已完成」、`actionSummary` 与「查看思考链 / 收起」文字，改为状态文案 + chevron 箭头（运行中 `执行中`、完成 `用时 X 秒` / `执行过程`、中断或失败 `未完成 · X 秒` / `未完成`）；删除「工作详情」二级折叠，展开后直接平铺思考区 + 时间线 + 尾部诊断/验证/压缩；无真实模型推理且无 thinking 准备提示时不展示「思考过程」标题、不合成假总结；`executionTimeline.ts` 删除 `toolActionSummary` / `buildThoughtMonologue`，工具分组阈值改为 ≥ 2，单条工具直接平铺为单行，命令「为什么执行」、参数与结果统一收进点击详情。
- **设置页文案与布局去噪**：`CommandRulesSection.vue` 收至「对话默认」底部并默认折叠为 `高级：命令允许 / 拒绝规则` 一行，删除执行模式只读行，修正拒绝规则 placeholder 与允许规则说明；`LspServersPanel.vue` 删除底部重复脚注，将 Node 运行时与数据目录收进默认折叠的「环境信息」（Node 不可用时保留提醒）；`McpServersPanel.vue` 压缩空态、弹窗说明、环境变量与风险提示；`SettingsView.vue` / `KeysView.vue` 删除指定冗余副标题，保留 BaseURL 版本前缀、默认工作权限、Agent 指令与语言服务高价值短说明。
- **系统提示词微调**：`coding/system-v2.md` 将 Java 绑定规范改为语言无关务实表述并删除 LaTeX 输出规范；`tool-notes/terminal-v1.md` 第 3 条改为优先简洁单条命令；同步更新 `prompts/index.json` 两文件 sha256。
- **测试迁移**：重写 `ExecutionTimeline.test.ts`（9 条）与 `CommandRulesSection.test.ts`，更新 `executionTimeline.test.ts`、`ChatMessage.test.ts`、`execution-summary.spec.ts`、`desktop-sse.spec.ts`、`reasoning-effort.spec.ts`、`visual-baseline.spec.ts`，覆盖新顶栏、扁平展开、分组阈值、默认折叠与环境信息折叠。
- **验证**：后端完整 `mvn test` **1333 tests / 0 failures / 0 errors / 14 skipped**；前端 `npm run build` 通过；Vitest **34 files / 244 passed**；Playwright 全量 **65 passed / 1 skipped / 0 failed**；受影响暗/浅视觉基线已重生成并人工核验；`styleGuard.baseline.json` 未改动（33 / 27 / 44，只降不升）。

### 2026-12-31：UI 重设计 B5d（分支 feat/ui-redesign，已提交）

- **Shell 三级命令策略（ALLOW / ASK / DENY）**：`ShellCommandPolicy` 引入 `Verdict` 与 `Decision(verdict, rule, reason)`，未命中允许列表返回 `ASK`；`CommandService.checkShellPolicy` 仅对 `DENY` 抛错；`ApprovalGate` 新增 `ShellPolicyResolver` 与 `assess(..., Long userId)` 重载，`ASK` 在 `MANUAL` / `AUTO` 强制审批、`FULL` 放行，支持会话允许跳过，`DENY` 不弹卡；`ReActAgentService` 接入 `CommandSettingsService` 解析策略，`withRiskNote` 对非破坏性 ASK 命令补充白话风险提示；`buildApprovalPreview` 的 `run_command` 移除固定 Shell 模式 / 默认超时 / Job Object 工程黑话。
- **审批卡与规则说明**：`ApprovalCard` 移除固定副作用免责声明，仅 `DESTRUCTIVE` 显示「此操作不可撤回，请谨慎确认」；`CommandRulesSection` 补充允许规则说明。
- **失败/中断时间线假死修复**：`ExecutionTimeline` 在 `props.msg.failed || props.msg.stopped` 时 `isActive` 恒为 `false`，残留 `running` 工具显示「已中断」而非「正在执行」；`sendMessageService` 与 `stores/chat.ts`（`recoverRun` 终态及失败耗尽）通过共享 `settleRunningTools` 将残留 `running` 工具统一收口为 `error`（保留工具名与参数，缺省错误文案补「已中断」）；`ChatMessage` 的 `.failed-inline` 仅在 `!failedReply.streaming` 时显示并移除红底框，保留轻量图标、tooltip 与点击重试。
- **测试与旧报告**：补齐三级策略、审批门控、风险提示、时间线失败态、工具收口、失败标记与 E2E 断言；`V40MigrationScopeTest` 源码已在 SQLite 迁移 `94d24cc` 删除，仅清理 `target/surefire-reports` 中 12-27 陈旧报告，无过期断言需要更新。
- **验证**：`npm run build` 通过；Vitest **34 files / 246 passed**；Playwright 全量 **65 passed / 1 skipped**；后端完整 `mvn test` **1333 tests / 0 failures / 0 errors / 14 skipped**；`styleGuard.baseline.json` 未改动（33 / 27 / 44，只降不升）。

### 2026-12-31：UI 重设计 B5c（分支 feat/ui-redesign，已提交 11a6f99）

- **审批卡 ⋯ 菜单**：改用 Element Plus `el-dropdown`（`trigger="click"`、`placement="top-end"`）浮层，避免被 `.approval-queue-body` overflow 裁切；「本会话总是允许」提交 `respond('APPROVE', true)`；清理旧 `moreOpen/moreRef/onDocumentClick` 与 `.approval-menu*` 样式。
- **审批卡信息瘦身与排版**：`diffLines` 兼容带空格 `+ `/` - ` diff 行（`replace(/^\+ ?/, '')`）；新建文件过滤 `@@`，已有文件 `@@ -a,b +c,d @@` 显示「第 c 行起」；写文件分支移除副作用免责声明；长路径 ellipsis 且仅在截断时详情重复路径；单卡/选中卡「允许」为 `primary`（`primaryAction` prop）；`.approval-queue` 与 720px 正文列居中协调且不与恢复条/输入区重叠；`.file-dir` 移除 `direction: rtl`，修复 `src/` 显示为 `/src`。
- **移除无修饰键单键审批快捷键**：移除 `ApprovalCard` A/D、`ChatView` J/K 及队列 title / 读屏播报中的快捷键文案；`shortcutList` 与设置页速查表删除 A、D、J/K，保留 Ctrl+K、Esc Esc、Enter、Shift+Enter、@、/、Ctrl+/。
- **默认权限 AUTO**：`stores/chat.ts` 初始 `permission`/`defaultPermission` 与 `SettingsView.vue` 初始 `lastPermission` 改 `AUTO`；保留三档与胶囊手动切换，显式保存 MANUAL 的旧会话/项目保持原值。
- **验证**：`npm run build` 通过；Vitest **34 files / 240 passed**；Playwright 全量 **64 passed / 1 skipped**；V19 暗/浅截图已重生成并人工核验 `src/App.ts` 正常、两卡同宽、选中卡允许实心橙。

### 2026-12-31：UI 重设计 B5b（分支 feat/ui-redesign，已提交 56a5cc5）

- **对话区表面家族**：提问气泡改 `--surface-3`；审批卡 / 询问卡 / 待审查入口统一 `--bg-app` + `--shadow-pop` 无边框；待审查抽屉改 `--bg-overlay`；思考链改竖线时间轴（去框套框、去嵌套边框）；代码块/diff/编辑器统一 `--bg` + `--font-mono`；删除面板内多余分隔与旧样式规则，`style.css` 魔法数字下降。
- **审批卡与恢复提示条重叠修复**：`.approval-queue` 从绝对定位浮层改为输入区上方正常文档流（`align-self: flex-start` + 左右 20px 外边距），与 `.stream-status` / 输入区不再重叠；V19 增加两张卡同宽与不重叠断言。
- **桌宠气泡**：新增 `--radius-bubble: 20px`，仅用于桌宠气泡整体圆角，小尖角保留 `--radius-md`；空态品牌标记改 `--primary`。
- **小功能收口**：全站「插件管理」统一为「扩展工具 (MCP)」；新增 `CommandRulesSection.vue` 对接 `GET/PUT /api/settings/command`（模式标签、允许/拒绝规则、内置默认规则、400 错误内联保留输入、恢复/保存）；`exportSessionMd` 迁移至 `utils/exportMarkdown.ts`，入口移到当前会话 ⋯ 菜单「导出为 Markdown」（生成中置灰），删除追踪旧导出按钮。
- **样式守卫**：总基线 hex 34→33、radius 97→27、fontSize 80→44；`ChatView` / `ChatMessage` / `ApprovalCard` / `AskUserCard` / `ExecutionTimeline` / `PendingChangesCard` 全部降至 0/0/0，`style.css` 1/43/12→0/6/4。
- **验证**：`npm run build` 通过；Vitest **34 files / 235 passed**；Playwright **61 passed / 1 skipped**（新增 `session-export.spec.ts` 2 条、V18–V24 暗/浅截图，V1–V4 回归截图；V18 滚动裁切、V19 重叠已修正并人工核验）。

### 2026-12-31：UI 重设计 B5a（分支 feat/ui-redesign）

- **工作台重塑**：删除「资料」tab；「追踪」降级为头部右侧 `activity` 脉冲图标按钮（带待审批徽标，可来回切换）；头部右侧依次为上下文/缓存胶囊 → 追踪 → 全屏 → 收起；卡片、行高、按钮与字号全部走 token。
- **胶囊**：新增 `WorkbenchStatusCapsule.vue`，只消费每轮 usage 与模型 `contextWindowTokens`，无数据时不渲染；悬停提示使用 `effect="light"` 走 `--overlay-bg`；`sendMessageService` 补齐 `cacheReadTokens` 透传。
- **保留 / 撤回闭环**：新增 `usePendingReview()` 统一变更集与回退变更状态；「变更」行内与 `FileEditorPane` 头部提供「保留 / 撤回」，全站统一「撤回」用词；不支持撤回时置灰并显示原因；`FileEditorPane` 头部按钮支持换行/紧凑布局与保存按钮 4px 图标间距。
- **样式守卫**：`WorkbenchDock.vue` 0/0/21→0/0/0、`FileEditorPane.vue` 1/2/7→0/0/0；新增组件均为 0/0/0。
- **验证**：`npm run build` 通过；Vitest **32 files / 224 passed**；Playwright **57 passed / 1 skipped**（新增 `workbench-review.spec.ts` 5 条与 V14–V17 暗/浅截图）；V14–V17 截图人工核验，胶囊浮层反色与活动脉冲图标已修正；B5a 验收通过。

### 2026-12-29：UI 重设计 B4b（分支 feat/ui-redesign）

- **桌宠气泡底色**：`ChatView.vue` `.composer-bubble` 与 `::before` 由 `--surface` 改 `--bg-app`，暗色灰壳/浅色浅灰与内容面板区分，保留 `border: none` 与 `--shadow-pop`。
- **Agent 指令**：`RulesPanel.vue` 去重标题、分区改分隔线、项目选择器与标题同行 240px；`RulesFileEditor.vue` 左列表 200px、整块仅外层 1 层边框（父级 `:deep(.cm-rule-host)` 去 CodeMirror 内框）、选中态改 `--surface-active` + 左侧 2px `--primary` 指示条（移除实心橙填充）、按钮统一 `el-button`（保存 primary、删除 text danger）。
- **扩展工具 / 语言服务**：`McpServersPanel.vue`、`LspServersPanel.vue` 列表改分隔线列表、去重复标题/框套框；状态标签统一语义文字色 + `-bg` 浅底；操作统一 `el-button`（危险删除 text danger）；MCP 仅 `+ 添加` 与弹窗保存 primary，LSP 弹窗保存 primary；长说明收敛，弹窗切换用 `el-radio-group`。
- **验证**：`npm run build` 通过；Vitest **30 files / 213 passed**；Playwright **48 passed / 1 skipped**；26 张暗/浅截图重生成并核对 V1 气泡 + V9/V10/V11；`styleGuard` 基线 **61 / 120 / 160 → 35 / 99 / 108**（4 组件均降至 0/0/0）。B4b 验收通过。

### 2026-12-29：UI 重设计 B4a（分支 feat/ui-redesign）

- **侧栏接管设置导航**：`route.name === 'settings'` 时侧栏切换为「← 返回对话」+ 当前模式可见分类（桌面态 7 项：`chat` / `models` / `rules` / `mcp` / `lsp` / `appearance` / `about`，Web 额外 `account`），当前 tab 通过 URL `?tab=` 同步；移除 `SettingsView.vue` 旧横向 `.settings-nav` 与顶层 `h1 设置`。
- **内容区规范与四页重排**：表单区 `max-width: 720px`、靠左、内边距 32px；每页仅 1 个标题，简单设置改「左标签 + 一行说明 / 右控件（≥240px）」两栏行；`chat` 默认模型/工作权限/快捷键、`models`（`KeysView.vue` API Key 改分隔线列表、去框套框、短字段限宽、长说明 tooltip、仅保存 Key 为 primary）、`appearance` 主题/字号/密度/减少动效、`about` 应用版本 + 高级诊断；`rules` / `mcp` / `lsp` 保留在新外壳内正常渲染，待 B4b 重排。
- **暗色层级微调（`efe35e2`）**：`tokens.css` 暗色 `--bg-app #18181b`、`--surface #0f0f11`、`--bg #131316`、`--input-bg/--surface-2 #161618`、`--surface-3 #222226`、`--border-subtle #242428`、`--border #2e2e33`、`--border-strong #3e3e44`；`desktop/main.js` 4 处暗色初始底与 `titleBarOverlay.color` → `#18181b`；`DESIGN.md` 层级说明更新，浅色主题不变。
- **测试迁移**：`diagnostics.spec.ts` `.settings-nav` 迁至 `.sidebar .settings-nav`；`reasoning-effort.spec.ts` `.card` 改 `.settings-row`；`visual-baseline.spec.ts` 无需修改。
- **验证**：`npm run build` 通过；Vitest **30 files / 213 passed**（含对比度 18、styleGuard 2）；Playwright 全量 **48 passed / 1 skipped / 0 failed / 0 flaky**（`--retries=0`）；26 张暗/浅截图重生成，V7/V8/V12/V13 人工核对；`styleGuard` 基线 **61 / 125 / 174 → 61 / 120 / 160**（`SettingsView.vue` radius 5→0、font-size 14→0，KeysView 保持 0/0/0）。B4a 验收通过。

### 2026-12-29：UI 重设计 B3（分支 feat/ui-redesign）

- **删除浮窗与重复编辑器**：删除 `ProjectExplorerDialog.vue` / `ProjectExplorerPanel.vue` / `ProjectExplorerPanel.test.ts`，移除标题栏旧「项目资源管理器」按钮与弹窗挂载；`frontend/` 下无残留引用。
- **侧栏「任务 | 文件」**：侧栏顶部新增分段切换，56px 收起轨补「文件」入口；文件视图直接渲染 `WorkspaceFileTree.vue`，单击文件调用 `chat.openFile(path)` 并切到 `/chat`，全站只保留右侧工作台一套编辑器；文件树工具栏去掉路径原文（tooltip 保留路径、点击仍打开工作区设置），行高 24px，文件大小只放 tooltip，选中态改 `--surface-active` 中性底。
- **定向简报迁移**：新增 `stores/brief.ts` 接管 `cardId` / `filePath` 与生命周期（新生成、点「结束」、切换工作区释放，后端 TTL 兜底）；入口 1 右键菜单「生成简报」直接以该路径为目标，入口 2 工具栏 `✦` 小浮层支持输入路径或 https 链接；工作台文件 tab 顶部新增 `BriefFollowBar.vue`，仅当打开文件等于简报 `filePath` 时显示追问输入 + 追问 + 结束，追问后通知工作台重新读取。
- **测试迁移**：原 4 个简报核心行为迁移到 `stores/brief.test.ts`（5 tests）+ `components/BriefFollowBar.test.ts`（4 tests）；`WorkspaceFileTree.test.ts` 增加右键简报目标、工具栏浮层、行内无大小 3 条；`visual-baseline.spec.ts` V5 改为侧栏「文件」视图（展开多级目录、验证 `✦` 浮层开关、单击文件在右侧工作台打开）。
- **验证**：`npm run build` 通过；Vitest **30 files / 213 passed**；Playwright 全量 **48 passed / 1 skipped / 0 failed / 0 flaky**（`--retries=0`）；26 张暗/浅截图重生成，V5 暗/浅人工核对通过；`styleGuard` 基线 **61 / 139 / 177 → 61 / 125 / 174**（删除旧浮窗 2 文件、`WorkspaceFileTree` radius 2→0、`WorkbenchDock` radius 11→0 / font-size 24→21）。B3 验收通过。

### 2026-12-29：UI 重设计 B2（分支 feat/ui-redesign）

- **单层 40px 标题栏**：删除 `.topbar`，原右侧按钮（项目资源管理器 / 任务详情侧边栏 / 主题）移入 40px 标题栏并加 `no-drag`；中间面包屑「工作区 / 当前会话」，最右预留 140px 给系统窗口按钮；`desktop/main.js` 两处 `titleBarOverlay` 高度 `36 → 40`；`tokens.css` 以 `--titlebar-height: 40px` 替代 `--header-height`（`WorkbenchDock.vue` 同步 1 行引用）。
- **浮起内容面板**：`.main` 与 `.workbench` 统一 `--surface` / `--radius-lg` / `--border-subtle`，与外壳、彼此及底部间隔 8px；`≤768px` 窄屏内容面板贴边铺满以保留 480px 审查入口与输入气泡并排。
- **侧栏重构**：去掉「对话」导航项，「设置」固定底部；顶部为「新建任务」→ 常驻搜索 → 「工作区 ＋」；工作区行仅加粗，会话选中态为 `--surface-active` + 左侧 2px `--primary` 指示条，时间 `--text-tertiary` / 12px / tabular-nums；行内操作统一收进 hover 显示的 `⋯` 菜单（删除仅放菜单）；收起态为 56px 图标轨（新建任务 / 搜索 / 任务 / 设置）。未新增快捷键。
- **测试迁移**：`responsive.spec.ts` 最后一条改写为工作台与对话面板顶部对齐、间距 8px；`changeset-delivery.spec.ts` 一条不重叠断言改 `expect.poll` 等动态收窄收敛；`composer.spec.ts` 等 `.page` 入场动画结束再量桌宠位置，消除既有动画抖动。`styleGuard` 基线 **61 / 155 / 182 → 61 / 139 / 177**（`AppLayout.vue` radius 1→0，`style.css` radius 58→43 / font-size 17→12）。
- **验证**：`npm run build` 通过；Vitest **29 files / 205 passed**；Playwright 全量 **48 passed / 1 skipped / 0 failed / 0 flaky**（`--retries=0`）；26 张暗/浅截图重生成，附真实 Electron 标题栏截图（Windows 125% 缩放，标题栏背景 `#0f0f11`）。B2 验收通过。

### 2026-12-29：UI 重设计 B1（分支 feat/ui-redesign）

- **设计 token**：`tokens.css` 重建外壳/面板/文字/强调色层级（暗色外壳 `#0f0f11`、面板 `#161618`，橙色强调 `#f28a3c` / `#c2410c`），新增 `--surface-active`、`--font-ui` / `--font-mono` 与 4 档圆角，删除 `--workbench-bg`、`--radius` 及零引用 token。
- **Element Plus 皮肤**：EP 变量映射与 popper/dialog/drawer 覆写迁入 `frontend/src/styles/element-theme.css`，通过 `color-mix` 派生浅深色阶；主按钮映射 `--primary-strong` / `--on-primary`。
- **桌面壳**：`desktop/main.js` 4 处暗色底 `#101012`→`#0f0f11`（overlay 高度仍 36，B2 改 40）；标题栏同步 `theme.ts` 改读 `--bg-app`。
- **门禁**：新增 `tokens.contrast.test.ts`（暗/浅 18 tests）；`styleGuard` 基线 hex/radius/font-size **61 / 156 / 182 → 61 / 155 / 182**；仅改写 `changeset-delivery.spec.ts` 一处颜色断言；`responsive.spec.ts` 未改全绿；26 张视觉截图重生成并附真实 Electron 标题栏截图。
- 详情见 [docs/plans/2026-12-29-ui-redesign-execution-plan.md](docs/plans/2026-12-29-ui-redesign-execution-plan.md)。

### 2026-12-29：UI 重设计 B0（分支 feat/ui-redesign）

- **B0 基线与清债**：清理 `var(--x, 兜底值)` 52 处与未定义变量（`--text-primary`→`--text`、`--text-muted`→`--text-secondary`、`--bg-secondary`→`--surface-2`、`--bg-tertiary`→`--surface-3`、`--shadow-sm`→`--shadow`、`--bg-hover`→`--surface-hover`、`--brand`→`--primary`）；删除 `AppLayout.vue` / `SettingsView.vue` 模板未引用的死 CSS；修正 `tokens.css` 头注释（`--chat-font-size` 是唯一运行时覆盖变量）。
- **守卫与基线**：新增 `frontend/src/styles/styleGuard.test.ts`（限制魔法数字只减不增 + 未定义变量引用 = 0，`UPDATE_STYLE_BASELINE=1` 生成）与 `styleGuard.baseline.json`（34 文件；hex / radius / font-size = **61 / 156 / 182**，B0 前 85 / 161 / 193）。
- **截图基线**：新增 `frontend/e2e/visual-baseline.spec.ts`（V1–V13 × dark/light 共 26 张，输出 `frontend/test-results/visual/<dark|light>/`）；补齐 `e2e/fixtures/api.ts` 最小 mock（工作区文件树、API Key、规则、MCP、LSP、Provider、Web 搜索）。
- **设计文档**：`DESIGN.md` 写入 §2 视觉设计系统更新稿，保留原聊天区 720px、待审查抽屉、思考链汇总、耗时条目约束。
- **验证**：`npm run build` 通过；Vitest 28 files / 187 passed；Playwright 49 tests（48 passed / 1 skipped）；B0 验收通过。
- 详情见 [docs/plans/2026-12-29-ui-redesign-execution-plan.md](docs/plans/2026-12-29-ui-redesign-execution-plan.md) 与 [docs/lessons/2026-12-28-first-screen-pet-settings.md](docs/lessons/2026-12-28-first-screen-pet-settings.md)。

### 2026-12-28：固定 prompt 开销 v1、cache 指标、coding-bench 扩题、A/B 与 README 重写

- **Prompt 固定开销 v1（`1e109ee`）**：
  - `ReActAgentService` 仅在存在可见 `mcp_*` 工具时注入 MCP 规则（无 MCP 时每轮省约 347 tokens）；
  - 压缩 7 个工具类描述与其少量字段说明：`DelegateSubtasksTool`、`UpdatePlanTool`、`RunCommandTool`、`BackgroundCommandTool`、`EditFilesTool`、`AskUserQuestionSchemaTool`、`ReadFileTool`；
  - 离线同构 4 轮探针：prompt 47,696→41,928（估算 -12.1%），行为/轮次/工具调用不变；真实 A/B 首轮固定块每任务恰好 **-1,018 tokens（-11.85%）**；
  - 详情见 [docs/lessons/2026-12-28-prompt-token-overhead-optimization.md](docs/lessons/2026-12-28-prompt-token-overhead-optimization.md)。
- **编码基准缓存可观测性（`737c498` + `361bf2f`）**：
  - `eval/coding-bench/run_bench.py` 报告新增 `cacheReadTokens`、`cacheHitRate`、`usageHistory`；summary 新增 `cacheReportedTasks`、`totalCacheReadTokens`、`cacheHitRate`；缓存缺失输出 `null` 而非误报 0；过滤收尾零增量 usage 事件；
  - 后端原本已在 SSE/AgentRun 支持 cacheReadTokens；P1 只是补齐报告消费。
- **coding-bench 扩题（`62c1e95`）**：新增 4 个 `smoke=false` 任务，总 11 题：
  - `java-feature-order-discount`（feature/java，多文件 + 新 `PromoRule` 类，初始验证失败）；
  - `js-refactor-split-module`（refactor/javascript，拆分 `currency.js` 保持公共 API，初始验证通过）；
  - `js-bugfix-cross-module`（bug-fix/javascript，修复 `money.js` 百分比折扣）；
  - `py-feature-config-merge`（feature/python，`merge_config` 递归合并）。
  - 离线 gate 11/11；新 4 题真实运行 4/4 PASS（记录于 `860ef57`）。
- **全量 11 题真实运行（`141f95b`）**：见 §0 数据，报告 `eval/coding-bench/reports/coding-bench-20261228-173952.json`（reports 已 gitignore）；未更新基线。
- **重复 A/B（`037a35d`）**：见 §0 数据，报告 `eval/coding-bench/reports/ab-old-1..3.json` / `ab-new-1..3.json`（已 gitignore）；旧 worktree 已移除，两个临时后端已停止。
- **README 重写（`7c62c67`）**：中英文同步；新增核心特性、评测与工程数据、Mermaid 架构概览；清理 Web 版共用、知识库/向量服务商、Git 集成等过期表述；补充准确数据目录（`%USERPROFILE%\.lunargold\desktop`、`%APPDATA%\lunargold\blobs`、安装目录 `uploads/chat-attachments`）与自定义 Base URL 版本前缀提示；无真实界面截图，未放占位图。
- **产品评审文档**：新增 [docs/plans/2026-12-28-product-review-and-recommendations.md](docs/plans/2026-12-28-product-review-and-recommendations.md)，涵盖设计/功能/视觉不足、优先级路线与明确不建议事项（未实施）。

### 2026-12-27：SQLite 全量切换（分支 feat/sqlite-migration）

- 全环境统一 SQLite：`V1__init.sql` 成为唯一 Flyway 基线（14 表 + 唯一/索引/级联外键），删除旧 V2~V40 / `PendingFileChangePrecheckCallback` / `V40MigrationScopeTest`；旧桌面 PG 数据按确认不迁移。
- 配置：`jdbc:sqlite:...?journal_mode=WAL&busy_timeout=5000&foreign_keys=on`、`org.sqlite.JDBC`、`config.SqliteDialect`、Hikari 4/1、Flyway + validate；桌面库固定 `<data-dir>/db/lunargold.db`，`DbLifecycleManager` 不再起停内嵌 PG。
- 移除 PG：pom 删除 `postgresql` / `flyway-database-postgresql` / `embedded-postgres` / `with-pg-runtime`，删除 `scripts/build-pg-runtime.ps1`；同步清理 desktop 主进程/侧车/诊断/升级/烟测、构建与合规脚本、docker-compose、NOTICE/README/PRIVACY、自述事实与评测关键点。
- 测试：删除 `EmbeddedPgSupport` / `FlywayV18MigrationAcceptanceTest` / spike，新增 `FlywaySqliteBaselineAcceptanceTest` 与 `SqliteDataDirectoryInitializerTest`，重启恢复/多实例验收与 `DbLifecycleManagerTest` 改用临时 SQLite 文件；顺手修复既有 `RunDisconnectHttpAcceptanceTest` callback 参数下标 16→15。
- 复核补漏：`SqliteDataDirectoryInitializer`（不限 profile，desktop 跳过）在 DataSource/Flyway 前自动创建 SQLite 父目录，解决默认 `./data` 或 dev `./build/dev-db` 不存在时启动失败。
- 验证：全量后端 1323 tests（当时）；打包 jar 以 desktop 与 dev（父目录不存在）profile 实机启动成功；未跑安装包构建、真实桌面 SSE 冒烟与 Playwright。
- 详情见 [docs/lessons/2026-12-27-sqlite-full-switch.md](docs/lessons/2026-12-27-sqlite-full-switch.md)。

### 2026-12-27：SQLite 兼容性 spike（分支 feat/sqlite-migration）

- 用户确认：全环境统一 SQLite；桌面旧 PG 数据可删除，不做迁移。
- `SqliteCompatibilitySpikeTest` **4 tests / 0 failures / 0 errors**：Boot 4.1.2 + Hibernate 7.4.13 + community SQLiteDialect 启动、SQLite 基线 + validate、WAL/busy_timeout=5000/foreign_keys=ON + 4 连接并发读写、附件与事件读写/唯一约束/FK 全部通过。
- 兼容性发现：主键须 `INTEGER PRIMARY KEY`；需 `config.SqliteDialect` 修正 Hibernate `equivalentTypes(BIGINT, INTEGER)` 方向性误报；移除两处阻塞 validate 的 `columnDefinition`。
- 详情见 [docs/lessons/2026-12-27-sqlite-migration-spike.md](docs/lessons/2026-12-27-sqlite-migration-spike.md)。

### 2026-12-27：过期 Playwright 用例修复与附件上传提示

- 11 个过期 E2E 对齐当前 UI：`composer`、`reasoning-effort`×2、`long-task-progress`×2、`execution-summary`、`desktop-sse`×2、`responsive`×2；删除已下线功能对应的 `task-state-banner.spec.ts`，并清理前端未使用的 taskState API 与夹具路由。
- 附件上传：`ChatView.vue` file input 增加 `accept=".txt,.md,.jpg,.jpeg,.png,.gif,.bmp,.webp"`；上传按钮 title、拖拽浮层、工作台附件空态统一提示「支持 txt / md / 图片」；清理残留的「资料」「推理档位」文案。
- 追加清理：配置失败「去设置」跳转修正为 `?tab=models`（`ChatMessage.vue` + 单测 + E2E 断言「模型服务」页）；`taskStages.ts` 的轮次上限提示改为拆分任务/缩小范围后重试并补单测；移除 `ChatView.vue` 已无对应控件的「推理强度」切换 toast。
- 验证：Vitest 27 文件 / 185 用例通过（追加修复后定向 2 文件 / 37 用例通过）；`npm run build` 通过；Playwright 全量 46 tests，45 passed / 1 skipped / 0 failed。详情见 [docs/lessons/2026-12-27-playwright-stale-tests-upload-hint.md](docs/lessons/2026-12-27-playwright-stale-tests-upload-hint.md)。

### 2026-12-24：截断落盘修复、回归用例收口与文档知识库剥离

- **Bug 1**：工具结果按工具分级 limit（run_command 8k、搜索/引用/repo_map/MCP 4k）；超过 limit 即落盘，命令输出尾重预览保留报错栈；`read_file` 对 toolSpillDir 只读白名单（toRealPath + tool-*.txt + offset/limit），写/改/删链路拒绝落盘目录；启动清理 7 天前 `tool-*.txt`。新增 `ToolResultSpillIntegrationTest` 先复现后修复。
- **Bug 2**：审批测试改写为无超时批准/拒绝路径，重启恢复区分历史 TIMEOUT 与无超时 SYSTEM；`LoopGuard.checkFileAccumulation` 尊重 `maxRepeats <= 0`；`AgentPolicyTest` 对齐 AUTO/STANDARD；`ExternalRepositorySmokeTest` 缺本地仓库时 assumption 跳过。`RuntimeEvalGate` 仅剩既有 `completion avg_rounds 1.70→2.00` 基线漂移（按用户要求未改基线）。
- **文档知识库 + 向量剥离**：删除 Document*/VectorStoreService/EmbeddingService/解析器/实体仓库/DTO/配置/前端 Knowledge 页与 @资料提及/RAG 评测与脚本；移除 pdfbox/poi/tika 依赖；聊天附件仅支持 txt/md/图片；`Capability.KNOWLEDGE` 移除；未改 Flyway 迁移（旧表暂留，SQLite 迁移时统一处理）。
- 详情见 [docs/lessons/2026-12-24-truncation-spill-tests-rag-removal.md](docs/lessons/2026-12-24-truncation-spill-tests-rag-removal.md)。

### 2026-12-24：live smoke 与启动/benchmark 修复

- 真实模型 smoke（deepseek-v4.1-flash-1214，AUTO，desktop profile）**3/3 PASS**：`verifyPassRate=1.0`、`statusConsistencyRate=1.0`、`protectedViolations=0`、`unexpectedChanges=0`，tokens=107,799，墙钟 42.7s，`baseline gate: PASS common=3 regressions=0 warnings=0`。
- 启动修复：`WorkspaceFileService.walService` 加 `@Lazy` 打破与 `FileWriteWalService` 的循环依赖；`FileBlobStore(@Value String)` 构造器加 `@Autowired` 解决多构造器实例化失败。
- benchmark 修复：`run_bench.py` 的 `is_ignored` 支持目录前缀，`manifest.json` 忽略 `.lunargold/wal`（M3 WAL 审计文件，不再误判为 `unexpectedChanges`）；离线 gate 7/7 通过。
- 修复后 `WorkspaceFileServiceTest,FileWriteWalServiceTest,FileBlobStoreTest,FileBlobGcServiceTest,BlobChangeSetIntegrationTest,BlobToolRecordTest,ReviewRecordFailureWalWindowTest` 7 类通过。

### 2026-12-22：P1-3/M4 安全与权限护栏

- 新增/重写：`UntrustedContent`（工具/文件/命令/子任务结果入模型前包裹不可信边界 + system 安全规则）、`CommandRisk`（确定性命令风险分类与审批风险摘要）、`SensitiveDataRedactor`（日志/SSE/审批预览/工具摘要完整脱敏，命令输出仅脱敏凭据保留路径）、`CodeIndexService.snapshot` 子目录 realpath 校验。
- 32 类后端定向回归退出码 0；详见 [P1-3 阶段记录](docs/lessons/2026-12-22-p1-3-security-guardrails.md)。

### 更早里程碑

- M3 三阶段（含 WAL 与旧内容快照 blob 化/GC）、M2 环境探测/验证/后台命令、M1 通用 LSP、M0 coding benchmark 均已完成；概要见 [docs/worklog.md](docs/worklog.md)，细节见 `docs/lessons/` 与归档 HANDOFF。

## 2. 下一步待办（按优先级）

1. **UI 重设计（`feat/ui-redesign`）**：B0–B6b 与 0.2.0 压测修复已全部验收并已以 `--no-ff` 合并回 `master`；暂不推送远程。后续待远端同步、GitHub Actions 绿灯与真实 Electron 验收。
2. **0.2.0 发布收尾**：本轮封箱合并已完成但**尚未 push**，本地未见 `v0.2.0` tag。发布前确认远端/GitHub Actions 绿灯，再打 tag 触发 `release.yml`（安装包未签名，SignPath 流程按 CI 现配置）。
3. **产品评审落地（[新文档](docs/plans/2026-12-28-product-review-and-recommendations.md)）**，建议顺序：
   - P0：统一本地数据目录与附件写入位置（附件目前在 `user.dir/uploads/chat-attachments`，应迁入数据根目录）；冷启动专项优化（本机实测后端 Ready 约 12~13s）；同步 `docs/TESTING.md` 过期信息；
   - P1：run 开始前静态工具子集 A/B（整个 run 内不改 schema，守住 KV Prefix Cache）；扩充真实仓库级 benchmark；Provider 配置错误可读性；回滚边界一次性说明 + 长任务时间线折叠；
   - P2：真实界面截图/GIF 与截图级视觉审查（含 i18n/暗色/无障碍确认）；运行详情只读 token/缓存展示；签名分发。
4. **不要随意更新 coding-bench baseline**：当前 `baseline.json` 仍是原 7 题基线，新增 4 题不在 baseline 中；后续若刷新需要先审查轮次波动与警告并得到用户确认，不要为了消除 warning 直接 `-UpdateBaseline`。
5. **文档同步**：`docs/TESTING.md` 多处仍是旧口径（7 题、旧测试数量、旧机制说明如 §15 已实现 LLM 重试、SQLite 段落等），改动前先以当前代码和 HANDOFF 为准；后续统一更新。
6. **P2 增强项（未开始）**：MCP 工具生态与子智能体协作质量、联网搜索/抓取质量与配额、可选静态检查、IDE 式 hover/补全/格式化。
7. **截图与视觉审计**：B0 已建立 `frontend/test-results/visual/<dark|light>/` 26 张基线截图；做 UI 改动前遵守真实浏览器验证规则。

## 3. 当前环境、启动与常用命令

- 环境为 Windows + PowerShell，JDK：`C:\Users\16680\.jdks\ms-21.0.11`。
- 启动前后端开发环境（当前已停止）：
  `powershell -ExecutionPolicy Bypass -File scripts\dev-desktop.ps1 -JavaHome "C:\Users\16680\.jdks\ms-21.0.11" -NoOpen`
  - 临时变量 `AGENT_CONTEXT_MODEL_WINDOW_TOKENS` 仅压测用，正常必须去掉；默认 128k 来自模型目录（deepseek* → 128k）。
- 临时启动打包后端做真实 benchmark（本轮实测，路径在沙箱可写区）：
  - 需要设置 `DESKTOP_DATA_DIR`、`AGENT_BLOB_DIR`（指向工作区内 `build/.../blobs`，避免沙箱写 `%APPDATA%\lunargold` 被拒）、`AES_MASTER_KEY`（每次临时生成）、`DESKTOP_SERVER_PORT`（如 18080/18081）、`DESKTOP_LOG_TOKEN=false`；
  - 等 `/actuator/health` 返回 200 后，用 `local-token` 调 `POST /api/keys` 保存 live key；自定义端点的 `baseUrl` 要带版本前缀（本轮为 `https://maas.qianwenaiapi.com/compatible-mode/v1`）。
  - 运行结束务必停止临时后端进程并清理测试数据目录。
- live benchmark：
  ```powershell
  . .\.secrets\live-eval.ps1
  powershell -ExecutionPolicy Bypass -File scripts\run-coding-bench.ps1 -Mode live -Smoke
  ```
  - 全量或指定任务可直接调用：
    ```powershell
    python eval/coding-bench/run_bench.py live --base-url http://127.0.0.1:18080 --token-file build/<run>/local-token
    python eval/coding-bench/run_bench.py live --task py-pricing-discount --base-url http://127.0.0.1:18080 --token-file build/<run>/local-token
    ```
  - 模型以 `eval/coding-bench/manifest.json` 的 `defaults.model` 为准（当前 `deepseek-v4.1-flash-1214`）；勿用不存在的模型别名（如不带 `-1214`）导致 404；
  - 后端需能写 `%APPDATA%\lunargold`（沙箱内会报「保存旧内容快照失败」；本地测试可用 `AGENT_BLOB_DIR` 覆盖，见上）。
- coding benchmark 离线门禁（0 成本）：`python -B eval/coding-bench/run_bench.py gate`（或 `powershell -ExecutionPolicy Bypass -File scripts\run-coding-bench.ps1`）。
- 后端全量回归：`mvn test`（审批测试已改为无超时路径，不再需要排除）
  - 评测门禁：`mvn -q "-Dtest=EvalGate,RuntimeEvalGate" test`（Surefire 默认 `*Test` 不匹配 `*Gate`）
  - 定向回归命令集合见 `docs/worklog.md` / `docs/TESTING.md`；SQLite 相关验收（`FlywaySqliteBaselineAcceptanceTest` / `RestartRecoveryAndMultiInstanceAcceptanceTest` / `DbLifecycleManagerTest`）全部使用临时 SQLite 文件，离线可跑，不再需要 `DESKTOP_PG_RUNTIME`。
- 前端：`npm.cmd run test -- --run`（当前 34 files / 253 passed）、`npm.cmd run build`；Playwright：`E2E_CHANNEL=chrome npx playwright test`（当前 73 passed / 1 skipped；新增滚轮用例后 `workbench-review.spec.ts` 6/6 通过）。

## 4. 关键约束与已知踩坑（仍生效）

- **数据库（全环境 SQLite）**：默认 `./data/lunargold.db`（`DB_PATH` 覆盖，dev 用 `./build/dev-db/lunargold.db`），桌面端 `<data-dir>/db/lunargold.db`；非 desktop 由 `SqliteDataDirectoryInitializer` 启动前自动创建父目录；JDBC URL 参数固定 `journal_mode=WAL&busy_timeout=10000&foreign_keys=on&transaction_mode=IMMEDIATE`（不要退回 5000/DEFERRED，否则并发先读后写会忽略 `busy_timeout` 立刻 `SQLITE_BUSY`），连接池保持 4/1（≥2，避免 `REQUIRES_NEW` 饿死）；SQLite 自增主键必须是 `INTEGER PRIMARY KEY`；Hibernate validate 需 `com.capsule.agentkey.config.SqliteDialect`（修正 BIGINT/INTEGER 等价误报）；Flyway 为 `V1__init.sql` 基线 + `V2__add_custom_models.sql` 增量（`user_api_key.custom_models`；已执行迁移文件不得修改内容），旧 PG V2~V40 与旧桌面 PG 数据不迁移；旧 trigram 索引已去掉，搜索走 LIKE。
- **后端启动期**：`WorkspaceFileService.walService` 的 `@Lazy` 与 `FileBlobStore(@Value String)` 构造器的 `@Autowired` 是 Spring 启动必需，不要移除。
- **沙箱**：Trae Shell 沙箱不允许写 `%APPDATA%\lunargold`；在沙箱内启动后端会导致 blob 保存失败并触发「保存旧内容快照失败」。真实运行需在沙箱外/授权目录；本地临时评测可把 `AGENT_BLOB_DIR` 指向工作区内（仅测试旁路，不改产品默认）。
- **WAL 文件保留**：正常完成后按设计保留 `<workspace>/.lunargold/wal/*.json` 审计文件（`FileWriteWalServiceTest` 明确断言）。benchmark 只忽略 `.lunargold/wal` 前缀，**不要整体忽略 `.lunargold`**（会漏掉受保护文件 `.lunargold/verify.json`）。
- **blob 位置**：`%APPDATA%/lunargold/blobs`（其他系统 `~/.lunargold/blobs`，`agent.blob.dir` 可覆盖），不落工作区；按 workspace hash + SHA-256 前两位分桶；大于 256MB 不支持撤销。
- **附件位置**：当前 `ChatAttachmentService` 使用 `user.dir/uploads/chat-attachments`（安装目录下）；与数据目录/`%APPDATA%` 三处分散是产品评审 P0 待改进项，迁移前不要假设它已迁走。
- **上下文压缩**：`usableTokens = window - outputReserve(16k) - safetyMargin(2k)`；默认触发 80%、目标 55%、最少回收 20%。压测不要用 56k（物理上装不下多份 45KB 源码），至少 76k/80k，并同时看摘要次数与 L3 淘汰数。
- **LoopGuard**：搜索预算 12 次软提示、25 次强提示、40 次且连续 8 轮无生产性动作停止；同文件重复读取 3/5/8 次分别软提示/强提示/停止；每次压缩丢失原文只宽恕紧接着的下一次读取；`maxRepeats <= 0` 时跳过同文件累计拦截（runtime eval 用 0 专测轮次上限）。
- **`read_file`**：传入 `offset/limit` 时对所有文件大小只返回请求区间；整读按 path 去重、区间读取按 path+offset/limit 去重。绝对路径仅允许 toolSpillDir 内 `tool-*.txt` 只读回读（toRealPath 校验，禁止写/改/删）；工具结果超过分级 limit 即落盘，`run_command` / `background_command`（8k）预览尾重保留报错栈；启动清理 7 天前 `tool-*.txt`。
- **附件与知识库**：文档知识库 + 向量检索已剥离，`CodeIndexService` 代码索引保留；聊天附件仅支持 txt/md 与图片（txt/md 按 UTF-8 读取，图片转视觉输入），PDF/Word/Excel 上传返回 400；旧附件已提取文本仍可读。
- **审批等待**：`ToolApprovalRegistry.await` 无超时挂起直到用户批准/拒绝或停止会话；测试已改为无超时路径，重启恢复区分历史过期 TIMEOUT 与无超时 SYSTEM。
- **CommandService**：子进程环境走 allowlist 并保留完整系统 PATH（Windows 注意 `Path`/`PATH` 大小写）；注入 `PYTHONUTF8=1`、`PYTHONIOENCODING=utf-8`；验证命令优先 `.lunargold/verify.json`，自动探测（pom 等）继承全局 `maxRetries=2` 即 `maxAttempts=3`（1 次初验 + 2 次自修复重试，不要写死 0）；`unittest` 0 测试即使 exit=0 也判失败。
- **前后端文案/测试硬约束**：`ContextCondenserTest`、`LoopGuardTest`、`ContextAssemblerTest`、`ScriptedAgentLoopTest`、`CommandServiceShellModeTest`、前端 `ChatMessage/ExecutionTimeline/executionTimeline` 等核心测试要保持通过；审批处保留一次短副作用提示，时间线不再重复长提示。
- **代理/模型**：`deepseek-v4.1-flash-1214` 在模型目录中映射 128k；无手动推理强度入口，默认 AUTO/STANDARD；`AGENT_CONTEXT_MODEL_WINDOW_TOKENS` 只用于压测验收。
- **Prompt 固定块 v1**：`ReActAgentService` 仅在暴露 `mcp_*` 工具时注入 MCP 规则；7 个工具描述已压缩，回退会丢失 -11.85% 首轮固定块收益，勿随手改回。
- **coding-bench 缓存语义**：后端 SSE 仅在 `cacheReadTokens > 0` 时输出该字段；`run_bench.py` 报告层面缺字段写 `null`，不要改成 0；`promptTokens` 包含缓存命中，不等于真实费用；报告不做硬编码价格换算。
- **运行中工具 schema 稳定性**：KV Prefix Cache 依赖 run 内稳定前缀；不要在同一 run 中途增删/改序工具 schema。候选优化是 run 开始前静态裁剪，须先消融并守住通过率。
- **docs/TESTING.md 口径**：仍停留在 12-06 / 旧 7 题口径，且 §15 等旧机制说明（如称 LLM 无重试）可能已过时；接手时以代码、当前 HANDOFF 与本轮计划文档为准。

## 5. 仍生效的架构与设计结论

- **LSP**：最终方案为本地 LSP 核心 + 内置受控目录 + 按需下载校验 + 设置页“语言服务”管理；**不把 MCP 作为 LSP 传输**；LSP 缺失/失败自动降级到搜索、Java AST、轻量索引；首批 TS/JS、Python、Java、Go、Rust；桌面端数据目录 `<desktop-data>/lsp`。
- **WAL 与撤回**：WAL 负责写入前落盘与崩溃恢复（PENDING/COMPLETED/ABORTED 等，启动只告警不静默改文件，用户选择回滚/继续/忽略）；`PendingFileChange` 负责正常审查与撤回；新写入旧内容统一走 blob，先 blob+fsync 再写 WAL；旧全文/逆补丁只读兼容；撤回冲突不覆盖且不部分提交；旧 V40 的 `old_blob_hash` / `revert_unsupported_reason` 可空列已并入 `V1__init.sql` 基线（仅 DDL，不做数据回填）。
- **blob GC**：存活集合 = 未过期 PENDING 记录的 `oldBlobHash` + pending WAL 的 `oldBlobHash`；记录超过 30 天视为过期；孤儿 blob 有 600s 宽限期防并发误删；启动与会话结束时触发。
- **安全模型（P1-3）**：提示注入边界是软防护，硬边界是审批与工作区作用域；命令风险分类为确定性纯函数、不调用模型；脱敏分为 `redact`（日志/SSE/摘要）与 `redactSecrets`（命令输出保留路径）；保持进程级白名单/Shell 策略/`ProcessSandbox`，不恢复写入隔离；不新增 telemetry。
- **编辑可靠性**：`edit_file`/`edit_files` 支持外部修改检测（mtime/hash）、失败回滚、多文件变更集与原子撤回；大文件流式编辑上限 16MB；单据写入路径统一走工作区 realpath/符号链接校验；CRLF/LF 入参与目标文件换行风格不一致时自动适配并保持文件原换行风格，多处匹配拒绝与唯一匹配语义不变。
- **Prompt/缓存设计**：v1 固定块瘦身已由重复 A/B 证实（首轮固定 prompt -1,018 tokens，-11.85%）；缓存读取走 provider 前缀缓存，同一 run 内保持工具与 system 前缀稳定；不做运行中工具增删。
- **评测体系**：`coding-bench` 11 题（Python/JS/Java，5 类）支持离线 gate 与真实基线对比；缓存指标已接入报告；baseline 仍为原 7 题 1 次样本，不用于统计置信度结论；长会话评测与前端 E2E 保持分层。
- **桌面数据布局（待改进）**：现状三处（data dir、APPDATA blobs、安装目录 uploads）已文档化，统一迁移列入产品评审 P0；改之前不要隐式改路径。

## 6. 历史归档与参考

- 工作日志（每次工作简要记录）：[docs/worklog.md](docs/worklog.md)
- 阶段/主题详细记录：[docs/lessons/](docs/lessons/)
- 整理前 HANDOFF 全文快照：[docs/archive/handoff-pre-2026-12-24.md](docs/archive/handoff-pre-2026-12-24.md)
- 阶段规划与验收：[docs/plans/2026-12-20-general-coding-agent-plan.md](docs/plans/2026-12-20-general-coding-agent-plan.md)
- 本轮优化与评测计划：[docs/plans/2026-12-28-prompt-cost-and-bench-ablation-plan.md](docs/plans/2026-12-28-prompt-cost-and-bench-ablation-plan.md)
- 产品评审与改进建议（新）：[docs/plans/2026-12-28-product-review-and-recommendations.md](docs/plans/2026-12-28-product-review-and-recommendations.md)
- UI 重设计执行包与 B0 记录：[docs/plans/2026-12-29-ui-redesign-execution-plan.md](docs/plans/2026-12-29-ui-redesign-execution-plan.md)
- Prompt 固定开销优化记录：[docs/lessons/2026-12-28-prompt-token-overhead-optimization.md](docs/lessons/2026-12-28-prompt-token-overhead-optimization.md)
- 测试说明与完整命令：[docs/TESTING.md](docs/TESTING.md)（部分口径待同步）