# 工具面 P0 加固：行区间读取、可全量替换、正则检索（已完成）

> 日期：2026-12-12。
> 状态：P0-1～P0-3 已完成；定向 43 例测试通过，`mvn -o -DskipTests compile` 通过。
> 范围：只改工具与服务层能力，不改主循环、审批、沙箱与数据库；未做真实模型与浏览器验收。
> 背景：[项目状态速查](../STATUS.md) 中「合格但编辑精度不足」的差距清单。

## 1. 缺口现象

1. `read_file` 只能整文件读取，超过 `workspace.max-read-bytes`（默认 100 KiB）直接截断，模型无法查看大文件的指定行。
2. `edit_file` 固定替换第一处匹配；同一段代码出现两次时，模型既改不对，也拿不到「还有几处」的信息。
3. `search_files` 只有子串匹配，无法用正则定位 `class\s+Foo`、`@RequestMapping("/x")` 这类模式；遍历深度固定 8 层，深层源码会静默漏检。

## 2. 改动

| 能力 | 改动 | 关键位置 |
|---|---|---|
| 行区间读取 | 新增 `readFile(root, path, offsetLine, limitLines)`；区间模式返回 `行号\| 内容`，仍受同一读取预算约束 | `WorkspaceFileService` |
| 读取工具参数 | `read_file` 新增可选 `offset` / `limit`（1-based），不传时行为与旧版一致 | `ReadFileTool` |
| 全量替换 | `editFile` 新增 `replaceAll` 重载，返回 `EditOutcome(occurrences, replaced)`；旧签名保留并委托 | `WorkspaceFileService` |
| 替换提示 | `edit_file` 有多处匹配且只替换第一处时，结果明确提示可设 `replaceAll=true` | `EditFileTool` |
| 正则检索 | `searchInFiles` 新增 `regex` 重载；无效正则在建 Pattern 时转成 `BusinessException`，模式长度上限 500 字符 | `WorkspaceFileService` |
| 检索工具参数 | `search_files` 新增可选 `regex`，默认 false 保持旧行为 | `SearchFilesTool` |

保持向后兼容：三个工具名、必填参数与默认行为均未变，已有脚本与评测用例不需要改。

## 3. 测试暴露的真实问题

单元测试直接 `new WorkspaceFileService()`，`@Value` 字段全为 0，导致：

- 行区间读取的读取预算 `maxReadBytes = 0`，第一行就判定超限；
- `editFile` 走整文件读取时被截断成空内容，任何替换都报「找不到原文」；
- `Files.walk` 深度 `maxListDepth = 0`，正则检索只遍历根目录，永远 0 命中。

处理：区间读取增加 `maxReadBytes > 0` 守卫；测试用 `ReflectionTestUtils` 注入生产默认值。这条经验对后续新增服务测试同样适用——**脱离容器时不要假设 `@Value` 有值**。

## 4. 验证

- `mvn -o "-Dtest=WorkspaceFileServiceTest,ToolRegistryTest,ToolExecutorTest,ScriptedAgentLoopTest" test`：43 例通过，0 failure / 0 error（2 例软链接用例按平台跳过）。
- 新增用例覆盖：行区间内容、越界提示、默认只替换第一处并报告总数、全量替换、正则命中、非法正则拒绝。

## 5. 边界与后续

- 未实现：按行号锚定的 patch、多文件原子编辑、`find_files` glob 工具、跨文件重命名（LSP rename）。
- `read_file` 仅区间模式带行号；整文件模式保持原样，避免破坏既有提示词与评测假设。
- `search_files` 仍是逐文件 `readAllLines`，超大文件会整读后跳过；后续可改为流式逐行匹配。
- 未跑真实模型验证模型是否会主动使用 `offset` / `limit` / `regex` / `replaceAll`，需在下一轮 dogfood 中观察工具调用参数分布。

## 6. 追加：遍历深度收口（A1-03 完成）

首轮只做了正则，深度仍固定 8 层，深层源码会静默漏检。本次把「固定深度」改为「高深度安全上限 + 扫描文件预算」：

| 项 | 旧值 | 新值 | 说明 |
|---|---|---|---|
| `workspace.max-list-depth` | 8 | 64（0 表示不限制） | 只作为防扫全盘的最后保险，常见项目 10~17 层不再被截断 |
| `workspace.max-scan-files` | 无 | 20000 | 真正的遍历边界；达到上限提前停止并标记截断 |

- `searchFiles` 返回 `SearchOutcome(hits, scannedFiles, truncated)`，`searchInFiles` 保留为兼容包装。
- 空结果不再笼统说「最多遍历 N 层」，而是报告「已扫描 N 个文件」；达到扫描上限时明确提示结果不完整，避免把「没扫到」误读成「不存在」。
- `findFilesByName`（@ 引用）同步改用同一深度与扫描预算，避免 @ 选择器在深目录下也漏文件。
- 测试新增：11 层深文件可命中、扫描上限触发 `truncated`、按文件名可命中深层文件。
- 定向 `WorkspaceFileServiceTest`（14 例）与 `ProjectBriefServiceTest`（4 例）通过，2 例软链接按平台跳过。

> 注意：`IndexAbEvalRunner` 等评测夹具仍显式设置 `maxListDepth=3` 来构造「搜索看不到深文件」的场景，本次改动不影响这些夹具；但 `docs/TESTING.md` 中「生产默认 8」的描述已同步改为 64 + 扫描预算。

## 7. 追加：截断可观测与执行摘要

### 7.1 不让截断静默

`max-scan-files` 到顶后原先只有返回值里的 `truncated` 布尔量，日志层看不见。补两处：

- `searchFiles` 达到上限时 `log.warn`，打印 root、pattern、scanned、limit、hits、depthLimit 与最后扫描到的文件路径。
- `findFilesByName`（@ 引用）同样在预算耗尽时告警，避免文件名选择器静默截断。
- 工具结果显式带 `truncated=true`，并保留「结果不完整、可缩小 glob 或调高上限」的说明。

### 7.2 执行摘要对齐 Trae

- `executionTimeline.ts` 新增 `toolActionSummary`：按读取 / 编辑 / 搜索 / 目录 / 命令 / 联网 / MCP 聚合计数，失败调用不计入。
- `ExecutionTimeline.vue` 在折叠状态行展示摘要，例如「已完成 · 12 秒 · 已读取 5 个文件，编辑 2 个文件，搜索 2 次」，用户不展开也能知道这一轮做了什么。
- 新增 `frontend/e2e/execution-summary.spec.ts`，用 Playwright + Edge 仿真 SSE 验证摘要文案与渲染，截图 `frontend/test-results/a1-execution-summary.png`。
- 验证：后端 `WorkspaceFileServiceTest` 14 例、前端 Vitest 4 例、`vue-tsc --noEmit`、Playwright 1 例全部通过。

## 8. 追加：大文件编辑截断止血

`editFile` 之前复用 `readFile` 读取内容，而 `readFile` 在超过 `max-read-bytes`（默认 100 KiB）时会截断并追加提示；编辑后再整体写回，等于把文件尾部删掉并把提示写进源码。这是数据损坏，不是体验问题。

修复：

- 新增 `readFileForEdit`：编辑链路专用完整读取；超过 `max-write-bytes`（默认 512 KiB）显式拒绝，不写回部分内容。
- `editFile`、`EditFileTool` 的前后内容与 diff 全部改用完整读取。
- 新增回归：`maxReadBytes=1024` 时编辑 4 KB 文件、替换窗口外文本，断言文件完整；超写上限时拒绝且原文件不变。
- 验证：`WorkspaceFileServiceTest` 16 例 + `ProjectBriefServiceTest` 4 例通过。

教训：**读取路径一旦为了上下文预算做截断，就不能被写入/编辑路径复用**；两条路径必须用不同方法名区分，靠注释约束不可靠。

## 9. 追加：`find_files` glob 工具（A1-04）

- 新增 `WorkspaceFileService.findFilesByGlob`：`pattern` 不含 `/` 匹配文件名，含 `/` 匹配工作区相对路径；可选子目录与返回上限。
- 新增只读工具 `FindFilesTool`（`find_files`），描述里明确「只知道文件名时优先用它」。
- 复用 `SKIPPED_DIRS`、`max-list-depth`（默认 64）与 `max-scan-files`（默认 20000）；预算耗尽时 `log.warn` + 结果带 `truncated=true`。
- 测试新增 4 例：文件名 glob、路径 glob + 子目录限定、预算截断、非法 glob 拒绝；`WorkspaceFileServiceTest` 20 例通过。
- 前端执行时间线补了 `find_files` 标签、参数摘要、阶段归属与摘要计数，避免新工具在思考链里显示成「查找信息」。
- 仍需 dogfood 观察模型是否主动选用 `find_files`，而不是继续逐层 `list_dir`。

## 10. 追加：思考链视觉收敛

按 Trae 的呈现方式收敛三处：

- 步骤标签去掉「」：`读取 A.java`、`修改 A.java`、`搜索代码 class B`，文件名不再被括号包裹。
- 成功步骤不再显示「已完成」，只保留「进行中」「失败」；减少每行末尾的重复噪音。
- 正文不再着色：行内代码由 `--danger` 改为正文色，加粗由主色改为继承；唯一彩色是智能体引用的文件链接（蓝色）。
- 文件引用可点击：DOMPurify 默认会剥掉 `file:` 协议的 `href`，需在 `ALLOWED_URI_REGEXP` 中放行；`MarkdownContent` 拦截点击，把 `file:///D:/...` 换算成工作区相对路径后调用 `chat.openFile()`，由后端 `resolveInWorkspace` 继续做边界校验。
- Playwright 断言：成功步骤 `.step-state` 数量为 0；行内代码颜色等于正文；文件链接颜色不同于正文；点击链接后编辑器面板打开且页面未导航。

边界：目前只有 Markdown 链接形式的文件引用会变蓝可点，模型直接写裸路径（如 `src/A.java`）不会自动变成引用。

## 11. 追加：多文件原子编辑（A1-06 剩余）

- 新增 `edit_files`：`edits` 数组按顺序应用，同一文件可多条，单次最多 12 个文件 / 40 条。
- 服务层 `editFiles` 先完整读取并在内存中完成全部替换，再写临时文件、逐个 rename 提交；任一条 `oldText` 找不到或不唯一则整批不写；提交失败时恢复已提交文件并清理临时文件。
- 行号锚定 patch 明确放弃：行号会在同一批次多次编辑后漂移，改用 `oldText` 精确锚定，失败时提示先 `read_file`。
- 前端执行时间线补 `批量修改 N 个文件`（按去重文件数）、参数摘要、阶段「修改」、摘要编辑计数。
- 测试：后端 8 例（跨文件成功、整体不写入、同文件多条、原文不唯一、大文件不截断、提交中途失败恢复、条数超限、文件数超限），`WorkspaceFileServiceTest` 28 例通过；前端 Vitest 5 例、`vue-tsc`、Playwright 通过。

教训：**校验阶段零写入，写入阶段先落临时文件再 rename**。补偿式回滚在进程被强杀时没有机会执行，原文件会停在半改状态；临时文件方案下原文件在 rename 前始终完整。多文件 rename 之间仍有窗口，但这是文件系统的实践上限，不要宣称「绝对事务」。

残余风险：进程被强杀可能留下 `.agentkey-edit-*.tmp`（尚无启动清理）；`write_file` 仍是直接截断写入，未纳入原子路径。

## 12. 追加：提示词哈希必须与内容同步

全量回归时发现 `prompts/tool-notes/mcp-v1.md` 已被加入 `find_files`，但 `prompts/index.json` 里的 `sha256` 仍是旧值，`PromptCatalog` 启动即抛异常，连锁导致 65 个用例失败（不是本轮功能引入）。

规则：**改 `src/main/resources/prompts/**` 下任何提示词，必须在同一次提交里更新 `prompts/index.json` 对应条目的 `sha256`**，否则启动校验会直接失败。计算方式为文件字节的 SHA-256（小写）：

```powershell
(Get-FileHash -Algorithm SHA256 src/main/resources/prompts/tool-notes/mcp-v1.md).Hash.ToLower()
```

教训：**跨文件写入要先做全量校验再落盘**。只要边校验边写，第二条 `oldText` 失配就会留下改了一半的仓库，比单文件失败更难排查。

