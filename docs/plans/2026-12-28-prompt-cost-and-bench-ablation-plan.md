# Prompt 成本优化与 coding-bench 消融规划（2026-12-28）

## 目标

在已完成「固定上下文瘦身 v1」的基础上，补齐成本可观测性、扩充 coding-bench 样本并做小样本消融，最后更新 README 门面事实。每一步保持小提交、可回滚、不跑偏。

## 范围与不做

**要做**

1. 提交 v1：8 个 Java 改动 + `docs/lessons/2026-12-28-prompt-token-overhead-optimization.md`（独立 commit）。
2. coding-bench 报告补充缓存与分轮用量：`cacheReadTokens`、`cacheHitRate`、`usageHistory`。
3. 扩充 coding-bench 任务（离线可独立核验）。
4. 小样本真实 A/B 消融（网络与 token 成本允许时）。
5. 重写门面 README。

**明确不做**

- 不改 ReAct 主循环、轮次策略与验证机制。
- 不做运行中动态增删工具 schema（避免打穿 KV Prefix Cache）。
- 不做「run 开始前按任务类型裁剪工具」的实现，除非前面缓存数据证明值得另开一批。
- 不硬编码模型价格算钱；只记录 token 构成与命中率。
- 不自动 `-Deval.updateBaseline=true` 更新 coding-bench 基线；基线更新需人工审查报告后单独提交。
- 不改前端与桌面打包。

## 阶段拆分与验收

### P0：提交 v1（低风险，仅 Git 操作）

- [x] 检查 `git diff` 只包含 8 个 Java 文件 + lesson 文档。
- [x] commit `1e109ee`：`perf: trim repeated fixed prompt context for agent loop`（9 个文件，110 insertions / 77 deletions）。
- 验收：已确认提交只包含上述 9 文件，未夹带临时探针文件。

### P1：coding-bench 报告增加缓存指标（低风险，局部脚本）

改动集中在 `eval/coding-bench/run_bench.py`：

- 解析 SSE `usage` 事件里的 `cacheReadTokens`（后端仅在 >0 时输出）。
- 报告任务结果新增：
  - `cacheReadTokens`：可为 `null`（provider 未上报/无字段）或非负整数；
  - `cacheHitRate`：`cacheReadTokens / promptTokens`，`promptTokens <= 0` 或缺失时为 `null`；
  - `usageHistory`：按轮记录 `{round, promptTokens, completionTokens, cacheReadTokens, totalTokens}`（由后端累加 usage 换算为每轮增量）。
- summary 新增 `cacheReportedTasks`、`totalCacheReadTokens`、`cacheHitRate`（仅对有上报缓存的任务统计）。
- 保持旧报告字段兼容，不影响现有门禁读取逻辑。
- [x] 离线验证：
  - `python -m py_compile eval/coding-bench/run_bench.py` 通过；
  - 脚本化 usage（含/不含 `cacheReadTokens`）断言通过，缺失时输出 `None` 而非 0；
  - `python eval/coding-bench/run_bench.py gate`：7/7 任务通过。
- 验收：离线校验通过；已提交为 commit `737c498`（含本规划文档）。

### P2：扩充 coding-bench 任务（中风险，需先设计再写）

- [x] 先列 3-5 个候选任务（不同语言/任务类型：bug-fix、测试补齐、小重构、多文件改动、CLI/配置修复），说明每个任务的独立可核验工件与验证命令。
- [x] 每个任务补齐 fixture、gold、verify 配置，并先离线校验：
  - 初始状态 verify 按预期失败（或按任务设计失败）；
  - gold 应用后 verify 通过；
  - 不依赖网络、不依赖宿主专有环境。
- [ ] 小样本跑通后再决定是否加入 baseline；不自动刷新旧任务数据。
- 验收：新任务离线校验全过；不破坏已有任务与门禁。

**本批实际新增（4 个，均 `smoke=false`）**

- `java-feature-order-discount`（feature / java）：实现 `PromoRule` 参数校验、百分比折扣、满额免运费并接入 `OrderCalculator`。
- `js-refactor-split-module`（refactor / javascript）：把 `roundCents` 拆到 `src/currency.js`，保持公共 API 不变。
- `js-bugfix-cross-module`（bug-fix / javascript）：修复 `src/money.js` 中百分比折扣错误，跨模块定位。
- `py-feature-config-merge`（feature / python）：实现 `merge_config(base, override)` 递归合并与类型校验。

离线校验：`python eval/coding-bench/run_bench.py gate` → 11/11 全通过（原有 7 个 + 新增 4 个）。已提交为 commit `62c1e95`。

### P3：小样本真实 A/B 消融（依赖网络与 token 成本，先确认）

- [x] 确认 live provider 可达、key 有效：
  - `GET https://maas.qianwenaiapi.com/compatible-mode/v1/models` → HTTP 200；
  - 单任务 `py-pricing-discount` 使用基线模型 `deepseek-v4.1-flash-1214` 跑通并 PASS。
- 首次 smoke 结果（当前优化后代码，2026-12-28 16:52，报告 `eval/coding-bench/reports/coding-bench-20261228-165209.json`）：
  - PASS / COMPLETED / verifyPassed=true；rounds=5、toolCalls=8；
  - promptTokens=43,081、completionTokens=1,179、totalTokens=44,260；
  - cacheReadTokens=34,624、cacheHitRate=0.8037（80.37%）；按轮命中约 92%~97%（第 2~5 轮）；
  - 与基线（4 轮 / 38,957 tokens / 6.3s）相比本轮多 1 轮导致总 token +13.6%，未触发 token 告警；耗时触发 +50% 告警（单样本噪声 + 多一轮），基线门禁 PASS。
  - 首次尝试使用 `deepseek-v4.1-flash` 且未覆盖 blob 目录时失败（测试环境沙箱不允许写 `%APPDATA%\lunargold\blobs`），改为基线模型并设置 `AGENT_BLOB_DIR` 到工作区内后通过；非产品代码改动。
- [x] 新增 4 题真实模型验证（2026-12-28 17:28，报告 `eval/coding-bench/reports/coding-bench-20261228-172815.json`）：
  - 4/4 PASS、verify 全通过、protectedViolations=0、unexpectedChanges=0；
  - promptTokens=246,213、completionTokens=13,507、totalTokens=259,720；
  - cacheReadTokens=207,808、cacheHitRate=84.4%；
  - 分题：java-feature 8 轮 / 12 工具、js-refactor 10 轮 / 13 工具、js-bugfix 5 轮 / 9 工具、py-feature 4 轮 / 5 工具；总耗时约 100s。
- [x] 全量 11 题真实运行（2026-12-28 17:39，报告 `eval/coding-bench/reports/coding-bench-20261228-173952.json`）：
  - 11/11 PASS、passRate=1.0、verify 全通过、0 protected violation、0 unexpected change；
  - promptTokens=461,135、completionTokens=17,860、totalTokens=478,995；
  - cacheReadTokens=366,208、cacheHitRate=79.41%；平均 rounds=4.82、toolCalls=7.18；总耗时 145.4s；
  - 基线门禁 PASS（common=7，regressions=0），但有 1 条 warning：可比 7 题总 token 254,042 → 320,165（+26%）。主要因轮次波动：py-refactor-rename 4→8 轮、java-shipping-bug 3→9 轮；同轮次任务单轮 token 下降约 11%~12%（如 py-pricing 9,739→8,634、js-inventory 9,597→8,442），与 v1 固定块缩水方向一致；不更新基线。
- [x] 优化前后重复 A/B（2026-12-28 17:46，7 道原基线任务 × 每边 3 次，双后端并行、同模型 `deepseek-v4.1-flash-1214`）：
  - 旧代码 `a723826`（3 次）vs v1 `1e109ee`（3 次）：每边 21/21 PASS、verify 全通过、无保护/意外改动；
  - 固定块实测：每任务首轮 prompt tokens 均确定下降 **1,018 tokens**（7 任务均值 8,587 → 7,569，**-11.85%**）；
  - 按轮归一化：prompt tokens/round 9,625.6 → 8,732.9（**-9.27%**），total tokens/round 9,902.7 → 9,012.0（**-9.0%**）；
  - 3 次总 token 均值：326,789 → 306,407（-6.2%），但旧臂总轮次 99、新臂 102（新臂平均反而多一轮），轮次方差主导总量，故以首轮固定块和按轮归一化为主证据；
  - 缓存命中率旧 78.4%、新 79.7%；报告 `eval/coding-bench/reports/ab-old-1..3.json`、`ab-new-1..3.json`；基线未更新。
- [x] 顺带修复 `build_usage_history` 过滤零增量尾部 usage 事件（避免同轮重复 0 记录）。
- 验收：产出对比数据与是否更新基线的建议；无网络则停在 P1/P2 并记录限制。

### P4：重写门面 README（低风险）

- [x] 中英文 README 重写（2026-12-28）：新增「评测与工程数据」「架构概览」；清理「Web 版共用」「知识库/向量服务商」等过期表述；补充准确数据目录（含 `%APPDATA%\lunargold\blobs`）与自定义 Base URL 说明；同步 `README.en.md`。
- 仅在 P1-P3 事实稳定后更新，避免写入未验证的优化宣称。
- 验收：功能、版本、运行方式与实测数据一致；无夸大/过期信息。
- 验证：中英文相对链接全部存在；前端 Vitest 185 通过；未放占位截图（仓库暂无真实截图资产），架构图使用 Mermaid。

## 难度与风险判断

- P0 / P1：**低风险**，局部改动，验收清晰。
- P2：**中风险**，主要风险在任务质量与「可独立核验」；需要先列任务卡片再写 fixture。
- P3：**外部依赖风险**（网络/API 成本），需要单独确认；失败不影响已完成代码。
- P4：低风险，但必须等数据稳定后再写。

## 停止与回报规则

遇到以下情况立即停下来向用户汇报，不自行扩大改动：

- live provider 不可达或认证失败；
- 新增任务无法做到离线独立核验；
- 测试出现与本次改动无关的失败；
- 任何需要改主循环、工具裁剪策略或前端的需求；
- 真实模型调用成本需要扩大到全量前。
