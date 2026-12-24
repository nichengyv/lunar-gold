# M3 第二阶段：多文件变更集、撤回与失败回滚、外部修改检测、LSP 内存采样（2026-12-22）

## 目标与范围
按 `docs/plans/2026-12-20-general-coding-agent-plan.md` P1-1 / P1-2 的三阶段拆分，完成第二阶段：
1. 多文件变更集（`edit_files`）全有或全无提交、写入失败回滚与临时文件清理；
2. `ChangeSetService` 整批撤回原子化：冲突时不部分撤回，提交中途失败时回滚已改文件、保留 PENDING 状态；
3. 外部修改检测：最近读取快照 + 工具参数 `expectedHash`/`expectedMtime` + 写入前复核，补齐“读取→外部修改→编辑”“写入窗口冲突”测试；
4. LSP 进程常驻内存可配置采样，超阈值重启连接（best-effort，不阻塞主链路）；
5. 编辑后诊断/验证注入既有回归用例复跑（`ReActDiagnosticsIntegrationTest`、`ReActVerifyIntegrationTest`）。
第三阶段（80% 压缩、真实长任务、WAL 崩溃恢复）不在本次范围。

## 实现要点

### 1. 外部修改检测（`WorkspaceFileService`、`EditFileTool`、`EditFilesTool`）
- 新增内存快照 `fileSnapshots`（上限 4096，键为规范化工作区根 + `|` + 相对 POSIX 路径），保存 `FileState(size, mtimeMillis, sha256)`；SHA-256 流式计算。
- `readFile`（整读/截断/区间）、`writeFile`、`writeFileAtomically`、`createEntry`、`renameEntry`、`deleteEntry`、成功编辑后刷新快照；`readFileForEdit` 刻意不写快照，避免工具内部回读覆盖外部修改判定。
- `editFile(..., replaceAll, expectedHash, expectedMtime)`：
  - 编辑前校验显式 `expectedHash`/`expectedMtime` 与最近读取快照（若存在），不符返回“文件已被外部修改，已拒绝写入…”并提示重新读取；
  - 流式扫描/写临时文件后、原子提交前再次复核文件状态，写入窗口内被外部修改时中止提交并删除临时文件；
  - 失败不改原文件，也不污染快照。
- `editFiles`：
  - 每条 `BatchEdit` 支持 `expectedHash`/`expectedMtime`，同一文件多条编辑按顺序链式流式处理；
  - 提交前复核所有目标文件状态；任一处外部修改整批拒绝且不写任何文件；
  - 提交前用 `.agentkey-backup-*.tmp` 备份，逐个 `commit(temp,target)`；中途失败按备份恢复已提交文件并还原初始 mtime，清理全部临时/备份文件。
- 工具层：`edit_file`/`edit_files` schema 增加可选 `expectedHash`/`expectedMtime`；小文件（≤512KB）读取后自动以 `sha256Hex(before)` 作为期望哈希兜底，检测工具读取与写入之间的外部改动；大文件仅流式编辑 + 片段 diff，不整文件回读。

### 2. 变更集撤回原子化（`ChangeSetService`）
- `applyReverts` 重写为四段：
  1. **虚拟状态模拟**：按从新到旧顺序对每批 pending 变更校验（新建后外部修改/删除后外部重建/修改后外部删除或改动/工作区缺失等），同一文件多次变更在虚拟状态上串行推演，冲突文案保持既有语义；新建文件已被删除视为已回到目标状态（noop）。
  2. **任一处冲突/校验失败**：直接返回 `ok=false, count=0`，磁盘和 `PendingFileChange.status` 均不改变（修复旧实现“先撤回部分文件再遇冲突”的部分撤回问题）。
  3. **暂存与提交**：所有写操作先落同目录 `.agentkey-revert-*.tmp`，再逐个原子替换/删除；`commitRevert(temp,target)` 作为包可见故障注入缝，内部回滚走不可覆盖的 `moveReplacing`。
  4. **中途失败回滚**：按初始快照恢复已执行及当前失败键（写回内容或删除），清理临时文件，刷新文件快照，状态保持 PENDING，返回冲突原因“撤回失败，已回滚已修改文件：…”。
- 全部成功后才批量置 `REVERTED` 并刷新 `WorkspaceFileService` 快照；`ACCEPTED` 跳过与审计语义不变。

### 3. LSP 进程内存采样（`LspMemoryProbe`、`LspConnection`、`LspServerManager`、`LspProperties`）
- 新增 `LspMemoryProbe` 函数式接口，默认 `SYSTEM` 实现跨平台 best-effort 采样：Linux `/proc/<pid>/status` 的 `VmRSS`、macOS `ps -o rss=`、Windows `tasklist /FI "PID eq <pid>" /FO CSV /NH`；命令带 1.5s 超时，失败或无法解析返回 empty（按未知处理，不重启）。
- `LspProperties` 新增 `memoryLimitMb=512`（0 关闭）、`memorySampleIntervalMs=30000`；`LspConnection` 记录最近采样时间/字节，采样按连接节流。
- `LspServerManager.acquire` 复用连接前检查内存，超阈值时移除旧连接、关闭进程、提示最后状态并自动拉起新连接；重启期间仍受 `readyWaitMs` 快速降级预算约束。
- 单测通过 `manager.setMemoryProbe(...)` 注入假探针验证“超限重启 + 复用新连接 + 关闭策略 + 采样失败不重启”。

### 4. 编辑后诊断/验证注入回归
- 复跑既有 `ReActDiagnosticsIntegrationTest`（坏 Java 诊断注入并阻断完成、重复诊断触发 no-progress 停止、消息顺序、非 Java 改动保持 unverified）与 `ReActVerifyIntegrationTest`（验证失败重试与终止），确认编辑后诊断/验证注入链路未受本次改动影响。

## 测试与证据
- 新增/增强用例：
  - `WorkspaceFileServiceTest`：读取后外部修改再编辑被拒绝且原文件不变；`expectedHash`/`expectedMtime` 匹配才允许写入；写入窗口被外部修改时中止并清理临时文件（大文件 + 并发监控临时文件出现后改写原文件）；批量编辑外部修改整批拒绝；批量编辑超过 `maxWriteBytes` 的大文件与同文件多步替换；批量提交中途失败恢复内容并保持 mtime/快照一致、后续编辑不误报；编辑失败不破坏原文件且不污染快照；既有批量回滚测试强化为检查无 `.agentkey-*` 残留。
  - `ChangeSetServiceTest`：多文件变更集原子撤回成功（含无临时文件残留）；多文件冲突整批中止不部分撤回、状态保持 PENDING；撤回提交中途失败回滚已提交文件并清理临时文件、状态保持 PENDING。
  - `LspCoreTest`：`memoryOverLimitRestartsConnectionBestEffort`（超阈值关闭旧进程并重启、新连接可复用、关闭策略后不反复重启、采样失败不重启）。
- 验证命令：
  `mvn -q -Dtest=WorkspaceFileServiceTest,ChangeSetServiceTest,LspCoreTest,ReActDiagnosticsIntegrationTest,ReActVerifyIntegrationTest,ScriptedAgentLoopTest,ContextCondenserTest,ScopeConstraintServiceTest,WorkspaceIgnoreRulesTest,CodeIndexServiceTest,RepoMapServiceTest,CodeReferenceServiceTest,SearchToolTest,ReActRepoMapInjectionTest,PromptCatalogTest test`
  退出码 0（15 个测试类全部通过）。
- 环境踩坑：把 `ToolApprovalRegistryTest` 放入同一批回归时其 `await(ToolApprovalRegistry.java:336)` 在测试线程长时间等待（与本阶段改动无关，未修改该类；单独排查后再纳入常规回归）。`LspCoreTest` 之前因 FakeLspServer 子进程使用完整 28KB surefire classpath，在 Windows 上冷启动约 2.3s，超过 1500ms 快速降级预算而失败；测试辅助 `testClasspath()` 已裁剪为 `target/classes`、`target/test-classes` 与 Jackson 相关 jar（FakeLspServer 的唯一第三方依赖），修复后整类通过。

## 已知限制与后续
- 超过 512KB 的大文件经 `edit_file`/`edit_files` 编辑时仍只生成片段 diff、不落完整 `PendingFileChange` 全文，因此变更集撤回/审查不覆盖大文件编辑；如需大文件可撤回，建议第三阶段与 WAL/逆补丁方案一并设计，避免在 DB 与内存中保存超大全文。
- 撤回失败回滚恢复的是文件内容并刷新快照，不回写原 mtime；`edit_files` 提交失败回滚会恢复原 mtime。两者都不会把内部回滚误报为外部修改。
- LSP 内存采样为 best-effort，仅在复用连接时触发且按 `memorySampleIntervalMs` 节流；平台命令不可用或解析失败时静默按未知处理。
- WAL 崩溃恢复、压缩 80%/真实长任务验证留待第三阶段。
