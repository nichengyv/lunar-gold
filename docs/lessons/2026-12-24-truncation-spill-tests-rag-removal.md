# 工具截断落盘修复、回归用例收口与文档知识库剥离（2026-12-24）

## 范围与结论

按用户确认的方向一次推进四项：

1. **先提交回滚锚点**：提交 `0758492 feat: complete M0-M4 general coding agent milestones and docs reorganization`，工作区恢复干净。
2. **Bug 1 修复**：工具结果按工具类型分级 limit；超过 limit 即落盘，消除 1001~20000 字符直接丢弃中间内容的盲区；`read_file` 增加 toolSpillDir 严格只读白名单；启动时清理 7 天前 `tool-*.txt`。
3. **Bug 2 收口**：审批测试改为无超时路径；`LoopGuard.checkFileAccumulation` 尊重 `maxRepeats <= 0`；`AgentPolicyTest` 对齐 AUTO/STANDARD；`ExternalRepositorySmokeTest` 缺仓库时 assumption 跳过。
4. **文档知识库 + 切向量板块剥离**：产品全力聚焦桌面端 Coding Agent，不再商用/B 端 SaaS；保留 `CodeIndexService` 代码索引，移除文档知识库、Embedding/向量库及 PDF/Word/Excel/Tika 解析链路。

未改 Flyway 迁移文件（PG 阶段暂时保留旧表和 V3 向量迁移，SQLite 迁移时再统一处理）。

## Bug 1：截断与落盘

### 证据与复现

- 旧行为：`AgentPolicy.Reasoning.toolContentLimit` 为 500/1000/2000，`AgentOrchestrator` 只豁免 `read_file`；`ReActAgentService.truncateForContext` 仅在 `s.length() > toolSpillChars(20000)` 时落盘，1001~20000 区间直接丢弃中间内容。
- 落盘文件写到 `~/.lunargold/tool-results/tool-*.txt` 并提示 `read_file`，但 `WorkspaceFileService.resolveInWorkspace` 把工作区外路径判为越界，提示与能力自相矛盾。
- 新增 `ToolResultSpillIntegrationTest` 先复现失败：
  - 8000 字 `search_files` 结果中段标记丢失且无落盘路径；
  - 30000 字 `run_command` 结果落盘后 `read_file` 读取被沙箱拒绝。
- 修复后 4 例全部通过（8k 中间内容可读、30k 尾重预览 + 分段读取 + 落盘目录禁止写入、7 天清理、白名单拒绝越界/非工具文件名/符号链接）。

### 改动

- `AgentPolicy.Reasoning.toolContentLimit(String toolName)`：短输出工具沿用档位收紧值；`run_command` 至少 8192；`search_files` / `find_references` / `repo_map` / `mcp_*` 至少 4096。
- `AgentOrchestrator.ToolContentFormatter.format(content, toolName, limit)`；主循环与子任务委派（固定 6000）传入工具名。
- `ReActAgentService.truncateForContext(s, toolName, limit)`：
  - 超过 limit 即调用 `spillToolResult` 落盘（删除 `tool-spill-chars` 配置，落盘失败时退化为不落盘截断）；
  - `run_command` 使用尾重预览（1/4 头 + 3/4 尾）保留末尾报错栈，其余工具头尾各半；
  - 预览提示支持 `read_file` 的 `offset/limit` 分段读取。
- `WorkspaceFileService`：
  - 新增 `toolSpillDir` 配置（`agent.budget.tool-spill-dir`，默认 `~/.lunargold/tool-results`）；
  - `readToolSpillFile(spillDir, rawPath, offset, limit)`：规范化路径必须在落盘目录内、文件名必须 `tool-*.txt`、`NOFOLLOW_LINKS` 普通文件 + `toRealPath` 不越界，支持区间读取，不记录工作区快照；
  - 抽取 `readWholeText` / `readRangeText` 复用整读与区间读逻辑；
  - 写/编辑/新建/重命名/删除链路增加 `assertNotToolSpillWriteTarget`，即使工作区包含落盘目录也禁止改写落盘结果。
- `ReadFileTool`：绝对路径命中 toolSpillDir 时走白名单只读回读，其余仍走工作区沙箱；工具描述补充一句落盘路径说明。
- `ReActAgentService.cleanupExpiredToolResults(dir, 7)` + `@PostConstruct`：启动时只删除 7 天前的 `tool-*.txt` 普通文件，失败仅告警。

## Bug 2：测试与环境

- 审批等待确认继续保持无超时（D18）：
  - `ToolApprovalRegistryTest`：删除过期自动超时用例，新增 `等待无超时直到用户批准后才返回`（`@Timeout(5)`，另一线程批准后返回 APPROVE/USER）。
  - `ToolApprovalRegistryPersistenceTest`：新增无超时等待后批准落库用例、`expiresAt=0` 残留审批按 SYSTEM 收口用例；历史过期审批（`expiresAt > 0` 且已过期）仍记 TIMEOUT。
  - `ToolApprovalRegistry.restorePersistedApprovals` 修正判断为 `expiresAt > 0 && expiresAt <= now`，避免无超时记录被误记 TIMEOUT，并清理相关注释歧义。
- `LoopGuard.checkFileAccumulation` 在 `maxRepeats <= 0` 时直接返回不拦截（与其他无进展检测一致；该累计计数只被本检测使用，跳过计数不影响其他路径）。
  - `LoopGuardTest` 新增 `阈值关闭时同一文件累计读取和搜索不拦截`。
- `AgentPolicyTest` 改为验证手动推理强度入口下线后统一返回 AUTO/STANDARD。
- `ExternalRepositorySmokeTest` 在 `%TEMP%\m6-06-petclinic` 缺失时 `assumeTrue` 跳过。
- `RuntimeEvalGate`：`runtime-max-tool-rounds` 恢复 pass；仍剩 `completion avg_rounds: 1.70 -> 2.00` 失败。对比上一份报告 `20261222-220718-919.json`，`runtime-plan-incomplete` 当时已为 3 轮（基线记录于 2026-11-14，之后产品加入计划未完成提醒），属既有基线漂移；按用户要求未改 dataset、未更新 `runtime-baseline.json`。

## 文档知识库 + 切向量板块剥离

### 调用链评估

- `DocumentController`（`/api/knowledge/**`）→ `DocumentProcessingService`（异步解析 + 分块 + `EmbeddingService` 向量化）→ `DocumentParserService`（PDFBox/POI）与 `VectorStoreService`（pgvector 原生 SQL）。
- `DocumentService`：RAG 检索与 `@资料:《文件名》` 引用解析；被 `ReActAgentService` 主链路调用（检索结果拼入 system prompt + `onSources`）。
- `ProjectService.deleteOwned`：删除工作区时清理资料向量/chunk/落盘文件。
- `ChatAttachmentService`：聊天附件解析（`DocumentParserService`）+ 附件向量化与 RAG 检索（`EmbeddingService`/`VectorStoreService`）。
- `FileUploadValidator`：Tika 内容嗅探。
- `SpringAiEmbeddingModelConfig` + `application.yml` 的 `embedding:` / `rag:` 配置。
- 前端：`KnowledgeView.vue` / `api/knowledge.ts` / 路由 `/knowledge` / 导航「我的资料」/ ChatView 的 `@资料` 提及。
- 代码索引 `CodeIndexService`（符号 + 增量缓存）与 RAG 无耦合，保留。

### 删除

- 后端：`DocumentController`、`DocumentService`、`DocumentProcessingService`、`DocumentParserService`、`VectorStoreService`、`EmbeddingService`、`SpringAiEmbeddingModelConfig`、`Document` / `DocumentChunk` 实体、`DocumentRepository` / `DocumentChunkRepository`、`DocumentSummary` / `DocumentUploadRequest`。
- 前端：`KnowledgeView.vue`、`api/knowledge.ts`、`DocumentInfo` 类型、路由与导航入口、ChatView 的 `@资料` 候选项。
- 依赖：`pom.xml` 移除 `pdfbox`、`poi`、`poi-ooxml`、`poi-scratchpad`、`tika-core`。
- 评测/脚本：`eval/rag/**` 测试运行器与 Gate、`eval/rag-datasets/`、`eval/datasets/rag.jsonl`、`eval/baselines/rag*.json`、`scripts/run-rag*-eval.ps1`、`.gitignore` 中 `eval/rag-reports/`；本地忽略的 `eval/rag-reports/` 已删除。
- 测试：`DocumentServiceRagTest`、`DocumentParserServiceTest`、`DesktopPgVectorIntegrationTest` 删除。

### 修改

- `ReActAgentService`：移除 `DocumentService` 构造参数、`useRag` 参数、RAG 检索块、`onSources` 回调、`ragContext` 拼接与日志；`buildMessages` 去掉 `ragContext` 参数。
- `AgentPolicy.Reasoning`：移除 `ragHistoryCount`，`historyCount()` 单一取值；同步 `ContextSummaryService`、`LongSessionDataset`、`AgentPolicyTest`。
- `ChatStreamBridge`：移除 `sources` SSE 事件与 trace 字段（前端旧消息仍可按历史 trace 展示）。
- `ProjectService`：构造器只保留 `ProjectRepository` / `ChatSessionRepository` / `ChatMessageRepository`；删除工作区时不再清理资料。
- `ChatRequest` / `AgentChatController`：移除 `useRag` 字段与参数；附件上下文统一走 `buildFileContext`。
- `ChatAttachmentService`：只支持纯文本/Markdown 读取 + 图片信息/视觉输入；移除解析、向量化、检索与向量删除；附件上下文单文件上限 15000 字符。
- `FileUploadValidator`：移除 Tika，改为扩展名白名单（txt/md/jpg/jpeg/png/gif/bmp/webp）；PDF/Word/Excel 上传会返回 400。
- `Capability.KNOWLEDGE` 移除（`CapabilityService`、`MetaControllerTest`、`CapabilityServiceTest`、前端类型与 e2e fixture 同步）。
- `SecurityConfig`：移除 `/knowledge` 与 `/api/knowledge/**` 放行/鉴权配置。
- `application.yml`：移除 `embedding:` 与 `rag:` 配置段；保留 `spring.ai.model.embedding: none` 与 `openai.embedding.enabled: false` 避免 Spring AI 自动装配 EmbeddingModel。
- 所有构造 `ReActAgentService` 的测试与评测运行器同步移除 `mock(DocumentService.class)` 与 `execute` 的 `useRag` 实参。
- `FileUploadValidatorTest` 重写为纯扩展名白名单测试。

### 已知限制

- Flyway `V1`–`V40` 未改，PG 库中旧 `document*`/向量表仍存在但无代码读写；SQLite 迁移时统一重写基线并去掉向量表与 pgvector。
- 旧附件记录若为 PDF/Word/Excel 已提取的 `contentText` 仍可读取；新上传同类型文件会被拒绝。
- 前端未新增「仅支持 txt/md/图片」的上传提示文案（本轮不涉及 UI 调整；Playwright 过期用例留待下一批）。

## 验证记录

- 后端受影响 20 个测试类汇总：**196 tests / 0 failures / 0 errors / 3 skipped**，退出码 0。
  - 含 `ToolResultSpillIntegrationTest`（4 例）、`WorkspaceFileServiceTest`、`ScriptedAgentLoopTest`、`ToolApprovalRegistryTest`、`ToolApprovalRegistryPersistenceTest`、`LoopGuardTest`、`AgentPolicyTest`、`CapabilityServiceTest`、`MetaControllerTest`、`FileUploadValidatorTest`、`ChatStreamBridgeTest` 等。
- `RuntimeEvalGate`：仅剩既有 `completion avg_rounds 1.70 -> 2.00` 基线漂移（未改基线）。
- 前端：`npm run build`（vue-tsc + vite build）通过。
- 工作区状态：锚点 `0758492` 之后的本轮改动尚未提交。

## 收尾补丁（复核后）

- 清理残留配置：`.env.example` 删除 `EMBEDDING_API_KEY`，`src/main/resources/application-dev.yml` 删除 `embedding:` 配置段；`HANDOFF.md` 更新后端全量回归命令（审批测试已不挂起，无需排除）。
- `background_command` 纳入命令类上限：`AgentPolicy.Reasoning.toolContentLimit` 给它 8192，`ReActAgentService.truncateForContext` 同样按尾重预览；`AgentPolicyTest` 补充断言。
- `WorkspaceFileService` 三处边界加固：
  - `assertNotToolSpillWriteTarget` 改为双向包含判断（禁止删除/改名落盘目录的祖先目录）；
  - 新增 `realPathBestEffort`：目标尚不存在时沿最近存在祖先解析符号链接，阻断通过软链接父目录在落盘目录内新建文件；
  - `resolveInToolSpill` 要求父目录必须直接是落盘根目录（拒绝子目录扩大白名单），真实路径同样校验。
  - `ToolResultSpillIntegrationTest` 补充祖先删除、软链接父目录新建、子目录文件拒绝用例。
- 用户确认「计划未完成提醒」导致 `runtime-plan-incomplete` 从 2 轮变为 3 轮属预期行为；`eval/baselines/runtime-baseline.json` completion `avg_rounds` 更新为 2.0，`RuntimeEvalGate` 全绿。
- 验证：`AgentPolicyTest` / `ToolResultSpillIntegrationTest` / `WorkspaceFileServiceTest` / `RuntimeEvalGate` 全部通过；受影响 20 类汇总 **197 tests / 0 failures / 4 skipped**。
