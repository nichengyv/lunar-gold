# G3 委派答案保真度 - 规格

> 状态：**待执行**。来源：G2 收尾后的真实全量复跑（`eval/runtime-reports/g1-subtask-delegation-20261203-174703-085.json`）暴露的问题。
> 硬约束：`agent.subtasks.enabled` 保持 `false`；不提交代码、不回滚工作区其他改动；不擅自追加真实模型调用（G3 验收需要真实模型，执行前必须获得用户授权并明确 case 数量）；不改前端/SSE 契约。

## Overview

G2 修好了委派的**可用性与成本边界**（能跑、有上限、能重试、证据可判），但 G2 收尾的真实全量复跑显示：委派后的**答案保真度**显著低于单 Agent。

| arm | 质量通过 | 说明 |
|---|---|---|
| single（不委派） | **10/10** | 事实与答案在同一上下文，无搬运损耗 |
| serial（串行委派） | **3/10** | 父 agent 从 2 份自然语言报告里转录事实 |
| parallel（并行委派） | **2/10** | 同上，且并发加剧上下文膨胀 |

15 个失败的归因（来自同一份报告，逐条核对 child summary 与父最终答案）：

| 类型 | 数量 | 性质 | 典型证据 |
|---|---|---|---|
| **A. 未委派** | 3 | 策略冲突，非模型缺陷 | `g1-l2-pricing` serial/parallel、`g1-l3-observability` serial：`delegationPassed=false`、`childCount=0`、`qualityPassed=true` |
| **B. 轻度漏** | 5 | 转录/抄写错误 | `g1-l1-billing` serial：child 正确写出 `ROUND-HALF-UP-2`，父答案写成 `ROUND-2-HALFUP` |
| **C. 重度漏** | 7 | 长上下文整合失真 + 幻觉 | `g1-l2-storage` serial：child summary 完整含 `cold-v1`/`DAYS-90-COLD-V1`/`STORAGE_WRITE_CODE`，父答案写成 `archive_`/`STG_RET_2026` 并漏项；父还自述“原报告中因截断显示为 READ_…”，但主链路无二次截断（已核实） |

**关键判断**：这不是 G2 的回归，而是 G2 之后暴露的**新问题**——根因是“让模型用自然语言抄事实”这一动作本身不可靠，漏项数量与需要汇总的事实条数正相关（`g1-l3-payment` 6+ 常量跨 2 文件，serial/parallel 各漏 6 项；`g1-l1-*` 单文件 2-3 常量最多漏 1 项）。

本批做三件事：**让 child 产出机器可读事实清单**、**让父 agent 只排列不转录**、**统一“是否必须委派”的评测口径**。

## 已核实事实

| 事实 | 位置 |
|---|---|
| child 结果回灌父上下文 | `agent/subtask/SubtaskRunCoordinator.java` 的 `resultJson(spec, summary)`（约 L759-772） |
| 回灌截断上限 | 同文件 `RESULT_SUMMARY_MAX_CHARS = 2000`（约 L90-95）与 `truncate`（约 L786） |
| 主链路无二次截断 | `service/AgentOrchestrator.java` 无工具结果截断逻辑（已 grep 核实，仅 `substring(0,8)` 用于 id） |
| 子任务角色枚举 | `agent/subtask/SubtaskSpec.java` 的 `enum Role { EXPLORE, REVIEW, IMPLEMENT }` |
| 子任务提示词装配 | `service/ReActAgentService.java` 的 `buildSubtaskPrompt(Spec, int attempt)` |
| 委派工具 schema 与描述 | `agent/subtask/DelegateSubtasksTool.java`（`getDescription` 约 L38-41，`getParametersSchema` 约 L44-90） |
| 准入提示词 | `src/main/resources/prompts/tool-notes/subtask-delegation-v1.md`（登记为 `tool-subtasks@v1`） |
| 评测的事实判定 | `eval/longsession/SubtaskDelegationLiveRunner` 的 `answerFactsPassed`（expectedFacts 全部命中才算过） |
| 评测的期望事实 | `eval/longsession/SubtaskDelegationDataset` 的 `spec(...)` 第 8/9 参数（如 L54-L64 的 `"RULE_CODE", "ROUND-HALF-UP-2"`） |
| 失败归因原始数据 | `eval/runtime-reports/g1-subtask-delegation-20261203-174703-085.json` |
| 现有测试 | `SubtaskRunCoordinatorTest`、`SubtaskDelegationLiveRunnerTest`、`SubtaskDelegationEvidenceTest`、`PromptCatalogTest` |

## 设计决策

1. **child 必须有结构化事实块，而不是靠父 agent 读散文**：只读角色（EXPLORE/REVIEW）的子任务提示词要求答案末尾输出固定格式的 `FACTS` 块，每行一事实：`<name> = <value> @ line <N> @ <relativePath>`；IMPLEMENT 角色不强制。
2. **facts 由系统解析，不靠模型再总结**：`SubtaskRunCoordinator` 用确定性正则解析 `FACTS` 块，得到 `List<Fact>`；解析失败不报错，退化为空列表并保留原 summary（向后兼容）。
3. **回灌结构双通道**：tool result JSON 同时携带 `facts`（结构化数组）与 `summary`（截断后的原文）。父 agent 被要求“最终答案的事实只能来自 facts 数组，不得从 summary 自由摘抄”。
4. **facts 是唯一事实源**：父提示中明确“字符串字面值必须逐字符复制 `facts[].value`”，替代上一版自由文本的“整合提醒”。
5. **child 输出瘦身**：只读子任务的提示词要求“分析性段落可选，FACTS 块必填”；`FACTS` 块不计入 2000 字符截断预算（单独字段），避免关键事实被散文挤掉。
6. **评测增加自检度量**：报告为每次委派记录 `parentRereadAfterDelegate`（父 agent 在收到 child 结果后是否又调用 `read_file`/`search_files`）。这是“父 agent 是否信任并核对”的客观信号，用于验证修复是否真的降低了转录依赖。
7. **A 类按“合理拒委派”处理，不改产品准入**：serial/parallel arm 若 `delegationPassed=false` 但 `qualityPassed=true`，判为 `PASS_WITH_JUSTIFICATION` 而非失败；前提是父答案里出现明确的“无需委派”理由。不改 `subtask-delegation-v1.md` 的准入口径（产品不应该强制委派）。
8. **验收用真实模型，但必须授权**：单测全部离线；真实验收仅在用户明确授权后执行，默认只跑 `g1-l1-*` 与 `g1-l2-*`（7 个 case × 3 arm = 21 次），不重复跑 L3 全量。
9. **不引入第二套事实抽取模型**：不接受“让一个 LLM 先总结 child 结果再给父 agent”的方案，那是增加成本且引入新的幻觉环节；解析必须是确定性的。

## 功能需求

### FR-1 child FACTS 输出契约（G3-01）

- `ReActAgentService.buildSubtaskPrompt`：当 `spec.role().isReadOnly()` 为 true 时，追加一段输出契约：
  - “答案末尾必须输出 `FACTS:` 行，随后每行一个事实，格式 `<常量名> = <字面值> @ line <行号> @ <相对路径>`。”
  - “字面值必须与文件中完全一致（含引号、大小写、连字符），不得改写或省略。”
  - “没有可枚举事实时输出 `FACTS:` 后跟 `- NONE`。”
- 示例（提示词内给出）：
  ```
  FACTS:
  - GRACE_DAYS = 7 @ line 2 @ src/billing/InvoicePolicy.java
  - OVERDUE_CODE = "INV-OVERDUE-7" @ line 3 @ src/billing/InvoicePolicy.java
  ```
- IMPLEMENT 角色不注入该契约。

### FR-2 FACTS 解析（G3-01）

- `SubtaskRunCoordinator` 新增 `List<Fact> parseFacts(String summary)`：
  - 从最后一个 `FACTS:` 标记开始截取到文末（允许模型在末尾重复输出）。
  - 每行按 `^(- )?(.+?) = (.+) @ line (\d+) @ (\S+)$` 解析。
  - `value` 原样保留（不 trim 引号，不做类型推断）。
  - 无法解析的行跳过，不抛异常；`- NONE` 视为空列表。
- 新增 record `Fact(String name, String value, int line, String path)`。
- 解析结果写入 `SubtaskResult`，并在 `resultJson` 中输出 `facts` 数组。

### FR-3 结构化回灌（G3-01）

`SubtaskRunCoordinator.resultJson` 输出结构变更为：

```json
{
  "subtaskId": "explore_primary",
  "status": "SUCCEEDED",
  "facts": [
    {"name": "GRACE_DAYS", "value": "7", "line": 2, "path": "src/billing/InvoicePolicy.java"}
  ],
  "factsComplete": true,
  "summary": "（截断到 2000 字符的原文，去掉 FACTS 块）"
}
```

- `factsComplete=true` 表示解析出至少 1 条事实；false 时父提示要求“facts 为空，必须自行 read_file 核对，不得仅凭 summary 作答”。
- `summary` 中移除 FACTS 块，避免父子事实出现两份互相矛盾的副本。
- 移除上一版 `【整合提醒…】` 前缀（被 `facts` 字段取代）。

### FR-4 父提示适配（G3-02）

- `DelegateSubtasksTool.getDescription()` 增加：
  - “工具返回包含 `facts` 数组时，最终答案中的常量名、字面值、行号必须逐字取自 `facts`，不得改写大小写或字符顺序；`factsComplete=false` 时必须先用 read_file 自行核对再作答。”
- `prompts/tool-notes/subtask-delegation-v1.md` 增加对应段落（不改变既有准入规则）。

### FR-5 评测自检度量（G3-02）

- `SubtaskDelegationLiveRunner` 每次 run 记录：
  - `parentRereadAfterDelegate`：父 agent 在首次 `delegate_subtasks` 结果之后是否调用过 `read_file` / `search_files`。
  - `factsParsed`：本次委派解析出的 fact 条数总和。
- 写入报告 `runs[]`，用于判断“结构化回灌是否让父 agent 不再需要重读”。

### FR-6 评测 A 类口径（G3-03）

- `SubtaskDelegationLiveRunner.evaluate`：`arm != single` 且 `delegationPassed=false` 且 `qualityPassed=true` 时：
  - `success=true`，新增 `passMode="PASS_WITH_JUSTIFICATION"`。
  - 在 `byArm` 中单独统计 `justifiedSkips`。
- 其余 arm 的判定不变。

## 非功能需求

- **零额外模型调用**：FR-1~FR-4 只是提示词与确定性解析，不新增 LLM 调用轮次。
- **上下文不膨胀**：`facts` 数组按每条 ≤ 120 字符估算，10 条事实约 1.2KB，远小于原 2000 字符 summary 预算；同时移除 FACTS 块后的 summary 更短。
- **向后兼容**：模型未输出 FACTS 块时，`facts=[]`、`factsComplete=false`，回灌行为退化为 G2 现状，不报错。
- **可观测**：FACTS 解析失败率、facts 平均条数写入委派成本日志（沿用 `ReActAgentService.logDelegationCost`）。

## 验收标准

**离线（必须全绿）**

- `SubtaskRunCoordinatorTest`：新增 FACTS 解析正例（含引号值、含连字符值、`- NONE`、末尾重复 FACTS 块）与反例（无 FACTS 块、行格式错乱、行号非数字）。
- `SubtaskDelegationLiveRunnerTest`：A 类口径单测（`delegationPassed=false` + `qualityPassed=true` → `PASS_WITH_JUSTIFICATION`）。
- `PromptCatalogTest`：新增提示词段落不影响既有装配。
- 定向回归：`SubtaskRunCoordinatorTest,SubtaskDelegationLiveRunnerTest,SubtaskDelegationEvidenceTest,PromptCatalogTest,ReActAgentServiceTest`。

**真实模型（需用户授权）**

- 跑 `g1-l1-*`（4 个）+ `g1-l2-*`（4 个）× 3 arm = 24 次。
- 通过门槛：
  - `serial` 质量通过 ≥ **6/8**（G2 基线 3/10，按同 case 集合折算约 2.4/8）
  - `parallel` 质量通过 ≥ **6/8**（G2 基线约 1.6/8）
  - C 类（漏 ≥3 项）失败 ≤ **2** 个
  - `single` 保持 **8/8**
  - 单 case token 较 G2 基线上升 ≤ **15%**
- 未达门槛则回滚 FR-1/FR-2 的提示词改动，保留确定性解析代码（无副作用）。

## 风险与回滚

| 风险 | 影响 | 缓解 |
|---|---|---|
| 模型不遵守 FACTS 格式 | facts 为空，退回 G2 行为 | 提示词给正反例；`factsComplete` 驱动父 agent 自行核对 |
| 解析正则被中文标点打断 | 漏解析 | 解析失败只跳过该行，不整体失败；加解析失败率日志 |
| facts 与 summary 不一致 | 父 agent 困惑 | summary 中删除 FACTS 块，facts 为唯一事实源 |
| 提示词变长挤压有效上下文 | 轻微 | 删除旧“整合提醒”前缀；新增段落控制在 300 字内 |
| 评测 A 类口径放宽被误读为“放水” | 指标失真 | 单独统计 `justifiedSkips`，不与 `passMode` 混算 |

## 不在本批

- 换更强模型（如让父 agent 用更大参数模型）——成本决策，不在本规划内。
- 引入 fact 抽取 LLM 或二次校验模型——违反设计决策 9。
- G2-05 UI 验收、G2-06 状态语义文档化——仍挂起。
- child 结果的多轮增量回灌（streaming facts）——复杂度高，先看本批效果。
