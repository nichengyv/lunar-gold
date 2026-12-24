# 2026-12-19：read_file 行范围 / 摘要复用误判 / 动作提示 / 模型窗口元数据

## 1. read_file 支持行范围 + Python UTF-8 子进程环境

- **问题**：`WorkspaceFileService.readFile` 对 <100KB 文件忽略 offset/limit 返回全文，模型为看某段代码改用 `python -c` 打印行段，在 Windows 控制台触发 `UnicodeEncodeError` 反复重试。
- **改动**：
  - `readFile(root, path, offset, limit)` 对任意大小文件遵守行区间（1-based、带 `行号|`）；不传时保持整读；超读上限提示用 offset 续读。
  - `ReadFileTool` 描述/参数说明更新：看代码/文本优先用 read_file，大文件局部用 offset/limit。
  - `ContextCondenser` 删除 `isFullFileRead` 旧标记特判，L0 折叠统一按 `foldKey`（整读=path，区间=path+offset/limit）。
  - `CommandService.applyHostEnvironment` 注入 `PYTHONUTF8=1`、`PYTHONIOENCODING=utf-8`。
- **验证**：`WorkspaceFileServiceTest`、`CommandServiceShellModeTest`、`ContextCondenserTest`；真实浏览器任务日志显示模型调用 `read_file {"path":"README.md","limit":20}`。

## 2. 摘要只生成一次、之后大量 L3 淘汰

- **根因**：`applySummaryIfNeeded` 复用缓存摘要前用 `cachedSummary + newMiddleSize(fold 后)` 对比 `summarizeThreshold`。L0 折叠把旧大读取压成占位符，使中间新增历史看起来很小，总是误判无需重新摘要；但真正约束是 `applyTokenBudget` 的目标水位（token 模式 `targetTokens/scale`，字符模式 `windowChars`）。于是复用后仍超目标，L3 把未折叠的中间消息（刚读到的文件内容）整批淘汰。
- **修复**：新增 `projectedReuseSize`，按与 `applyTokenBudget` 同口径估算「替换旧覆盖段为摘要后的整份副本大小」，并扣除最近保护区稍后会被截断的超大 read_file 回收量；超过目标水位则把「旧摘要 + 新增历史」重新摘要，而不是复用后让 L3 淘汰。
- **验证**：`ContextCondenserTest#多轮新增历史超出目标水位时应重新摘要而不是淘汰新消息`（旧逻辑仅 1 次摘要且 evicted>0；修复后 2 次摘要、evicted=0、保留最近大读取）。
- **待办**：76k 窗口真实全量长会话重跑成本高，暂缓；需重点看日志中摘要次数与 L3 `淘汰` 数。

## 3. 前端当前动作提示 + 不可撤回提示精简

- **当前动作**：`executionTimeline.ts#currentActionText` 生成动作文案，优先级：等待审批（`等待你确认命令…` 等，先于 running 工具，避免审批等待时被当成已执行）→ 运行中工具（读取/搜索/查找/编辑/写入/命令/联网…）→ 活跃子任务 → `正在分析结果…` / `正在生成回答…`。`ChatMessage.vue` 在三点动画后与已有正文末尾常驻显示 `.typing-action`，`showWorking = streaming || currentAction`；样式重置避免被全局 `.typing span` 画成圆点。
- **提示精简**：删除 `ExecutionTimeline.vue` 每条命令的 `.step-side-effect` 长提示与子事件 notice 后缀；`ApprovalCard.vue` 决策处保留一次短提示「仅工作区文本文件改动可撤回，其他副作用不可撤回」；后端 `sideEffectNotice` 保留。
- **验证**：`ChatMessage.test.ts`、`executionTimeline.test.ts`、`ExecutionTimeline.test.ts`、e2e `m3-revert.spec.ts`；浏览器真实运行看到 `正在分析结果…` 且无长版提示。审批等待→通过后的 `等待你确认命令…`→`正在执行命令…` 有单测覆盖（实际审批卡片视觉未单独截图）。

## 4. 上下文窗口优先使用模型自身配置

- **现状**：原本只有静态 `ModelWindowCatalog` 目录，无模型配置字段。
- **改动**：`ApiKeyService` 每次成功拉取 provider `/models` 时解析条目上下文窗口（`context_length` / `context_window` / `max_context_length` / `max_model_len` / `max_input_tokens` / `top_provider.context_length`）并注册到 `ModelWindowCatalog`；解析优先级改为「显式配置 > provider 模型元数据 > 本地目录 > 默认 128k」；`resolveSource` 写入日志来源；`/api/settings/models` 暴露 `contextWindowTokens`。
- **验证**：`ModelWindowCatalogTest`、`ApiKeyServiceTest`、`SettingsControllerModelsTest`。实测 deepseek 官方 `/models` 无窗口字段，回落到目录 128k（日志：来源：模型目录）；返回 `context_length` 的 OpenAI 兼容网关会命中「模型元数据」。

## 5. 第二次真实任务验收（17:13–17:15）

- 共 21 轮，prompt 从 10,645 增长到峰值 49,656 tokens；128k 窗口的摘要触发线约 99k，**本次任务没有触发压缩**，所以任务 2 的「多次摘要 + 无大量 L3 淘汰」未在真实运行中得到验证。
- `read_file` 带 `offset/limit` 区间读取 9 次，全程无 `UnicodeEncodeError`，任务 1 生效。
- 若要验收任务 2，需用 `AGENT_CONTEXT_MODEL_WINDOW_TOKENS=76000`（或 80000）重跑一次会超过触发线的任务。

## 6. 思考链两区域重构 + 工作详情

- 完成后点「查看思考链」：区域一展示简要思考与决策独白（`msg.reasoning` 优先；无 reasoning 时用 `buildThoughtMonologue` 按计划/工具轨迹合成）；其下是无边框「工作详情」按钮，点击后才显示原工作过程，默认折叠。
- 工作过程：`read_file` / `search_files` / `find_files` / `find_references` / `run_command` 各自聚合成可展开分组（即使只有 1 次也可展开）；读取分组按去重路径显示「已读取 N 个文件」，组内列出每个文件与行范围，点单项再看参数/结果；命令分组显示「执行 N 条命令」，每条带「为什么执行」（优先模型 `reason` 参数，其次计划步骤标题，再按命令形态推断）。`RunCommandTool` 新增可选 `reason` 参数并提示模型填写。
- 文案区分三个动作：`read_file`=读取文件内容，`search_files`=搜索代码内容，`find_files`=按文件名查找，避免用户误以为是同一件事。
- 测试：`ExecutionTimeline.test.ts` / `executionTimeline.test.ts` 更新并新增两区域/展开/目的用例；`RunCommandToolDescriptionTest` 通过；浏览器真实任务验证通过（思考过程 → 工作详情 → 已读取 1 个文件 → 展开 README.md 与行范围）。

## 7. 76k 窗口长任务压缩真实验收（17:51–17:53，session/run 183/217）

- 临时环境：`AGENT_CONTEXT_MODEL_WINDOW_TOKENS=76000`（日志：来源=显式配置）；通过本地 `/api/agent/chat/stream` 直接发起 16 文件只读架构审计长任务（projectId=40、READ_ONLY），无需用户手动发送。
- 结果：17 轮、36 次工具调用、约 130 秒完成；共触发 **16 次压缩**，其中「上下文摘要已生成」**5 次**（覆盖历史消息 1→8→20→35→48 条），新修复的「复用摘要后仍超出目标水位 → 重新摘要新增历史」触发 **4 次**；所有压缩的 L3 **淘汰均为 0**（总淘汰 0），折叠 50 次、截断 21 次；长会话失真提示在第 3 次压缩时正常给出。
- 结论：任务 2 根因（摘要只生成一次 + L3 大量淘汰）已通过真实运行验证。
- 新发现问题（非压缩问题）：本轮模型输出完整报告后没有同步更新计划步骤状态，编排器判定 `INCOMPLETE / PLAN_INCOMPLETE`（模型已停止但计划仍有未完成步骤）；后续可评估「最终回答交付时自动收口计划」或改进计划完成检测。
- 测试后已恢复默认 128k 后端（不再带显式窗口环境变量）。

## 8. 修复计划假阴性（PLAN_INCOMPLETE）

- 根因：模型创建计划后忘记在最终回答前更新步骤状态；而 `agent.loop.plan-unfinished-nudge.max-attempts` 默认 0 关闭，`candidateCompletion` 看到未完成步骤直接判 `PLAN_INCOMPLETE`，即使完整回答已产出。
- 修复：计划未完成拦截默认改为 1 次；提示改为「计划状态未收口」：已完成的工作先 `update_plan` 标 completed 再简短确认，未完成则继续执行；system-v1/v2 prompt 增加最终答案前核对计划规则，并更新 `prompts/index.json` 的两个哈希。
- 验证：`ScriptedAgentLoopTest`（含关闭拦截仍回退旧行为、拦截提示要求 update_plan）、`RunTerminationTest`、`PromptCatalogTest` 通过；真实 6 文件定向任务（session 215）产生 4 次 plan 事件，模型主动收口，终态 `COMPLETED / NO_VERIFICATION_REQUIRED`。若模型忽略提示，仍保守返回 `PLAN_INCOMPLETE`，不伪造完成。

## 9. 真实改代码评测（3 个隔离夹具任务）

- 夹具位于 `%TEMP%\moon-eval\task1..3`，通过 API 创建临时项目绑定工作区（AUTO 权限，结束后删除临时项目，未触碰真实仓库）。
- 结果：task1 修折扣 bug 并跑通 6 个测试（10s，但产品因 Python 无 verify 配置报 `UNVERIFIED / VERIFY_NOT_CONFIGURED`）；task2 跨文件重命名 3 个文件引用+删除旧模块并自动 `VERIFY_PASSED`（13s，计划 3 步 completed）；task3 根据失败日志修 duration 解析并自动 `VERIFY_PASSED`（11s，测试未改）。
- 结论：改代码→跑测试→修复→复验闭环三类任务均通过；待改进：Python 已有测试命令但无 verify 配置时完成状态为 UNVERIFIED；可扩展 VerifyCommandDetector 识别 Python 测试，或在验证缺失时参考最终 run_command 测试结果。

## 10. 扩展 VerifyCommandDetector 识别 Python 测试

- `VerifyCommandDetector` 新增 Python 规则：根目录有 `tests/` 或 `test_*.py`/`*_test.py` 才探测；有 pytest 标记（`pytest.ini`、`conftest.py`、`tests/conftest.py`、`pyproject.toml`/`setup.cfg` 含 `pytest`）用 `python -m pytest -q`，否则用 `python -m unittest discover -v`；命令均为固定白名单文本，不拼入文件内容。
- 验证：`VerifyCommandDetectorTest`（4 个新用例）与 `VerifyServiceTest` 通过；真实重跑 task1 折扣修复（session 219，临时项目 44 已清理）自动探测 unittest 并 `VERIFY_PASSED`，终态 `COMPLETED`（约 9 秒）。
