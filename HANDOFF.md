# HANDOFF（交接文档）

> 用途：只保留接手必需的**当前状态、近期完成、下一步待办、运行环境、仍生效的约束与设计结论**。  
> 历史流水账见 [docs/worklog.md](docs/worklog.md)，详细方案/排障见 `docs/lessons/`，整理前的完整 HANDOFF 快照见 [docs/archive/handoff-pre-2026-12-24.md](docs/archive/handoff-pre-2026-12-24.md)。  
> 原则：证据先于结论；一次只改一项；只做被要求的事；UI 改动必须浏览器验证；不改 Flyway 迁移文件内容（会破坏校验和）。

## 0. 当前状态速览（2026-12-27）

- 产品定位：**桌面端优先的通用 coding agent**（网页端暂缓、不走 B 端 SaaS）；文档知识库 + 向量板块已剥离，保留代码索引。阶段规划见 [docs/plans/2026-12-20-general-coding-agent-plan.md](docs/plans/2026-12-20-general-coding-agent-plan.md)。
- 规划主线 **M0–M4 已完成**，验收项全部勾选；**P2 增强项未开始**（不阻塞核心）。
- 最近验证：版本 **0.1.8** 安装包 `release/installer/LunarGold-Setup-0.1.8.exe`（305.86 MiB，未签名）；用户安装版（`D:\AgentKeyPack\lunar-gold`）已完成 4 轮真实模型验收（简单对话、read_file、附件读写、write_file 审批落盘，全部 SUCCEEDED）与异常退出“继续启动”恢复（SQLite 2 会话/8 消息/4 run/42 事件/1 附件/1 审批/1 pending 完整保留，sidecar 10.933s 起，无 SQLITE_BUSY），revert-run 撤回成功；旧 PG 文件已从桌面数据目录删除；自定义 BaseURL 需带版本前缀（前端输入提示已明确，后端不自动补 `/v1`）、`/api/meta` 版本默认值已改 0.1.8 且桌面侧车注入 `APP_VERSION=app.getVersion()`；未跑签名/自动更新。
- 上轮验证：desktop profile jar 启动（Flyway V1 + validate + 15.097s）、dev profile + 不存在嵌套 `DB_PATH`（自动建目录 + 15.392s）、桌面 JS `node --check`；前端 Playwright 全量 **45 passed / 1 skipped / 0 failed**（前端未改，0.1.8 打包时重新 build 通过）。
- 环境：后端 8080、前端 5173 当前均已停止。
- Git：回滚锚点 `0758492`（M0–M4 + 文档整理）；SQLite 迁移前锚点 `f8cc522`（截断落盘/回归用例/知识库剥离）；`feat/sqlite-migration` 已合并入 `master`（`21ff007`）并推送 GitHub；后续 CI 修复：`e85e28d`（版本同步 + BaseURL 提示）、`92cf260`/`553d962`（Python 3.12 unittest 零测试退出码 5 兼容）、`9f1b780`（移除已删除 RAG 用例后的 EvalGate 基线）。GitHub Actions CI Run 42 全绿。

## 1. 近期完成（不要重做）

### 2026-12-27：SQLite 全量切换（分支 feat/sqlite-migration）

- 全环境统一 SQLite：`V1__init.sql` 成为唯一 Flyway 基线（14 表 + 唯一/索引/级联外键），删除旧 V2~V40 / `PendingFileChangePrecheckCallback` / `V40MigrationScopeTest`；旧桌面 PG 数据按确认不迁移。
- 配置：`jdbc:sqlite:...?journal_mode=WAL&busy_timeout=5000&foreign_keys=on`、`org.sqlite.JDBC`、`config.SqliteDialect`、Hikari 4/1、Flyway + validate；桌面库固定 `<data-dir>/db/lunargold.db`，`DbLifecycleManager` 不再起停内嵌 PG。
- 移除 PG：pom 删除 `postgresql` / `flyway-database-postgresql` / `embedded-postgres` / `with-pg-runtime`，删除 `scripts/build-pg-runtime.ps1`；同步清理 desktop 主进程/侧车/诊断/升级/烟测、构建与合规脚本、docker-compose、NOTICE/README/PRIVACY、自述事实与评测关键点。
- 测试：删除 `EmbeddedPgSupport` / `FlywayV18MigrationAcceptanceTest` / spike，新增 `FlywaySqliteBaselineAcceptanceTest` 与 `SqliteDataDirectoryInitializerTest`，重启恢复/多实例验收与 `DbLifecycleManagerTest` 改用临时 SQLite 文件；顺手修复既有 `RunDisconnectHttpAcceptanceTest` callback 参数下标 16→15。
- 复核补漏：`SqliteDataDirectoryInitializer`（不限 profile，desktop 跳过）在 DataSource/Flyway 前自动创建 SQLite 父目录，解决默认 `./data` 或 dev `./build/dev-db` 不存在时启动失败。
- 验证：全量后端 **1323 tests / 0 failures / 0 errors / 14 skipped**，BUILD SUCCESS；打包 jar 以 desktop 与 dev（父目录不存在）profile 实机启动均成功；未跑安装包构建、真实桌面 SSE 冒烟与 Playwright。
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

1. ~~Playwright 11 个过期用例 + 附件上传 accept/提示文案~~：已于 2026-12-27 完成，Playwright 全量绿（45 passed / 1 skipped）。
2. ~~RuntimeEvalGate 基线漂移~~：已确认「计划未完成提醒」导致 `runtime-plan-incomplete` 2→3 轮是预期行为，`runtime-baseline.json` 的 completion `avg_rounds` 已更新为 2.0，`RuntimeEvalGate` 全绿。
3. **0.1.8 发布收尾**：SQLite 迁移已合并 `master` 并推送，GitHub Actions CI 全绿；安装版已完成真实模型对话/工具/附件/审批/重启恢复验收；剩余：打 tag `v0.1.8` 触发 `release.yml` 发布（产物未签名，SignPath 流程按 CI 现配置）；随后可切入小任务 prompt tokens 排查优化与 coding-bench 消融。
4. **可选：live benchmark 全量 7 题**：默认只对比 `baseline.json`，不要随意 `-UpdateBaseline`。
5. **P2 增强项（未开始）**：MCP 工具生态与子智能体协作质量、联网搜索/抓取质量与配额、可选静态检查、IDE 式 hover/补全/格式化。

## 3. 当前环境、启动与常用命令

- 环境为 Windows + PowerShell，JDK：`C:\Users\16680\.jdks\ms-21.0.11`。
- 启动前后端开发环境（当前已停止）：
  `powershell -ExecutionPolicy Bypass -File scripts\dev-desktop.ps1 -JavaHome "C:\Users\16680\.jdks\ms-21.0.11" -NoOpen`
  - 临时变量 `AGENT_CONTEXT_MODEL_WINDOW_TOKENS` 仅压测用，正常必须去掉；默认 128k 来自模型目录（deepseek* → 128k）。
- live benchmark（先启动后端并加载凭据）：
  ```powershell
  . .\.secrets\live-eval.ps1
  powershell -ExecutionPolicy Bypass -File scripts\run-coding-bench.ps1 -Mode live -Smoke
  ```
  - 后端需在沙箱外/授权写 `%APPDATA%\lunargold`，否则会误报「保存旧内容快照失败，已拒绝写入」（见 §4）。
  - 本地令牌文件：`build/dev-desktop-data/local-token`。
- coding benchmark 离线门禁（0 成本）：`powershell -ExecutionPolicy Bypass -File scripts\run-coding-bench.ps1`
- 后端全量回归：`mvn test`（审批测试已改为无超时路径，不再需要排除）
  - Runtime 运行时门禁：`mvn -Dtest=RuntimeEvalGate test`
  - 定向回归命令集合见 `docs/worklog.md` / `docs/TESTING.md`；SQLite 相关验收（`FlywaySqliteBaselineAcceptanceTest` / `RestartRecoveryAndMultiInstanceAcceptanceTest` / `DbLifecycleManagerTest`）全部使用临时 SQLite 文件，离线可跑，不再需要 `DESKTOP_PG_RUNTIME`。
- 前端：`npm.cmd run test -- --run`、`npm.cmd run build`；Playwright 默认 Chromium 未装，需 `E2E_CHANNEL=chrome npx playwright test`。

## 4. 关键约束与已知踩坑（仍生效）

- **数据库（全环境 SQLite）**：默认 `./data/lunargold.db`（`DB_PATH` 覆盖，dev 用 `./build/dev-db/lunargold.db`），桌面端 `<data-dir>/db/lunargold.db`；非 desktop 由 `SqliteDataDirectoryInitializer` 启动前自动创建父目录；JDBC URL 参数 `journal_mode=WAL&busy_timeout=5000&foreign_keys=on`，连接池 4/1；SQLite 自增主键必须是 `INTEGER PRIMARY KEY`；Hibernate validate 需 `com.capsule.agentkey.config.SqliteDialect`（修正 BIGINT/INTEGER 等价误报）；Flyway 仅 `V1__init.sql` 基线，旧 PG V2~V40 与旧桌面 PG 数据不迁移；旧 trigram 索引已去掉，搜索走 LIKE。若并行子智能体/SSE 偶发 `SQLITE_BUSY_SNAPSHOT`，将连接池调为 1 或 URL 加 `transaction_mode=IMMEDIATE`。
- **后端启动期**：`WorkspaceFileService.walService` 的 `@Lazy` 与 `FileBlobStore(@Value String)` 构造器的 `@Autowired` 是 Spring 启动必需，不要移除。
- **沙箱**：Trae Shell 沙箱不允许写 `%APPDATA%\lunargold`；在沙箱内启动后端会导致 blob 保存失败并触发「保存旧内容快照失败」。真实运行需在沙箱外/授权目录。
- **WAL 文件保留**：正常完成后按设计保留 `<workspace>/.lunargold/wal/*.json` 审计文件（`FileWriteWalServiceTest` 明确断言）。benchmark 只忽略 `.lunargold/wal` 前缀，**不要整体忽略 `.lunargold`**（会漏掉受保护文件 `.lunargold/verify.json`）。
- **blob 位置**：`%APPDATA%/lunargold/blobs`（其他系统 `~/.lunargold/blobs`，`agent.blob.dir` 可覆盖），不落工作区；按 workspace hash + SHA-256 前两位分桶；大于 256MB 不支持撤销。
- **上下文压缩**：`usableTokens = window - outputReserve(16k) - safetyMargin(2k)`；默认触发 80%、目标 55%、最少回收 20%。压测不要用 56k（物理上装不下多份 45KB 源码），至少 76k/80k，并同时看摘要次数与 L3 淘汰数。
- **LoopGuard**：搜索预算 12 次软提示、25 次强提示、40 次且连续 8 轮无生产性动作停止；同文件重复读取 3/5/8 次分别软提示/强提示/停止；每次压缩丢失原文只宽恕紧接着的下一次读取；`maxRepeats <= 0` 时跳过同文件累计拦截（runtime eval 用 0 专测轮次上限）。
- **`read_file`**：传入 `offset/limit` 时对所有文件大小只返回请求区间；整读按 path 去重、区间读取按 path+offset/limit 去重。绝对路径仅允许 toolSpillDir 内 `tool-*.txt` 只读回读（toRealPath 校验，禁止写/改/删）；工具结果超过分级 limit 即落盘，`run_command` / `background_command`（8k）预览尾重保留报错栈；启动清理 7 天前 `tool-*.txt`。
- **附件与知识库**：文档知识库 + 向量检索已剥离，`CodeIndexService` 代码索引保留；聊天附件仅支持 txt/md 与图片（txt/md 按 UTF-8 读取，图片转视觉输入），PDF/Word/Excel 上传返回 400；旧附件已提取文本仍可读。
- **审批等待**：`ToolApprovalRegistry.await` 无超时挂起直到用户批准/拒绝或停止会话；测试已改为无超时路径，重启恢复区分历史过期 TIMEOUT 与无超时 SYSTEM。
- **CommandService**：子进程环境走 allowlist 并保留完整系统 PATH（Windows 注意 `Path`/`PATH` 大小写）；注入 `PYTHONUTF8=1`、`PYTHONIOENCODING=utf-8`；验证命令优先 `.lunargold/verify.json`；`unittest` 0 测试即使 exit=0 也判失败。
- **前后端文案/测试硬约束**：`ContextCondenserTest`、`LoopGuardTest`、`ContextAssemblerTest`、`ScriptedAgentLoopTest`、`CommandServiceShellModeTest`、前端 `ChatMessage/ExecutionTimeline/executionTimeline` 等核心测试要保持通过；审批处保留一次短副作用提示，时间线不再重复长提示。
- **代理/模型**：`deepseek-v4.1-flash-1214` 在模型目录中映射 128k；无手动推理强度入口，默认 AUTO/STANDARD；`AGENT_CONTEXT_MODEL_WINDOW_TOKENS` 只用于压测验收。

## 5. 仍生效的架构与设计结论

- **LSP**：最终方案为本地 LSP 核心 + 内置受控目录 + 按需下载校验 + 设置页“语言服务”管理；**不把 MCP 作为 LSP 传输**；LSP 缺失/失败自动降级到搜索、Java AST、轻量索引；首批 TS/JS、Python、Java、Go、Rust；桌面端数据目录 `<desktop-data>/lsp`。
- **WAL 与撤回**：WAL 负责写入前落盘与崩溃恢复（PENDING/COMPLETED/ABORTED 等，启动只告警不静默改文件，用户选择回滚/继续/忽略）；`PendingFileChange` 负责正常审查与撤回；新写入旧内容统一走 blob，先 blob+fsync 再写 WAL；旧全文/逆补丁只读兼容；撤回冲突不覆盖且不部分提交；旧 V40 的 `old_blob_hash` / `revert_unsupported_reason` 可空列已并入 `V1__init.sql` 基线（仅 DDL，不做数据回填）。
- **blob GC**：存活集合 = 未过期 PENDING 记录的 `oldBlobHash` + pending WAL 的 `oldBlobHash`；记录超过 30 天视为过期；孤儿 blob 有 600s 宽限期防并发误删；启动与会话结束时触发。
- **安全模型（P1-3）**：提示注入边界是软防护，硬边界是审批与工作区作用域；命令风险分类为确定性纯函数、不调用模型；脱敏分为 `redact`（日志/SSE/摘要）与 `redactSecrets`（命令输出保留路径）；保持进程级白名单/Shell 策略/`ProcessSandbox`，不恢复写入隔离；不新增 telemetry。
- **编辑可靠性**：`edit_file`/`edit_files` 支持外部修改检测（mtime/hash）、失败回滚、多文件变更集与原子撤回；大文件流式编辑上限 16MB；单据写入路径统一走工作区 realpath/符号链接校验。

## 6. 历史归档与参考

- 工作日志（每次工作简要记录）：[docs/worklog.md](docs/worklog.md)
- 阶段/主题详细记录：[docs/lessons/](docs/lessons/)
- 整理前 HANDOFF 全文快照：[docs/archive/handoff-pre-2026-12-24.md](docs/archive/handoff-pre-2026-12-24.md)
- 阶段规划与验收：[docs/plans/2026-12-20-general-coding-agent-plan.md](docs/plans/2026-12-20-general-coding-agent-plan.md)
- 测试说明与完整命令：[docs/TESTING.md](docs/TESTING.md)
