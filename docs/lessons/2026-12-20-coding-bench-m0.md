
## 1. M0 真实仓库 benchmark 基线与回归门禁

- **背景**：通用 coding agent 定位下，原有离线单测 + 长会话评测无法证明跨语言、多类型改代码任务稳定；需要可重复的端到端清单、固定报告格式和基线回归门禁，并控制真实模型调用成本。
- **落地方案**：
  - 目录 `eval/coding-bench/`：`manifest.json`、`fixtures/<id>/`、`gold/<id>/`、`run_bench.py`、`baseline.json`，报告输出到 `reports/`（gitignore）。
  - 7 个隔离夹具任务覆盖 3 种语言、5 类任务：`py-pricing-discount`（bug-fix，smoke）、`py-refactor-rename`（refactor，初始通过、重构后仍需通过）、`py-parser-repair`（test-failure-repair）、`js-inventory-bug`（bug-fix，smoke）、`js-feature-discount`（feature）、`js-config-pkg`（config-dependency，smoke）、`java-shipping-bug`（bug-fix）。
  - 判定口径：`passed = 独立验证通过 && protected 未改 && expectChanged/Missing/Present/Absent 满足 && 无多余文件变更`；`statusConsistent = (产品终态 == COMPLETED) == verifyPassed`。保护文件包含测试与 `.lunargold/verify.json`，防止改测试/改验证配置作弊。
  - `gate` 离线模式：临时复制夹具，校验初始验证结果（fail/pass 符合预期）、gold overlay + `goldDelete` 后验证通过、受保护文件未变、manifest 与夹具 `verify.json` 命令一致；不调用模型。
  - `live` 模式：本地后端创建临时项目并绑定工作区（`permission=AUTO`，`useRag=false`），解析 SSE 收集轮次、工具调用/失败、token、耗时、计划完成率、压缩、审批、完成状态；独立执行验证命令并做文件快照比对；无论成功失败都 DELETE 临时项目并清理工作区。
  - 回归门禁：默认对比 `baseline.json`；基线通过任务本次失败或新增任务失败为硬回归（退出码非 0）；可比任务 token 增长 >25% 或模型耗时增长 >50% 为告警。`--update-baseline` 仅在全量 7/7 通过时写基线，避免把失败状态固化。
- **证据**：
  - 离线 gate 7/7 PASS；真实 smoke 3/3 PASS 且基线对比 `gatePassed=true`（107k 级 tokens 内）。
  - 全量基线（deepseek-v4.1-flash-1214）：7/7 PASS，254,042 tokens，中位 38,957 tokens/任务，总墙钟 102 秒，平均 3.71 轮 / 6.14 次工具调用，全部 `COMPLETED / VERIFY_PASSED`，受保护文件违规 0、多余变更 0。
  - 合成数据验证 `compare_to_baseline` 能识别「基线通过→本次失败」并置 `gatePassed=false`。
  - 运行后 `GET /api/projects` 无 `coding-bench-*` 残留。
- **注意**：
  - 基线只有 1 次全量样本（7 题），只作回归参照，不用于统计置信度结论。
  - SSE `context_compacted` 事件当前只带 `levels` 字符串不含精确淘汰条数，报告记录压缩次数与含 L3 标记次数作为近似；如后续需要精确 L3 淘汰数，应扩展事件字段而非另加遥测。
  - `java-shipping-bug` 验证用 `javac -d out` 会在工作区生成 `out/`，`manifest.defaults.ignore` 已忽略 `out`、`__pycache__`、`*.pyc`、`node_modules`、`.git`、`target`。
