# M3 第三阶段记录：压缩策略、20 轮真实长任务、大文件逆补丁、WAL 恢复（2026-12-22）

## 1. 上下文压缩（80% 阈值 + 规则优先 + 关键信息校验 + token 统计）

- 触发阈值：`ReActAgentService` 默认 `agent.context.condense.trigger-ratio=0.8`，触发线取 `min(usableTokens, round(windowTokens * 0.8))`；`usableTokens = windowTokens - outputReserve - safetyMargin`，目标水位维持可用预算 55%，单次最少回收 20%。
- 规则优先：新增 `agent/context/ContextKeyInfo.java`，从待压缩历史确定性提取五类关键信息：涉及文件、最近编辑、技术决策、未完成步骤、验证状态；规则足够（有文件且决策/步骤至少一类）时直接生成规则摘要，**摘要模型 token 成本为 0**，不调用 summarizer。
- 规则不足时才调用模型摘要；模型摘要产出后对照同一份关键信息清单校验，缺失项用 `missingSupplement` 规则补齐，不重读全文；模型异常/空返回时回退规则摘要或保持未压缩。
- token 统计与防反升：`CompactionEvent` 增加 `summaryInputTokens/summaryOutputTokens/netSavedTokens/keyInfoTotal/keyInfoRetained/summarySource`（规则摘要为 0）；`ContextCondenser` 累计摘要输入/输出/净节省，`netSaved = before - after - summaryTokens <= 0` 时记录告警；SSE `context_compacted` 与 Run 事件同步携带摘要 token、净节省、关键信息保留数与来源。
- 测试：`ContextCondenserTest` 新增规则足够跳过模型、模型摘要缺失补齐、20 轮压缩后关键信息保留率 100% 且连续净节省为正；原有 29 例全部通过。

## 2. 20 轮多文件真实长任务与验证失败重试上限

- 新增 `ReActLongTaskCompressionIntegrationTest`：在真实 ReAct 循环 + 真实 `WorkspaceFileService`/`ReadFileTool`/`WriteFileTool`/`EditFileTool`/`UpdatePlanTool` + 真实 WAL 条件下，执行 22 轮工具调用（4 文件写入 + 16 轮跨文件读/改 + update_plan 收口），小窗口配置触发多次压缩；前两次验证失败（回灌修复）后通过，终态 `COMPLETED / VERIFY_PASSED`。
  - 断言：规则摘要来源 `rules`、摘要 token=0、净节省 >0、`keyInfoRetained == keyInfoTotal`；后续请求快照包含「【较早上下文摘要】」且保留文件路径与未完成步骤；WAL 全程落盘且完成后无 pending/备份/临时文件残留。
- 验证失败重试上限：`VerifyService` 裸 Java 源码兜底也遵守全局重试预算（`1 + maxRetries`，默认 2 次重试 => 最多 3 次尝试），避免项目初始编译失败时只剩 1 次验证导致 agent 无法修复；`AgentOrchestrator` 在轮内验证与候选完成分支均在 `attempt >= maxAttempts` 时以 `VERIFY_RETRY_EXHAUSTED` 停止，并输出「验证失败达到重试上限（x/y 次）」及最后验证输出，不再无限重试。
  - 行为变更说明：`ed017aa` 曾删除该终止路径（因裸源码兜底 `maxAttempts=1` 导致首次失败即停）；本次把兜底预算改为默认 3 次后恢复硬上限，`ReActVerifyIntegrationTest` 两个旧用例同步改为断言达到上限停止并说明原因。`VerifyServiceTest.missingConfig` 的 maxAttempts 期望由 1 更新为 3。

## 3. 大文件逆补丁变更记录（审查与撤回统一）

- 数据：`PendingFileChange` 新增 `oldHash`/`newHash`/`inversePatch` 三列（新增迁移 `V39__add_pending_file_change_inverse_patch.sql`，未修改任何既有迁移）。
- 逆补丁格式（`FileInversePatch`）：`steps[]` 每步记录 `inputHash`/`outputHash` 与 `operations[{offset, deleteLength, replacement}]`，offset 以该步骤输出文件字符坐标为基准；同文件多步编辑按顺序记录，撤回按逆序应用。每步都校验当前文件 hash 与输出 hash 一致、还原后与输入 hash 一致，任一不符拒绝覆盖。
- 工具落库：`EditFileTool`/`EditFilesTool` 对 >512KB 大文件不再只记片段 diff：`editFile`/`editFiles` 返回 `oldHash/newHash/inverseStep(s)`，工具写入 `PendingFileChange`（`oldContent/newContent` 为空，`inversePatch` 为 JSON），与 `ChangeSetService`/`FileReviewController` 审查撤回入口完全统一。
- 撤回实现：`WorkspaceFileService.stageInversePatch` 流式应用逆补丁到临时文件并逐步校验 hash；`ChangeSetService.applyReverts` 支持 patch 记录虚拟 hash 链校验，先备份原大文件再暂存还原结果、逐个原子提交；外部改动返回冲突不覆盖；提交中途失败用备份恢复并保持 PENDING；同一文件多条逆补丁按新到旧链式撤回。全文记录与逆补丁记录混用同一文件时返回冲突，不冒险部分撤回。
- 测试：`ChangeSetServiceTest` 新增大文件撤回恢复原文、连续编辑链式撤回、外部修改冲突；`EditFileToolLargeChangeRecordTest` 验证 >512KB 编辑落逆补丁记录且可驱动还原；`WorkspaceFileServiceTest` 原有流式/临时文件/快照用例继续通过。

## 4. WAL 写前日志与崩溃恢复

- 存储：`<workspace>/.lunargold/wal/<id>.json`（隐藏目录，不参与索引/搜索），旧内容备份为 `<id>.bak`；JSON 写入使用 FileChannel.force + 原子替换，备份先写临时再原子移动。字段包含 id/changeSetId/projectId/sessionId/turnId/userId、相对路径、action、source、oldHash/newHash、existedBefore、backupFile、status、时间与 resolution，**不替代** 数据库 `PendingFileChange`。
- 写前/写后：`WorkspaceFileService` 在 `edit_file`/`edit_files`（同批共享 changeSetId）/`write_file`/`writeFileAtomically`/`delete_entry` 实际写入前落 PENDING WAL，写入成功后标记 COMPLETED 并删除备份；可捕获失败则标记 ABORTED；进程在写入与标记之间崩溃时保留 PENDING 与备份。WAL 落盘失败直接拒绝写入（fail-closed）。
- 恢复动作（`FileWriteWalService.resolve`）：
  - **ROLLBACK**：按当前磁盘 hash 判断：create 删除新建文件；modify/delete 从备份原子恢复并校验旧 hash；已是旧状态则 noop；当前既不是旧也不是新 hash 时返回冲突，不覆盖、不丢弃记录。
  - **CONTINUE**：保留当前磁盘状态并标记 CONTINUED；**IGNORE**：不改文件标记 IGNORED；两者都清理备份。
- 启动检测与 API：`FileWalStartupDetector`（ApplicationRunner）启动扫描全部项目工作区未完成 WAL 仅记录告警与数量，不静默修改文件；`FileWalController` 提供 `GET /api/file-wal/pending`（仅当前用户项目工作区）与 `POST /api/file-wal/{id}/resolve?projectId=&action=ROLLBACK|CONTINUE|IGNORE`（项目归属校验 + 工作区路径校验）。
- UI：`FileWalRecoveryBanner.vue` 在 ChatView 启动时拉取未完成 WAL，置顶提示逐条展示操作类型/路径/来源/前后 hash 短码，提供 回滚 / 继续 / 忽略 三个显式按钮；冲突时错误 toast 且记录保留；成功后的回滚刷新文件快照。
- 测试与浏览器验证：
  - `FileWriteWalServiceTest` 9 例：正常完成标记与备份清理、批量共享变更集、崩溃模拟三条恢复路径、外部修改冲突、新建/删除回滚、启动检测不静默改文件、写入失败中止清理。
  - 前端 e2e：`frontend/e2e/file-wal-recovery.spec.ts`（`E2E_CHANNEL=chrome npx playwright test e2e/file-wal-recovery.spec.ts` 通过；截图 `frontend/test-results/m3-file-wal-prompt.png`、`m3-file-wal-resolved.png`），覆盖 2 条 WAL 提示、回滚成功移除、回滚冲突保留记录并报错、继续关闭提示、请求参数 projectId/action、无运行时错误。

## 5. 取消/超时/异常退出清理回归

- 新增 `CommandServiceTimeoutTest.取消标记后整棵进程树被终止且不留孤儿`：真实 Java 父/子睡眠进程，取消标记置位后结果标记 `cancelled=true`（非超时）且子进程 pid 已退出。
- 新增 `ScriptedAgentLoopTest.工具执行中途取消立即收尾不调用下一轮模型且清理线程上下文`：工具内触发取消，后续模型轮次不调用，终态 `INCOMPLETE / CANCELLED`，`WorkspaceContext` 清空。
- 既有临时文件/快照清理断言（`WorkspaceFileServiceTest`、`FileWriteWalServiceTest`）继续通过。

## 6. 定向回归命令与结果

```powershell
$env:JAVA_HOME='C:\Users\16680\.jdks\ms-21.0.11'
mvn -q "-Dtest=ContextCondenserTest,ScriptedAgentLoopTest,WorkspaceFileServiceTest,ChangeSetServiceTest,FileWriteWalServiceTest,ReActVerifyIntegrationTest,ReActLongTaskCompressionIntegrationTest,EditFileToolLargeChangeRecordTest,VerifyServiceTest,CommandServiceTimeoutTest,ReActAgentServiceTest,ReActDiagnosticsIntegrationTest,ReActToolCallProtocolTest,ReActRepoMapInjectionTest" test
# 退出码 0（14 个测试类）
cd frontend
npm run build
$env:E2E_CHANNEL='chrome'; npx playwright test e2e/file-wal-recovery.spec.ts
```

- 前端构建（vue-tsc + vite）通过；WAL e2e 1/1 通过。
- 环境备注：本机 Playwright 默认 Chromium 二进制缺失，使用系统 Chrome `E2E_CHANNEL=chrome` 可运行；`FlywayV18MigrationAcceptanceTest` 需 `DESKTOP_PG_RUNTIME` 且其断言版本仍为旧值，不在本次离线回归内；V39 仅新增可空列，未改既有迁移内容。
- 遗留限制：WAL 目录随工作区存放，清理工作区即清理日志；删除目录操作仅对普通文件写 WAL（目录递归删除仍走工具层逐文件变更记录）。原“全文/逆补丁混用撤回冲突”已在下方 blob 化重构中通过统一虚拟 hash 链解决。

## 7. 旧内容快照 blob 化（2026-12-22 追加）

- 存储：新增 `FileBlobStore`。默认应用数据目录（Windows `%APPDATA%/lunargold/blobs`，其他系统 `~/.lunargold/blobs`，可用 `agent.blob.dir` 覆盖），不落工作区；按 workspace 规范路径 SHA-256 分子目录，再按内容 SHA-256 前两位分桶（`<workspaceKey>/<2位>/<sha256>`）；写入临时文件 → `FileChannel.force(true)` → 原子移动，相同内容复用；恢复流式复制并校验 hash。
- 数据：`PendingFileChange` 新增 `oldBlobHash`/`revertUnsupportedReason`（`V40__add_pending_file_change_blob.sql`，仅新增可空列，不迁移存量数据）；`FileWriteWalEntry` 新增 `oldBlobHash`，先写 blob 并 fsync，再写 WAL 携带 oldBlobHash；blob 失败拒绝写入且不产生 WAL。新写入 100% 走 blob（`edit_file/edit_files/write_file/delete_file/run_command`），>512KB 不再写逆补丁；旧全文/逆补丁记录保持只读兼容。
- 熔断：单文件 >256MB 不存 blob，记录 `revertUnsupportedReason="文件超过 256MB，不支持撤销"`；`ChangeSetService` 直接返回冲突不改文件；`PendingChangesCard` 显示「不支持撤销」徽标并禁用整批撤回并给出原因。
- 撤回：`ChangeSetService` 统一虚拟 hash/内容状态，旧全文、旧逆补丁与 blob 记录可在同一文件上链式混合撤回；blob 缺失/外部改动/不支持均冲突且不覆盖，失败按备份恢复；WAL `ROLLBACK` 优先从 blob 恢复（无 oldBlobHash 时退回 .bak）。
- GC：新增 `FileBlobGcService`，存活集合 = 未过期 PENDING 记录 oldBlobHash + pending WAL oldBlobHash；其余无引用 blob 删除，超过 `agent.blob.gc-max-age-days`（默认 30 天）的记录视为过期无条件清理；复用 `FileWalStartupDetector.detect()` 启动触发，并在 `ChatService.deleteSession`、`AgentRunService.clearSessionTaskState` 会话结束时触发。
- 测试：`FileBlobStoreTest`、`FileBlobGcServiceTest`、`BlobChangeSetIntegrationTest`、`BlobToolRecordTest`、`RunCommandBlobRecordTest`、更新 `EditFileToolLargeChangeRecordTest`；前端 `PendingChangesCard.test.ts` 2 例 + `npm run build` 通过；Playwright 浏览器实测 `e2e/pending-unsupported.spec.ts`（`E2E_CHANNEL=chrome` 1/1）通过；后端 21 个测试类定向回归退出码 0（含既有 M3 阶段 14 类与 blob 新增 7 类）。

## 8. Blob 化三处风险修复（2026-12-22 追加）

- **迁移脚本口径**：明确 `V40__add_pending_file_change_blob.sql` 仅做可空列 schema DDL（`ADD COLUMN old_blob_hash`、`ADD COLUMN revert_unsupported_reason`），不写 `UPDATE/INSERT/DELETE` 数据回填；存量全文/逆补丁记录继续只读兼容。新增 `V40MigrationScopeTest` 锁定该口径（禁止 NOT NULL/DEFAULT/数据迁移语句/改写旧逆补丁字段）。
- **WAL 与 PendingFileChange 崩溃窗口**：`edit_file`/`edit_files`/`write_file` 改为延后完成 WAL（`editFileDeferred`/`editFilesDeferred`/`writeFileTracked`），工具在 `PendingFileChange` 落库成功后再调用 `completeWal`；若落库失败或进程在落库前崩溃，WAL 保持 PENDING、携带 oldBlobHash，启动可回滚/继续/忽略，GC 因 pending WAL 引用而保留旧内容快照。`delete_file` 仍先记录 PendingFileChange 再删除，不存在写后缺审查记录的窗口。新增 `BlobChangeSetIntegrationTest` 延后 WAL 用例与 `ReviewRecordFailureWalWindowTest`（覆盖 edit_file/write_file 落库失败后 PENDING、GC 不删 blob、WAL 回滚恢复）。
- **GC 并发误删**：`FileBlobGcService` 增加新建无引用 blob 宽限期 `agent.blob.gc-orphan-grace-seconds`（默认 600 秒），覆盖 blob 已落盘但 WAL/变更记录尚未写入的毫秒级并发窗口；宽限期过后仍未引用才删除，超过 `gc-max-age-days` 的过期记录快照仍无条件清理。`FileBlobGcServiceTest` 增加宽限期保护与过期后清理用例。
- 回归：后端 23 个测试类定向回归退出码 0（原 21 类 + `V40MigrationScopeTest` + `ReviewRecordFailureWalWindowTest`）。
