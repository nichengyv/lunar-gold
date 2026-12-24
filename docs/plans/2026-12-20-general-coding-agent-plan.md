# 金月通用 coding agent 能力补齐规划

> 日期：2026-12-20
> 定位：**通用 coding agent**，不设产品侧重点（原「仓库级重构 / 遗留迁移」侧重点已取消）。
> 关联：[决策记录](../decisions-remediation-and-positioning.md)、[HANDOFF](../../HANDOFF.md)。

## 1. 目标与验收口径

目标不是补某一个单点功能，而是让金月能在**任意主流技术栈的真实仓库**中稳定完成：

> 理解代码 → 制定计划 → 修改/创建文件 → 执行命令与测试 → 读取失败信息并修复 → 验证通过 → 安全交付。

验收看真实任务结果，不看功能数量：

- 真实仓库任务通过率（修复 bug、跨文件重构、新增功能、测试失败自愈、依赖/配置变更）；
- 完成状态与自动验证一致率（`COMPLETED / VERIFY_PASSED`，不出现「测试已通过却 UNVERIFIED」或「0 测试却通过」）；
- 长任务稳定性：压缩后不丢关键上下文、计划可收口、不陷入循环；
- 轮次、工具调用数、token/耗时与成本可观测；
- 不误改无关文件，变更可审查、可按轮撤回。

## 2. 当前基线（已具备，不重复建设）

- **推理与执行闭环**：ReAct、轻量计划、`update_plan`、LoopGuard、子智能体、上下文分层压缩（76k 长任务已验证：16 次压缩、摘要 5 次、L3 淘汰 0）。
- **代码工具**：`read_file`（支持行区间）、`find_files`、`search_files`、`find_references`、`repo_map`、`edit_file` / `edit_files`、`write_file`、`delete_file`、`run_command`、`probe_toolchain`、`ask_user_question`、联网搜索/抓取、MCP。
- **验证与诊断**：`.lunargold/verify.json`、`VerifyCommandDetector`（Maven/Gradle/npm/Go/Cargo/tsc/Python）、Javac/LSP 诊断、完成状态判定、工作区规则文件加载（`.lunargold/rules`、`.cursor/rules`、`AGENTS.md`、`CLAUDE.md` 等）。
- **工程护栏**：审批、作用域校验、变更集、按轮撤回；文件写入隔离已按产品决定移除，保留进程级防护。
- **已有真实证据**：3 个隔离夹具任务全部独立复验通过（bug 修复、跨文件重命名、失败日志自修复）；只读 16 文件长任务通过；Python 项目自动验证已从 `UNVERIFIED` 修复为 `VERIFY_PASSED`。

## 3. 能力短板与补齐清单

### P0-1 真实仓库 benchmark 与回归门禁（最高优先）

**问题**：当前验证主要是离线单测 + 自造小夹具 + 少量只读任务，无法证明在真实中型仓库、跨语言构建和多轮改代码场景下稳定。

**要补的能力**：
- 建立 6~10 个可重复的端到端任务，覆盖：bug 修复并跑测试、跨文件重命名/重构、新增小功能、测试失败自修复、依赖/配置改动、长会话多文件修改；
- 每个任务明确：初始失败现象、允许修改范围、验收命令、禁止项（如不得修改测试）；
- 记录指标：任务通过率、验证通过率、轮次、工具调用、prompt/completion tokens、耗时、计划完成率、L3 淘汰/上下文丢失、误改文件数；
- 输出固定报告，作为关键改动的回归门禁；发版前跑 smoke 子集，避免每次改动消耗大量模型调用。

**验收**：
- [x] 仓库内有一键可复跑的 benchmark 清单与结果报告格式；
- [x] 至少覆盖 3 种语言/技术栈、5 类任务；
- [x] 任意 P0/P1 改动后能对比基线，确认无回归。

**M0 已落地（2026-12-20）**：
- 位置：`eval/coding-bench/`，含 `manifest.json`、`fixtures/<id>/`、`gold/<id>/`、`run_bench.py`、`baseline.json`；报告输出到 `eval/coding-bench/reports/`（已 gitignore）。
- 清单：7 个隔离端到端任务，覆盖 Python / JavaScript(Node) / Java 三种语言，bug-fix、refactor、test-failure-repair、feature、config-dependency 五类任务；smoke 子集 3 个（`py-pricing-discount`、`js-inventory-bug`、`js-config-pkg`）。
- 判定：`gate` 离线校验夹具初始状态、gold overlay、受保护文件与 `verify.json` 一致性（0 模型成本）；`live` 通过本地后端真实模型运行，每任务独立执行验证命令并检查受保护文件未改、期望工件/删除/文本满足、无多余文件变更；同时记录轮次、工具调用、工具失败、token、耗时、计划完成率、压缩次数、审批数、产品完成状态与一致率。
- 回归门禁：`live` 默认对比 `baseline.json`；基线通过任务本次失败或新增任务失败记为硬回归（退出码非 0），可比任务 token 增长 >25% 或模型耗时增长 >50% 仅告警；`--update-baseline` 仅在 7/7 全通过时写基线。
- 真实基线（2026-12-20，deepseek-v4.1-flash-1214，AUTO）：**7/7 通过**，验证通过率 100%，状态一致率 100%，受保护文件违规 0，多余变更 0；合计 254,042 tokens，中位 38,957 tokens/任务，总墙钟 102 秒，平均 3.71 轮 / 6.14 次工具调用。
- 一键入口：`scripts/run-coding-bench.ps1`（`-Mode gate` 默认 / `-Mode live -Smoke` / `-Mode live -UpdateBaseline`）。

### P0-2 通用代码语义理解（LSP 与离线索引）

**问题**：现有 `LspDiagnosticsProvider` 只做诊断、单语言服务器全局配置、每次批次临时启停；非 Java 的 `find_references` 基本是文本近似；`repo_map` 符号抽取较轻量。复杂引用、重导出、别名导入、跨模块重构可能漏改。

**最终方案（2026-12-20 定稿）**：

- **架构路线：本地 LSP 核心（A）**。恢复并完善本地 LSP 客户端与语言服务器进程管理，语言服务器作为外部进程通过 LSP 协议（stdio JSON-RPC）直连；**不把 MCP 作为 LSP 传输层**，也不把原始 LSP MCP 工具全部暴露给模型。LSP 仍是可选增强，未配置/探测不到/启动失败自动降级到搜索、Java AST、轻量索引。
- **分发方式：内置受控目录 + 按需安装（B）**。不做插件市场，不把全部语言服务器二进制硬塞进安装包；内置静态语言服务器目录与预设，首批支持 **TypeScript/JavaScript、Python、Java、Go、Rust**。启动或首次需要时探测 PATH、常见目录和项目本地，已有服务器直接用；缺失时从固定官方源按需下载到应用数据目录（固定版本、SHA-256 校验、后台进度、可取消/卸载）。
- **用户感知：设置页管理**。设置中新增“语言服务 / LSP”管理页，展示各语言状态（已检测到 / 已安装 / 未安装 / 运行异常）、版本、路径与来源，支持启用/禁用、安装/更新/卸载、重新探测，以及自定义命令/参数/扩展名覆盖。**不在启动时弹窗提示安装**；主界面保持干净，LSP 缺失时静默降级，仅在工具结果里简短说明。
- **其他语言与安全边界**：目录外语言先支持手动填写自定义命令；不读取仓库内命令配置，不执行仓库指定的程序；不默认让模型自由上网搜索并安装来路不明的包，后续如做“查找候选”必须展示官方来源、版本、校验值与安装命令并由用户确认后执行。

**要补的能力**：
- **本地 LSP 核心**：多语言配置/预设、同工作区常驻复用、超时/崩溃恢复、`documentSymbol` / `definition` / `references`、紧凑的 LSP 工具输出；
- **工具与诊断接入**：`find_references` 优先 LSP references（不可用/失败/空结果/截断显式降级并说明）、`repo_map` 优先 `documentSymbol`、变更诊断复用连接；不按语言写专属智能体逻辑；
- **内置受控目录与安装器**：静态目录记录每个语言服务器的官方来源、安装方式（npm 包或官方归档）、固定版本、平台、校验值、启动命令与扩展名/语言 ID；复用内置 Node/npm 管理 TS/JS、Python 等 npm 类服务器，独立二进制（jdtls、gopls、rust-analyzer 等）按平台下载校验；安装前检测 JDK/Go/Rust 等项目运行时依赖；
- **设置页管理界面**：语言服务器状态、安装/卸载/更新、重新探测、自定义配置覆盖，与现有设置页风格一致；
- **降级与可解释**：LSP 不可用时行为与原有搜索、Java AST、轻量索引一致，不中断 ReAct。

**验收（M1 已完成，2026-12-20）**：
- [x] 本地 LSP 核心恢复：多语言配置、常驻复用、超时/崩溃恢复、`documentSymbol`/`definition`/`references` 均有离线 fake server 测试；
- [x] `find_references`、`repo_map`、诊断恢复 LSP 优先接入，LSP 失败/为空时显式降级且不静默漏报；
- [x] 内置受控目录覆盖 TS/JS、Python、Java、Go、Rust，支持自动探测已有服务器；
- [x] 缺失服务器时可按需下载到应用数据目录，校验哈希、显示进度、可取消与卸载（至少 npm 类服务器先跑通）；
- [x] 设置页“语言服务 / LSP”管理页可查看状态、启用/禁用、安装/卸载、重新探测和自定义命令覆盖；
- [x] 启动不弹安装提示，未安装/启动失败时自动降级不中断 ReAct；
- [x] 至少用真实 TypeScript/JavaScript（及 Python）语言服务器完成一次真实工程冷启动与引用/诊断调用验证。

**当前进展与状态（2026-12-20）**：
- 已按最终方案（本地 LSP 核心 + 内置受控目录/按需安装 + 设置页管理）完成 M1：
  - 本地 LSP 核心 `com.capsule.agentkey.lsp`：stdio JSON-RPC（Content-Length 帧、反向请求应答）、按工作区+服务器常驻复用与 LRU、初始化/请求超时、崩溃重建、`documentSymbol`/`definition`/`references`、`publishDiagnostics` 等待；离线 `FakeLspServer` + `LspCoreTest` 14 例覆盖初始化、复用、多工作区、多语言路由、LRU、崩溃/超时恢复、反向请求、诊断、工具集成、自动降级、安装校验/取消。
  - 工具与诊断：`CodeReferenceService` / `FindReferencesTool` LSP 优先并在空结果/失败/无服务器时显式降级（结果附 `note`，工具输出打印说明）；`RepoMapService` 优先 `documentSymbol` 并保留缓存、条数与字符预算、降级 footer；`agent.diagnostics.provider` 默认 `auto`（LSP 优先；Java 无可用服务器或初始化失败回退 javac；其余显式 unavailable），旧 `agent.diagnostics.lsp.command` 保留为兼容兜底。
  - 目录与安装器：`LspServerCatalog` 内置 TS/JS（`typescript-language-server@6.1.0` + `typescript@6.0.3`）、Python（`pyright@1.1.414`）、Java（jdtls）、Go（gopls）、Rust（rust-analyzer）；npm 类走固定版本+固定包 SHA-256 校验（下载 tarball 校验后本地 npm 安装，`--ignore-scripts`），支持进度、取消、临时目录清理、staging 切换与失败回滚旧版本、卸载；手工类仅自动探测 PATH/常见目录/项目本地或自定义命令，不伪造下载地址。
  - 设置页与 API：`/api/settings/lsp`（状态、重新探测、启停、自定义 command/args/extensions、安装/任务查询/取消、卸载）+ 前端设置“语言服务”页；桌面端默认安装目录为 `<desktop-data>/lsp`（`agent.lsp.data-dir` 可覆盖），不读取仓库内命令配置、不执行仓库指定程序；启动不弹提示。
  - 真实服务器验证：`LspRealServerLiveTest`（`-Dlsp.live=true`）通过安装器真实安装 `typescript-language-server@6.1.0` 与 `pyright@1.1.414`：TS 冷启动+引用 1.7s、诊断（TS2345）、definition/documentSymbol/find_references/repo_map/diagnostics provider 全部通过；pyright 冷启动+诊断 1.0s、引用/符号通过。
  - 浏览器实测：设置“语言服务”页安装 TS（进度/成功 toast/版本/命令）、启停、重新探测、自定义命令错误与清除、卸载确认全部通过。
- 保留的 MCP 路线成果：工作区 Root 注入（`McpToolBridge` / `McpServerRuntime` / `StdioMcpClientFactory` roots 能力）、system【当前工作区】绝对路径和 `tool-mcp` 提示，继续服务其他 MCP 工具；不把 MCP 作为 LSP 传输。
- 限制与后续：pull diagnostics 未实现（仅 `publishDiagnostics`）；目录外语言通过自定义命令/扩展名与内置语言 ID 回退支持；M1 过程记录见 `docs/lessons/2026-12-20-general-lsp-m1.md`。下一步进入 M2。

### P0-3 执行环境与验证体系泛化

**问题**：验证命令仍偏固定；Python 使用系统 `python`，不识别 `.venv`/poetry/uv；`unittest discover` 发现 0 个测试时退出码为 0 可能造成假验证通过；缺少后台进程/开发服务器管理。

**要补的能力**：
- **项目环境探测**：识别项目虚拟环境/解释器（如 `.venv`、venv）、包管理器（npm/pnpm/yarn 等按配置/锁文件）、常见构建包装器；探测结果只用于生成固定白名单命令，不执行不可信脚本；
- **验证正确性**：
  - Python 适配器优先使用项目解释器；支持 pytest 配置与依赖声明识别；无 pytest 标记时 `unittest` 输出 0 tests 应判为未验证/失败而非通过；
  - 支持多步验证（如 build/typecheck → test），保留 `.lunargold/verify.json` 覆盖优先级；
- **后台命令管理**：支持启动/查询/停止长驻进程（开发服务器、watch、交互式命令），读取增量日志，结束时清理子进程与端口占用；
- **失败可恢复**：命令超时、输出截断、环境缺失给出结构化提示，便于模型自行修复。

**验收（M2 已完成，2026-12-20）**：
- [x] 单测覆盖各语言探测优先级、0 测试保护、虚拟环境命令选择、超时与降级；
- [x] 真实夹具验证：无 verify 配置的 Python/Node/Java 项目能正确选择命令并得到准确完成状态；
- [x] 后台进程启动后可读日志、可停止，不遗留僵尸进程。

**当前进展与状态（2026-12-20）**：
- 项目环境探测：新增 `ProjectEnvironment`（只读、不执行项目脚本）。Python 按 `.venv`/`venv`/`env` 项目解释器 → `uv.lock`（`uv run python`）→ `poetry.lock`+`[tool.poetry]`（`poetry run python`）→ 系统 `python`；Node 按 `pnpm-lock.yaml`/`yarn.lock`/`package-lock.json` 选择 `pnpm`/`yarn`/`npm`；识别 `mvnw`/`gradlew` 包装器但不自动执行工作区脚本，仅在失败提示中说明。`probe_toolchain` 新增“项目环境”摘要。
- 验证命令泛化（`VerifyCommandDetector` / `CommandService` / `VerifyService`）：npm 项目支持多步验证（有 `typecheck` 先 `typecheck` 否则 `build`，随后 `test`；仅限固定脚本名，不执行任意脚本）；Python 支持 `pytest.ini`/`conftest.py`/`pyproject.toml`/`setup.cfg`/`Pipfile` 与 `requirements*.txt` 中 pytest 依赖识别；`CommandService` 严格允许 `.venv`/`venv`/`env` 下固定 python 解释器路径并白名单补充 `poetry`、`uv`，其余工作区相对脚本仍拒绝；`.lunargold/verify.json` 覆盖优先级不变。
- 验证正确性与失败可恢复：`VerifyResult.CommandOutcome` 新增 `truncated`、`issue` 与 `failed()`（兼容旧构造）；`VerifyService` 识别 unittest 输出 `Ran 0 tests` / `NO TESTS RAN`（退出码 0 也判 FAILED）并写入指纹；`formatForPrompt` 对 0 测试、超时、输出截断给出结构化修复提示；可执行程序缺失/白名单错误时补充项目环境探测、构建包装器说明与处理建议。
- 后台命令管理：新增 `BackgroundCommandService` 与 `background_command` 工具（`start`/`logs`/`status`/`list`/`input`/`stop`）；有界环形缓冲 + 逻辑偏移增量读取、stdin 输入、端口探测、自然退出状态；`stop`/超过 30 分钟自动回收/应用 `@PreDestroy` 时强制终止整棵进程树并关闭沙箱句柄释放端口；每工作区上限 8、全局 16，已结束任务保留 10 分钟日志。审批：`start`/`input`/`stop` 需 EXECUTE，`logs`/`status`/`list` 免审批；`terminal-v1` 提示词与哈希已同步。
- 测试与真实证据：
  - `VerifyCommandDetectorTest`（21 例）覆盖语言/包管理器/虚拟环境/uv/poetry/multi-step/requirements pytest/包装器不执行；`VerifyServiceTest`（24 例）覆盖 0 测试保护、超时与截断提示、环境缺失结构化建议、多步探测、venv 命令。
  - `RealFixtureVerifyIntegrationTest`（5 例，真实工具链）：Node 项目自动 `npm run typecheck`→`npm run test` PASSED；Python unittest PASSED；真实 `python -m venv` 项目使用 `.venv\Scripts\python.exe` PASSED；无 TestCase 的 Python 项目真实输出 `Ran 0 tests` 且退出码 0 被判 FAILED；Java Maven 项目自动 `mvn -B -q -DskipTests compile` PASSED 并产出 `target/classes/demo`。
  - `BackgroundCommandServiceTest`（5 例，真实 Node 服务夹具）：启动/增量日志/交互输入/端口探测；`stop` 后父子进程退出、端口释放且日志可读；工作区隔离、自然退出 exitCode=0；`shutdown` 全部回收；有界缓冲偏移与端口提取。
  - `BackgroundCommandToolTest`（7 例）动作分发、参数映射、提示与审批分类；定向回归 15 个测试类（验证/命令/工具/提示词/ReAct 验证集成等）通过，`PromptCatalogTest` 哈希校验通过。
- 限制与后续：后台任务仅宿主进程模式（不走 Docker 容器）、仅存活于当前后端进程，重启不保留；构建包装器（mvnw/gradlew）出于“不执行工作区脚本”约束不自动运行；未新增前端管理页。过程记录见 `docs/lessons/2026-12-20-env-verify-background-m2.md`。下一步进入 M3。

### P1-1 编辑可靠性与大仓库性能

**问题**：`oldText/newText` 编辑对中小文件可靠，但大文件局部修改、模糊上下文、多文件一致性修改、外部并发修改、超大仓库检索/索引（含 LSP 与 ignore 协同）、内存预算尚未系统压测。

**要补的能力**：
- **编辑可靠性**：
  - 大文件按行区间读取/编辑与失败回退；编辑前检查唯一匹配/上下文不足/多处匹配，给出可操作提示（扩大 `oldText` 或显式 `replaceAll`）；失败不破坏原文件。
  - **外部修改/并发编辑检测**：编辑前校验目标文件 mtime + hash（基于最近读取快照或工具参数 `expectedHash`/`expectedMtime`）；发现外部修改时返回冲突并要求重新读取、重新定位；无法安全定位时提示用户“文件已被外部修改”，不强行写入；补齐“读取 → 外部改动 → 编辑”“写入窗口冲突”测试。
  - 多文件修改保持变更集、可撤回与冲突检测（复用并增强 `PendingFileChange` / `ChangeSetService`）。
  - 编辑后自动触发诊断/验证，结果注入下一轮上下文（保持现有能力并纳入回归）。
- **统一 ignore 与内存/时间双预算**：
  - 抽出唯一 ignore 规则源（覆盖 `.git`、`.idea`、`.gradle`、`.mvn`、`node_modules`、`.venv`/`venv`、`target`/`build`/`dist`/`out`、`.next`/`.nuxt`、`coverage`、`__pycache__`、`.tmp`、锁文件、二进制/大资源；验证命令探测读取锁文件不受此过滤影响）；搜索、索引、引用候选、`repo_map`、规则加载共用同一份规则，消除 `WorkspaceFileService`/`CodeIndexService`/`CodeReferenceService`/`RepositoryOnboardingService` 等处的重复列表。
  - 索引分片/增量缓存（mtime+size/hash），不一次性全量载入；同时设**时间预算与内存预算**，内存超阈值时降级为当前模块/目录索引并提示，不 OOM、不卡死。
- **LSP 与大仓库协同（best-effort，不承诺协议外能力）**：
  - 暴露语言服务器状态（初始化中/就绪/忙碌/异常）；服务器支持 `$/progress` 或非标准索引进度时 best-effort 展示，不阻塞对话、搜索等其他操作。
  - `find_references` / `repo_map` / 诊断在 LSP 未就绪或忙碌时**不等待索引完成**；加总时间预算与候选/文件上限，超预算立即降级轻量索引/grep/Java AST 并显式说明（保留现有 `note`/footer 语义）；冷启动重试有界。
  - 我方发起的候选文件、`repo_map` 文件与诊断文件列表共用统一 ignore 规则，不把 `node_modules`/`.venv` 等交给 LSP；对 pyright/jdtls/tsserver 等可通过 `initializationOptions`/`workspace/configuration` 传入排除配置的尽力传入同一份规则，并明确第三方服务器是否遵守不受我们完全控制。
  - **LSP 进程内存监控作为可配置增强**（跨平台 best-effort 采样，阈值可配；超阈值提示或重启连接，不影响主链路），单测通过采样适配器/假实现验证，放在第二阶段实现。

**验收（先测现状基线再锁定阈值）**：
- [x] 大文件（5 万行）与小片段编辑准确、**不把全文回传给模型**，后端单次编辑内存增量不超过首测基线锁定的上限（候选 64MB，以实测为准）；
- [x] 10 万文件夹具首次索引耗时与增量索引耗时不超过基线报告锁定上限（性能 profile，不放入默认单测）；搜索/索引/引用在时间与内存双预算内完成，超内存阈值自动降级且不崩溃、不遗漏应扫描内容；
- [x] 统一 ignore 规则有单测覆盖 `.git`、`node_modules`、`.venv`、构建产物、锁文件、二进制资源，并确认各入口共用同一规则源；
- [x] 编辑失败/冲突不破坏原文件、可撤回；外部修改检测用例（读取后外部修改、写入时冲突）通过；
- [x] LSP 未就绪/忙碌时 `find_references`/`repo_map` 在总时间预算内降级返回并说明原因，不阻塞其他操作；状态可见（支持进度的服务器 best-effort 展示，否则至少显示初始化中/就绪/忙碌）；
- [x] 编辑后诊断/验证结果注入下一轮上下文保持有效并有回归用例。

**M3 第一阶段进展（2026-12-20，离线可验证部分已完成）**：
- 已完成性能基线并锁定阈值：100k 文件首次索引 19.5s→16.3s（≤30s）、增量 1.06s→0.95s（≤5s）、全仓搜索 386s→51.6s（≤60s）；5 万行文件编辑 89ms、单次分配 10.1MB（≤64MB）；详见 [M3 第一阶段记录](../lessons/2026-12-20-m3-phase1-large-repo-edit.md)。
- 统一忽略规则源 `WorkspaceIgnoreRules` 已接入搜索/索引/引用/repo_map/规则加载/目录浏览/清单扫描，验证命令探测仍读锁文件。
- 索引与搜索时间+内存双预算降级（`stopReason` + repo_map footer + 工具提示），LSP 初始化/忙碌快速降级与 `runtimeState/runtimeLabel/progress` 状态字段已落地。
- 单文件 `edit_file` 流式编辑与唯一匹配检查完成（多处匹配拒绝并给行号/replaceAll 提示）；`edit_files` 批量大文件、外部修改检测、LSP 内存采样留待第二阶段，压缩策略/真实长任务/WAL 留待第三阶段。
- 定向回归 16 个测试类通过（`WorkspaceFileServiceTest`、`WorkspaceIgnoreRulesTest`、`CodeIndexServiceTest`、`RepoMapServiceTest`、`LspCoreTest`、`CodeReferenceServiceTest` 等）。

**M3 第二阶段进展（2026-12-22，多文件变更集/撤回/失败回滚/外部修改检测/LSP 内存采样已完成）**：
- 外部修改检测：`WorkspaceFileService` 维护最近读取/写入快照（size+mtime+SHA-256），`edit_file`/`edit_files` 支持 `expectedHash`/`expectedMtime` 并在提交前复核；读取→外部修改→编辑、写入窗口并发修改、批量外部修改整批拒绝均有用例；详见 [M3 第二阶段记录](../lessons/2026-12-22-m3-phase2-changeset-revert-rollback.md)。
- 失败回滚与撤回原子化：`edit_files` 流式链 + 备份/恢复（含 mtime）与临时文件清理；`ChangeSetService` 虚拟状态模拟校验后整批撤回，冲突不部分撤回，提交中途失败回滚已改文件并保持 PENDING；多文件变更集成功/冲突/中途失败用例通过。
- LSP 内存采样：`LspMemoryProbe` 跨平台 best-effort 采样，`agent.lsp.memory-limit-mb`（默认 512，0 关闭）与 `memory-sample-interval-ms` 可配，超阈值重启连接；假探针单测覆盖。
- 编辑后诊断/验证注入回归：`ReActDiagnosticsIntegrationTest`、`ReActVerifyIntegrationTest` 等 15 个测试类回归退出码 0。
- 已知限制：>512KB 大文件编辑仍仅片段 diff、不落 `PendingFileChange` 全文，大文件撤回与压缩/WAL 一起留待后续评估；`ToolApprovalRegistryTest` 单独运行时出现无关 `await` 长等待，未纳入本次回归。

**M3 第三阶段进展（2026-12-22，压缩/20 轮真实长任务/大文件逆补丁/WAL 已完成）**：
- 压缩：触发线调整到模型窗口 80%（`trigger-ratio` 可配，受可用预算封顶），新增 `ContextKeyInfo` 规则优先提取（文件/最近编辑/决策/未完成步骤/验证状态），规则足够时摘要 token 成本为 0；模型摘要缺失项用规则补齐；记录摘要输入/输出/净节省与关键信息保留数，并透出 SSE/Run 事件；详见 [M3 第三阶段记录](../lessons/2026-12-22-m3-phase3-compression-longtask-wal-revert.md)。
- 长任务与验证重试：`ReActLongTaskCompressionIntegrationTest` 真实施工 22 轮跨 4 文件读写改 + 多次压缩 + 前两次验证失败后通过，终态 `COMPLETED / VERIFY_PASSED`，规则摘要 `keyInfoRetained == keyInfoTotal`、净节省为正；验证失败达到重试上限（含裸源码兜底默认 3 次尝试）以 `VERIFY_RETRY_EXHAUSTED` 停止并说明原因，不再无限重试。
- 大文件逆补丁：`PendingFileChange` 新增 oldHash/newHash/inversePatch（V39 新迁移，不改既有迁移）；>512KB 的 `edit_file`/`edit_files` 落逆补丁记录，与审查/撤回统一走 `ChangeSetService`；撤回逐步 hash 校验、外部改动冲突不覆盖、中途失败备份恢复。
- WAL 崩溃恢复：写入前落 `<workspace>/.lunargold/wal/`（changeSetId、路径、旧/新 hash、旧内容备份、状态），写入完成标记；启动检测只告警不静默改文件；提供 `GET /api/file-wal/pending` 与 `POST /api/file-wal/{id}/resolve`（回滚/继续/忽略）及前端置顶恢复横幅，Playwright 浏览器实测通过，含崩溃模拟与冲突用例。
- 取消/超时清理：新增取消后整棵进程树终止、工具执行中途取消立即收尾并清空线程上下文的回归；定向回归 14 个后端测试类退出码 0，前端构建与 WAL e2e 通过。
- Blob 化续作（2026-12-22）：新增 `FileBlobStore` 把旧内容快照放应用数据目录（`%APPDATA%/lunargold/blobs`，workspace 路径 hash 分目录 + SHA-256 前两位分桶，fsync 原子落盘，不落工作区）；`PendingFileChange` 新增 `oldBlobHash`/`revertUnsupportedReason`（V40 仅可空列 DDL，不写数据回填，`V40MigrationScopeTest` 锁定）；新写入 100% 走 blob，先 blob 再 WAL 携带 oldBlobHash，且工具延后到 `PendingFileChange` 落库成功才完成 WAL，落库失败/崩溃保持 PENDING 可恢复；>256MB 熔断标记不支持撤销并在审查卡片提示、禁用撤回；旧全文/逆补丁只读兼容且可与 blob 链式混合撤回；`FileBlobGcService` 在启动 WAL 检测与会话结束时清理无引用/过期快照，并加 600 秒新建无引用宽限期防并发误删；新增 blob 存储/GC/撤回/工具/命令副作用/窗口回归单测与前端提示测试，23 类后端定向回归 + 前端构建/vitest/Playwright e2e 通过。

### P1-2 长任务稳定性与恢复

**问题**：压缩根因已修，但只验证了只读长任务；多轮编辑、测试失败循环、长计划、上下文压缩保真与 token 开销、中断恢复及金月自身崩溃后的 WAL 恢复尚未充分验证。

**要补的能力**：
- **上下文压缩策略明确化**：
  - 触发阈值对齐模型窗口的 **80%**（以真实 usage 锚点为准，保持可配置；先核对现有 soft/hard 阈值配置再落地，不硬编码）；保留现有确定性裁剪/清理/淘汰与摘要缓存机制。
  - 压缩优先用**规则提取**（涉及文件路径、技术决策关键词、未完成步骤/计划、最近编辑、验证状态），规则不足时再用模型总结；压缩后对关键信息清单做可校验检查，缺失时补充规则提取，不重读全文。
  - 记录每次压缩的摘要调用 token 与净节省，避免频繁压缩导致成本反升。
- **真实长任务验证**：跨多文件、多轮修改、多轮压缩（含 20 轮对话场景）、验证失败重试的真实任务；压缩后保留文件清单、关键决策、未完成步骤、最近编辑；计划收口、LoopGuard、验证失败重试上限协同（达到上限停止并说明原因，不无限重试）。
- **资源清理与状态恢复**：取消、超时、Provider 超长重试、异常退出后的子进程/锁/状态清理。
- **崩溃恢复（WAL）**：
  - 编辑操作写入前先落 WAL（变更集 id、路径、旧/新 hash、旧内容备份、意图状态），写入完成后再标记；写前日志不替代现有变更集持久化。
  - 启动时检测未完成的 WAL/变更集；发现时提示用户选择 **回滚 / 继续 / 忽略**，不静默处理；提供对应 API/UI 并做浏览器实测；支持故障注入测试模拟写入中崩溃。
- 长会话进度反馈与用户可理解的提示。

**验收**：
- [x] 至少一个跨多文件、多轮压缩（≥20 轮或等价场景）、含验证失败重试的真实任务通过；
- [x] 20 轮对话触发压缩后，关键信息（文件路径、技术决策关键词、未完成步骤）保留率 ≥95%；压缩调用 token 有统计，不出现连续压缩导致净 token 反升；
- [x] 压缩后不出现已读文件大面积重读或计划状态丢失；验证失败重试达到上限后停止并给出原因；
- [x] 取消、超时、异常退出、强制中断后无残留子进程/锁/未清理状态；
- [x] WAL 恢复的“回滚 / 继续 / 忽略”三种路径均有测试（含崩溃注入或仿真），UI 经浏览器验证，不静默修改用户文件。

**M3 分阶段执行（2026-12-20 补充定稿）**：
- **第一阶段（离线可验证）**：统一 ignore 规则源并接入搜索/索引/引用/`repo_map`/规则加载；索引分片/增量缓存与时间+内存双预算降级；大文件按行区间编辑与唯一匹配/失败提示加固、不整文件回传；性能基线测量（10 万文件索引、5 万行文件编辑）先出基线数据；LSP 总时间预算与未就绪/忙碌快速降级。
- **第二阶段（需构造多文件场景）**：多文件变更集/撤回与失败回滚验证；外部修改检测（mtime+hash、冲突提示、外部改动模拟测试）；LSP 进程内存采样可配置增强；编辑后诊断/验证注入回归。
- **第三阶段（需真实长任务/崩溃场景，单测不足必须真实跑通）**：80% 压缩阈值校准、规则优先提取、关键信息保全校验与压缩 token 开销统计；20 轮多文件多轮修改/验证失败重试真实任务；WAL 写前日志、启动检测与“回滚/继续/忽略” API + UI（浏览器实测）；崩溃/中断恢复验证。
- **阶段门禁**：每阶段需单元测试 + 对应真实夹具/浏览器/性能基线报告；性能阈值以首测基线为准写入报告并纳入后续回归对比，不凭感觉拍数字；第三阶段必须真实任务跑通才算完成。

### P1-3 安全与权限护栏

**问题**：通用 agent 面对不可信仓库文件、网页内容、复杂命令，提示注入和误操作风险高于只读评测。

**要补的能力**：
- 明确区分系统指令与仓库/网页等不可信内容，防止读取内容诱导越权或执行危险命令；
- 命令风险分类、审批策略与输出摘要；敏感信息（token/key/私有路径）日志脱敏；
- 路径作用域、工作区越界校验、符号链接防护保持全覆盖；
- 在用户已选择不恢复文件写入隔离的前提下，补齐策略级与进程级防护。

**验收**：
- [x] 安全单测覆盖提示注入、路径越界、危险命令审批、敏感信息脱敏；
- [x] 正常 coding 任务的审批打扰不增加，危险操作不静默执行。

**P1-3 进展（2026-12-22，已完成）**：
- 提示注入：新增 `UntrustedContent`，工具/文件/命令/MCP/子任务结果回灌模型前统一包裹「不可信数据开始/结束」边界，正文伪造结束标记会转义；`ReActAgentService.buildMessages` 向所有场景 system prompt 追加安全边界规则，repo_map 注入声明为不可信项目内容；`ScriptedAgentLoopTest` 增加端到端回归（系统规则 + 边界 + 伪造标记转义）。
- 命令风险与审批：重写 `CommandRisk` 为确定性纯函数（`Assessment/analyze`），按顶层 `&& || ; |` 换行拆段，剥离环境变量/sudo 与 `cmd /c`、`sh -c`、PowerShell 包装，识别递归删除、破坏性 Git、数据库清空、根目录权限修改、下载即执行、网络外传、编码 PowerShell、系统控制等；自动档下危险命令需审批、`mvn test`/`git status` 等普通命令保持放行；审批卡片 note 追加风险原因且保留命令原文，普通命令不增加提示；`ApprovalGateTest` 与 `ScriptedAgentLoopTest` 覆盖。
- 脱敏：新增 `SensitiveDataRedactor`（Bearer/供应商 token/JSON 与 KV 密码/Windows 与 POSIX 私有路径）；`redact` 用于日志、SSE 工具事件/审批预览/变更 diff 与工具摘要，`redactSecrets` 用于同步/后台命令输出以保留工作区路径（避免破坏编译/报错定位）；`ChatStreamBridge`、`AgentOrchestrator`、`CommandService`、`BackgroundCommandService`、`RunCommandTool` 已接入并有单测/集成回归。
- 路径与符号链接：`CodeIndexService.snapshot` 子目录补 `toRealPath()` 校验，防 `../` 与软链接目录逃逸；`CommandService.validate` 的 cwd 越界/软链接拒绝、`WorkspaceFileService` 文件读写软链接拒绝均有回归；工具与命令继续复用 `resolveInWorkspace` 及进程级白名单/策略/`ProcessSandbox`，未新增写入隔离。
- 回归：后端 32 个测试类定向回归退出码 0（含新增 `UntrustedContentTest`、`SensitiveDataRedactorTest`、`CommandRiskClassificationTest` 及扩展的 `ScriptedAgentLoopTest`、`ApprovalGateTest`、`ChatStreamBridgeTest`、`CodeIndexServiceTest`、`CommandServiceTest`）；本次无前端改动，无需浏览器验证。详见 [P1-3 阶段记录](../lessons/2026-12-22-p1-3-security-guardrails.md)。
- 已知无关失败：`AgentPolicyTest.指定推理强度时由强度决定内部执行预算` 仍失败（产品已统一默认 AUTO/STANDARD、不再接受手动 LOW→FAST，测试未同步），与本次改动无关；`ToolApprovalRegistryTest` 历史挂起未纳入，`FlywayV18MigrationAcceptanceTest` 需桌面 PG 运行时。

### P2 增强项（不阻塞核心）

- MCP 工具生态与子智能体协作质量；
- 联网搜索/抓取质量与配额控制；
- 可选静态检查（ruff、mypy、eslint 等）作为验证命令补充；
- IDE 式 hover/补全/格式化暂不追，避免偏离 coding agent 主链路。

## 4. 推进顺序与状态

| 阶段 | 内容 | 入口/产物 | 状态 |
|---|---|---|---|
| M0 | 真实仓库 benchmark 基线与报告格式 | benchmark 清单 + 基线报告 | 已完成（2026-12-20） |
| M1 | 通用 LSP：本地核心 + 内置受控目录/按需安装 + 设置页管理 | LSP 核心 + 目录/安装器 + 设置页 + 真实语言服务器验证 | 已完成（2026-12-20；离线 14 例 + 浏览器实测 + 真实 TLS/pyright 验证） |
| M2 | 执行环境探测、验证正确性（0 测试保护等）、后台命令 | detector/verify/command 改动 + 真实验收 | 已完成（2026-12-20；单测 + 真实 Node/Python/Java 夹具 + 真实后台进程验证） |
| M3 | 大仓库性能（统一 ignore/内存与时间预算/LSP 降级）、编辑可靠性（大文件/外部修改检测）、长任务稳定性与 WAL 恢复 | 三阶段：离线性能与编辑 → 多文件与并发检测 → 真实长任务/压缩保真/WAL 恢复 + 性能基线报告 | 已完成（2026-12-20/22；三阶段均完成，旧内容快照已 blob 化并补 GC/宽限期；详见 [工作日志](../worklog.md) 与 [HANDOFF 归档 §15–§18](../archive/handoff-pre-2026-12-24.md)） |
| M4 | 安全护栏与提示注入防护 | 安全单测与回归 | 已完成（2026-12-22；提示注入边界、危险命令分类审批与摘要、敏感信息脱敏、路径/软链接防护；32 类后端定向回归通过） |

执行约束：
- 一次只改一个点，真实运行或可复现测试验证通过后再叠加下一改动；
- 结论必须有日志、代码或测试证据，不凭症状推测；
- 不为测试修改产品核心逻辑；语言能力通过通用机制和配置扩展，不按语言写专属智能体代码；
- 不新增遥测；更新记录写入 `docs/lessons/`，重大 bug 单独写 `docs/errorlog/`；UI 改动必须浏览器实际验证。

## 5. 待决定事项

- ~~benchmark 采用哪些仓库/夹具，如何控制真实模型调用成本与可重复性~~（M0 已定：仓内隔离夹具 + gold overlay，日常 smoke 3 题、全量 7 题，临时项目与工作区自动清理）；
- ~~LSP 路线与配置方式~~（2026-12-20 定稿：采用“本地 LSP 核心 + 内置受控目录 + 按需安装”组合；本地 LSP 逻辑保留，语言服务器为外部进程；不做插件市场、不把 MCP 作为 LSP 传输；不读取仓库内命令配置；首批内置 TS/JS、Python、Java、Go、Rust，其他语言支持手动配置，受控目录外不自动联网乱装）；
- ~~LSP 用户入口~~（2026-12-20 定稿：设置页新增“语言服务 / LSP”管理页，集中管理检测状态、安装/更新/卸载、启停、重新探测与自定义命令；不在启动时弹窗提示安装，不兼容时静默降级）；
- ~~是否默认内置轻量离线索引（tree-sitter 等），还是先仅在有 LSP 时启用~~（已定：保持现有轻量离线索引作为默认兜底路径；LSP 为可选增强）；
- ~~后台命令的权限模型与超时/清理策略~~（M2 已定：`start`/`input`/`stop` 走 `EXECUTE` 审批，`logs`/`status`/`list` 免审批；每工作区最多 8 个、全局 16 个；最长存活 30 分钟自动停止，已结束任务保留 10 分钟日志；`stop`/过期回收/应用关闭终止整棵进程树并关闭 Windows Job Object 句柄释放端口；后台命令仅宿主模式，不走 Docker）。
- ~~M3 补充范围与执行顺序~~（2026-12-20 定稿：采纳统一 ignore 规则源、时间+内存双预算、编辑前 mtime/hash 外部修改检测、压缩 80% 阈值+规则优先+保全校验+token 开销统计、WAL 崩溃恢复、量化性能基线；LSP 索引进度与内存监控按 best-effort 做，不作为硬承诺；按“离线验证 → 多文件/并发 → 真实长任务/恢复”三阶段推进，阈值以首测基线为准）。
