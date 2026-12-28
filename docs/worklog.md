# 工作日志（Worklog）

> 用途：用最短篇幅记录每一次工作做了什么、验证结果和遗留问题，防止遗忘。  
> 当前状态与待办见 [HANDOFF](../HANDOFF.md)，详细方案、设计取舍和排障细节见 `docs/lessons/` 与 [HANDOFF 归档](archive/handoff-pre-2026-12-24.md)。  
> 更新规则：每次完成一段工作追加一条，**最新在上**；每条尽量控制在 3–6 行。

## 当前状态速览

- 规划主线 **M0–M4 已完成**，验收项全部勾选；P2 增强项未开始（不阻塞核心）。
- 产品定位更新：全力桌面端 Coding Agent；网页端暂缓；文档知识库 + 向量板块已剥离，保留代码索引。
- 最近验证：截断落盘/回归用例/知识库剥离受影响 20 类 **197 tests / 0 failures / 4 skipped**，`RuntimeEvalGate` 全绿；前端 Vitest **27 文件 / 185 用例通过**、`npm run build` 通过、Playwright 全量 **45 passed / 1 skipped / 0 failed**；2026-12-24 live smoke **3/3 PASS**。
- 工作区锚点提交 `0758492`，截断落盘/回归用例/知识库剥离收尾已提交为 SQLite 迁移前锚点 `f8cc522`；2026-12-27 E2E/上传提示修复已提交为 `4c2cd15`；当前在 `feat/sqlite-migration` 分支，SQLite spike + 全量切换已完成并提交 `94d24cc`。
- 最近后端全量：`mvn test` **1323 tests / 0 failures / 0 errors / 14 skipped**（SQLite 全量切换 + 非 desktop 自动建库目录修复后）。
- 当前版本：`desktop/package.json` **0.1.8**；已产出 `release/installer/LunarGold-Setup-0.1.8.exe`（305.86 MiB，未签名）并完成安装版真实模型/工具/附件/审批/重启恢复验收；`feat/sqlite-migration` 已合并 `master` 并推送 GitHub，CI 修复（Python 3.12 零测试退出码 5、RAG 移除后的 EvalGate 基线）后 Run 42 全绿；待打 tag `v0.1.8`。

---

## 2026-12-27

### SQLite 全量切换（完成，分支 feat/sqlite-migration）

- **迁移基线**：把 spike 候选 `V1__init.sql` 提升为主基线（14 张业务表 + 唯一/索引/级联外键），删除旧 `V2~V40`、`PendingFileChangePrecheckCallback` 与过时的 `V40MigrationScopeTest`。
- **全环境配置**：`application.yml` / 本地 `application-dev.yml` / `application-desktop.yml` 统一 SQLite（`jdbc:sqlite:...?journal_mode=WAL&busy_timeout=5000&foreign_keys=on`、`org.sqlite.JDBC`、`config.SqliteDialect`、池 4/1、Flyway + validate）；`DesktopDataSourceConfig` 与 `DbLifecycleManager` 改为 `<data-dir>/db/lunargold.db`。
- **移除 PostgreSQL**：pom 删除 `postgresql`、`flyway-database-postgresql`、`embedded-postgres` 及 Windows 二进制、`with-pg-runtime` profile；删除 `build-pg-runtime.ps1`；清理 desktop（sidecar/main/diagnostics/updater/real-sse-smoke）、dev/build/e2e/compliance 脚本、docker-compose、.env.example、README/PRIVACY/NOTICE、自述事实中的 PG 残留。
- **测试**：`EmbeddedPgSupport`、`FlywayV18MigrationAcceptanceTest`、spike 测试删除；新增 `FlywaySqliteBaselineAcceptanceTest`；重启恢复/多实例验收与 `DbLifecycleManagerTest` 改临时 SQLite 文件并可离线运行；顺手修复既有 `RunDisconnectHttpAcceptanceTest` callback 参数下标 16→15。
- **复核补漏**：新增 `config/SqliteDataDirectoryInitializer`（`BeanFactoryPostProcessor`，非 desktop 启动前自动创建 SQLite 父目录），解决全新 clone 默认 `./data`/`./build/dev-db` 不存在导致 sqlite-jdbc 启动失败；补 `SqliteDataDirectoryInitializerTest` 4 例，并用打包 jar 以 dev profile + 不存在的嵌套 `DB_PATH` 实机启动验证（自动建目录 + Flyway V1 + Started 15.392s）。
- **验证**：定向 15 tests 通过；全量后端 **1323 tests / 0 failures / 0 errors / 14 skipped**；打包后 desktop profile 实机启动成功（Flyway V1 + validate + `Started AgentkeyApplication in 15.097s`）；desktop JS `node --check` 通过；未跑安装包/真实桌面 SSE/Playwright（前端未改）。
- **0.1.8 打包与安装包验收（2026-12-28）**：bump 0.1.8（`8757939`）；`build-desktop-installer.ps1` 产出 `LunarGold-Setup-0.1.8.exe`（305.86 MiB，含前端/jar/私有 JRE/Node 运行时，jar 内含 sqlite-jdbc + hibernate-community-dialects 且无 PG）；刷新 `SBOM.json`（216 组件，0 PG）并同步 `NOTICE`/`NOTICE.en` 计数；静默安装退出码 0（249 文件/637 MiB），隔离数据目录启动已安装应用成功（SQLite 建库 + WAL、sidecar 12.024s 启动、前端元数据/模型/项目/会话接口与默认项目写入正常），静默卸载退出码 0 且目标目录清空。
- **0.1.8 安装版真实模型/重启验收（2026-12-28）**：删除旧桌面 PG 文件（仅剩 SQLite + WAL）；安装版 4 轮真实模型全部成功（简单对话、read_file 工具、附件上传读取、write_file 审批落盘）；强制结束后诊断卡片“继续启动”恢复，SQLite 数据完整保留（2 会话/8 消息/4 run/42 事件/1 附件/1 审批/1 pending）；revert-run 成功撤回写文件；baseUrl 需带版本前缀（后端不自动补 `/v1`，前端输入提示已明确）、`/api/meta` 版本默认值改为 0.1.8 且桌面侧车注入 `APP_VERSION=app.getVersion()`；未跑签名与自动更新。
- **记录**：`docs/lessons/2026-12-27-sqlite-full-switch.md`。

### SQLite 兼容性 spike（通过，分支 feat/sqlite-migration）

- **范围确认**：用户确认全环境统一 SQLite；桌面端旧 PG 数据可删除，不做数据迁移。
- **验证**：`SqliteCompatibilitySpikeTest` **4 tests / 0 failures / 0 errors**；覆盖 Boot 4.1.2 + Hibernate 7.4.13 + hibernate-community-dialects SQLiteDialect 启动、Flyway SQLite 基线 + validate、WAL/busy_timeout=5000/foreign_keys=ON + 4 连接池并发读写、附件与运行事件 JPA 读写及唯一/FK 约束。
- **兼容性发现**：SQLite 自增主键必须 `INTEGER PRIMARY KEY`；Hibernate 7.4 `equivalentTypes(BIGINT, INTEGER)` 不对称导致 validate 误报，新增 `config.SqliteDialect` 仅把整数族视为等价；移除 `AgentRule.migrated` 与 `AgentRun.cacheReadTokens` 的 `columnDefinition`（默认值由 Flyway 基线负责）。
- **产物**：候选基线 `src/test/resources/db/sqlite-spike/V1__init.sql`、`config/SqliteDialect`、最小测试上下文 `spike/SqliteSpikeApplication`；详见 `docs/lessons/2026-12-27-sqlite-migration-spike.md`。
- **遗留**：全量切换已由后续条目「SQLite 全量切换」完成，本条仅保留 spike 证据。

### 过期 Playwright 用例修复 + 附件上传 accept/提示文案（完成）

- **E2E 修复**：对齐 11 个过期用例到当前 UI——`composer` 改为 3 个下拉且无推理强度入口并断言上传 `accept`/title；`reasoning-effort`×2 改为断言设置页推理卡片隐藏、权限保存持久化、聊天页无推理强度/执行预算且请求 `reasoningEffort=AUTO`；`long-task-progress`×2 改为三点动画+当前动作+停止、`.failed-inline-btn[aria-label="去设置"]`；`execution-summary` 重复计数限定在 `.work-details`；`desktop-sse`×2 先展开折叠时间线再查计划步骤、失败原因改查 `.failed-inline-mark[title]` 与重试按钮；`responsive`×2 侧栏宽度 252px、工作台左边线 1px；删除已下线功能对应的 `task-state-banner.spec.ts` 及前端无用 taskState API/夹具路由。
- **附件上传提示**：`ChatView.vue` 隐藏 file input 增加 `accept=".txt,.md,.jpg,.jpeg,.png,.gif,.bmp,.webp"`；上传按钮 title、拖拽浮层与 `WorkbenchDock.vue` 空态提示补充「支持 txt / md / 图片」，保留 `aria-label="上传文件"`；清理输入框 title / 引用面板 / 设置快捷键里残留的「资料」「推理档位」文案。
- **追加清理**：`ChatMessage.vue` 配置失败「去设置」跳转由 `?tab=model` 修正为有效 tab `?tab=models`（更新单测并让 E2E 断言进入「模型服务」页）；`taskStages.ts` 的 `MAX_TOOL_ROUNDS` 提示改为「已达到工具轮次上限，请拆分任务或缩小修改范围后重试。」并补单测；移除 `ChatView.vue` 切模型时已无对应控件的「当前模型不支持推理强度，已切换为自动」toast。工作台追踪面板的两处「推理强度」文案用于解释内部执行预算与 wire 参数，保留；`types/chat.ts` 的 `REASONING_EFFORT_OPTIONS` 仅未使用死代码，未改动。
- **验证**：`npm run build`（vue-tsc + vite）通过；Vitest 全量 **27 文件 / 185 用例通过**，追加修复后定向 `ChatMessage.test.ts` + `chat.test.ts` **37 用例通过**；Playwright 全量重跑 **46 tests：45 passed / 1 skipped / 0 failed**；检查真实渲染截图（输入区、工作台布局）无异常。
- **记录**：`docs/lessons/2026-12-27-playwright-stale-tests-upload-hint.md`。

---

## 2026-12-24

### 截断落盘修复、回归用例收口与文档知识库剥离（完成）

- **提交锚点**：先提交既有工作区改动 `0758492`（M0–M4 + 文档整理），工作区干净后再开始本轮。
- **Bug 1**：`AgentPolicy` 按工具分级 limit（run_command 8k、搜索/引用/repo_map/MCP 4k）；超过 limit 即落盘，命令输出尾重预览保留报错栈；`ToolResultSpillIntegrationTest` 先复现后修复（4 例）；`WorkspaceFileService` 增加 toolSpillDir 只读白名单（toRealPath + tool-*.txt + 区间读），写/改/删链路拒绝落盘目录；启动清理 7 天前 `tool-*.txt`。
- **Bug 2**：审批测试改为无超时批准/拒绝路径，重启恢复区分历史 TIMEOUT 与无超时 SYSTEM；`LoopGuard.checkFileAccumulation` 尊重 `maxRepeats<=0`；`AgentPolicyTest` 对齐 AUTO/STANDARD；`ExternalRepositorySmokeTest` 缺仓库 assumption 跳过。`RuntimeEvalGate` 的 runtime-max-tool-rounds 恢复 pass，仅剩既有 `completion avg_rounds 1.70→2.00` 基线漂移（未改基线）。
- **RAG 剥离**：删除文档知识库 + 向量板块（Document*/VectorStoreService/EmbeddingService/解析器/实体仓库/DTO/配置/前端 Knowledge 页与 @资料提及/评测脚本与数据），移除 pdfbox/poi/tika 依赖；`CodeIndexService` 保留；聊天附件仅支持 txt/md/图片；`Capability.KNOWLEDGE` 移除；未改 Flyway 迁移。
- **验证**：受影响 20 个测试类 **196 tests / 0 failures / 3 skipped**；`npm run build` 通过。
- **记录**：`docs/lessons/2026-12-24-truncation-spill-tests-rag-removal.md`。
- **收尾（Gemini 复核项）**：清理 `.env.example` / `application-dev.yml` 残留 embedding 配置与 HANDOFF 过期回归命令；`background_command` 纳入 8k 命令类上限与尾重预览；`WorkspaceFileService` 补三处边界（祖先目录删除保护、软链接父目录新建文件、落盘白名单仅限根目录）；用户确认后更新 `runtime-baseline.json` completion `avg_rounds` 1.7→2.0，`RuntimeEvalGate` 全绿；提交为 SQLite 迁移前锚点。

### live benchmark smoke 与启动修复（通过）

- **工作**：启动 desktop profile 后端，加载 `.secrets/live-eval.ps1`，运行 `scripts/run-coding-bench.ps1 -Mode live -Smoke`（deepseek-v4.1-flash-1214，AUTO）。
- **修复 1（启动期）**：`WorkspaceFileService.walService` 加 `@Lazy` 打破与 `FileWriteWalService.workspaceFileService` 的循环依赖；`FileBlobStore(@Value String)` 构造器加 `@Autowired` 解决多构造器无默认构造问题。
- **修复 2（benchmark）**：M3 按设计保留 `.lunargold/wal/*.json` 审计文件，原 benchmark 误判为 `unexpectedChanges`；`run_bench.py` 的 `is_ignored` 支持目录前缀，`manifest.json` 忽略 `.lunargold/wal`；离线 gate 复跑 7/7 PASS。
- **结果**：live smoke **3/3 PASS**（py-pricing-discount / js-inventory-bug / js-config-pkg），verifyPassRate=1.0、statusConsistencyRate=1.0、protectedViolations=0、unexpectedChanges=0，tokens=107,799，总墙钟 42.7s，`baseline gate: PASS common=3 regressions=0 warnings=0`；报告 `eval/coding-bench/reports/coding-bench-20261224-175116.json`。
- **补充**：`WorkspaceFileServiceTest,FileWriteWalServiceTest,FileBlobStoreTest,FileBlobGcServiceTest,BlobChangeSetIntegrationTest,BlobToolRecordTest,ReviewRecordFailureWalWindowTest` 7 类通过；后端已停止，8080 端口已释放。
- **排障提醒**：后端在受限沙箱中无法写 `%APPDATA%\lunargold\blobs`，会误报「保存旧内容快照失败，已拒绝写入」；真实运行需在沙箱外或授权该目录，不是产品缺陷。

### 全量回归（存在既有失败）

- **后端**：`mvn "-Dtest=!ToolApprovalRegistryTest,!ToolApprovalRegistryPersistenceTest" test` 结果 **1322 tests, 3 failures, 0 errors, 31 skipped**。
  - 2 个审批测试类挂起：`ToolApprovalRegistryTest`（历史已知）；`ToolApprovalRegistryPersistenceTest.等待超时写审批表并记录超时来源`（实现已改为无超时等待，旧用例仍按过期自动超时断言）。
  - `RuntimeEvalGate.runtimeQualityAndCostMustNotRegress`：`runtime-max-tool-rounds` 被本地 `LoopGuard.READ_STOP_AT=8` 提前拦截为 `REPEATED_FILE_READ`，旧 runtime 基线仍期望 10 次读后 `MAX_TOOL_ROUNDS`。
  - `AgentPolicyTest.指定推理强度时由强度决定内部执行预算`：旧断言期望 LOW→FAST，当前产品统一默认 AUTO/STANDARD。
  - `ExternalRepositorySmokeTest.fullPipelineOnPetclinic`：依赖本机 `%TEMP%\m6-06-petclinic` 仓库，当前缺失。
- **前端**：`npm run test` 27 个文件 / 185 用例通过；`npm run build` 通过；`E2E_CHANNEL=chrome npx playwright test` 47 个用例：35 通过、1 跳过、11 失败。
  - 11 个 Playwright 失败均为改版后未同步的过期用例：`composer`、`reasoning-effort`×2、`execution-summary`、`long-task-progress`×2、`desktop-sse`×2、`responsive`×2、`task-state-banner`。
- **结论**：未发现 P1-3 引入的新回归；以上均为既有遗留，待后续清理。

---

## 2026-12-22

### M4 / P1-3 安全与权限护栏（完成）

- **工作**：新增 `UntrustedContent`（工具/文件/命令/子任务结果入模型前包裹不可信边界，伪造结束标记转义；system prompt 追加安全规则）；重写 `CommandRisk` 为确定性命令风险分类（串联/管道/Windows/PowerShell/下载执行/外传等），审批预览追加风险原因；新增 `SensitiveDataRedactor`（凭据 + 私有路径，日志/SSE/审批预览/工具摘要完整脱敏，命令输出仅脱敏凭据保留路径）；`CodeIndexService.snapshot` 子目录补 realpath 校验。
- **验证**：32 类后端定向回归退出码 0（新增 `UntrustedContentTest`、`SensitiveDataRedactorTest`、`CommandRiskClassificationTest`，扩展 `ScriptedAgentLoopTest`、`ApprovalGateTest`、`ChatStreamBridgeTest`、`CodeIndexServiceTest`、`CommandServiceTest`）。
- **记录**：`docs/lessons/2026-12-22-p1-3-security-guardrails.md`、[HANDOFF 归档 §19](archive/handoff-pre-2026-12-24.md)。

### M3 第三阶段 + 旧内容快照 blob 化（完成）

- **工作**：80% 压缩阈值与规则优先提取/关键信息校验/token 净节省统计；22 轮 4 文件真实长任务与验证失败重试上限；大文件审查撤回统一；WAL 写前日志、启动检测、回滚/继续/忽略 API + 前端横幅；旧内容快照改为 `%APPDATA%/lunargold/blobs` 内容寻址存储，补 GC（600s 孤儿宽限期）、256MB 熔断、V40 仅 DDL、WAL 延后至 PendingFileChange 落库。
- **验证**：23 类后端定向回归退出码 0；前端构建、Vitest、Blob/WAL 相关 Playwright 用例通过。
- **记录**：`docs/lessons/2026-12-22-m3-phase3-compression-longtask-wal-revert.md`、[HANDOFF 归档 §17–§18](archive/handoff-pre-2026-12-24.md)。

### M3 第二阶段（完成）

- **工作**：多文件变更集/撤回与失败回滚；外部修改 mtime+hash 检测与工具参数提示；LSP 进程内存采样可配置；编辑后诊断/验证注入回归。
- **验证**：15 类后端定向回归退出码 0。
- **记录**：`docs/lessons/2026-12-22-m3-phase2-changeset-revert-rollback.md`、[HANDOFF 归档 §16](archive/handoff-pre-2026-12-24.md)。

---

## 2026-12-20

### M3 第一阶段（完成）

- **工作**：统一 `WorkspaceIgnoreRules` 接入搜索/索引/引用/repo_map/规则加载；索引与搜索时间+内存双预算降级；大文件流式编辑与唯一匹配/行号提示；LSP 未就绪/忙碌快速降级与状态；性能基线 100k 索引/搜索与 5 万行编辑复测。
- **记录**：`docs/lessons/2026-12-20-m3-phase1-large-repo-edit.md`、[HANDOFF 归档 §15](archive/handoff-pre-2026-12-24.md)。

### M2 执行环境与验证体系（完成）

- **工作**：`ProjectEnvironment` 环境探测（Python venv/uv/poetry、Node pnpm/yarn/npm、Java 等）；`unittest` 0 测试保护；超时/截断/环境缺失结构化提示；`BackgroundCommandService` + `background_command` 工具。
- **验证**：真实 Node/Python（含 venv、0 tests）/Java Maven 夹具与真实后台进程清理测试通过。
- **记录**：`docs/lessons/2026-12-20-env-verify-background-m2.md`、[HANDOFF 归档 §14](archive/handoff-pre-2026-12-24.md)。

### M1 通用 LSP（完成）

- **工作**：本地 LSP 核心（多语言常驻复用、超时/崩溃恢复、definition/references/documentSymbol）；内置受控语言服务器目录与按需下载校验；设置页“语言服务”管理；不可用时静默降级到搜索/Java AST/轻量索引。
- **验证**：离线 `LspCoreTest` 14 例、真实 TLS/pyright 验证与浏览器实测通过。
- **记录**：`docs/lessons/2026-12-20-general-lsp-m1.md`、[HANDOFF 归档 §13](archive/handoff-pre-2026-12-24.md)。

### M0 真实仓库 benchmark 与回归门禁（完成）

- **工作**：建立 `eval/coding-bench/`（7 个隔离任务，覆盖 Python/JS/Java 三语言与 5 类任务；smoke 3 题）、固定报告格式与 `baseline.json`；`scripts/run-coding-bench.ps1` 支持 gate / live / update-baseline。
- **基线**：2026-12-20 真实全量 7/7 通过，254,042 tokens，总墙钟 102s，平均 3.71 轮 / 6.14 次工具调用；离线 gate 7/7。
- **记录**：`docs/lessons/2026-12-20-coding-bench-m0.md`、[HANDOFF 归档 §11](archive/handoff-pre-2026-12-24.md)。

---

## 更早工作

2026-12-19 及之前的上下文读取/压缩、工具面治理、成本与延迟等记录见 `docs/lessons/` 其余文档及 [HANDOFF 归档](archive/handoff-pre-2026-12-24.md)对应章节。

## 待办 / 下一步

- 清理全量回归遗留：两个审批测试类挂起、`RuntimeEvalGate` 与 `REPEATED_FILE_READ` 基线/用例漂移、`AgentPolicyTest` 旧断言、Petclinic 环境依赖、11 个过期 Playwright 用例。
- 视需要评估 P2 增强项：MCP 工具生态与子智能体协作质量、联网质量与配额、可选静态检查、IDE 式 hover/补全/格式化。
- 视需要跑 live benchmark 全量 7 题（不要随意加 `-UpdateBaseline`），并整理提交当前工作区改动。
