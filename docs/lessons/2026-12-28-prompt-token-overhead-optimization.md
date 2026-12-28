# 小任务 4 轮 43k prompt tokens 排查与固定上下文瘦身 v1（2026-12-28）

## 结论

`py-pricing-discount` 的 43,291 prompt tokens 不是历史或工具输出膨胀，而是**每轮都重发的固定上下文**：

- 4 轮模型调用，每轮 system + 16 个工具 schema 固定约 11k（离线估算口径），4 轮重复约 44k，占总 prompt 的 **92.1%**。
- 固定开销里：工具 schema 约 7.2k（60.1%），system prompt 约 3.8k（32.0%）；工具输出与对话历史合计仅约 3.8k（7.9%）。
- 同批 coding-bench 基线所有任务都稳定在 **~9.5k prompt tokens / 模型调用**（`37979/4`、`38076/4`、`28287/3`、`28524/3`、`47520/5`），说明这是按轮线性放大的固定成本，不是某个任务特殊膨胀。
- 注意：provider 的 `prompt_tokens` 包含缓存命中 token；DeepSeek 等自动前缀缓存可降低实际计费，但原始 promptTokens 指标仍会按轮累计。

## 证据

### 1. 既有真实报告

- `eval/coding-bench/reports/coding-bench-20261224-175116.json`：py-pricing-discount 4 轮、7 次工具调用（list_dir×1、read_file×4、run_command×1、edit_file×1），promptTokens=43,291，completionTokens=671。
- `eval/coding-bench/baseline.json`（12-20 基线）：py-pricing-discount 4 轮 38,076 prompt tokens，同样是每轮 ~9.5k。

### 2. 离线可复现探针（真实后端 + 本地脚本化 OpenAI 兼容 mock）

用真实 `target/agent-gateway-1.0.0.jar`、独立 SQLite 数据目录、指向本地 mock LLM 的 BaseURL，按与真实报告一致的 4 轮/7 工具调用顺序（list_dir、read×4、run_command 失败、edit_file、最终答复）驱动完整 ReAct 循环，抓取每轮实际 HTTP 请求体并做统一启发式 token 估算（CJK 1 字/token，其余 3.5 字符/token）。

| 指标 | 优化前 | 优化后 | 变化 |
|---|---:|---:|---:|
| 第 1 轮请求体字节 | 34,730 | 30,268 | -12.8% |
| system prompt tokens/轮 | 3,822 | 3,474 | -348 |
| 16 个工具 schema tokens/轮 | 7,162 | 6,068 | -1,094 |
| 固定开销/轮（system+tools） | 10,984 | 9,542 | -13.1% |
| 4 轮 prompt tokens 估算合计 | 47,696 | 41,928 | -5,768（-12.1%） |
| 行为结果 | PASS / 4 轮 / 7 工具 | PASS / 4 轮 / 7 工具 | 不变 |

按真实基线换算：`43,291 × (41,928 / 47,696) ≈ 38,050`，预计节省约 5.2k real prompt tokens（-12.1%）。真实模型 tokenizer 下的绝对值需联网后复测确认。

## 优化 v1 改动

主题：只压缩重复的固定上下文文案与按需规则注入，不删减工具能力、不改主循环。

- `ReActAgentService.hasVisibleMcpTools`：只有本轮实际会暴露非 fallback 的 `mcp_*` 工具且具备执行权限时，才注入 `tool-mcp` 说明；无 MCP 工具时每轮省约 347 tokens。
- 精简冗余/重复的工具文案，保留全部参数、枚举、权限与行为约束：
  - `DelegateSubtasksTool`：准入细节见同轮注入的 `tool-subtasks` 规则，工具描述只保留并行/串行契约与必填项；
  - `UpdatePlanTool`：压缩描述与枚举字段说明；
  - `RunCommandTool`：压缩两类 shell 的规则与示例；
  - `BackgroundCommandTool`：action 列表已在 schema 中枚举，不再重复；
  - `EditFilesTool`、`AskUserQuestionSchemaTool`、`ReadFileTool`：压缩冗长描述。

## 验证

- `mvn -q test`：全量 1,324 个用例通过（0 failures / 0 errors，14 skipped）。
  - 首轮曾失败两项：`SubtaskDelegationLiveRunnerTest` 要求描述保留「最多 2 路并行」与「IMPLEMENT 与前后只读批保持串行」契约，已补回；`RunDisconnectHttpAcceptanceTest` 为时序抖动，单测与全量复跑均通过。
- 离线探针：优化后 4 轮任务 `PASS`、`verifyPassed=true`、`rounds=4`、`toolCalls=7`，与基线一致。

## 限制与后续

- 本次环境 DNS 无法解析 live provider 域名（原 API 端点不可达），未跑真实模型 A/B，也未更新 coding-bench 基线；联网后应小样本复测并记录真实 `promptTokens`（同时记录 `prompt_cache_hit_tokens`）。
- 进一步优化候选（未做）：
  1. 工具按需加载/裁剪：16 个工具中本任务仅用 4 个，未用工具 schema 仍占约 4.4k tokens/轮；
  2. 压缩 `coding-system-v2` 与 `tool-subtasks`/`tool-terminal` 中的重复规则；
  3. 扩充 coding-bench 任务并做消融，比较「文案瘦身」与「工具裁剪」的收益及质量影响。
