# A1-09 成本与延迟：先观测，再决定压缩默认值

> 日期：2026-12-13。状态：已收口（观测与展示落地；压缩默认开启，按模型窗口 80% 触发）。关联：[A1 规格](../../.trae/specs/a1/a1.md)、[STATUS](../STATUS.md)、[handover](../handover.md)。

## 1. 结论先行

- **规格里“无 prompt caching”不成立**：测试 provider 的缓存一直在生效，缺的是观测。补上 `cacheRead/cacheWrite` 日志后，L1 单用例实测缓存命中约占 prompt 的 **90.2%**。
- **压缩改为默认开启，按模型窗口触发（同日修订）**：原先“默认关闭”等于完全禁用，长会话只能靠滑窗硬裁；改为在 `modelWindowTokens × 80%` 才触发摘要、`× 90%` 作为硬上限、最近 6 条与工具调用组始终保留。正常会话（L1/L2）不会走到压缩分支，只有接近窗口的长会话才摘要。
- **缓存命中做进运行详情**：`agent_run.cache_read_tokens` + 追踪面板 Token 卡片；常驻统计栏不做。

修订说明：早期结论是“默认关闭”，因为旧的 120k 字符窗口会在约 3 万 tokens 就触发压缩。用户指出大厂智能体的正确形态是“到阈值才压缩、最近几条不压缩”，完全禁用不可接受。据此把触发线改成模型窗口的 80%，正常会话不会触发，才敢默认开启。

## 2. 观测与展示改动

[SpringAiAgentClient.java#L366-L385](../../src/main/java/com/capsule/agentkey/client/SpringAiAgentClient.java#L366-L385)：

- provider 返回缓存字段时打 INFO：`model usage cache: prompt=… completion=… cacheRead=… cacheWrite=…`；
- 未映射时 DEBUG 打 `getNativeUsage()` 原文，便于确认不同 MaaS 的字段差异（DeepSeek 为 `prompt_cache_hit_tokens`，OpenAI 为 `prompt_tokens_details.cached_tokens`）；
- 不改变 `onUsage` 上报与任何默认配置。

验证：编译通过；`SpringAiAgentClientEffortTest`、`SpringAiAgentClientResilienceTest` 通过。

## 3. 用户可见展示（同日追加）

按“做进运行详情、不做常驻栏”的结论落地：

- 后端链路：`Usage.cacheRead/cacheWrite` → `AgentStreamCallback.onUsageDetail` → `StreamPublisher.UsageSink.onUsageDetail` → `ReActAgentService.StreamCallback.onUsageDetail` → `ChatStreamBridge` 累加。
- 落库：`agent_run.cache_read_tokens`（新迁移 `V38__add_agent_run_cache_tokens.sql`，初版误占 V10 与 `V10__add_message_trace` 撞号导致 Flyway 启动失败，已顺延）；`recordUsage` 增加缓存重载，`usageBySession` 汇总 `cacheReadTokens`，不改变 `totalTokens` 口径。
- 前端：追踪面板“运行详情 → Token 卡片”显示“缓存命中 90%”，tooltip 显示输入/输出与命中明细；provider 不返回时保持 0 且不展示。
- 验证：`ChatStreamBridgeTest` 覆盖 trace/落库/SSE；Playwright 用例“追踪面板的 Token 卡片展示缓存命中率”通过（Edge），截图 `frontend/test-results/a1-09-cache-usage.png`。

## 4. 实测（L1 单用例）

环境：`.secrets/live-eval.ps1`（`deepseek-v4.1-flash`，OpenAI 兼容 MaaS），`P7_02_LEVELS=L1`、`P7_02_MAX_CASES=1`、`P7_02_CONDENSE=off`。

| 指标 | 值 |
|---|---|
| 用例 | `l1-single-module-refactor#r01`，success=true |
| 模型调用 | 15 次 |
| tokens | prompt 111,622 + completion 3,212 = 114,834 |
| 耗时 | wall 100.4s，首字 5.8s |
| 缓存 | 首轮 0，之后 5,504～9,728；累计约 100,736，占 prompt 90.2% |
| cacheWrite | null（服务端自动缓存） |
| 最大单轮 prompt | 约 9,975 tokens（约 4 万字符） |

解读：

1. 首轮无缓存、后续每轮递增并稳定命中，说明系统前缀（系统提示 + 规则 + repo map）是稳定的，计划/任务态用合成 user 消息后置的设计起了作用。
2. 缓存命中使有效成本远低于表面 tokens；继续优化“少发 token”的收益要先扣掉缓存折扣。
3. 默认压缩窗口 120,000 字符 ≈ 3 万 tokens，L1 峰值约 1 万 tokens，根本不会触发；L2 也大概率不到阈值。

## 5. 效果验证与回退条件

默认开启后，用 dogfood 与 `l3-cumulative-history-memory` 两臂观察摘要后的任务成功率、tokens、延迟。出现任一情况则回退：

- 摘要后任务成功率下降，或模型反复重新读取刚被摘要掉的文件；
- 摘要触发过于频繁，正常任务也被压缩（说明 `trigger-ratio` 偏低）；
- 缓存命中率显著下降且延迟/成本上升超过收益。

回退方式：先把 `agent.context.condense.trigger-ratio` 调高（如 0.9），仍不行再设 `agent.context.condense.enabled=false`。不要直接删除压缩器，它是长会话的保底路径。

## 6. 复跑

```powershell
. .\.secrets\live-eval.ps1
$env:P7_02_LEVELS='L1'; $env:P7_02_MAX_CASES='1'; $env:P7_02_CONDENSE='off'
mvn -o -Dtest=LongSessionLiveRunner#runLiveBaseline test
```

报告写入 `eval/runtime-reports/long-session-*.json`。Key 只从 `.secrets` 或环境变量读取，不写进仓库与命令。

## 7. 剩余风险

- 缓存字段依赖 provider 返回；不返回时只有 DEBUG 原文可查，没有统一兜底。
- 只测了一个 provider 的一个用例，90.2% 不能外推到所有 MaaS。
- 缓存命中率已随 `agent_run` 落库并展示在运行详情；历史 run 没有该字段时显示为 0/不展示。
- 压缩按静态 `model-window-tokens`（默认 128k）计算触发线；使用更小窗口的模型时必须同步调低该配置，否则可能到不了触发线就撞上 provider 上限。
