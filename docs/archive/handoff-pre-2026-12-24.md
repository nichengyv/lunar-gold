# 金月修复交接（2026-12-19）

> **归档快照**：这是 2026-12-24 整理前的 HANDOFF 原文，保留历史细节以便追溯；文中的相对路径按仓库根目录理解，当前有效状态请看根目录 [HANDOFF.md](../../HANDOFF.md) 与 [docs/worklog.md](../worklog.md)。

> 本文件只记录当前有效状态、已证实的问题与下一步改动方案，供新任务直接接手。
> 原则：证据先于结论；一次只改一项；只做被要求的事；UI 改动必须浏览器验证；不改 Flyway 迁移文件内容（会破坏校验和）。

## 0. 当前进度速览（2026-12-22）

- 产品定位：**通用 coding agent**，阶段规划见 [docs/plans/2026-12-20-general-coding-agent-plan.md](docs/plans/2026-12-20-general-coding-agent-plan.md)（M0–M4）。
- 简要工作日志：[docs/worklog.md](docs/worklog.md)（按时间线记录每次工作与验证结果，最新在上；详细细节见本文件与 `docs/lessons/`）。
- 已完成：**M0 真实仓库 benchmark 基线与回归门禁**（`eval/coding-bench/`，7 个任务覆盖 3 语言/5 类，离线 gate 7/7、真实全量基线 7/7，`baseline.json` 已生成；详见 §11）。
- 已完成：**M1 通用 LSP（最终方案：本地 LSP 核心 + 内置受控目录/按需安装 + 设置页管理）**（`com.capsule.agentkey.lsp`、`/api/settings/lsp`、前端“语言服务”页、离线 `LspCoreTest` 14 例、真实 TLS/pyright 验证与浏览器实测均通过；MCP 工作区 Root 注入保留服务其他 MCP 工具；详见 §13）。
- 已完成：**M2 执行环境与验证体系泛化**（`ProjectEnvironment` 环境探测、Python venv/uv/poetry + Node pnpm/yarn/npm + npm 多步验证、unittest 0 测试保护、超时/截断/环境缺失结构化提示、`BackgroundCommandService` + `background_command` 工具；真实 Node/Python（含真实 venv、0 tests）/Java Maven 夹具与真实后台进程清理测试通过；详见 §14）。
- 已完成：**M3 第一阶段（离线可验证）**（统一 `WorkspaceIgnoreRules` 接入搜索/索引/引用/repo_map/规则加载等；索引与搜索时间+内存双预算降级；大文件流式编辑与唯一匹配/行号提示、不整文件回读；LSP 未就绪/忙碌快速降级与 `INITIALIZING/READY/BUSY/ERROR` + `progress` 状态；性能基线 100k 索引/搜索与 5 万行编辑实测并复测；详见 §15 与 `docs/lessons/2026-12-20-m3-phase1-large-repo-edit.md`）。
- 已完成：**M3 第二阶段**（多文件变更集/撤回与失败回滚、外部修改 mtime+hash 检测与工具参数、LSP 进程内存采样可配置增强、编辑后诊断/验证注入回归；详见 §16 与 `docs/lessons/2026-12-22-m3-phase2-changeset-revert-rollback.md`）。
- 已完成：**M3 第三阶段**（80% 压缩阈值 + 规则优先提取/关键信息校验/token 净节省统计、22 轮 4 文件真实长任务与验证失败重试上限、大文件审查撤回统一、WAL 写前日志/启动检测/回滚继续忽略 API + 前端横幅经浏览器 e2e 实测；后续旧内容快照已统一 blob 化，详见 §17、§18 与 `docs/lessons/2026-12-22-m3-phase3-compression-longtask-wal-revert.md`）。
- 已完成：**P1-3/M4 安全与权限护栏**（不可信内容边界 + 系统安全规则、确定性命令风险分类与审批风险摘要、敏感信息脱敏接入日志/SSE/命令输出、路径与符号链接越界防护补漏；32 类后端定向回归退出码 0；详见 §19 与 `docs/lessons/2026-12-22-p1-3-security-guardrails.md`）。
- 下一步：P1-3 已完成；可评估 P2 增强项，或在全量回归时处理与本轮无关的历史失败 `AgentPolicyTest`（推理强度旧用例）。
- 环境：后端 8080、前端 5173 当前均已停止（先前后台任务已停止）；跑 `live` benchmark 或端到端验证前先执行下方 §1 的 `dev-desktop.ps1` 启动。
- LSP 离线验证命令：`mvn -q -Dtest=LspCoreTest test`；真实服务器（需联网，会下载到临时目录）`mvn -q -Dtest=LspRealServerLiveTest -Dlsp.live=true test`。桌面端 LSP 安装目录默认 `<desktop-data>/lsp`（`agent.lsp.data-dir` 可覆盖）。
- M2 验证命令：`mvn -q -Dtest=VerifyCommandDetectorTest,VerifyServiceTest,RealFixtureVerifyIntegrationTest,BackgroundCommandServiceTest,BackgroundCommandToolTest test`（真实夹具需本机 node/npm/python/mvn，缺失自动跳过）。
- M3 第二阶段验证命令：`mvn -q -Dtest=WorkspaceFileServiceTest,ChangeSetServiceTest,LspCoreTest,ReActDiagnosticsIntegrationTest,ReActVerifyIntegrationTest,ScriptedAgentLoopTest,ContextCondenserTest,ScopeConstraintServiceTest,WorkspaceIgnoreRulesTest,CodeIndexServiceTest,RepoMapServiceTest,CodeReferenceServiceTest,SearchToolTest,ReActRepoMapInjectionTest,PromptCatalogTest test`（15 类退出码 0）。
- M3 第三阶段验证命令：`mvn -q -Dtest=ContextCondenserTest,ScriptedAgentLoopTest,WorkspaceFileServiceTest,ChangeSetServiceTest,FileWriteWalServiceTest,ReActVerifyIntegrationTest,ReActLongTaskCompressionIntegrationTest,EditFileToolLargeChangeRecordTest,VerifyServiceTest,CommandServiceTimeoutTest,ReActAgentServiceTest,ReActDiagnosticsIntegrationTest,ReActToolCallProtocolTest,ReActRepoMapInjectionTest,FileBlobStoreTest,FileBlobGcServiceTest,BlobChangeSetIntegrationTest,BlobToolRecordTest,RunCommandBlobRecordTest,DeleteFileToolTest,RunCommandToolTest,V40MigrationScopeTest,ReviewRecordFailureWalWindowTest test`（23 类退出码 0）；前端 `npm run build`、`npx vitest run src/components/PendingChangesCard.test.ts`（2/2）与 `E2E_CHANNEL=chrome npx playwright test e2e/file-wal-recovery.spec.ts e2e/pending-unsupported.spec.ts`（1/1 + 1/1 通过）。
- P1-3 验证命令：`mvn -q -Dtest=UntrustedContentTest,SensitiveDataRedactorTest,CommandRiskTest,CommandRiskClassificationTest,ApprovalGateTest,ToolExecutorTest,ScriptedAgentLoopTest,ChatStreamBridgeTest,CodeIndexServiceTest,CommandServiceTest,CommandServiceShellModeTest,CommandServiceTimeoutTest,WorkspaceFileServiceTest,BackgroundCommandServiceTest,BackgroundCommandToolTest,RunCommandToolTest,RunCommandToolDescriptionTest,DeleteFileToolTest,ReActToolCallProtocolTest,ReActRepoMapInjectionTest,ReActDiagnosticsIntegrationTest,ReActVerifyIntegrationTest,ReActAgentServiceTest,ReActLongTaskCompressionIntegrationTest,ContextCondenserTest,ContextAssemblerTest,ContextPipelineTest,AgentOrchestratorSubtaskResumeTest,AgentOrchestratorTokenLimitTest,SubtaskExposureRevealTest,PromptCatalogTest,ScopeConstraintServiceTest test`（32 类退出码 0）。
- M3 第一阶段验证命令：`mvn -q -Dtest=WorkspaceFileServiceTest,WorkspaceIgnoreRulesTest,CodeIndexServiceTest,RepoMapServiceTest,LspCoreTest,CodeReferenceServiceTest,WorkspaceInstructionLoaderTest,ProjectBriefServiceTest,RepositoryOnboardingServiceTest,SelfFactExtractorTest,JavaSourceVerifierTest,PromptCatalogTest,ChangeSetServiceTest,ReActRepoMapInjectionTest,SearchToolTest,RunCommandToolTest test`；性能 profile（默认跳过，需先用 PowerShell 预生成 100k 夹具，见 §15）：`mvn -q -Dtest=M3PerformanceBaselineTest -Dperf.m3=true -Dperf.dir=target/m3-perf-psfixture100 -Dperf.out=target/m3-perf-after.txt test`。
- 工作区有较多未提交改动（后端、前端、评测与文档），接手时不要 reset/覆盖，先看 `git status` / `git diff` 或对应章节。
- 回归顺序建议：先跑 `scripts\run-coding-bench.ps1`（gate，0 成本）；改动智能体行为后跑 `-Mode live -Smoke`（约 10 万 tokens，对比基线确认无回归）。

## 1. 当前环境状态

- 前端 5173 与后端 8080 当前均已停止（先前带 Python 验证探测修复的后台启动任务已结束，退出码 0，服务进程随窗口关闭）。
- 需要验证/运行 live benchmark 时先启动：
  `powershell -ExecutionPolicy Bypass -File scripts\dev-desktop.ps1 -JavaHome "C:\Users\16680\.jdks\ms-21.0.11" -NoOpen`（不带 `AGENT_CONTEXT_MODEL_WINDOW_TOKENS`；不带 `-NoOpen` 会打开窗口，也可直接不带参数启动）。
- 临时环境变量 `AGENT_CONTEXT_MODEL_WINDOW_TOKENS` 仅用于压测，正常使用必须去掉；当前 128k 来源为模型目录（deepseek* → 128k）。
- 主要测试命令：
  - 后端：`mvn -q -Dtest=ContextCondenserTest,LoopGuardTest,ContextAssemblerTest,ScriptedAgentLoopTest,CommandServiceShellModeTest test`
  - 前端：`npm.cmd run test -- --run src/components/ChatMessage.test.ts src/components/ExecutionTimeline.test.ts src/utils/executionTimeline.test.ts`
  - 类型检查：`npx.cmd vue-tsc --noEmit`
  - coding benchmark 离线门禁（0 成本）：`powershell -ExecutionPolicy Bypass -File scripts\run-coding-bench.ps1`
  - coding benchmark 真实 smoke（约 10 万 tokens，需后端运行）：`powershell -ExecutionPolicy Bypass -File scripts\run-coding-bench.ps1 -Mode live -Smoke`
  - coding benchmark 全量并更新基线（约 25 万 tokens，仅全过时写入）：`powershell -ExecutionPolicy Bypass -File scripts\run-coding-bench.ps1 -Mode live -UpdateBaseline`

## 2. 本轮已完成并验证的改动（不要重做）

1. **P0-A LoopGuard 全局搜索预算**（`agent/run/LoopGuard.java`、`service/AgentOrchestrator.java`、`LoopGuardTest.java`）
   - 每 run 统计 `search_files` + `find_references`：12 次软提示、25 次强提示、40 次且连续 8 轮无生产性动作才 `SEARCH_BUDGET_EXCEEDED` 停止。
   - 生产性动作：`edit_file/edit_files/write_file/delete_file/run_command/update_plan` 成功；`read_file` 成功首次读取新文件也算进展（纯阅读任务不被误停）。
2. **P1-A search_files 超长 pattern 报错**（`service/WorkspaceFileService.java`、`tool/SearchFilesTool.java`）
   - 超 500 字符给出可操作提示（拆分短 pattern / 用 `read_file`），工具描述同步提示不要拼超长 OR。
3. **CommandService Windows PATH 被覆盖 bug**（`service/CommandService.java`）
   - Windows 上 `ProcessBuilder.environment()` 的 key 是 `Path`，原代码 `env.get("PATH")` 返回 null，导致子进程 PATH 被覆盖成只剩 JDK/Maven bin，python/node/git/System32 等全部丢失。
   - 已加 `prependPath()` 大小写无关更新原 key、保留完整系统 PATH；`CommandServiceShellModeTest` 有回归用例。
4. **上下文压缩已有改动**（`agent/context/ContextCondenser.java`、`ReActAgentService.java`）
   - 摘要输入保留工具调用参数（路径/关键词），tool 结果标注来源；摘要 prompt 要求列出已读/搜索/修改文件清单（只读任务也列）。
   - L0 折叠键带 offset/limit，避免大文件分段读取互相覆盖（2026-12-19 起 read_file 对所有文件遵守行区间，整读按路径去重、区间读取按区间去重）。
   - L3 前新增对最近窗口中超大 `read_file` 结果做截断（前缀 `【大文件读取已按窗口预算截断】`，保留路径 + 开头 2500 字符 + 结尾 1200 字符 + offset/limit 补读提示），被截断视为原文丢失上报 LoopGuard。
   - LoopGuard 压缩宽恕改为「每次原文丢失只宽恕紧接着的下一次读取」，不再有每文件 3 次上限；无新压缩丢失时同文件累计 8 次仍停止。
   - 相关测试：`ContextCondenserTest`、`LoopGuardTest` 已覆盖并通过。
5. 更早完成：P0-1 截断标记、P0-2 摘要原文再清理、LoopGuard 压缩重读宽恕、前端思考链（运行中只显示当前文件、耗时放三点动画后）等；单元测试与类型检查均已通过。

## 3. 最近真实任务基线（默认 128k，任务 2：只读梳理 CommandService 两种执行模式）

- 原始基线：23 轮 / 63 工具调用（search 43）/ 10.5 分钟。
- 修复后一次成功：20 轮 / 34 工具调用（search 12，0 失败）/ 约 1 分 30 秒 / 正常完成（峰值约 59k tokens，未触发 L2 摘要）。
- 56k 压测失败：37 轮、37 次 read_file、反复读 5 个文件，摘要生成 2 次，L3 淘汰 12→68，最后 `REPEATED_FILE_READ repeats=8` 强制停止（计划未完成）。
- **76k 压测失败（最新，关键证据）**：
  - 日志：`C:\Users\16680\AppData\Roaming\Trae CN\ModularData\ai-agent\command-execution\eb1e134b1294af127e2a08c1d2e407e1\output.log`
  - 16:14:26–16:40:00（约 25.5 分钟），**60 轮**（第 28 轮 `STANDARD→DEEP` 自动放宽 30→60，顶到 60 轮）。
  - 79 次工具调用：`read_file 26 / search_files 25 / run_command 23 / find_files 3 / find_references 2`。
  - 摘要只在 16:20:33 生成 **1 次**（覆盖 49 条历史），之后上下文涨到 20 万+ tokens 也没有第二次摘要。
  - 截断生效（多轮 `截断 1–3`），但仍每隔 3–4 轮 L3 大量淘汰：`淘汰 9 / 21 / 30 / 36 / 52 / 70 / 88 条`（16:39:26 一次淘汰 88 条只剩约 9.6k tokens），把进度清掉导致重读、重试、误会话。
  - 全局搜索提示 12/25 都触发，但仍无法抵消上下文丢失。
  - 23 次 `run_command` 参数全部互不相同（distinct=23），不是系统重复执行；失败统一为 Python 在 Windows cp1252 控制台打印中文源码时 `UnicodeEncodeError: 'charmap' codec can't encode characters`；模型后来加 `sys.stdout.reconfigure(encoding='utf-8')` 后有一次成功。
  - 对话中仅一个命令预检失败（16:25:11 `工具预检未通过`），其余失败均为上述编码错误。

## 4. 下一步修复计划（按顺序）

### 任务 1：read_file 行范围读取 + Python UTF-8 子进程环境（解决“看文件误用命令/命令失败”）

**问题证据**
- `ReadFileTool` 描述明确要求不要传 offset/limit；`WorkspaceFileService.readFile` 对 <100KB 文件忽略 offset/limit 返回全文（带“未超出读取上限，已返回完整内容（忽略 offset/limit）”标记）。
- 模型需要按行细读细节（例如某 200-240 行），反复传 offset/limit 仍拿回 45KB 全文，膨胀上下文→被截断/淘汰→细节丢失→改用 `python -c` 打印行段→遇到 cp1252 编码错误反复重试（23 次命令、反复审批、耗时暴涨）。

**改动方案**
1. `service/WorkspaceFileService.readFile`：对所有文件大小（或至少 ≤100KB 的常见源码）真正按行遵守 `offset`（1-based 行号）与 `limit`（行数）；不传 offset/limit 时保持整读行为。输出需带清晰行号/范围，便于模型引用。
2. `tool/ReadFileTool`：更新描述与参数说明（需要局部细节时用 offset/limit；已知文件优先 read，不要为看代码跑 shell/python）。
3. 兼容 `ContextCondenser`：`isFullFileRead` 依赖旧标记“未超出读取上限，已返回完整内容”，改契约时同步更新 L0 折叠/整读去重逻辑与 `ContextCondenserTest`。
4. `service/CommandService`：启动子进程环境注入 `PYTHONUTF8=1`、`PYTHONIOENCODING=utf-8`（Windows 控制台安全），并在 `CommandServiceShellModeTest` 加断言。
5. 检查并补充测试：`WorkspaceFileServiceTest` / ReadFileTool 相关测试 / `ContextCondenserTest` / `CommandServiceShellModeTest`。

**验收**
- 默认 128k 重跑任务 2：查看文件不再依赖 `run_command`/Python；无 `UnicodeEncodeError`；轮次/搜索不明显退化，答案完整。
- 代码层面：`read_file offset/limit` 只返回请求区间，不再把整文件塞回上下文。

### 任务 2：修“摘要只生成一次、之后大量 L3 淘汰”的压缩问题（76k 失败根因）

**问题证据**
- 见第 3 节 76k 日志：仅 1 次 `上下文摘要已生成`；之后每 3–4 轮 `淘汰 9→88`，上下文被压到 9–11k tokens，刚到手的文件内容/命令结果消失。
- 重点检查 `ContextCondenser.applySummaryIfNeeded` 的缓存分支：
  - `summaryEnd` 是生成摘要时记录的下标；之后多轮 authority `messages` 持续增长，需要验证 `cachedSummary != null && summaryEnd <= protectedStart`、`newMiddleSize = size(working.subList(summaryEnd, protectedStart))`、`needResummarize` 是否始终误判为 false；
  - 如确为缓存判断/下标问题，修成：新增历史足够大时必须重新生成摘要（而不是复用旧摘要 + 让 L3 把新消息整批淘汰）；并复核 `applyTokenBudget` 在 summary 复用后的淘汰行为。
  - 同时排查为何 `截断` 之后仍大量淘汰：截断只处理最近保护区 [protectedStart, end)，而 summary 与保护区之间的旧新消息是 L3 淘汰的大头；必要时让截断/摘要覆盖该段或调整保护策略。
- 现有单测只覆盖“短历史复用缓存不重复摘要”，需要补一个多轮权威历史增长（每轮 condense 传全量 messages）测试：第二轮/第三轮新增大量内容时应重新摘要，而不是只淘汰消息。

**验收**
- 单元测试复现并覆盖多轮历史上限。
- 用临时 76k（或 80k）窗口重跑任务 2：应出现多次摘要；L3 淘汰降到接近 0/很小；不反复整文件重读；能在 30 轮内正常完成、答案完整。
- 通过后恢复默认 128k（务必去掉 `AGENT_CONTEXT_MODEL_WINDOW_TOKENS`）。

### 任务 3：前端动作状态提示 + 命令不可撤回提示精简

**3a. 执行中状态（用户明确要求）**
- 现状：`ChatMessage.vue` 的 `.typing` 仅在 `!msg.content && msg.streaming` 时显示；用户反馈同意命令后三点动画消失，像卡死；`ExecutionTimeline.vue` 显示工具执行行。
- 要求：运行中在三点动画后常驻显示当前动作，例如：
  - 等待审批：`等待你确认命令…`
  - 命令执行中：`正在执行命令…`
  - 读取/搜索/编辑：`正在读取 xxx…` / `正在搜索 xxx…` / `正在编辑文件…`
  - 其他阶段：`正在分析结果…` / `正在生成回答…`
- 动作来源：`msg.tools` 中 `status==='running'` 的工具（参数可取 path/pattern/command），以及审批 pending 状态 / stage；审批通过后到工具结果返回前不得消失；需求不只针对命令，其他动作也要提示。
- 需要同步检查 `sendMessageService` / 审批流是否在等待/执行期间改了 `msg.streaming`，避免仅靠 streaming 判断显隐。
- 补/改 `ChatMessage.test.ts`、`ExecutionTimeline.test.ts`；启动前后端用浏览器实际看运行效果。

**3b. 不可撤回提示**
- 文案来源：`RunCommandTool.java` 常量：`仅工作区内可识别的文本文件变更可撤回；此命令的网络、数据库、外部服务及工作区外副作用不可撤回。`
- 展示位置：`ExecutionTimeline.vue` 的 `.step-side-effect`（每条命令工具结果都展示），并持久化在 `sideEffectNotice`。
- 用户认为多余；建议：**审批确认处保留一次完整提示**（真正做决策的地方），时间线里的每条命令改成短的「命令副作用不可撤回」或不再展示长句；如果用户确认完全不要展示，可只删前端时间线显示、保留后端字段和审批处文案。改时同步更新 `ExecutionTimeline.test.ts`、`runRecovery.test.ts`。

### 任务 4（前三项通过后再做）：取消上下文窗口硬编码，优先用模型自身配置容量

- 现状：`agent/context/ModelWindowCatalog.java` 是本地写死目录（精确名/前缀映射，deepseek 128k、claude 200k、gpt-4.1 1M 等，兜底 128k）；`ReActAgentService.buildContextAssembler` 解析顺序：显式配置 `AGENT_CONTEXT_MODEL_WINDOW_TOKENS` > 本地目录 > 默认 128k。
- 用户要求：既然能读取模型设置里的上下文窗口，就优先使用所选模型自身配置的容量（模型配置/接口元数据，如 provider 的 `context_length`），目录只做兜底，最后才默认 128k；不要再靠硬编码表决定窗口。
- 待定位：模型配置实体/API（模型列表接口、密钥配置页、provider 元数据字段）里是否已有 context window 字段；没有则评估从模型配置或 provider 响应读取/保存。
- 改动点：窗口解析函数优先级调整 + `ReActAgentService` 日志来源标注 + 相关单测；显式环境变量覆盖仍保留仅用于验收。
- 验收：更换/新增模型后无需改代码即可使用该模型配置的窗口；旧的未知模型仍回落目录/128k；现有测试更新。

## 5. 已知注意事项与踩坑记录（避免重复）

- 不要把多轮真实 run 的失败归因于单个表面现象：先看日志中的 `上下文压缩`、`LoopGuard 提示`、`工具结果 success=false`、`ReAct 第 N 轮`、`终止/无进展停止`。
- 上下文窗口压测不要直接用 56k（物理上装不下多份 45KB 源码）；至少用 76k/80k，且验收必须同时检查摘要次数和 L3 `淘汰` 数。
- `ContextCondenser` 的压缩触发/目标水位按 `usableTokens = window - outputReserve - safetyMargin`，deepseek 输出预留 16k、安全余量 2k；76k 下摘要触发约 52k、目标约 32k。
- `CommandService` 子进程环境只保留 allowlist 并前置 JDK/Maven bin；修 PATH 时注意 Windows 的 `Path`/`PATH` 大小写与重复 key。
- 审批卡片/时间线里的“仅工作区内…不可撤回”文案改动前先确认用户是否希望完全删除还是精简保留。
- 之前的 P0/P1 单元测试是硬约束：`ContextCondenserTest`、`LoopGuardTest`、`ContextAssemblerTest`、`ScriptedAgentLoopTest`、`CommandServiceShellModeTest`、前端 `ChatMessage/ExecutionTimeline/executionTimeline` 测试都要保持通过。

## 6. 本轮已完成（2026-12-19 下午，任务 1–4 代码与单测/浏览器验证完成）

1. **read_file 行范围 + Python UTF-8 环境（任务 1）**
   - `WorkspaceFileService.readFile`：传入 `offset/limit` 时对所有文件大小（含 <100KB 小文件）只返回请求行区间（带 `行号|`），不再忽略参数返回全文；不传时保持整读。超读上限 footer 提示用 offset 续读。`ReadFileTool` 描述/参数同步更新，明确优先用 read_file 看代码。
   - `ContextCondenser`：删除 `isFullFileRead` 旧标记特判，L0 折叠统一按 `foldKey`（整读=path，区间=path+offset/limit）。
   - `CommandService.applyHostEnvironment`：注入 `PYTHONUTF8=1`、`PYTHONIOENCODING=utf-8`。
   - 测试：`WorkspaceFileServiceTest` 新增小文件区间/只传 limit/不传参全读；`CommandServiceShellModeTest` 新增环境断言；`ContextCondenserTest` 更新同区间重复折叠用例。
2. **摘要复用误判导致 L3 大量淘汰（任务 2）**
   - 根因：`applySummaryIfNeeded` 复用缓存摘要前比较 `cachedSummary + newMiddle(fold 后)` 与 `summarizeThreshold`；但 L0 折叠会把旧历史压成占位符、且真正执行预算的是目标水位（`targetTokens/scale`，字符模式 `windowChars`），于是新增中间历史看起来很小而反复复用旧摘要，随后 L3 把未折叠的中间消息整批淘汰。
   - 修复：新增 `projectedReuseSize` 计算「复用旧摘要替换后整份副本的大小」，并扣除最近保护区稍后会被截断的超大 read_file 回收量；超过目标水位则把「旧摘要 + 新增历史」重新摘要，而不是复用后让 L3 淘汰。日志新增“复用摘要后仍超出目标水位…重新摘要”。
   - 测试：`ContextCondenserTest#多轮新增历史超出目标水位时应重新摘要而不是淘汰新消息`（复现旧代码 evicted>0/仅 1 次摘要，修复后 2 次摘要且 evicted=0）。
   - 未完成：76k 窗口真实全量长会话重跑（25 分钟级、成本高）暂缓，按用户偏好优先核心功能；单测已覆盖根因路径。
3. **前端当前动作提示 + 不可撤回提示精简（任务 3）**
   - `executionTimeline.ts` 新增 `currentActionText`：等待审批（`等待你确认命令…` 等，优先于 running 工具）→ 运行中工具（读取/搜索/查找引用/写入/编辑/命令/联网等）→ 活跃子任务 → `正在分析结果…` / `正在生成回答…`。
   - `ChatMessage.vue`：三点动画后常驻 `.typing-action`（含已有正文的 `.typing-inline`），并用 `showWorking = streaming || currentAction` 避免审批等待期间消失；样式重置避免被全局 `.typing span` 画成圆点。
   - 提示精简：删除 `ExecutionTimeline.vue` 每条命令的 `.step-side-effect` 长提示与子事件 notice 后缀；在 `ApprovalCard.vue` 决策处只提示一次短文案「仅工作区文本文件改动可撤回，其他副作用不可撤回」；后端 `sideEffectNotice` 字段保留。
   - 测试：`ChatMessage.test.ts` 新增运行工具/已有正文/审批等待→通过后执行；`executionTimeline.test.ts` 新增动作映射；`ExecutionTimeline.test.ts`、e2e `m3-revert.spec.ts` 改为断言不再重复展示。
   - 浏览器验证：5173 桌面端真实发送「读取 README.md 前20行，只列出标题」，运行中可见 `正在分析结果… 已用时 1秒`，后端日志确认模型调用 `read_file {"path":"README.md","limit":20}`，页面无长版不可撤回提示。
4. **上下文窗口优先模型自身配置（任务 4）**
   - `ApiKeyService` 拉取 `/models` 时解析模型条目上下文窗口（`context_length` / `context_window` / `max_context_length` / `max_model_len` / `max_input_tokens` / `top_provider.context_length`），写入 `ModelWindowCatalog.registerProviderWindow`。
   - `ModelWindowCatalog` 解析优先级改为：显式配置 > provider 模型元数据 > 本地目录 > 默认 128k；新增 `resolveSource` 日志来源（显式配置/模型元数据/模型目录/默认窗口）；`SettingsController` 模型条目附带 `contextWindowTokens`。
   - 测试：`ModelWindowCatalogTest`、`ApiKeyServiceTest`（字段别名解析）、`SettingsControllerModelsTest`（窗口暴露与优先级）。
   - 实测：deepseek 官方 `/models` 无上下文窗口字段，日志显示 `model=deepseek-v4.1-flash → 128000 tokens（来源：模型目录）`，符合兜底预期；返回 `context_length` 的网关模型会显示「来源：模型元数据」。
5. **验证命令均通过**
   - 后端：`mvn -q -Dtest=ContextCondenserTest,ModelWindowCatalogTest,ApiKeyServiceTest,SettingsControllerModelsTest,SettingsControllerContractTest,ScriptedAgentLoopTest,CommandServiceShellModeTest,WorkspaceFileServiceTest test`
   - 前端：相关 vitest + `npx.cmd vue-tsc --noEmit`。
   - 开发后端已通过 `scripts\dev-desktop.ps1` 重启在 8080，dev 数据目录 `build/dev-desktop-data`（勿漏 DESKTOP_DATA_DIR / AES_MASTER_KEY / DESKTOP_PG_RUNTIME）。

## 7. 思考链两区域重构（2026-12-19 晚）

- 模型完成后「查看思考链」分两区域：区域一简要思考/决策独白（真实 `reasoning` 优先，无则按计划+轨迹合成）；下方无边框「工作详情」按钮，点击才展示原工作过程（默认折叠）。
- 工作详情中 `read_file` / `search_files` / `find_files` / `find_references` / `run_command` 均为可展开分组；读取分组按去重文件数统计并展示每个文件/行范围，单项再展开参数与结果；命令分组每条带「为什么执行」（模型 `reason` 参数 > 计划步骤标题 > 命令形态推断）。`RunCommandTool` 新增可选 `reason` 参数。
- 文案区分：`read_file` 读取内容、`search_files` 搜索代码内容、`find_files` 按文件名查找，减少“像同一件事”的歧义。
- 第二次真实任务验收（21 轮）峰值 prompt 49,656 tokens，未达 128k 窗口的压缩触发线（约 99k）。
- **76k 窗口长任务真实验收已通过**（17:51–17:53，session 183 / run 217）：16 文件只读审计任务 17 轮/36 工具调用/130 秒完成；触发 16 次压缩，摘要生成 5 次（覆盖 1→8→20→35→48 条历史），复用后重新摘要 4 次，L3 淘汰总数为 0。测试后已恢复默认 128k 后端。遗留观察：模型未更新计划步骤状态导致完成状态判为 `INCOMPLETE / PLAN_INCOMPLETE`，需后续评估自动收口计划。

## 8. 修复计划假阴性（PLAN_INCOMPLETE）

- 根因：模型在只读长任务中创建了计划，但交付最终答案时未调用 `update_plan` 更新 completed；计划未完成拦截默认 `0=关闭`，最终被 `candidateCompletion` 判 `INCOMPLETE / PLAN_INCOMPLETE`（实测 session 183：全部 5 步 aborted，但已有 14,870 字完整报告）。
- 修复：[ReActAgentService.java](src/main/java/com/capsule/agentkey/service/ReActAgentService.java) 与 `application.yml` 将计划未完成拦截默认值改为 **1 次**；[AgentOrchestrator.java](src/main/java/com/capsule/agentkey/service/AgentOrchestrator.java) 提示改为「计划状态未收口」：已完成则先 `update_plan` 标 completed 再简短确认，未完成则继续调工具；[system-v1.md](src/main/resources/prompts/coding/system-v1.md) / [system-v2.md](src/main/resources/prompts/coding/system-v2.md) 增加输出最终答案前核对计划状态的规则，并同步 `prompts/index.json` 哈希。
- 测试：`ScriptedAgentLoopTest`、`RunTerminationTest`、`PromptCatalogTest` 通过；真实定向任务（session 215 / run 249，6 文件、明确要求先 `update_plan`）4 次 plan 事件、完成状态 `COMPLETED / NO_VERIFICATION_REQUIRED`；模型未触发拦截，说明提示规则已能预防漏更新，拦截兜底由单测覆盖（关闭拦截的回退行为仍保留）。

## 9. 真实改代码评测（3 个隔离夹具任务）

- 临时项目 41/42/43（已清理）分别绑定 `%TEMP%\moon-eval\task1..3`，权限 AUTO，模型 deepseek-v4.1-flash-1214；任务后独立复验全部通过：
  1. **Bug 修复 + 测试**（task1 / session 216）：6 个 unittest 初始失败 2 个；金月自主读文件→跑测试失败→修 `SAVE10` 为 90% 折扣→重跑全部 6 个测试通过（10 秒）。产品终态为 `UNVERIFIED / VERIFY_NOT_CONFIGURED`——因为 Python 夹具未配置 `.lunargold/verify.json`，自动探测也不识别 Python unittest，虽然模型已用 run_command 跑通测试。
  2. **跨文件重命名重构**（task2 / session 217）：新建 `inventory/inventory_value.py`、改函数名与 3 个文件引用、删除旧模块、搜索确认无旧引用；计划 3 步全部 completed；自动验证 `VERIFY_PASSED`，终态 `COMPLETED`（13 秒）。模型未单独执行 `python app.py`，人工复验 app.py 输出正常。
  3. **失败日志自修复**（task3 / session 218）：先跑测试失败→读失败输出与源码→修 `parse_duration` 支持 `1h30m`/`2h 15m` 并保持非法输入抛错→自动验证通过，终态 `COMPLETED / VERIFY_PASSED`（11 秒），测试文件未改。
- 结论：核心「读代码→改代码→跑测试→修复复验」闭环已在 3 类任务上全部跑通；遗留产品小缺口：Python 项目无 verify 配置时，即使模型已执行测试并全绿，完成状态仍显示 UNVERIFIED（可考虑探测 `tests/` + unittest/pytest 或认可最终 run_command 测试结果）。

## 10. 扩展 VerifyCommandDetector 识别 Python 测试

- [VerifyCommandDetector.java](src/main/java/com/capsule/agentkey/verify/VerifyCommandDetector.java)：在现有 Maven/Gradle/npm/Go/Cargo/tsc 规则后新增 Python 探测：根目录存在 `tests/` 目录或 `test_*.py` / `*_test.py` 文件时，有 pytest 标记（`pytest.ini`、`conftest.py`、`tests/conftest.py`、`pyproject.toml`/`setup.cfg` 前 16KB 含 `pytest`）则产出 `python -m pytest -q`，否则产出 `python -m unittest discover -v`；只有业务 `.py` 无测试文件时不探测。
- 单测：`VerifyCommandDetectorTest` 新增 4 个 Python 用例（tests 目录、根目录 test 文件、pytest 三种标记、仅业务文件不探测），连同 `VerifyServiceTest` 全部通过。
- 真实验收：重置 task1 折扣 bug 后新建临时项目 44（已清理）运行同一修复任务，session 219 仅 4 次工具调用，自动探测 `python -m unittest discover -v` 并验证通过，终态从原来的 `UNVERIFIED / VERIFY_NOT_CONFIGURED` 变为 `COMPLETED / VERIFY_PASSED`（约 9 秒）。

## 11. M0 真实仓库 benchmark 基线与回归门禁（2026-12-20）

- 目录 [eval/coding-bench](eval/coding-bench/)：
  - `manifest.json`：7 个隔离端到端任务，3 种语言（Python/JS/Java）、5 类任务（bug-fix 3、refactor 1、test-failure-repair 1、feature 1、config-dependency 1）；smoke 子集 3 个（`py-pricing-discount`、`js-inventory-bug`、`js-config-pkg`）。每任务声明 `prompt / verify / protected / expectChanged / expectMissing / expectPresent / expectAbsent / initialVerify / goldDelete`。
  - `fixtures/<id>/` 与 `gold/<id>/`：初始夹具、金标准覆盖文件；`py-refactor-rename` 为「初始通过、重构后仍需通过」，其余 6 个初始验证失败。
  - `run_bench.py`：`gate` 离线校验夹具初始验证（fail/pass 符合预期）、gold 后全部通过、受保护文件未改、`verify.json` 与 manifest 命令一致、gold 文件均已在期望中声明；`live` 通过本地后端创建临时项目（`permission=AUTO`）跑真实模型，结束后独立执行验证命令并按文件快照检查受保护文件、期望工件、多余变更，收集轮次/工具/失败/token/耗时/计划完成率/压缩/审批/完成状态与一致性，最后自动删除临时项目与工作区。
  - `baseline.json`：真实基线；`live` 默认对比基线，基线通过任务本次失败或新增任务失败为硬回归（退出码非 0），可比任务 token +25% / 模型耗时 +50% 仅告警；`--update-baseline` 仅在 7/7 全通过时写基线。
  - 报告：`eval/coding-bench/reports/coding-bench-<runId>.json`（已 gitignore）。
- 一键脚本 [scripts/run-coding-bench.ps1](scripts/run-coding-bench.ps1)：默认 `gate`；`-Mode live -Smoke`；`-Mode live -UpdateBaseline`；`-Task <id>` / `-KeepWorkspaces`。
- 证据：
  - 离线 gate：7/7 PASS（Python/Node/Java 命令均在临时目录真实执行）。
  - 真实 smoke（未更新基线，验证对比路径）：3/3 PASS，`baseline gate: PASS common=3 regressions=0 warnings=0`，约 10.6 万 tokens。
  - 真实全量基线（deepseek-v4.1-flash-1214）：**7/7 PASS**，验证通过率 100%，状态一致率 100%（全部 `COMPLETED / VERIFY_PASSED`），受保护文件违规 0，多余变更 0；合计 254,042 tokens（prompt 246,942 + completion 7,100），单任务中位 38,957 tokens，总墙钟 102 秒，平均 3.71 轮 / 6.14 次工具调用；3 次工具失败均为模型主动先跑初始失败测试（预期）。
  - 回归检测单测（脚本内 `compare_to_baseline` 合成数据）：基线通过→本次失败能正确置 `gatePassed=false` 并输出回归原因。
  - 临时项目清理确认：`GET /api/projects` 仅剩原有项目 34–40，无 `coding-bench-*` 残留。
- 文档：规划文档 M0 验收项已勾选、状态改为已完成；`docs/TESTING.md` 新增 §4.3 与运行命令；过程记录见 `docs/lessons/2026-12-20-coding-bench-m0.md`。

## 12. M1 通用 LSP 改由用户 MCP 接入 + 工作区注入适配（2026-12-20）

- 方向决定：不做插件市场、不自研通用 LSP 客户端/服务器进程管理；用户在 MCP 设置里自行接入现成 LSP MCP server（如 `@treedy/lsp-mcp`）。原生 LSP 对 `find_references`/`repo_map`/诊断的透明增强已整体回退，默认行为恢复为 Java AST + 文本近似 + 轻量索引；旧 P5-05 单文件 `LspDiagnosticsProvider` 恢复原样。
- 已删除：`src/main/java/com/capsule/agentkey/lsp/`（`LspConnection` / `LspException` / `LspProperties` / `LspSemanticService` / `LspServerManager`）、`src/test/java/com/capsule/agentkey/lsp/` 全部测试、`application.yml` 的 `agent.lsp` 配置；`CodeReferenceService` / `FindReferencesTool` / `JavaReferenceAnalyzer` / `RepoMapService` 去掉 LSP 分支并恢复原输出；保留 RepoMap 子目录 `build(root, subPath)` 既有改动。
- 工作区注入适配：
  - `McpToolBridge` 保存当前工作区路径，向 YAML client 与用户自助 MCP client 统一发送 Roots；新增 `attachManagedClient` / `detachManagedClient`，后连接立即补发当前 Root，断开后停止发送。
  - `McpServerRuntime` 在 `initialize` 后登记 client，连接失败/删除/重载时注销。
  - `StdioMcpClientFactory` 声明 `ClientCapabilities.roots(true)`：此前用户自助 client 调 `addRoot` 会直接报 `Client must be configured with roots capabilities`（真实 `@treedy/lsp-mcp` 验证时发现）。
  - `ReActAgentService` 在 system 注入【当前工作区】绝对路径；`prompts/tool-notes/mcp-v1.md` 增加第 4 条，指导模型先对 LSP MCP 调 `switch_workspace_for_language` / `discover_language_workspaces` 再调用 definition/references/diagnostics；`prompts/index.json` 哈希已同步。
- 验证：
  - 离线单测：`McpToolBridgeWorkspaceTest`（YAML+managed 同时注入、后连接补发、断开不再注入）、`McpServerRuntimeTest`（attach/detach）、`StdioMcpClientFactoryIntegrationTest`（新增 `addRoot` 不抛异常回归），以及引用/RepoMap/诊断/ReAct/上下文/MCP 服务/PromptCatalog 共 20 个测试类通过。
  - 真实 `@treedy/lsp-mcp@0.2.8` 验证（`npx -y` 经内置 Node 启动，临时 TS 工作区）：握手成功，125 个工具；`ADD_ROOT=ok`；`status` 显示 `@treedy` 不自动消费 MCP Roots（workspaces 仍为 null），显式 `switch_workspace_for_language` / `discover_language_workspaces` 成功；`definition`（line 6 col 10 调用点 → `add` line 1 col 17）、`references`（返回声明+调用 2 处）、`diagnostics`（0 错误）均正常。冷启动握手 56.7s，缓存后 3.3s；TS 后端首次 npx 启动 25.8s，缓存后 3.2s。
- 限制：`@treedy/lsp-mcp` 注册 125 个工具，会显著增加每轮工具清单 token；用户必须手动在 MCP 设置配置并通过 npx 首次下载后端（Python 默认需 uvx，可设 `LSP_MCP_PYTHON_PROVIDER=pyright-mcp` 改走 npx）；它不自动使用 Roots，所以必须依赖 system 工作区路径 + 提示规则让模型显式切工作区。过程记录见 `docs/lessons/2026-12-20-general-lsp-m1.md`。
- 说明：以上 MCP 路线仅保留工作区 Root 注入与当前工作区提示（继续服务其他 MCP 工具）；LSP 最终方案为下方 §13 的本地核心 + 受控目录/按需安装 + 设置页管理，**不把 MCP 作为 LSP 传输**。

## 13. M1 通用 LSP 最终方案实现（2026-12-20）

- 方案：架构 A 本地 LSP 核心（外部语言服务器直连 stdio，常驻复用、多工作区/多语言隔离、LRU、超时与崩溃恢复）+ 分发 B 内置受控目录（5 语言）+ 按需下载安装（npm 类固定版本+固定 SHA-256）+ 设置页“语言服务 / LSP”管理；不做插件市场，不读取/执行仓库内命令配置，启动不弹窗。
- 新增后端 `src/main/java/com/capsule/agentkey/lsp/`：`LspException`、`LspProperties`、`LspServerCatalog`、`LspSettingsStore`、`LspServerDetector`、`JsonRpcConnection`、`LspConnection`、`LspServerManager`、`LspSemanticService`、`LspInstallerService`、`LspServerStatusService`；新增 `controller/LspSettingsController.java`（`/api/settings/lsp`，`@RequiresCapability(Capability.LSP)`）。
- 目录（5 语言）：TS/JS（npm：`typescript-language-server@6.1.0` + `typescript@6.0.3`，入口 `typescript-language-server/lib/cli.mjs`，args `--stdio`）、Python（npm：`pyright@1.1.414`，入口 `pyright/langserver.index.js`）、Java（手动/探测 `jdtls`）、Go（手动/探测 `gopls`）、Rust（手动/探测 `rust-analyzer`）；解析优先级：自定义命令 → 应用数据目录安装 → 项目本地 `node_modules` → PATH/常见目录；`runtimeCheck` 校验 node/java，构建内置 Node v22.23.5。
- 安装器：npm registry 元信息/同 host tarball 校验 → 下载（进度/取消）→ 包 SHA-256 校验（固定值，缺失哈希拒绝）→ staging 目录 `npm install --ignore-scripts --omit=dev` → 校验入口 → 写 `install.json` → 关闭旧连接、备份并切换、失败回滚、清理临时目录；`uninstall` 拒绝运行中任务。默认数据目录非桌面 `${user.home}/.lunargold/lsp`，桌面 `<desktop-data>/lsp`（`application-desktop.yml` 的 `agent.lsp.data-dir`，可用 `AGENT_LSP_DATA_DIR` 覆盖）。
- 工具与诊断：`CodeReferenceService`/`FindReferencesTool` LSP 优先（候选扫描+声明标记+`note` 显式降级）；`RepoMapService` 优先 `documentSymbol`（mtime+size 缓存、条数/字符预算、降级 footer）；`agent.diagnostics.provider` 默认 `auto`（LSP 优先，Java 无服务器/初始化失败回退 javac，其余 unavailable；保留旧 `agent.diagnostics.lsp.command` 单文件兼容）。
- 前端：`api/lsp.ts`、`components/LspServersPanel.vue`、`SettingsView.vue` 新增“语言服务”页签（仅 `Capability.LSP`）；状态 pill、版本/路径/来源/命令、启停、安装/更新进度+取消、卸载确认、重新探测、自定义命令/参数/扩展名覆盖与清除。
- 离线测试：`src/test/java/com/capsule/agentkey/lsp/FakeLspServer.java` + `LspCoreTest.java` 14 例全部通过（初始化/常驻复用/多工作区/多语言路由/LRU 淘汰进程/崩溃恢复/挂起超时恢复/反向请求与未知方法/诊断等待与 didChange/诊断超时不可用/find_references 及降级/repo_map 与 footer/诊断 auto 降级/设置持久化与哈希/安装器校验失败与取消）。定向回归 `DiagnosticsServiceTest,LspDiagnosticsProviderTest,CodeReferenceServiceTest,RepoMapServiceTest,ReActDiagnosticsIntegrationTest` 通过。
- 真实服务器验证（`LspRealServerLiveTest`，`-Dlsp.live=true`，默认跳过）：经安装器真实安装 TS 与 pyright 到临时数据目录。TS 安装约 22–28s；冷启动+跨文件 references 1.7s；diagnostics 返回 `src/use.ts:3:34` TS2345；definition `math.ts:1:17`；documentSymbol `add`；find_references engine=lsp 声明 1/引用 3；repo_map 含 `add()` 无降级 footer；diagnostics provider 1 条 ERROR。pyright 安装约 80s；冷启动+诊断 1.0s（2 条 error line 4）；references、documentSymbol 通过；同时 2 个常驻连接。
- 真实踩坑修复：① Windows 盘符大小写/URI 编码差异导致 `publishDiagnostics` URI 匹配不上等待键（曾超时 90s）→ `LspConnection` 全部改用归一化路径 key；② tsserver 首次 references 在后台加载完成前只返回当前文件 → `LspSemanticService.referencesAt` 冷启动（连接 <5s）且结果仅查询文件时最多重试 2 次×700ms；③ 开发沙箱下后端无法写 `C:\Users\...\.lunargold\lsp` → 桌面 profile 默认改用 `<desktop-data>/lsp`。
- 浏览器实测（`/settings?tab=lsp`）：安装 TS 显示进度/开始与成功 toast、状态 已安装 v6.1.0 与完整命令；启停切换；重新探测；自定义命令 `not-exist-lsp` 显示 运行异常/自定义命令不存在，清除后恢复未安装；卸载确认+toast+回到未安装。窄视口卡片已做 flex-wrap 响应式修正并截图确认。
- 限制/后续：pull diagnostics 未实现（仅 publishDiagnostics）；Java/Go/Rust 仅探测/自定义命令不提供自动下载；目录外语言通过自定义扩展名与内置语言 ID 回退支持。下一步 M2（规划文档 P0-3）。

## 14. M2 执行环境与验证体系泛化（2026-12-20）

- 项目环境探测：新增 `verify/ProjectEnvironment`（只读，不执行项目脚本）。Python：`.venv`/`venv`/`env` 项目解释器（Windows `Scripts/python.exe`、POSIX `bin/python`）→ `uv.lock`（`uv run python`）→ `poetry.lock` + `[tool.poetry]`（`poetry run python`）→ 系统 `python`；Node：`pnpm-lock.yaml`→`pnpm`、`yarn.lock`→`yarn`、`package-lock.json`/`npm-shrinkwrap.json`→`npm`，默认 `npm`；识别 `mvnw`/`gradlew` 但自动验证不执行工作区脚本，只在失败提示中说明。`ProbeToolchainTool` 输出新增“项目环境”一行。
- 验证命令泛化：`VerifyCommandDetector` npm 项目生成多步验证（`typecheck` 优先于 `build`，再接 `test`，仅固定脚本名，最多仍 3 条）；Python 增加 `requirements*.txt`/`Pipfile` pytest 依赖识别并使用探测到的解释器前缀；`CommandService` 增加 `poetry`、`uv` 白名单与 `.venv|venv|env` 固定 python 解释器路径校验（其余工作区相对脚本仍拒绝）；`.lunargold/verify.json` 优先级不变。
- 验证正确性与失败可恢复：`VerifyResult.CommandOutcome` 新增 `truncated` / `issue` 字段与 `failed()`（保留 9 参旧构造）；`VerifyService.reportsZeroTests` 识别 unittest `Ran 0 tests` / `NO TESTS RAN`，即使退出码 0 也判 FAILED 并计入指纹；`formatForPrompt` 对 0 测试、超时、截断输出结构化修复提示；可执行程序缺失/白名单错误时补充项目环境探测、包装器说明与处理建议。
- 后台命令管理：新增 `service/BackgroundCommandService.java`、`tool/BackgroundCommandTool.java`（工具名 `background_command`，动作 `start`/`logs`/`status`/`list`/`input`/`stop`）；`CommandService.startBackground` 复用相同安全校验、不设超时、保持 stdin 打开；有界输出缓冲（默认 64k 字符）按逻辑偏移增量读取；探测常见 localhost/port 输出；停止/30 分钟过期/应用 `@PreDestroy` 时终止整棵进程树并关闭沙箱句柄释放端口；每工作区 8、全局 16，已结束任务保留 10 分钟日志；审批仅 `start`/`input`/`stop` 需 `EXECUTE`，`logs`/`status`/`list` 免审批；`EXECUTE_TOOLS` 已加入 `background_command`；`prompts/tool-notes/terminal-v1.md` 第 6 条与 `prompts/index.json` 哈希已同步；`application.yml` 增加 `workspace.background.*` 与 `agent.verify.auto-detect*` 配置。
- 测试与真实证据：
  - `VerifyCommandDetectorTest` 21 例、`VerifyServiceTest` 24 例全过；新增测试覆盖 venv/uv/poetry、pnpm/yarn/npm、npm 多步、requirements pytest、包装器不执行、0 测试保护、超时/截断提示、环境缺失结构化建议。
  - `RealFixtureVerifyIntegrationTest` 5 例全过（真实 node/npm/python/mvn）：Node `npm run typecheck`+`npm run test` PASSED；Python unittest PASSED；真实 `python -m venv --without-pip` 虚拟环境项目用 `.venv\Scripts\python.exe` PASSED；无 TestCase 的 Python 项目真实输出 `Ran 0 tests`、退出码 0 但判 FAILED 并带指纹/提示；Java Maven 项目自动编译 PASSED 并产出 `target/classes/demo`。
  - `BackgroundCommandServiceTest` 5 例全过（真实 Node HTTP 服务 + 子进程）：启动、端口探测、增量日志（nextOffset）、stdin 输入回显、stop 后父子进程退出+端口释放+日志可读；自然退出 exitCode=0 与跨工作区隔离；`shutdown` 无残留；缓冲丢失标记/偏移与端口提取。
  - `BackgroundCommandToolTest` 7 例全过；定向回归 `VerifyCommandDetectorTest,VerifyServiceTest,RealFixtureVerifyIntegrationTest,ReActVerifyIntegrationTest,BackgroundCommandServiceTest,BackgroundCommandToolTest,ProbeToolchainToolTest,ToolRegistryTest,PromptCatalogTest,RunCommandToolTest,CommandServiceTest,CommandServiceIntegrationTest,CommandServiceShellModeTest,CommandServiceTimeoutTest,ReadOnlyToolBatchTest` 退出码 0。
- 真实踩坑/发现：Python `unittest discover` 在 `tests/` 缺少 `__init__.py` 时会静默 `Ran 0 tests` 且退出码 0；M2 保护将其判为失败并提示补充测试/配置，真实夹具已用 `tests/__init__.py` 区分“有测试通过”与“0 测试失败”。回归中另发现既存 `ToolApprovalRegistryTest.等待超过截止时间按超时记录来源` 与当前 `ToolApprovalRegistry.await`（设计为无超时、持续等待用户）不一致会挂起，本次未在 M2 范围内修改，后续单独处理或移除过期测试。
- 限制与后续：后台任务仅宿主模式（不走 Docker）、仅存活于当前后端进程；构建包装器不自动执行；未做前端后台任务管理 UI；过程记录见 `docs/lessons/2026-12-20-env-verify-background-m2.md`。下一步 M3（规划文档 P1-1/P1-2）。

## 15. M3 第一阶段：统一 ignore、双预算、大文件流式编辑、LSP 快速降级（2026-12-20）

- 统一忽略规则：新增 `service/WorkspaceIgnoreRules.java`（目录/锁文件/二进制资源唯一来源，区分目录浏览口径与扫描隐藏目录口径）；接入 `WorkspaceFileService`（浏览/搜索/glob/按名查找）、`CodeIndexService`、`CodeReferenceService`、`RepositoryOnboardingService`（改用 walkFileTree 跳过 node_modules 等）、`ProjectBriefService`、`SelfFactExtractor`、`RunCommandTool`、`JavaSourceVerifier`、`WorkspaceInstructionLoader`。验证命令探测读锁文件不受影响。
- 搜索性能修复：仅对软链接文件做 realpath 边界校验（目录软链接不被 Files.walk 跟随）、已知文本扩展名跳过二次打开探测、逐行流式读取；预算 `workspace.max-search-millis` 默认 60000，`SearchOutcome/FindFilesOutcome` 增加 `stopReason` 并透出到工具输出。
- 索引双预算：`CodeIndexService.ScanOptions` 增加 `maxMillis/maxMemoryBytes`（保留 3 参构造），默认 `workspace.index.max-millis=30000`、`workspace.index.max-memory-bytes=134217728`；缓存项估算常驻字节，超时/超内存提前 `TERMINATE`，`WorkspaceIndex` 增加 `stopReason`、`memoryDegraded()/timeDegraded()`；预算降级不清空未扫描缓存；`RepoMapService` footer 提示降级原因。`CodeReferenceService` 两处扫描接入时间预算，LSP 候选扫描改逐行流式。
- 大文件流式编辑：`WorkspaceFileService.editFile` 两遍流式（第一遍统计匹配数/行号，第二遍流式写临时文件后原子提交），`maxEditBytes` 默认 16MB（`workspace.max-edit-bytes`）；多处匹配默认拒绝并提示行号与 `replaceAll=true`；`EditFileTool` 对 >512KB 文件不做整文件读取/全文 diff（只做片段 diff，不落 `PendingFileChange` 全文），小文件行为不变。
- LSP：`LspProperties` 增加 `startupWaitBudgetMs=1500`、`busyFastDegrade=true`；`LspServerManager.acquire(..., readyWaitMs)` 后台线程初始化、超时快速降级并在就绪后复用同进程，`destroy()` 等待 pending 收尾防遗留进程；`LspSemanticService.acquireConnection` 统一用于 references/definition/documentSymbol/repoMapSymbols/诊断；`LspConnection` 在途计数与 `$/progress`，`LspServerStatusService.ServerStatus` 新增 `runtimeState/runtimeLabel/progress`（best-effort）。
- 性能实测（Windows 11/JDK 21.0.11/24 CPU，夹具预生成到 `target/` 后复用；详细表见 lesson）：
  - 100k 文件：首次索引 19.5s→16.3s（alloc 522MB）、增量 1.06s→0.95s、全仓搜索 386s→51.6s（scanned=100k, truncated=false, alloc 3.0GB）；均满足锁定阈值（≤30s/≤5s/≤60s）。
  - 5 万行文件（2.33MB）编辑：89ms，alloc 10.1MB、heapDelta 10MB（≤64MB），结果正确；旧实现默认 512KB 上限会直接拒绝。
  - LSP：1.2s 初始化延迟 + 250ms 预算下降级 <1s，后台就绪后复用单进程；忙碌时第二次调用 <500ms 降级且不打断在途请求。
  - 环境踩坑：Windows 下 Java 新写文件立刻读取会被扫描拖慢（约 7ms/文件，已存在文件 0.18ms/文件）；性能 profile 需预生成并复用夹具。
- 测试：新增/更新 `WorkspaceIgnoreRulesTest`（5）、`WorkspaceFileServiceTest`（预算/忽略/流式边界/唯一匹配）、`CodeIndexServiceTest`（忽略/内存与时间降级）、`RepoMapServiceTest`（降级 footer）、`LspCoreTest`（快速降级/状态/进度/忙碌，总 16 例）；定向回归 16 个测试类退出码 0（含 `PromptCatalogTest`、`ChangeSetServiceTest`、`ReActRepoMapInjectionTest`、`SearchToolTest` 等）。
- 限制：批量 `edit_files` 仍整文件读入并受 `maxWriteBytes` 限制；大文件编辑暂不落 `PendingFileChange` 全文（撤回待后续）；外部修改检测、LSP 内存采样已在第二阶段完成（见 §16）；压缩 80%/真实长任务/WAL 留待第三阶段。详见 `docs/lessons/2026-12-20-m3-phase1-large-repo-edit.md`。

## 16. M3 第二阶段：多文件变更集、撤回与失败回滚、外部修改检测、LSP 内存采样（2026-12-22）

- 外部修改检测：`WorkspaceFileService` 维护最近读取/写入快照（size+mtime+SHA-256，上限 4096），`readFile`/写入/创建/重命名/删除/成功编辑后刷新；`readFileForEdit` 不写快照。`editFile` 支持 `expectedHash`/`expectedMtime` 并在编辑前与提交前两次复核，写入窗口冲突时中止并清理临时文件；`editFiles` 每条 `BatchEdit` 支持期望状态，提交前整批复核、任一处外部修改整批不写。`edit_file`/`edit_files` schema 增加可选 `expectedHash`/`expectedMtime`，小文件读取后自动以内容哈希兜底。
- `edit_files` 流式与失败回滚：重写为按文件分组、同文件多步链式临时文件、小文件/大文件统一支持（不再受 `readFileForEdit`/`maxWriteBytes` 限制，受 `maxEditBytes=16MB` 限制）；提交前创建 `.agentkey-backup-*.tmp` 备份，逐文件提交；中途失败从备份恢复已提交文件并还原初始 mtime，清理全部 `.agentkey-*` 临时/备份文件。
- `ChangeSetService` 撤回原子化：`applyReverts` 先在虚拟文件状态上从新到旧模拟整条撤回链并校验冲突（保留原冲突文案与 noop 语义），任一冲突返回 `ok=false,count=0` 且不写磁盘、不改状态；全部通过后写操作先落 `.agentkey-revert-*.tmp` 暂存再逐个原子替换/删除，包可见 `commitRevert` 供故障注入测试；中途失败按初始快照恢复已执行/失败文件、清理临时文件、刷新快照并保持 PENDING；全部成功后才批量置 REVERTED。
- LSP 内存采样：新增 `lsp/LspMemoryProbe`（Linux `/proc/<pid>/status`、macOS `ps`、Windows `tasklist` CSV，1.5s 超时，失败返回 empty 按未知处理）；`LspProperties` 新增 `memoryLimitMb=512`（0 关闭）、`memorySampleIntervalMs=30000`；`LspConnection` 记录采样时间/字节并按连接节流；`LspServerManager.acquire` 复用前采样，超阈值关闭旧连接并重启新连接，仍受 `readyWaitMs` 快速降级约束；`setMemoryProbe` 供测试注入假探针。
- 测试：`WorkspaceFileServiceTest` 新增 7 例（读取后外部修改拒绝、expectedHash/mtime、写入窗口并发修改、批量外部修改整批拒绝、大文件+同文件多步、批量失败恢复 mtime/快照、失败不污染快照），并强化临时文件残留断言；`ChangeSetServiceTest` 新增 3 例（多文件原子撤回、冲突整批中止不部分撤回、中途失败回滚已提交文件）；`LspCoreTest` 新增内存超限重启用例。验证命令 15 类回归退出码 0（含 `ReActDiagnosticsIntegrationTest`、`ReActVerifyIntegrationTest` 编辑后诊断/验证注入回归）。
- 环境踩坑：`LspCoreTest` 的 FakeLspServer 子进程使用完整 surefire classpath 在 Windows 冷启动约 2.3s（超过 1500ms 快速降级预算）导致整类失败；已将测试 `testClasspath()` 裁剪为 `target/classes`、`target/test-classes` 与 Jackson 相关 jar（FakeLspServer 仅依赖 Jackson）。`ToolApprovalRegistryTest` 放入同批回归时在 `await(ToolApprovalRegistry.java:336)` 长等待，与本阶段改动无关，本次回归未包含该类。
- 限制：>512KB 大文件经 `edit_file`/`edit_files` 编辑只生成片段 diff、仍不落完整 `PendingFileChange` 全文，因此大文件编辑暂不可撤回/审查（如需支持，建议第三阶段与 WAL/逆补丁方案一起设计）；撤回失败回滚恢复内容并刷新快照但不还原 mtime（`edit_files` 失败回滚会还原 mtime）；LSP 内存采样仅在复用连接时触发且按间隔节流。详见 `docs/lessons/2026-12-22-m3-phase2-changeset-revert-rollback.md`。

## 17. M3 第三阶段：压缩策略、20 轮真实长任务、大文件逆补丁、WAL 恢复（2026-12-22）

- 上下文压缩：新增 `agent/context/ContextKeyInfo`（文件/最近编辑/技术决策/未完成步骤/验证状态确定性提取）；`ContextCondenser` 规则足够时直接生成规则摘要（0 模型 token），不足才调模型并对缺失关键信息用规则补齐；`CompactionEvent` 增加 `summaryInputTokens/summaryOutputTokens/netSavedTokens/keyInfoTotal/keyInfoRetained/summarySource`，累计摘要开销与净节省，`netSaved<=0` 告警；`ReActAgentService` 默认 `trigger-ratio=0.8`（`min(usableTokens, round(windowTokens*0.8))`，目标 55%、最少回收 20%），SSE/Run 事件透出摘要 token、净节省、关键信息保留与来源；`application.yml` 同步注释与默认值。
- 真实长任务：新增 `ReActLongTaskCompressionIntegrationTest`，真实 ReAct 循环 + 真实文件工具/服务 + WAL 注入，执行 update_plan + 4 文件写入 + 16 轮跨文件读写改 + 收口（22 轮工具调用），小窗口触发多次压缩；前 2 次验证失败回灌后通过，终态 `COMPLETED / VERIFY_PASSED`；断言规则摘要来源、0 摘要 token、净节省 >0、`keyInfoRetained==keyInfoTotal`、后续快照保留摘要/文件/未完成步骤、WAL 无残留。
- 验证失败重试上限：`VerifyService.verifyJavaSources` 裸源码兜底也按全局 `maxRetries` 给 `1+maxRetries` 次尝试（默认 3），修复 `ed017aa` 因 maxAttempts=1 删除终止路径的根因；`AgentOrchestrator` 轮内与候选完成验证达到 `attempt>=maxAttempts` 时以 `VERIFY_RETRY_EXHAUSTED` 停止并输出上限说明与最后验证输出；`ReActVerifyIntegrationTest` 旧“继续循环”用例改为断言达到上限停止并说明原因，`VerifyServiceTest.missingConfig` maxAttempts 期望改为 3。
- 大文件逆补丁：新增迁移 `V39__add_pending_file_change_inverse_patch.sql` 给 `pending_file_change` 增加 `old_hash/new_hash/inverse_patch`（不改既有迁移）；新增 `FileInversePatch`（按输出字符坐标的偏移逆向替换步骤 + 每步输入/输出 hash）；`WorkspaceFileService.editFile/editFiles` 返回前后 hash 与逆补丁步骤，新增 `stageInversePatch` 流式还原并逐步 hash 校验；`EditFileTool/EditFilesTool` 对 >512KB 文件落逆补丁 `PendingFileChange`（oldContent/newContent 为空），审查与撤回统一走 `ChangeSetService`；`ChangeSetService` 支持逆补丁虚拟 hash 链、原文件备份、暂存原子提交、外部修改冲突不覆盖、中途失败回滚保持 PENDING。
- WAL 崩溃恢复：新增 `FileWriteWalEntry`/`FileWriteWalService`（`<workspace>/.lunargold/wal/<id>.json` + `<id>.bak`，FileChannel.force + 原子移动）；`WorkspaceFileService` 在 `edit_file/edit_files/write_file/writeFileAtomically/delete_entry` 写入前落 PENDING、成功后 COMPLETED 并清理备份、可捕获失败 ABORTED，WAL 落盘失败拒绝写入；`FileWriteWalService.resolve` 支持 ROLLBACK/CONTINUE/IGNORE，按当前 hash 判断外部改动冲突不覆盖；新增 `FileWalStartupDetector`（ApplicationRunner 仅告警）、`FileWalController`（`GET /api/file-wal/pending`、`POST /api/file-wal/{id}/resolve`，校验项目归属）、前端 `api/fileWal.ts` + `components/FileWalRecoveryBanner.vue`（ChatView 置顶提示逐条操作）；e2e `frontend/e2e/file-wal-recovery.spec.ts` 经系统 Chrome 实测通过并产出截图。
- 取消/超时清理：`CommandServiceTimeoutTest` 新增取消标记后父子进程树全部终止用例；`ScriptedAgentLoopTest` 新增工具执行中途取消立即收尾、不请求下一轮模型且清空 `WorkspaceContext` 用例。
- 回归：后端定向 14 类退出码 0（`ContextCondenserTest,ScriptedAgentLoopTest,WorkspaceFileServiceTest,ChangeSetServiceTest,FileWriteWalServiceTest,ReActVerifyIntegrationTest,ReActLongTaskCompressionIntegrationTest,EditFileToolLargeChangeRecordTest,VerifyServiceTest,CommandServiceTimeoutTest,ReActAgentServiceTest,ReActDiagnosticsIntegrationTest,ReActToolCallProtocolTest,ReActRepoMapInjectionTest`）；前端 `npm run build` 通过、WAL e2e 1/1 通过（默认 Playwright Chromium 未安装，使用 `E2E_CHANNEL=chrome`）。
- 限制：WAL 随工作区存放，目录删除仅对普通文件写 WAL；`FlywayV18MigrationAcceptanceTest` 需 `DESKTOP_PG_RUNTIME` 且断言版本仍为旧值，本次未纳入离线回归。详见 `docs/lessons/2026-12-22-m3-phase3-compression-longtask-wal-revert.md`。

## 18. 旧内容快照 blob 化与 GC（2026-12-22）

- 存储：新增 `FileBlobStore`，旧内容快照放应用数据目录（Windows `%APPDATA%/lunargold/blobs`，其他 `~/.lunargold/blobs`，`agent.blob.dir` 可覆盖），按 workspace 路径 hash 分目录，再按 SHA-256 前两位分桶；流式写临时文件 + `FileChannel.force(true)` + 原子移动，不落工作区。
- 数据与写入顺序：`PendingFileChange` 新增 `oldBlobHash`/`revertUnsupportedReason`（`V40__add_pending_file_change_blob.sql`，仅 DDL，不迁移存量记录）；`FileWriteWalEntry` 新增 `oldBlobHash`。新写入 100% 走 blob（edit_file/edit_files/write_file/delete_file/run_command），必须先 blob+fsync 再写 WAL；blob 落盘失败拒绝写入且不产生 WAL；>512KB 不再写逆补丁，旧全文/逆补丁只读兼容。
- 熔断与 UI：单文件 >256MB 不存 blob，写入记录标记「文件超过 256MB，不支持撤销」；`ChangeSetService` 返回冲突不改文件；`PendingChangesCard.vue` 显示「不支持撤销」徽标、禁用整批撤回并给出原因（前端 `PendingChangesCard.test.ts` 2/2、`npm run build` 与 Playwright `e2e/pending-unsupported.spec.ts` 1/1 均通过）。
- 撤回与 WAL：`ChangeSetService` 用统一虚拟 hash/内容状态支持 blob、旧全文、旧逆补丁在同一文件上链式混合撤回；blob 缺失/外部改动/不支持均冲突且不覆盖，提交失败按备份恢复；WAL `ROLLBACK` 优先从 blob 恢复（旧 WAL 无 oldBlobHash 退回 `.bak`）。
- GC：新增 `FileBlobGcService`，存活集合 = 未过期 PENDING 记录的 oldBlobHash + pending WAL 的 oldBlobHash；其余无引用 blob 删除，超过 `agent.blob.gc-max-age-days`（默认 30）的记录视为过期无条件清理；复用 `FileWalStartupDetector.detect()` 启动触发，并在 `ChatService.deleteSession`、`AgentRunService.clearSessionTaskState` 会话结束时触发。
- 测试与回归：新增 `FileBlobStoreTest`、`FileBlobGcServiceTest`、`BlobChangeSetIntegrationTest`、`BlobToolRecordTest`、`RunCommandBlobRecordTest`，更新 `EditFileToolLargeChangeRecordTest`；前端 vitest 2/2 + `npm run build` 通过；Playwright `e2e/pending-unsupported.spec.ts` 经系统 Chrome 1/1 通过（截图 `frontend/test-results/m3-pending-unsupported.png`）。
- 三处风险修复（同日追加）：
  - 迁移口径：`V40` 仅新增可空列 DDL，无数据回填；`V40MigrationScopeTest` 锁定禁止 `NOT NULL/DEFAULT/UPDATE/INSERT/DELETE`。
  - WAL/审查记录窗口：`edit_file`/`edit_files`/`write_file` 延后完成 WAL，工具在 `PendingFileChange` 保存成功后再 `completeWal`；落库失败或崩溃时 WAL 保持 PENDING 并可启动恢复，GC 通过 pending WAL 的 oldBlobHash 保留快照；`BlobChangeSetIntegrationTest` 与 `ReviewRecordFailureWalWindowTest` 覆盖。
  - GC 并发误删：新增 `agent.blob.gc-orphan-grace-seconds`（默认 600 秒）宽限期保护刚写入尚未被引用的 blob，`FileBlobGcServiceTest` 覆盖宽限期与过期清理。
  - 修复后后端 23 个测试类定向回归退出码 0（`V40MigrationScopeTest`、`ReviewRecordFailureWalWindowTest` 为新增 2 类）。

## 19. P1-3/M4 安全与权限护栏（2026-12-22）

- 提示注入边界：新增 `util/UntrustedContent`（`HEADER_PREFIX/FOOTER/SYSTEM_RULE/wrap`），工具结果、断点恢复工具结果、子任务委派结果写入模型上下文前统一包裹不可信边界，正文伪造结束/开始标记转义；`ReActAgentService.buildMessages` 给所有场景 system prompt 追加安全规则，repo_map 注入声明为不可信项目内容。`ScriptedAgentLoopTest` 新增端到端用例断言第二轮 system 含规则、tool 消息有边界且伪造 FOOTER 被转义。
- 命令风险分类与审批：重写 `util/CommandRisk` 为确定性纯函数（`Assessment/analyze`，不调用模型），支持顶层 `&& || ; |` 换行拆段、环境变量/sudo 剥离、`cmd /c`/`sh -c`/PowerShell 包装递归分析，识别递归删除、破坏性 Git、数据库清空、根目录权限修改、下载即执行、网络外传、PowerShell 编码命令、系统控制；管道下载执行在拆段前整体判断。自动档下危险命令仍走审批、普通 `mvn test`/`git status` 等不增加审批；`ReActAgentService.withRiskNote` 在审批预览 note 合并风险原因且保留命令原文，普通命令不加噪声；`ApprovalGateTest`、`ScriptedAgentLoopTest` 覆盖。
- 敏感信息脱敏：新增 `util/SensitiveDataRedactor`；`redact` = 凭据（Bearer/供应商 token/JSON 与 KV 密码）+ 私有路径（Windows `C:\Users\<user>`、POSIX `/home|Users/<user>`），用于日志、SSE 工具事件/审批预览/变更 diff 与工具摘要；`redactSecrets` = 仅凭据，用于同步/后台命令输出，保留工作区路径避免破坏编译/报错定位（修复了 `CommandServiceShellModeTest` PATH 用例因路径被脱敏而失败）。`ChatStreamBridge`（tool_call args、tool_result content/error、file_change diff、approval_required preview）、`AgentOrchestrator`（工具调用日志）、`CommandService`（命令/失败输出日志、命令输出）、`BackgroundCommandService`（创建/超时日志、后台输出）、`RunCommandTool.format` 已接入。
- 路径与符号链接：`CodeIndexService.snapshot` 子目录参数补 `toRealPath().startsWith(realRoot)` 校验；`CodeIndexServiceTest` 新增 `../` 与软链接子目录逃逸用例，`CommandServiceTest` 新增 `validate` cwd `../` 与软链接逃逸用例；文件读写软链接防护沿用 `WorkspaceFileService.resolveInWorkspace` 与既有 `WorkspaceFileServiceTest` 用例。工具与命令入口继续复用工作区解析、白名单/Shell 策略与 `ProcessSandbox` 进程级防护；未恢复写入隔离、未新增 telemetry、无迁移脚本、无前端改动。
- 回归与限制：后端 32 个测试类定向回归退出码 0（新增 `UntrustedContentTest`、`SensitiveDataRedactorTest`、`CommandRiskClassificationTest`，扩展 `ScriptedAgentLoopTest`、`ApprovalGateTest`、`ChatStreamBridgeTest`、`CodeIndexServiceTest`、`CommandServiceTest`）；本次无 UI 改动，未跑浏览器。`AgentPolicyTest.指定推理强度时由强度决定内部执行预算` 为既有失败（仓库中已注明 2026-12-17 起统一 AUTO/STANDARD、不再暴露手动强度，测试未同步），与 P1-3 无关；`ToolApprovalRegistryTest` 历史挂起与 `FlywayV18MigrationAcceptanceTest`（需 `DESKTOP_PG_RUNTIME`）仍未纳入离线回归。详见 `docs/lessons/2026-12-22-p1-3-security-guardrails.md`。

## 20. P1-3 后 live benchmark smoke 与启动修复（2026-12-24）

- 真实模型 smoke（deepseek-v4.1-flash-1214，AUTO，后端 desktop profile）**3/3 PASS**：`verifyPassRate=1.0`、`statusConsistencyRate=1.0`、`protectedViolations=0`、`unexpectedChanges=0`，tokens=107,799，墙钟 42.7s，`baseline gate: PASS common=3 regressions=0 warnings=0`；报告 `eval/coding-bench/reports/coding-bench-20261224-175116.json`。
- 启动修复（此前全量单测未覆盖 Spring 容器装配）：
  - `WorkspaceFileService.walService` 加 `@Lazy`，打破与 `FileWriteWalService.workspaceFileService` 的构造/字段循环依赖；
  - `FileBlobStore(@Value(...) String)` 构造器加 `@Autowired`，解决多构造器无默认构造导致的 Bean 实例化失败。
- benchmark 修复：M3 WAL 设计上会在工作区保留 `.lunargold/wal/*.json` 审计文件（`FileWriteWalServiceTest` 明确断言），原 benchmark 把它算作 `unexpectedChanges`；`run_bench.py` 的 `is_ignored` 支持目录前缀并允许 `manifest.defaults.ignore` 增加 `.lunargold/wal`。离线 gate 7/7 通过，live smoke 3/3 通过。
- 排障记录：后端若在受限沙箱中启动，无法写 `%APPDATA%\lunargold\blobs`，工具会误报「保存旧内容快照失败，已拒绝写入」；真实运行后端需在沙箱外或授权该目录，不要误判为产品缺陷。
- 回归：`WorkspaceFileServiceTest,FileWriteWalServiceTest,FileBlobStoreTest,FileBlobGcServiceTest,BlobChangeSetIntegrationTest,BlobToolRecordTest,ReviewRecordFailureWalWindowTest` 7 类通过；后端已停止，8080 端口已释放。
