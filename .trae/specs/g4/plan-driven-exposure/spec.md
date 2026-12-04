# G4 计划驱动工具暴露 - 规格

> 状态：**已完成**。来源：G3-07 负样本复跑暴露的固定成本（`eval/runtime-reports/g1-subtask-delegation-20261203-210544-055.json`）。
> 结果：离线 945 例全绿；真实模型 28 次全部达标（负样本每次省 2 882 prompt token、0 委派；正样本委派率 16/16、质量 16/16、token 持平）。详见 [tasks.md](tasks.md)。
> 硬约束：`agent.subtasks.enabled` 保持 `false`、新开关默认 `always`（行为与 G3 完全一致）；不提交代码；不改前端/SSE 契约。

## Overview

G3 收尾实测：同一单文件任务，`delegate_subtasks` 打开与关闭的 prompt 用量为 8 352 vs 5 470 token，**每次模型调用固定多付约 1 441 token**，与是否真的委派无关。构成：

| 组成 | 字符数 | 占比 |
|---|---|---|
| 工具描述 + JSON schema | ≈2 100 | 75% |
| 准入提示 `subtask-delegation-v1.md` | 685 | 25% |

这笔成本对所有请求常驻，而委派只对「多文件 / 需交叉核对」的任务有价值。G3-07 同时证明：负样本 4 case × 3 arm 共 12 次运行 **0 次委派**，说明模型对「显然单文件」的任务本来就不会委派——缺的不是复杂度判断能力，而是「简单请求不该看到这个工具」。

本批目标：**用模型已经产出的计划作为证据，决定是否把委派工具及其准入提示放进本轮上下文**。简单请求 0 成本，复杂请求按需付费。

## 为什么不采用关键词场景判定

现成的 `PromptScenarioSelector` 用关键词选场景，方案是「先判场景，符合委派条件才注入」。不采用的理由：

1. **误判单向不可逆**：关键词漏判 → 工具被藏 → 模型永远看不到、永远不会委派，且没有任何运行时可恢复路径；这类回归在评测里表现为「委派率下降」，但线上表现为「功能消失」，很难归因。
2. **判定依据不是证据**：关键词匹配的是意图措辞，不是任务结构。用户说「帮我看看这两个模块」和「帮我看看这个模块」只有一个词之差，却对应完全不同的工具集。
3. **计划是模型自己产出的结构**：计划步骤标题里的文件路径是模型对任务范围的显式声明，用它当信号，误判方向更安全——判错只是多花 token，不会藏掉能力。

## 判定信号

**用户 prompt + 当前计划步骤标题中「不同文件路径」的数量 ≥ 2 时暴露。**

- 路径按常见源码/配置/文档扩展名识别（`.java/.kt/.py/.go/.ts/.tsx/.js/.vue/.md/.json/.yml/.yaml/.xml/.sql/.properties/.gradle/...`），含 `/` 的相对路径同样可识别。
- 去除行号后缀（`path:12`）、反引号、引号、首尾标点后去重计数；同一路径重复出现只算 1。
- 计划步骤标题来自模型自己调用 `update_plan` 的结果，不引入任何额外模型调用。

**误判可恢复性（与关键词方案的本质区别）**

| 误判方向 | 结果 | 可恢复性 |
|---|---|---|
| 判成「该暴露」 | 多付 ≈1 441 token | 无需恢复，只是成本 |
| 判成「不该暴露」 | 本轮少一个可选工具 | **每轮重新判定**；计划一旦补出第二个路径，工具下一轮即补入 |

## 功能需求

### FR-1 门控类（G4-01）

新增 `agent/subtask/SubtaskExposureGate.java`：

```java
public static boolean shouldExpose(String prompt, List<PlanStep> planSteps)
```

- 只做确定性文本提取与计数，不调用模型、不读文件。
- `extractPaths` 包级可见，便于单测覆盖边界。
- 阈值常量 `MIN_DISTINCT_PATHS = 2`。

### FR-2 起始轮判定（G4-01）

`ReActAgentService.execute`：

- 新配置 `agent.subtasks.exposure: always|plan-driven`，默认 `always`。
- `delegationVisible = delegationAvailable && (always || gate.shouldExpose(userPrompt, runContext.plan()))`。
- 工具注册与 system 准入提示（`promptCatalog.text("tool-subtasks")`）**同时**受 `delegationVisible` 控制，不能只藏其中一个。
- 日志记录：模式、判定的不同路径数、是否暴露。

### FR-3 运行中补暴露（G4-02）

`AgentOrchestrator`：

- `Invocation` 增加 `SubtaskExposure` 描述：`planDriven`、`tool`（`delegate_subtasks` 的 `ToolCallback`）、`admissionNote`（准入提示全文）、`shouldExposeNow`（读取当前计划的门控）。
- 每轮模型调用前：`planDriven && 尚未暴露 && shouldExposeNow() == true` 时，把工具加入本轮 `tools`，并追加一次准入提示 `user` 消息（与预算提示同一注入位置与角色），日志记录 `subtask exposure reveal: round=N, paths=K`。
- **单向暴露**：一旦加入不回收。理由是模型已经基于该工具写过 tool_calls，中途移除会让历史里出现「调用了不存在的工具」的悬空引用；且回收没有成本收益（工具已在 prompt 里付过费）。
- `always` 模式不经过该分支，工具在进入循环前已由 Service 加好，行为与 G3 逐字一致。

### FR-4 观测（G4-02）

- Service 与 Orchestrator 各一条 info 日志：`exposure=always|plan-driven`、`distinctPaths`、`revealedRound`。
- 评测报告每次 run 记录 `subtaskExposure` 与 promptTokens（已有），可直接对比模式间成本。

### FR-5 评测开关（G4-03）

`SubtaskDelegationLiveRunner`：

- 新增 `G1_SUBTASK_EXPOSURE`（默认 `always`），通过 `ReflectionTestUtils.setField(agent, "subtaskExposure", ...)` 生效。
- preflight 报告记录 `subtaskExposure`；`runs[]` 记录同样字段。

## 非功能需求

- **零额外模型调用**：门控是纯文本计数。
- **零行为变化（默认）**：`exposure=always` 时工具与准入提示的出现时机、内容、顺序与 G3 完全一致。
- **不破坏消息配对**：运行中补暴露只影响下一轮可选工具，不插入 assistant/tool 消息之间。
- **可逆部署**：出问题把 `agent.subtasks.exposure` 改回 `always` 即回到 G3 行为，不需要回滚代码。

## 验收标准

**离线（必须全绿）**

- `SubtaskExposureGateTest`：
  - 两个不同路径 → 暴露；同一路径重复 → 不暴露；单路径 → 不暴露；无路径 → 不暴露。
  - 计划步骤标题补出第二个路径 → 暴露（对应「运行中补暴露」的信号来源）。
  - 行号后缀（`A.java:12`）、反引号、引号、中文标点包裹的路径仍正确计数；同一路径两种写法去重后只算 1。
- 定向回归：`SubtaskExposureGateTest,ReActAgentServiceTest,SubtaskRunCoordinatorTest,SubtaskDelegationLiveRunnerTest,PromptCatalogTest`。
- 全量回归：`mvn.cmd -o test` 934 例基线不减少、0 失败。

**真实模型（需授权，28 次以内）**

| 组 | 规模 | 门槛 |
|---|---|---|
| 负样本 4 case × 3 arm，`plan-driven` | 12 次 | 委派 0；质量全通过；prompt token 较 G3 `always` 基线（同 case）每次降 ≥ **1 000** |
| 正样本 8 case × serial/parallel，`plan-driven` | 16 次 | 委派率 16/16；质量 ≥ **7/8 每 arm**；token 相对 G3 最终基线（serial 28 766 / parallel 28 902）上升 ≤ **15%** |

- 正样本提示词本身点名两个路径，起始轮即暴露，预期 token 与 G3 持平——该组用于确认「没有因改造掉委派」。
- 主要收益看负样本组：预期每次调用少 ≈1 441 token。
- 未达门槛：把默认改为 `always`（代码保留），精度问题另行收敛。

## 风险与回滚

| 风险 | 影响 | 缓解 |
|---|---|---|
| 正则误判（两个文档路径、URL） | 多付 token，不改变行为 | 只做扩展名白名单；URL 含 `://` 时先剥离 |
| 初始 prompt 无路径且模型不更新计划 | 工具整轮不可达 | 计划步骤标题通常含目标文件（`update_plan` 必填 title）；仍不可达时用户显式要求或切 `always` |
| 运行中补暴露导致 prompt 前缀变化 | 该轮无缓存收益 | 一次性成本，仅发生在真正复杂任务上 |
| 中途移除工具造成悬空引用 | 请求 400 | 设计为单向暴露，不回收 |
| 门控与准入提示不同步 | 模型看到工具但不守规则 | FR-2/FR-3 强制「工具与提示同进同退」，单测断言 |

## 不在本批

- 改变 `delegate_subtasks` 的描述与 schema（G3 已定稿）。
- 对子 Run 做任何暴露控制（child 本来就没有委派工具）。
- 用模型判断「任务复杂度」——本批信号是计划里的路径数，不是语义判断。
- 前端展示「工具是否暴露」（无用户可见变化）。
