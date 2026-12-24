# M3 第一阶段：统一 ignore、双预算降级、大文件流式编辑与 LSP 快速降级（2026-12-20）

## 目标与范围
按 `docs/plans/2026-12-20-general-coding-agent-plan.md` P1-1 / P1-2 的三阶段拆分，先完成离线可验证的第一阶段：
1. 先测性能基线（10 万文件索引/搜索、5 万行大文件编辑），再锁定阈值；
2. 抽出唯一 ignore 规则源并接入搜索/索引/引用/`repo_map`/规则加载/目录浏览/清单扫描；
3. 索引与搜索时间+内存双预算，超限显式降级、不崩溃；
4. 大文件流式编辑、编辑前唯一匹配/行号提示、不把全文读回模型；
5. LSP 总时间预算与未就绪/忙碌快速降级，状态可见（best-effort 进度）。
第二阶段（多文件变更集/撤回、外部修改检测、LSP 内存采样）与第三阶段（80% 压缩、真实长任务、WAL）不在本次范围。

## 性能基线（先测现状，再复测）
- Profile 入口：`src/test/java/com/capsule/agentkey/perf/M3PerformanceBaselineTest.java`，默认跳过，不进入默认单测。
- 运行命令：
  `mvn -q -Dtest=M3PerformanceBaselineTest -Dperf.m3=true -Dperf.dir=target/m3-perf-psfixture100 -Dperf.out=target/m3-perf-after.txt test`
- 夹具与测量口径：
  - 10 万文件：1000 个目录，每文件约 100 字节 Java 源码；先用 PowerShell 预生成并复用（见下方“环境踩坑”），指标含首轮/增量索引耗时、`snapshot.files`、扫描/复用/符号数、线程累计分配、全仓搜索耗时。
  - 5 万行文件：50,000 行、2,327,816 字节，目标片段位于中间行；测编辑耗时、结果正确性、线程累计分配与堆变化。
- 基线（改动前）与复测（改动后）对比：

| 指标 | 基线（改动前） | 第一阶段完成后 | 说明 |
|---|---|---|---|
| 100k 文件首次索引 | 19,514 ms，100k 文件/300k 符号，alloc 511.42 MB | 16,321 ms，100k 文件/300k 符号，limited=false，alloc 522.15 MB | 均在 30s 默认时间预算内完成 |
| 100k 文件增量索引 | 1,056 ms，scanned=0/reused=100k | 954 ms，scanned=0/reused=100k | 仅 stat 校验，未重读内容 |
| 100k 文件全仓搜索（`needle_m3_not_present_xyz`） | 386,020 ms，alloc 4,517 MB | 51,562 ms，scanned=100k，truncated=false，alloc 3,001 MB | 移除每文件两次 realpath 与重复打开；提速约 7.5 倍，默认 60s 预算内完成 |
| 5 万行文件单次编辑 | 67 ms，alloc 10.07 MB，heapDelta 16.00 MB（旧实现实为整文件读入；profile 将 `maxWriteBytes` 放宽到 10MB 才测到） | 89 ms，alloc 10.10 MB，heapDelta 10.00 MB，内容正确 | 流式两遍扫描，不再整文件载入；`maxEditBytes` 默认 16MB，旧默认 512KB 已无法编辑 2.3MB 文件 |
| LSP 未就绪快速降级 | 冷启动等待整次请求预算 | 初始化中最多等 1.5s 即降级，后台继续启动并复用 | Fake server 初始化延迟 1.2s 场景实测降级 <1s，后台就绪后同进程复用 |
| LSP 忙碌快速降级 | 排队等待 | 在途请求时立即降级（<500ms） | 在途请求本身不受影响 |

锁定阈值（写入后续回归对比）：100k 首次索引 ≤ 30s、增量 ≤ 5s、全仓搜索 ≤ 60s；5 万行编辑单次分配/内存增量 ≤ 64MB、编辑成功且不整文件读回；LSP 未就绪/忙碌降级 ≤ 1.5s。复测环境为 Windows 11 / JDK 21.0.11 / 24 CPU，磁盘与杀软会影响绝对值，报告以同机同夹具对比为准。

## 实现要点

### 1. 统一 ignore 规则源（`service/WorkspaceIgnoreRules`）
- 唯一常量集合：`IGNORED_DIRECTORIES`（`.git/.hg/.svn/.idea/.gradle/.mvn/.vscode/.settings/.tox/.cache/.next/.nuxt/.tmp/.venv/venv/node_modules/target/build/dist/out/release/logs/coverage/bin/obj/vendor/__pycache__/generated`）、`LOCK_FILES`（`package-lock.json`/`yarn.lock`/`pnpm-lock.yaml`/`poetry.lock`/`uv.lock`/`Cargo.lock`/`go.sum` 等 14 种）、`BINARY_RESOURCE_EXTENSIONS`（图片/归档/二进制/媒体/字体/数据库等）。
- 两套入口：`isIgnoredDirectoryName`（目录浏览、资源管理器、命令快照等显式忽略目录）与 `isHiddenOrIgnoredDirectoryName`（扫描类沿用历史口径，额外跳过所有点目录）；锁文件与二进制资源通过 `isIgnoredFileName` 过滤。
- 接入位置：
  - `WorkspaceFileService`：目录浏览/单链合并、`searchFiles`、`findFilesByGlob`、`findFilesByName`；
  - `CodeIndexService`：目录剪枝与待索引文件过滤（锁文件不索引）；
  - `CodeReferenceService`：LSP 候选扫描与回退扫描的目录/文件过滤；
  - `RepositoryOnboardingService`：清单扫描改为 `walkFileTree` 并跳过忽略/隐藏目录（此前会进入 `node_modules`）；
  - `ProjectBriefService`、`SelfFactExtractor`、`RunCommandTool`、`JavaSourceVerifier`、`WorkspaceInstructionLoader` 全部改走统一规则；
  - `VerifyCommandDetector` 读取锁文件不走 ignore 过滤，验证命令探测不受影响（既有测试保持通过）。
- 顺带修复搜索性能：`searchFiles`/`findFilesBy*`/引用候选仅对软链接文件做 realpath 边界校验（目录软链接不会被 `Files.walk` 跟随）；已知文本扩展名不再额外打开文件做 NUL 探测；搜索逐行读取，不再 `readAllLines`。

### 2. 时间+内存双预算与降级
- `WorkspaceFileService`：
  - 新增 `workspace.max-search-millis`（默认 60000ms，可注入 `nanoClock` 做单测）；`SearchOutcome` / `FindFilesOutcome` 增加 `stopReason`，超时或扫描文件上限时 `truncated=true` 并带可读原因，工具输出打印原因与缩小范围提示。
  - 搜索/glob/按名查找在文件循环与长文件行循环中检查预算；内存方面按行流式读取，不整文件载入。
- `CodeIndexService`：
  - `ScanOptions` 扩展为 `(maxDepth, maxFiles, maxFileBytes, maxMillis, maxMemoryBytes)`，保留 3 参构造兼容旧调用；默认预算 `workspace.index.max-millis=30000`、`workspace.index.max-memory-bytes=134217728`（可配置）。
  - 缓存项记录估算常驻字节（路径+对象头+符号名/类型），超过内存预算或时间预算即 `TERMINATE`，`WorkspaceIndex` 增加 `stopReason` 与 `memoryDegraded()/timeDegraded()`；预算降级时不误删未扫描到的缓存项；`RepoMapService` footer 明确提示“索引达到预算已提前停止：原因…”。
  - 索引仍是逐文件读取、不保留全文，缓存仅保留符号与 mtime/size，满足“分片/增量、不一次性全量载入”。
- `CodeReferenceService`：LSP 候选扫描与回退扫描接入 `workspaceFileService` 的时间预算与时钟，LSP 候选扫描改逐行流式读取；超时置 `truncated`。

### 3. 大文件流式编辑与唯一匹配
- `WorkspaceFileService.editFile` 重写为两遍流式：
  - 第一遍 `scanMatches`：固定 8KB 缓冲+结尾 `oldText.length()-1` 重叠区统计匹配数与前 5 个匹配行号，不载入整文件；
  - 唯一性检查：`occurrences==0` 报错并提示 `read_file` 查看实际内容；`occurrences>1 && !replaceAll` 拒绝写入，报错包含文件、匹配数、行号（如“第 1、2、3 行”）、扩大 `oldText` 或 `replaceAll=true` 的建议；原文件保持不变且不遗留临时文件；
  - 第二遍 `stageStreamingReplace`：流式写临时文件后原子 `commit`，支持 `replaceAll`，跨缓冲区匹配正确。
  - `maxEditBytes` 默认 16MB（可配置 `workspace.max-edit-bytes`）；`readFileForEdit` 仍服务批量编辑与小文件 diff，`maxWriteBytes` 不再阻断单文件流式编辑。
- `EditFileTool`：大文件（>512KB）不整文件读取/做全文 diff，只对 `oldText/newText` 片段做有界 diff 并记录变更摘要；小文件保持原有完整 diff 与 `PendingFileChange` 落库。工具描述更新为“唯一匹配否则拒绝、多匹配给行号提示、支持大文件流式编辑”。
- 兼容性：单文件 `edit_file` 默认不再“静默替换第一处”，与 `edit_files` 以及规划要求对齐；对应旧单测已改为断言拒绝与提示。

### 4. LSP 总时间预算与快速降级
- `LspProperties` 新增 `startupWaitBudgetMs=1500`、`busyFastDegrade=true`。
- `LspServerManager.acquire(root, server, timeoutMs, readyWaitMs)`：初始化改为后台 daemon 线程执行，调用方最多等待 `readyWaitMs`；超时抛“语言服务正在初始化…已快速降级”，后台继续完成并由后续请求复用同一进程；`destroy()` 等待后台启动收尾并关闭连接，防止遗留进程锁住工作区。
- `LspSemanticService.acquireConnection`：未就绪最多等 `min(剩余预算, 1.5s)`；连接 `isBusy()`（在途语义请求数 >0）时立即抛“语言服务忙碌…已快速降级”，不丢弃连接、不打断在途请求；`references`/`definition`/`documentSymbol`/`repoMapSymbols`/诊断统一走该入口。
- 状态可见：`LspConnection` 统计在途请求并处理 `$/progress`（title/message/percentage，best-effort）；`LspServerManager.runtimeState(serverId)` 返回 `INITIALIZING/READY/BUSY/ERROR`，`runtimeProgress` 返回进度文本；`LspServerStatusService.ServerStatus` 增加 `runtimeState/runtimeLabel/progress` 字段（就绪/忙碌/初始化中/运行异常），未启动过为 null。
- ignore 协同：LSP 候选文件、`repo_map` 文件来自统一 ignore 后的索引/候选扫描，不把 `node_modules/.venv` 等交给 LSP；第三方服务器自身是否遵守排除配置不在我们完全控制范围。

## 测试与验证证据
- 定向回归（退出码 0）：
  `mvn -q -Dtest=WorkspaceFileServiceTest,WorkspaceIgnoreRulesTest,CodeIndexServiceTest,RepoMapServiceTest,LspCoreTest,CodeReferenceServiceTest,WorkspaceInstructionLoaderTest,ProjectBriefServiceTest,RepositoryOnboardingServiceTest,SelfFactExtractorTest,JavaSourceVerifierTest,PromptCatalogTest,ChangeSetServiceTest,ReActRepoMapInjectionTest,SearchToolTest,RunCommandToolTest test`
- 新增/更新覆盖：
  - `WorkspaceIgnoreRulesTest` 5 例：目录/隐藏目录区别、14 种锁文件、二进制资源、嵌套路径、规则目录不被忽略；
  - `WorkspaceFileServiceTest`：搜索/查找跳过忽略目录与锁文件；搜索与 glob 时间预算提前停止并带原因；多处匹配拒绝含行号/replaceAll 提示且文件不变、无临时文件残留；跨 8KB 缓冲边界匹配与 replaceAll；超过 `maxEditBytes` 拒绝且原样，超过 `maxWriteBytes` 仍可流式编辑；
  - `CodeIndexServiceTest`：索引跳过忽略目录/锁文件；内存预算降级（limited+memoryDegraded+原因+提前停止）；时间预算降级（注入时钟）；
  - `RepoMapServiceTest`：预算降级 footer 含原因；
  - `LspCoreTest`：慢初始化（1.2s）在 250ms 预算下快速降级 → 状态 INITIALIZING → 后台就绪后 READY/进度 `Indexing 42%`/状态服务字段可见/同进程复用；忙碌时第二次调用 <500ms 降级且不打断在途请求；
  - 既有 `LspCoreTest` 14 例、`CodeReferenceServiceTest` 6 例、`WorkspaceFileServiceTest` 37 例等全部通过（`PromptCatalogTest` 哈希校验通过）。
- 性能 profile 见上表（基线 18:37–18:44，复测 18:55–18:59，同机同夹具）。

## 踩坑与环境发现
- **Windows 新建文件首次读取抖动**：首次基线曾把 10 万夹具建在 `%TEMP%`，单文件读取被系统扫描拖到约 7ms/文件，索引 10 分钟未完成；同一 JVM 写后立刻读 1000 个新文件需 7.9s，而已存在一段时间的同批文件仅 0.18s。改为在项目 `target/` 下用 PowerShell 预生成夹具并复用后，读取恢复正常（约 0.3–0.5ms/文件），测量才反映代码开销。后续大仓库 profile 应沿用“预生成+复用+落盘到项目盘”的方式。
- **全仓搜索最大瓶颈是每文件两次 realpath**：基线 100k 文件搜索 386s、分配 4.5GB；仅对软链接做边界校验后降到 51.6s、3.0GB。安全边界未放松：`Files.walk` 默认不跟随目录软链接，文件软链接仍逐个 realpath 校验。
- **异步启动与关闭竞态**：LSP 初始化改为后台线程后，测试 teardown 立刻删临时目录会遇到新进程锁工作区；`destroy()` 设置 destroyed 标志、等待 pending 收尾并让后台启动发现 destroyed 后立刻关闭连接，问题消除。
- **60s 搜索默认预算**：20s 在 100k 文件（约 52s）会提前截断；调整为 60s 后可在预算内扫完并仍远低于基线 386s，超时仍会显式标注 `truncated/stopReason`。

## 限制与后续（留给第二/三阶段）
- 第二阶段：多文件 `edit_files` 仍整文件读入且受 `maxWriteBytes` 限制，需做变更集/撤回与失败回滚验证；外部修改检测（mtime+hash、读取后外部修改、写入窗口冲突）未做；大文件编辑暂不落 `PendingFileChange` 全文（大文件 diff 仅片段摘要，撤回能力待第二阶段补齐）；LSP 进程内存采样未做。
- 第三阶段：压缩 80% 阈值/规则优先/保全校验/token 统计、20 轮真实长任务、WAL 启动恢复与 UI 未做。
- LSP 第三方服务器自身索引进度与排除配置仅 best-effort 暴露/无法完全控制；pull diagnostics 仍未实现。
