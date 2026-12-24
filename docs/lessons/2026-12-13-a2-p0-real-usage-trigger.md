# A2-P0/P1/P2：真实用量触发压缩、超限兜底、按龄清理与可观测

> 日期：2026-12-13（P2 与真实模型验收于 2026-12-15 完成）。状态：P0、P1、P2 已实施，真实模型验收通过（仅剩浏览器 dogfood 目检）。关联：[A2 方案](../../.trae/specs/a1/a2.md)、[A1 规格](../../.trae/specs/a1/a1.md)、[STATUS](../STATUS.md)、[handover](../handover.md)。

## 1. 结论先行

- **触发水位从“本地估算”改成“provider 真实用量”**：`TokenEstimator` 对压缩包、反编译产物、minified 代码、中文长句会低估，出现“本地没到阈值、真实已超窗”的失败。现在每次响应后锚定 `usage.promptTokens`，下一轮只对锚点之后新增的消息做增量估算。
- **可用预算而不是整窗**：`usable = modelWindowTokens − output-reserve-tokens(16000) − safety-margin-tokens(2000)`；触发线 `usable × 0.9`、目标水位 `usable × 0.55`、单次最少回收 `usable × 0.2`。原先“窗口 80% 触发、90% 硬上限”没有为输出预留，输入 90% + 输出预算仍可能超窗。
- **一次压到目标水位**：摘要后继续回收，避免“压到刚好低于触发线 → 下一轮立刻再压”反复破坏 KV cache；`clear_at_least` 回收不足时放弃本次主动压缩（超硬上限仍必压）。
- **摘要不会被反手丢掉**：滑窗把摘要合成消息当作受保护前缀，修掉“刚摘要完又被淘汰”的路径。

## 2. 代码位置

| 关注点 | 位置 |
|---|---|
| 真实用量锚点 | [PromptUsageTracker.java](../../src/main/java/com/capsule/agentkey/agent/context/PromptUsageTracker.java) |
| 触发/水位/clear_at_least | [ContextCondenser.java](../../src/main/java/com/capsule/agentkey/agent/context/ContextCondenser.java)（`condense(messages, anchoredTokens)` / `applyTokenBudget` / `applyWindow(limit, floor)`） |
| 装配与锚点生命周期 | [ContextAssembler.java](../../src/main/java/com/capsule/agentkey/agent/context/ContextAssembler.java)（`noteRequest` / `noteUsage` / 压缩后 `invalidate`） |
| 预算计算与配置 | [ReActAgentService.java](../../src/main/java/com/capsule/agentkey/service/ReActAgentService.java) `buildContextAssembler` |
| 调用侧接线 | [AgentOrchestrator.java](../../src/main/java/com/capsule/agentkey/service/AgentOrchestrator.java)（模型调用前登记条数、usage 回来锚定，含收尾生成路径） |
| 配置项 | [application.yml](../../src/main/resources/application.yml)（`agent.context.condense.*`） |

## 3. 关键取舍

1. **只放大不缩小**：`scale = 真实占用 / 本地估算` 钳在 `1..3`。provider 的 prompt 含系统提示与工具 schema，本地估算不含，比例天然略大于 1；只在接近窗口时使用，避免把固定开销误当内容密度。真实小于本地时按 1 处理，宁可不早压。
2. **目标水位不动最近窗口**：主动回收只清 `[任务态/摘要之后, 最近 6 条之前)`；之后仍超硬上限才允许继续淘汰最近窗口。用户明确要求“最近几条绝不压缩”。
3. **压缩后立刻失效锚点**：否则下一轮继续用压缩前的巨大值判断，会连续压缩。
4. **未到触发线只做零成本折叠**：语义折叠每轮都跑，摘要与滑窗只在触发线以上跑。

## 4. 验证

| 用例 | 结论 |
|---|---|
| `ContextCondenserTest`（15 例，含新增 4 例） | 真实用量 900 而本地仅 608 时仍触发压缩；锚点 700 不压；一次压到目标水位 300；可回收 10 < clear_at_least 300 时跳过 |
| `PromptUsageTrackerTest`（5 例） | 锚点 + 增量估算、无锚点回退、只登记请求不锚定、压缩后失效、消息变少自动失效 |
| `ContextAssemblerTest`（10 例） | 计划注入/检索注入行为未变，压缩只在触发线以上发生 |
| `ReActAgentServiceTest` / `AgentOrchestrator*Test` / `ScriptedAgentLoopTest` / `StreamPublisherTest` / `LongSessionOfflineRunner` | 全部通过（`mvn -o`，离线） |

## 5. 后续（未做）

- **P2**：按龄清旧工具输出（L1）、摘要提示词七类清单、压缩次数可见与连续 3 次提示、压缩事件在前端时间线展示。

## 5.1 真实模型验收（2026-12-15，deepseek-v4.1-flash @ qianwen MaaS）

- **L1/L2 不触发压缩** ✅：`l1-single-module-refactor#r01` 峰值 10667 tokens、`l2-cross-file-scope-review#r01` 峰值 10050 tokens，两者 `compactionCount=0`、`contextLengthErrors=0`、任务成功；level 汇总 `compactionCountMedian=0`。报告：`eval/runtime-reports/long-session-20261215-182101-766.json`。
- **L3 接近窗口触发并完成任务** ✅：`l3-30turn-goal-keeping#r01`（30 轮）+ 窗口压到 40000（触发线 19800、目标 12100），`compactionCount=12` 的锯齿循环（压缩→回涨→再压缩，每 2~3 轮一次），峰值 21418 始终低于硬上限 22000，全程 0 次真实超限报错，任务成功收口。报告：`eval/runtime-reports/long-session-20261215-185013-208.json`。
- **支撑改动**：`LongSessionLiveRunner` 新增 `P7_02_MODEL_WINDOW_TOKENS` 开关（压低窗口让触发条件在真实数据集可复现），窗口值与批次指纹都随报告落盘（`model_window_tokens`）。
- **经验**：真实数据集峰值（L2 约 1 万 tokens）远低于 128k，验收「接近窗口才压缩」必须显式压低窗口；锯齿循环的压缩次数与轮次线性相关是健康表现，判定异常要看「峰值是否越过硬上限」与「是否出现 contextLengthErrors」，而不是压缩次数本身。

## 6. P1 追加：超限报错兜底

- **分类**：[ContextLengthErrors.java](../../src/main/java/com/capsule/agentkey/agent/context/ContextLengthErrors.java) 沿 cause 链匹配 `context_length_exceeded`、`maximum context length`、`prompt is too long`、`context window`、`too many tokens`、`reduce the length of the messages`；先命中鉴权/限流/5xx/超时特征则一律不重试。
- **强制压缩**：`ContextCondenser.compactForced` 与 `ContextAssembler.compactNow` 跳过触发线和 `clear_at_least`——真实请求已经失败，“回收不够多”不再是放弃压缩的理由；仍然只压发送副本，权威消息与工具副作用不变。
- **重试边界**：[AgentOrchestrator.java](../../src/main/java/com/capsule/agentkey/service/AgentOrchestrator.java) 主循环内最多 `agent.context.condense.max-retries`（默认 2）次，只重试模型调用、不重跑工具，每次重试重置锚点并重新登记消息条数；重试前推送“已压缩后重试第 N 次”的可见分段。
- **验收**：`ContextLengthErrorsTest`（特征识别 + 429/401/503 排除 + cause 链）、`ContextCondenserTest#强制压缩跳过触发线与clearAtLeast`、`ScriptedAgentLoopTest`（先超限后成功＝2 次调用；429 只调 1 次即失败）。
- **未做**：压缩事件尚未进入前端时间线与评测报告（`compactionCount` / `contextLengthErrors`），随 P2 一起做。

## 7. P2 追加：L1 按龄清理、七类清单与压缩可观测

- **L1 按龄清理**：[ContextCondenser.java](../../src/main/java/com/capsule/agentkey/agent/context/ContextCondenser.java) `clearOldToolOutputs`——保护窗口之外 ≥200 字符的 tool 输出换成占位符（原工具名 + 原 token 数），`tool_call_id` 与位置不动、调用参数保留，协议不破；压缩轮内先 L1，回收够就不再付摘要成本。
- **七类清单**：`summarizeWithModel` 系统提示逐项列目标/决策/签名/错误/测试/环境约束/待办，缺类写「无」不编造。
- **可观测**：压缩事件 `CompactionEvent` → `CONTEXT_COMPACTED` Run 事件 + `context_compacted` SSE + 消息 trace `compactions` 字段；前端时间线在诊断/验证之后展示「上下文压缩第 N 次：X → Y tokens」。
- **拆分建议**：累计压缩 ≥ `thrash-guard-count`（默认 3）时事件带 hint，每个 run 只提示一次。
- **评测**：LongSessionLiveRunner 按 case 记 `compactionCount` / `contextLengthErrors`，level 汇总记中位数与总和。
- **顺带修掉**：`applyWindow` 在「最后一条消息单独超预算」时 `working.get(cut)` 越界的潜在崩溃（补 `cut < size` 守卫）。
- **验证**：`ContextCondenserTest` 新增 4 例、`PromptUsageTrackerTest` 峰值用例、`ScriptedAgentLoopTest` 集成用例（3 次超限 → 3 次强制压缩，hint 恰好一次落在 count=3）、前端 `streamService.test.ts` 解析用例；回归 `AgentOrchestrator*Test` / `StreamPublisherTest` / `LongSessionOfflineRunner` 全绿。
- **经验**：写压缩集成测试时，强制压缩必须真的有可回收量——默认 128k 窗口下小上下文压不出事件，要把 `modelWindowTokens` 一并调小；断言按「forced 事件数」而非「事件总数」，主动压缩轮次会叠加。

## 6. A2-P3：模型窗口从元数据读取（2026-12-15）

- **动机**：窗口此前是静态配置 128k，对窗口 200k 的 Claude 或 1M 的 Gemini 会过早压缩；对小于 128k 的模型会过晚触发、直接撞 provider 超限。这是 a2.md 开放问题 1。
- **做法**：新增 `ModelWindowCatalog`（本地模型目录，与 Cline 的 known-context-window 表同构）：精确模型名 → 最长前缀匹配（deepseek 128k、claude 200k、gemini 2.0/2.5 1M、gpt-4o 128k、gpt-4.1 1M、o3/o4-mini 200k），只收录公开文档数值稳定的模型族；中转 MaaS 派生名（如 deepseek-v4.1-flash）靠族前缀兜住。`buildContextAssembler` 按「显式配置 > 目录 > 默认 128k」解析并 log 来源；`model-window-tokens` 默认从 128000 改为 **0 = 自动**，显式值仍优先（验收压窗、人工覆盖不受影响）。LongSessionLiveRunner 报告的 `model_window_tokens` 同步改为目录解析口径。
- **刻意不做**：provider 元数据（OpenRouter `context_length`）需要把 provider 穿透进 `execute()` 链路，改动面大，留作增强；目录估错方向的兜底由 A2-P1 超限兜底承担（强制压缩 + 重试，不中断对话）。
- **验证**：新增 `ModelWindowCatalogTest` 6 例（精确/前缀/大小写空白/未知空/两级优先级）；回归 `ContextCondenserTest` / `PromptUsageTrackerTest` / `ContextAssemblerTest` / `ScriptedAgentLoopTest` / `ReActAgentServiceTest` 全绿。
- **经验**：改配置默认值语义（128000→0 自动）时，先 grep 该字段的全部消费点——验收 runner 的报告口径也要跟着换，否则报告与运行时窗口口径漂移，跨批次比较会失真。

## 7. A2-P4：输出预留动态化（2026-12-15）

- **动机**：预留固定 16000——对输出上限 64k 的 claude-sonnet-4 等模型，「输入压线 + 大输出」仍会顶爆窗口（只能靠 P1 兜底）；对 8k 输出的模型则浪费预算、过早压缩。规格原文就是 `max(maxOutputTokens, 16000)`（Claude Code 取 max(maxOutput, 20k)，同构）。
- **做法**：`ModelWindowCatalog` 增加 `MAX_OUTPUT_PREFIXES`（长前缀优先：gemini-2.5 65536、gpt-4.1 32768、o3/o4-mini 100000、claude-sonnet-4 64000、claude-opus-4 32000；deepseek/gpt-4o/claude 3.x/gemini 2.0 等小输出族收录为语义完整，实际由 16k 下限兜底）。`resolveOutputReserve(model, configured)`：`>0` 显式优先；`0`（新默认）= `max(目录输出上限, OUTPUT_RESERVE_FLOOR_TOKENS=16000)`。未知模型回落 8192 → 下限 16000，与旧行为一致。
- **顺带的教训**：`ScriptedAgentLoopTest` 逐轮压缩用例原来设 `condenseOutputReserveTokens=0` 表达「零预留」，0 改为「自动」后语义反转（解析成 16000，把 1200 窗口压成可用 1，主动压缩每轮触发、hint 落点漂移）。测试改设显式 `1` 保留原意图。**凡是「0 = 自动」的配置，旧测试里为表达字面 0 而写的用例都要复查**。
- **验证**：`ModelWindowCatalogTest` 增至 11 例（输出上限长前缀/小输出保守默认/预留两级优先级）；`ScriptedAgentLoopTest` 21 例、`ContextCondenserTest` 等压缩回归全绿。40k 显式窗口下 deepseek 预留仍为 16000（max(8192,16000)），L3 验收数字口径不变。

## 8. dev 后端重启的环境变量与内嵌 PG 坑（2026-12-15）

- **坑 1：漏 `DESKTOP_DATA_DIR` 会撞旧锁**。手工重启后端时漏设该变量，desktop profile 落到默认数据目录 `~/.lunargold/desktop/db`，读到远古残留的 `postmaster.pid`（pid 已死但删除失败），启动报 `recoverStaleLock` 异常。dev 数据目录实际固定在 `build/dev-desktop-data`（local-token、aes.key、db、日志都在此）。
- **坑 2：漏 `DESKTOP_PG_RUNTIME` 会 "No postgres binaries found (Windows/x86_64)"**。`spring-boot:run` 的 classpath 没有内置运行时（那是 `-Pwith-pg-runtime` 打包才有），必须显式指向 `build/pg-runtime/pg-runtime-*.txz`。
- **正确姿势**：直接用 [dev-desktop.ps1](../../scripts/dev-desktop.ps1)，或在手工命令里带全四个变量：`JAVA_HOME`、`AES_MASTER_KEY`（读 `build/dev-desktop-data/aes.key`）、`DESKTOP_PG_RUNTIME`（pg-runtime txz）、`DESKTOP_DATA_DIR`（`build/dev-desktop-data`）；压缩 dogfood 另加 `AGENT_CONTEXT_MODEL_WINDOW_TOKENS=40000`。
- **坑 3：孤儿 postgres 进程的甄别**。`Stop-Process -Force` 杀 java 后端时，同 job 对象的内嵌 PG 会被连带终止（`postmaster.pid` 残留但进程已死）；机器上还可能有一套无关的独立 PostgreSQL（pg_ctl 启动、服务账户、taskkill 拒绝访问、监听 5433）。甄别方法：对 `postmaster.pid` 第一行的 PID 做存活检查 + `Get-NetTCPConnection -OwningProcess` 看端口，不要见到 postgres.exe 就强杀。残留 pid 文件由 `recoverStaleLock` 在下次启动时自动清理。

## 9. 方案 A：推理强度默认 STANDARD + 接近轮上限自动放宽（2026-12-17）

- **动机**：dogfood 中重读取任务在 MEDIUM（STANDARD，30 轮）撞顶被强制收口，总结仓促。让用户手切「高推理强度」不直观——像 Trae 那样平时不暴露档位更顺滑。但 `maxToolRounds` 是防无限循环的服务端硬约束，**不能交给模型自己决定**。
- **做法**：[AgentOrchestrator.java](../../src/main/java/com/capsule/agentkey/service/AgentOrchestrator.java) 主循环内，当默认 `STANDARD` 档位、`remainingRounds <= 3` 且 `round > 0` 时，自动把 `roundLimit` 从 30 提到 `DEEP` 的 60（仍受 `runContext.maxToolRounds()` child 上限约束），每个 run 只放宽一次。放宽后注入一条 user 消息「已自动扩展工具调用轮次至 60 轮，请继续完成任务，无需仓促收口」，并把 `budgetHintSent` 重置为 false，让收口提示按新上限重新计时。
- **关键边界（来自经验）**：放宽只改运行时局部变量 `roundLimit` 与 `relaxed`，**绝不修改持久化用户设置或共享 `policy`**，避免污染跨会话行为；只对默认 `STANDARD` 生效，尊重用户显式选择的 LOW/FAST 与 HIGH/DEEP。
- **验证**：`ScriptedAgentLoopTest#默认STANDARD接近轮上限时自动放宽到DEEP`——32 轮工具调用 + 收尾，断言 COMPLETED、`modelCalls > 30`、且「已自动扩展工具调用轮次」消息注入模型上下文；日志显示「第 28 轮自动放宽 STANDARD→DEEP：30 -> 60」。全量 `ScriptedAgentLoopTest` 无回归。
