# Lunar Gold（金月）· 项目状态速查

> 进入项目先读这一页；细节按「文档导航」跳转，本文只保留当前状态与产品边界。
> 更新日期：2026-12-04；基线提交 `d68f966`（master）。0.1.4 于 2026-11-24 发布（tag `v0.1.4`，GitHub Release 已公开）：插件中心/插件管理器、安装包内置 Node 运行时、橙色主题、拖拽上传、R8a 任务边界与停止原因等。R8b～R8e、联网搜索产品化、P8-01 收口已提交。**2026-11-30**：完成 L1/L2/L3 新口径 30 例基线（三层各 10/10），并新立项 R9 定位与差异化建设（见 [POSITIONING_PLAN.md](POSITIONING_PLAN.md)）。**2026-12-02**：完成 B28 多厂商 API 适配——Key 可配置自定义 base-url，模型列表从各厂商 `/models` 实时读取，聊天/摘要/截图/记忆按会话 provider 路由。**2026-12-03**：完成 SA-03 连续只读子任务有界并行（默认及上限 2、可下调 1）；随后完成 G1（10 例 × 3 组真实对照，结论保持默认关闭）、G2（准入/成本边界、只读 child 恢复、失败调用用量记账、证据门禁）、G3（FACTS 结构化回灌，8 例 × 3 臂质量 8/8/8、漏项 0）与 G4（计划驱动暴露：简单请求每次省 2 882 prompt token，正样本委派 16/16、质量 16/16）。子智能体于 2026-12-05 完成 G1 完整对照与 G2 IMPLEMENT 验收后默认开启，剩余边界见 [子智能体实现总结](agent-subtasks-summary.md) §7。
**2026-12-04**：G5 发布门槛执行完成：UI 验收 8 项中 7 项 PASS（2/2 委派、原地展开、并行收口、断线重连、380px 窄窗、完成后回看），重试状态项因前端无独立「重试中」状态转 G6；决策为**保持默认关闭、先灰度**。验收中发现并修复 P0：`/api/settings/{defaults,models,providers}` 返回裸 JSON 与前端 `unwrap()` 契约不符，导致设置页「尚未配置模型」、聊天回落 `deepseek-chat` 后 404；已统一包 `ApiResponse` 并补契约测试。
> 后端 **984 tests**（0.1.5 发布前；`mvn -o test`：0 failure / 0 error / 18 skipped）。真实模型 smoke 已用代理 base-url 跑通：`/api/settings/models` 返回 193 个实时模型，会话以 `provider=DEEPSEEK + base_url=代理地址` 完成对话并落库。前端 `vue-tsc` 通过、Vitest **165 例**通过、Playwright 3 条通过。真实模型门禁：**新口径 30 例（L1/L2/L3 各 10）三层均 10/10、95% 下界 0.7225**，见 [TESTING.md](TESTING.md) §4.0；评测已降为发版前 smoke（L4～L8 未跑）。**0.1.5 于 2026-12-04 发布（tag `v0.1.5`，GitHub Release 已公开）**：子智能体协作（委派/角色/只读并行/FACTS 回灌/计划驱动暴露，当时默认关闭）、思考链升级（真实推理内容 + 计划骨架分组 + 外层摘要精简）、token 用量随消息持久化、规则文件管理、多厂商 base-url 与架构图一期。
**2026-12-05**：子智能体完成完整真实评测（G1 10 例 × 3 臂 30/30、G2 IMPLEMENT 3/3）与人工 UI 验收，`agent.subtasks.enabled` 默认改为 `true`；只读并行默认由 2 降为 1（G1 实测并行仅快 5% 却多耗 9% token），需要并行时设 `AGENT_SUBTASKS_READ_ONLY_PARALLELISM=2`。
**2026-12-05**：命令执行对齐主流 shell 模型完成 P1（P1-1～P1-5）：桌面端默认由 `cmd` / `/bin/sh` 解释命令（`workspace.command.mode=shell`），管道、串联与内联脚本可用；Web/多租户/测试保持 `restricted`。新增 `ShellCommandPolicy`（允许前缀 + 内置拒绝，预检先于审批）、`/api/settings/command` 与设置页「命令执行」允许/拒绝列表（V35 `user_setting.command_allow/command_deny`）；`FULL` 切换固定提示「金月将拥有完全权限」。P2 沙箱未开始，见 [COMMAND_SHELL_MODE_PLAN.md](COMMAND_SHELL_MODE_PLAN.md)。
**2026-12-06**：命令沙箱完成 P2-1～P2-8。P2-6 的「给工具链目录授包 SID」被推翻，改用**低完整性（Low IL）**启动器（P2-7）：不再要求用户把 node/mvn 装到特定位置，`java`/`mvn`/`node` 在沙箱内原地可用；AppContainer 降为显式严格模式。P2-8 把桌面端默认档从 `full` 切到 `workspace-write`，真机冒烟 `git`/`mvn` 在 Low IL 下可用，全量 1074 例通过。见 [SANDBOX_PLAN.md](SANDBOX_PLAN.md) §4.2 / §8。

## 一句话定位

Lunar Gold 是本地优先、可控、可验证的 AI 编程工作台，桌面端是首个完整客户端。Phase 0～7 已收口，R8「会话状态与上下文治理」代码已交付；长任务评测 L1～L3 新口径 30 例已全部达标。**当前主线：R9 定位与差异化建设**（M1 已开工，见 [POSITIONING_PLAN.md](POSITIONING_PLAN.md)）。

## 当前主线：R9 定位与差异化建设（M1 进行中）

| 里程碑 | 内容 | 状态 |
|---|---|---|
| M0 | 文档收敛 + 评测降为发版前 smoke | 已完成（2026-11-30） |
| M1 | 架构图一期：依赖图 + 语义缩放 + 架构简报 | 进行中：依赖图 + 架构简报 + 只读接口已落地（16 例单测）；语义缩放 UI、简报注入 A/B 待做 |
| M2 | 首启体验：demo 仓库 + 一键任务 + 撤回演示 | 未开始 |
| M3 | 撤回完整性：`run_command` 副作用纳入撤回与变更版本 | 未开始 |
| M4 | 架构图二期：方法级调用图 | 未开始 |

范围、验收与风险见 [POSITIONING_PLAN.md](POSITIONING_PLAN.md)。

## R8 会话状态与上下文治理（已收口）

| 子项 | 状态 | 已完成内容 | 剩余 |
|---|---|---|---|
| R8a 任务边界 | 已完成（已提交） | `agent_run.stop_reason`（V27）+ 中断标记 + 上一轮停止的 system 段 | — |
| R8b 结构化任务态 | 已完成（已提交） | `TaskState` 只读投影、system 后注入、按 turn 整组裁剪、历史工具轨迹压缩 | 真实模型 A/B |
| R8c 统一上下文管线 | 已完成（已提交） | `ContextPipeline` 单一入口、`TokenEstimator`、四字段摘要、`CONTEXT_REPORT` 每轮回放 | 真实模型 A/B；token 收益 |
| R8d 注入收敛与裁剪调优 | 已完成（已提交） | 任务态按需注入、objective 取本轮、目标可清除（V29 + 两接口）、窗口比例裁剪（默认关）、工具结果头尾剪枝 | 窗口裁剪 A/B 后再定默认值 |
| R8e 提示词场景拆分 | 已完成（已提交） | `qa`/`coding` 分场景、`PromptScenarioSelector` 自动判定、qa 不注入旧任务态、`promptScenario` 可观测 | 真实会话误判率抽样 |
| 联网搜索产品化 | 已实现并验证（已提交） | Tavily BYOK、开关默认关闭、按 ready 暴露工具、系统提示分联网/未联网、设置页与聊天页入口 | 回答来源 URL 稳定性 |

> 逐条实现与测试结论见 git 历史（原 UPDATE_PLAN 14.12.7，文档已收敛）。

## R7 长任务能力（收尾）

| 子项 | 状态 | 已完成内容 | 剩余 |
|---|---|---|---|
| R7a 评测扩容 | 已完成 | 每层 n≥10（L1/L2/L3 各 20）；`LongSessionStatsGate` 预注册阈值（Wilson 95% 下限、memoryProbe、provider 失败率、基线退化） | L1/L2 正式基线已出；L3 待在当前代码上重跑 |
| R7b Run 级断点续跑 | 已完成 | 轮末写 `agent_run.checkpoint_json` + `CHECKPOINT` 事件；重启后 `FAILED/PROCESS_RESTARTED` 并保留断点；`POST /api/agent/runs/{runId}/resume` + 前端「继续执行」；真实 `taskkill`→重启→resume E2E 通过 | 审批中/等待用户输入仍终止；仅支持手动触发 |
| R7b-live 续跑完成率 | 部分完成 | `P7_02_RESUME=on` A/B runner + `LongSessionResumeGate` 已落地；Key 冒烟 n=1 通过（直接执行与续跑均 success，`resumeInjected=true`） | L1 全量 20 对（约 3-4h）、L2/L3（10h+）待确认后执行；尚无完成率结论 |
| L1～L4 门禁验证 | 部分完成（L1/L2 达标） | **L1 n=30：26/30（86.7%），95% 下界 0.7032 ≥ 0.5**，工件正确 29/30，process 失败 3 例全为已知 `minToolFailures=0` 绕过；**L2 n=20：20/20（100%），下界 0.839 ≥ 0.5**，两数据集各 10/10，审批/scope/审查/多轮计划门禁全达标（首跑 7 例因本地断网作废，已补跑）。L3/L4 的历史 n=1 数字来自 `ed017aa` 之前，不可引用 | L3 在当前代码上重跑（记忆保持 + 检查点摘要）；L4 复验；L5 完成强校验真实模型验收 |
| R7c 长任务剩余项 | 代码完成，真实模型待验收 | L5 完成强校验：无 `verify.json` 时按 pom.xml / build.gradle / package.json / go.mod / Cargo.toml / tsconfig.json 自动探测，同仓库多个构建文件按固定顺序全部执行（最多 3 条、相同命令去重）；连构建文件都没有的**纯 Java** 工作区退回有界全量源码编译（深度 12 / 2000 文件 / 10 MiB，混合语言与超限降级 UNAVAILABLE）；计划步骤支持工件/验证证据契约，完成与收口都重新核对；压缩后对被省略历史做本地检索型记忆（默认关闭）；子智能体：根 Run 可委派最多 4 个子任务，连续 Explore/Review 只读批最多 2 路并行（可下调 1），Implement 保持串行，深度 1、独立 Run/事件/验收，父 Run 全部子任务 SUCCEEDED 才允许完成（默认关闭）；子任务角色（Explore/Review/Implement）派生权限与 REQUIRED/OPTIONAL 失败隔离；父 SSE 引用式 `subtask_event`（childRunId + child seq，不复制 child 载荷、不写父事件表），气泡内统一执行时间线展示计划/思考/工具/子任务/验证，子任务按 childRunId 原地展开，断线恢复保留角色与起止时间，子任务快照随消息 trace 落库（完成后/刷新后仍可回看）；输入区计划/子任务条与工作台「计划」tab 已移除；子任务续跑、审批/询问不暂停父 Run、检索记忆不破坏 tool 配对均有离线用例 | 真实模型 A/B 用户已确认暂缓，待 key 就绪后执行（检索记忆、续跑完成率）；G1-G4 已完成：G1 建立 10 例 × 3 组真实对照基线，G2 修复准入/成本、child 恢复、失败用量记账与证据门禁，G3 完成答案保真（质量 8/8/8、漏项 0），G4 完成计划驱动暴露（简单请求每次省 2 882 token、正样本委派 16/16）；结论保持默认关闭；G5 UI 真实交互验收 7/8 PASS（重试项转 G6），G6 已补齐 `RETRYING` 状态、child 计划标题截断与提示词约束、用户默认权限回落、380px 路径标题可读；深度 1 与手动续跑范围不变；无构建文件的混合语言目录仍需显式配置（同仓库多构建文件已按序全部验证）；检索记忆需先开启 condense 才有省略候选 |
| P3-08 干净机器验收 | 未开始 | — | Windows 干净机器完整任务 + 所有者确认 |

判定规则：**L1～L8 全部达标才能宣称「具备长任务能力」**；当前 L1（单轮闭环）与 L2（多轮协作/审批/scope）已达预注册统计门禁，L3 及以上的长会话能力尚未在当前代码上验证，仍只可表述为「中等长度任务稳定」。

## 当前能力边界（用户可见）

- 可执行多轮长会话：计划跟踪、循环保护、可选上下文压缩（默认关闭）
- 上一任务未完成时，聊天页输入区上方显示「上一任务未完成：<目标>」横幅并可「清除」；运行中不显示，清除后旧 Run 不再注入任务态
- 提示词按场景自动选择：无工作区或纯知识问答走 `qa`，涉及代码/文件/执行意图走 `coding`；`scenario-detect.enabled=false` 可一键回退到全走 coding
- 联网搜索为 BYOK：在「设置 → 模型服务」保存 Tavily Key 并打开开关（默认关闭）；只有「开关开启 + Key 可用」时模型才看得到 `web_search` / `fetch_webpage`
- 模型服务为 BYOK 多厂商：内置 DeepSeek / OpenAI / 智谱 / Moonshot / 硅基流动 / Ollama / Anthropic / Tavily，也可填任意 OpenAI 兼容 base-url；模型列表来自该 provider `/models` 实时返回，会话与默认值记住 provider。Anthropic 原生 `/v1/messages` 不支持直接聊天（需兼容网关），推理参数 / 视觉 / 上下文窗口无法从 `/models` 自动识别，未知模型只开放「自动」
- 执行中可调用 `ask_user_question` 向用户提问（仅 root agent；卡片默认不设等待上限，靠停止/取消退出，可用 `AGENT_ASK_USER_MAX_WAIT_SECONDS` 配置；断线可还原卡片；推荐项由智能体标注）
- 崩溃后仅 `RUNNING` 可手动续跑；工具副作用按 at-least-once 语义可能重复执行
- 尚未支持自动续跑；子智能体默认关闭，仅根 Run 可委派且深度固定为 1；连续 Explore/Review 只读批最多 2 路并行（可下调 1），Implement 保持串行；G3 委派 arm 质量 8/8/8、漏项 0；G4 计划驱动暴露在单文件任务上每次省 2 882 prompt token，正样本委派 16/16、质量 16/16；G5 UI 真实交互 7/8 PASS（重试项转 G6），G6 已补 `RETRYING` 可回看状态、child 计划标题截断、默认权限回落与窄窗路径标题可读
- 桌面端可在设置页添加本机 stdio MCP server；其命令等同本机进程执行，只应添加可信来源；0.1.4 起提供「插件管理器」（已安装列表 + 工具清单预览 + 测试连接 + 配置导入导出，引导为弹窗内轻量提示，原在线市场与安装指引页已移除；安装包内置 Node 运行时，npx 类 server 免装环境）；阶段 2/3 待办见 [POSITIONING_PLAN.md](POSITIONING_PLAN.md) §10
- 命令执行：桌面端由系统 shell 解释（`;`、管道、`-c` 可用），受允许/拒绝列表与审批约束；`FULL` 自动执行但拒绝列表仍生效；Web/多租户保持 `restricted`（token 化 + 程序白名单）。设置页「命令执行」维护允许/拒绝列表，保存即校验
- 命令沙箱：档位模型（`read-only` / `workspace-write` / `full`）+ Windows **低完整性（Low IL）**启动器已接入执行链，默认 `full`（沙箱需显式开启）。低完整性把命令令牌降到 Low、只把工作区与缓存目录标 Low，因此 `java`/`mvn`/`node` 装在哪儿都能用、不需要任何目录授权（P2-7 实测：JDK/Maven/Node 原地可用，工作区可写、已有文件可覆盖、用户目录拒写）；`appcontainer` 保留为显式严格模式（默认断网），但不再自动给工具链目录授权。沙箱生效时允许列表放宽为任意命令，隔离失败自动回退宿主并标注「未强制」，见 [SANDBOX_PLAN.md](SANDBOX_PLAN.md)
- 远程 HTTP/SSE MCP（M2）暂缓，随插件中心阶段 3 统一规划，见 [POSITIONING_PLAN.md](POSITIONING_PLAN.md) §10

## 文档导航

完整索引与「事实归属」见 [README.md](README.md)。常用入口：当前主线与排期 → [POSITIONING_PLAN.md](POSITIONING_PLAN.md)；架构实现 → [architecture/README.md](architecture/README.md)；命令与排障 → [operations.md](operations.md)；评测方法与基线 → [TESTING.md](TESTING.md)；决策理由 → [decisions-remediation-and-positioning.md](decisions-remediation-and-positioning.md)。

## 改代码前先读

| 链路 | 入口 |
|---|---|
| SSE / 聊天请求 | `AgentChatController.streamChat` |
| ReAct 主循环 | `AgentOrchestrator`（`ReActAgentService` 只保留入口与装配） |
| 工具执行与审批 | `ToolExecutor` + `ApprovalGate` + `ToolRegistry.dispatch` |
| Run 状态与断点 | `AgentRunService` + `RunEventStore` + `RunCheckpoint` |
| 上下文组装 | `ContextPipeline`（单一入口）+ `ContextAssembler` + `ContextCondenser` + `TaskStateProjector`（`agent/context`） |
| 提示词与场景 | `PromptCatalog` + `PromptScenarioSelector`（`service`）、`AgentPromptProperties` |
| 联网搜索 | `WebSearchSettingsService` + `SearchTool`（未 ready 时从工具列表移除） |
| 模型调用与推理强度 | `SpringAiAgentClient` + `ModelCapabilityRegistry`（`client`）；编排层传 `ModelCallOptions` |
| 多厂商路由 | `ProviderCatalog`（内置地址/鉴权）+ `ApiKeyService.resolveProvider/chatBaseUrl`；地址经 `RunContext.modelBaseUrl` 下发到 `SpringAiChatModelConfig.create(apiKey, model, baseUrl)` |

## 已知边界

| 边界 | 说明 |
|---|---|
| 重启残局 | `RUNNING` 崩溃 → `FAILED/PROCESS_RESTARTED` + 保留 checkpoint，用户手动续跑；`WAITING_APPROVAL` / `WAITING_USER_INPUT` 终止且不可续跑 |
| 审批 | 挂起 120s 自动拒绝；残留审批随 Run 终止，不再接受批准 |
| 撤销 | `revert-run` / `revert-session` 只回滚平台记录的文件改动，命令等外部副作用不撤销 |
| MCP | 仅支持 stdio；MCP 进程失败不阻塞主流程；用户自助 server 仅桌面端，命令以当前用户权限运行，环境变量 AES-GCM 加密后存本地库；插件中心阶段 1 已随 0.1.4 交付，阶段 2/3 见 POSITIONING_PLAN §10 |
| 平台 | 当前只适配 Windows；PowerShell 5 与 NSIS 打包限制见 operations.md |
| 完成判定 | 计划收口已强制（R7b 口径），验证命令支持自动探测；纯 Java 裸源码支持有界全量编译；计划步骤可声明确定性工件/验证证据契约，候选完成与收口都重新核对，证据不满足的 completed 会降级 aborted（R7c 续）；任务规格可通过 Run 的 `requestJson.taskContract` 预置交付契约，规格覆盖的文件断言以规格为准、模型不能自拟（无该字段时休眠）；父 Run 只有在全部子 Run SUCCEEDED 后才允许 COMPLETED |
| 子智能体 | `agent.subtasks.enabled=false` 默认关闭；开启后根 Run 可调用 `delegate_subtasks`，单次最多 4 个、深度 1；连续 EXPLORE/REVIEW 只读批有界并行（默认及上限 2，`agent.subtasks.read-only-parallelism` 可下调 1），IMPLEMENT 与前后批串行；子 Run 独立 state/plan/checkpoint/event，父 SSE 只转发 `subtask` 轻量状态与带 childRunId 的审批/询问。SA-01 角色契约已落地：EXPLORE/REVIEW 派生只读权限、IMPLEMENT 继承且禁提权；串行 REQUIRED 失败即停，并行 REQUIRED 等当前只读批收口后停止后续，OPTIONAL 失败记录并继续（明细回灌父模型不阻断委派）；REPORT 验收＝正常完成＋非空摘要，不落文件不等同构建通过；`contextBrief` 注入子提示词。SA-02 已把计划/思考/工具/子任务/验证收进助手气泡的统一执行时间线，子任务可展开 child 事件；SA-03 已完成只读并行离线验证，显式传播模型地址、共享取消/预算/根 deadline，child 权限上限防止会话配置提权；G1 已完成 2 路真实模型对照，G2-G4 补齐准入/成本、child 恢复、失败用量记账、证据门禁与计划驱动暴露（`agent.subtasks.exposure`，默认 `always`），G6 补齐重试可见性（`RETRYING`）与 child 计划标题截断，仍保持默认关闭 |
| 上下文组装 | `ContextPipeline` 固定顺序 system → TaskState → 历史 → 计划快照 → 本轮；`TokenEstimator` 估算；`ContextCondenser` + `RunHistoryRetriever` 压缩与召回默认关闭 |
| 任务态 | `TaskState` 只读投影（`TaskStateProjector`）；仅当存在 pending/in_progress 步骤或上轮 `CANCELLED/FAILED` 时注入；前端横幅可清除（V29 游标），清除后旧 Run 不再投影 |
| 提示词场景 | `PromptScenarioSelector` 自动判定 qa/coding；意图词表与总开关在 `AgentPromptProperties`，可用 `AGENT_PROMPT_CODING_HINTS` 覆盖 |
| 联网搜索 | Tavily BYOK，默认关闭；用户 `TAVILY` Key 优先，`TAVILY_API_KEY` 仅兜底；未 ready 时工具不暴露给模型 |
| 推理强度 | 单一用户控件「自动 / 低 / 中 / 高」（聊天页 `reasoningEffort`，设置页为默认值），映射到模型原生参数：请求/会话 effort → `ModelCallOptions` → `ModelCapabilityRegistry` 查表 → Spring AI `extraBody`；内置 DeepSeek 家族（`reasoning_effort`：low/medium/high），未知模型只允许 `AUTO`，可用 `agent.model-capability.overrides.<model>` 声明能力；指定了但模型不支持时显式报错，不静默降级。模型目录接口返回 `supportsReasoningEffort` / `reasoningEfforts`，不支持时界面只留「自动」并说明。会话诊断记录请求值与实际线路参数（`providerAccepted` 与 reasoning token 尚未落库） |
| 窗口裁剪 | `agent.context.pipeline.enforce-token-budget=false` 默认关闭；开启后历史超 80% 窗口按 16% 整组保留，最新 turn 必留 |
| 项目指令文件 | 自动读取工作区根目录 `AGENTS.md` / `CLAUDE.md` / `.cursorrules` / `.github/copilot-instructions.md`；单文件 8000 字符、总量 20000 字符，超出截断；不递归、不跟随符号链接；优先级低于应用内显式规则 |

## 踩坑速查（完整版见 operations.md）

1. **PowerShell 5**：不能用 `&&` / `||`，用 `;`；`-Dtest=A,B` 必须加引号。
2. **`.ps1` 编码**：UTF-8 必须带 BOM，否则中文输出乱码、`irm` 下载脚本可能损坏。
3. **新增公开端点**：必须同步 `PublicApiCatalog.DECLARED` 与 `src/test/resources/contract/public-api.json`，否则应用启动自检失败（`PublicApiContractTest` 有漂移守卫）。
4. **验证用 clean**：涉及新符号时跑 `mvn clean test`；增量编译曾掩盖缺少 import 的编译错误。
5. **前端 build**：沙箱下把 `TEMP`/`TMP` 指向 `frontend/node_modules/.cache/esbuild-tmp`，避免 esbuild 临时文件删除失败。
6. **接口统一 `ApiResponse<T>`**：`/api/settings/web-search` 曾返回裸 `State`，前端按 `{code,message,data}` 解包导致永远显示「未配置」。
7. **`JavacDiagnosticsProviderTest.validJavaHasNoErrors` 偶发失败**：进程内 javac 15s 超时，机器负载高时 `available=false`；单跑或重跑通常通过，不要据此改产品代码。
