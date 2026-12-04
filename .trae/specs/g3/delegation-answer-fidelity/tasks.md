# G3 委派答案保真度 - 任务清单

> 详情与验收见 [spec.md](spec.md)。状态：**全部完成；T15/T16 质量与 token 门槛在 G3-05 修正后全部达标**。
> 硬约束：`agent.subtasks.enabled` 保持 `false`；不提交代码；真实模型验收需用户单独授权。

## 阶段 1：child 产出结构化事实（G3-01）

- [x] T1 `agent/subtask/Fact.java` 新增 `record Fact(String name, String value, int line, String path)`；`SubtaskResult` 增加 `List<Fact> facts`（第 6 个组件，保留 5 参兼容构造）与派生方法 `factsComplete()`。
- [x] T2 `ReActAgentService.buildSubtaskPrompt(Spec, int attempt)`：`role().isReadOnly()` 时追加 FACTS 输出契约（含两条正例、`- NONE` 约定、字面值逐字符一致要求）。IMPLEMENT 不注入。
- [x] T3 `SubtaskRunCoordinator.parseFacts(String)`：从最后一个 `FACTS:` 起截取；正则 `^(- )?(.+?) = (.+) @ line (\d+) @ (\S+)$`；`- NONE` → 空列表；坏行跳过不抛异常。
- [x] T4 `SubtaskRunCoordinator.resultJson`：输出 `facts` 数组与 `factsComplete`；`summary` 去掉 FACTS 块后仍按 `RESULT_SUMMARY_MAX_CHARS=2000` 截断；已删除旧 `【整合提醒…】` 前缀。
- [x] T5 `SubtaskRunCoordinator.delegate` 委派成本切片日志追加 `factsParsed` 与 `factsParseFailures`。

## 阶段 2：父 agent 只排列不转录（G3-02）

- [x] T6 `DelegateSubtasksTool.getDescription()` 增加 facts 使用规则：常量名/字面值/行号逐字取自 `facts`；`factsComplete=false` 时必须先 read_file 自核。
- [x] T7 `prompts/tool-notes/subtask-delegation-v1.md` 增加「回灌事实的使用」段落（未改既有准入规则）；`prompts/index.json` 的 SHA-256 更新为 `178026bc…`。
- [x] T8 `SubtaskDelegationLiveRunner`：每个 run 记录 `parentRereadAfterDelegate` 与 `factsParsed`，子任务节点记录 `factsCount`，写入 `runs[]`。

## 阶段 3：评测口径对齐（G3-03）

- [x] T9 `SubtaskDelegationLiveRunner.evaluate`：`arm != single` 且 `delegationPassed=false` 且 `qualityPassed=true` → `success=true`、`passMode="PASS_WITH_JUSTIFICATION"`；`rescoreReport` 同口径。
- [x] T10 `byArm` 增加 `justifiedSkips`；`decision.summary` 同步说明该项含义（不与普通通过/质量失败混算）。

## 阶段 4：测试与验收

- [x] T11 `SubtaskRunCoordinatorTest` 新增解析用例：引号值、连字符值、`- NONE`、末尾重复 FACTS 块、坏行（缺分隔符/行号非数字/中文标点）。
- [x] T12 `SubtaskRunCoordinatorTest` 新增回灌断言：`facts` 字段、`factsComplete`、`summary` 不含 FACTS 块且不含旧「整合提醒」，以及无 FACTS 块时退化为摘要。
- [x] T13 `SubtaskDelegationLiveRunnerTest` 新增 A 类口径用例：`delegationPassed=false + qualityPassed=true` → `PASS_WITH_JUSTIFICATION`；`qualityPassed=false` 仍判失败；`byArm.justifiedSkips` 单独统计。
- [x] T14 定向运行：`SubtaskRunCoordinatorTest,SubtaskDelegationLiveRunnerTest,SubtaskDelegationEvidenceTest,PromptCatalogTest,ReActAgentServiceTest` → 75 用例全绿。
- [x] T15 真实模型验收（qwen-plus，8 case × 3 arm = 24 次）：共五轮迭代，最终报告 `eval/runtime-reports/g1-subtask-delegation-20261203-204629-642.json`。
- [x] T16 验收门槛核对：质量 4 项 + token 3 项全部达标；24/24 success、漏项 0（G3-06 修正后，见最终表）。
- [x] T17 更新本文档状态与执行结果段落。
- [x] T18 证据口径补 `@ line N`（英文行号）并加单测，重算 24 次运行的 `evidencePassed`/`success`。
- [x] T19（G3-04）child 输出瘦身并复测 24 次：**未达标且质量回退**，已回退到第一版提示词（数据见下）。
- [x] T20（G3-05）定位 token 增量根因并修正：`modelCallDetails` 逐次调用对比显示每个只读 child 多跑一轮推理，来源是「计划未完成拦截」——模型先输出答案、步骤未标记 completed，被注入继续提示后又跑一轮。改为只读 child「先 update_plan 标记 completed，再输出最终答案」；全量 24 次复测 serial/parallel token 涨幅 +6.6% / +6.9%，质量 7/8、7/8。
- [x] T21（G3-06）修复「facts 从未到达父 agent」：`AgentOrchestrator.delegationToolContent` 只拼了 child 摘要，没回传 `facts`；且委派工具结果沿用推理档位上限（FAST=500），会把事实清单截成头 250 字符、尾部丢弃。改为工具结果内部先把事实清单列在最前，并给委派结果单独的内容上限 6000。L3 复测：漏项 2/2/1/2 → 0。
- [x] T22（G3-07）负样本验证「该不该委派」：新增 4 个单文件负样本（`g1-n1*`~`g1-n4*`，`G1_INCLUDE_NEGATIVES=1` 开启），4 case × 3 arm = 12 次。结果：**12/12 未委派**、质量全通过、`overDelegations=0`，说明模型对「显然单文件」的任务不会过委派。同时暴露固定成本：工具暴露本身让同一请求 prompt 从 5 470 → 8 352 token（**+2 882，约 +51%**），与是否委派无关，来自常驻的工具描述+schema+准入提示。默认开的前置因此不是「补复杂度评估」，而是「压低工具常驻成本」。

## 依赖关系

```
T1 → T2 → T3 → T4 → T5
              ↘ T11/T12（依赖 T3/T4）
T4 → T6 → T7 → T8 → T15
T9 → T13
T14 → T15 → T16 → T17
```

- T1~T5 必须先完成，否则 T11/T12 无法编写。
- T15 是唯一需要真实模型的任务，执行前必须获得授权并确认 case 数量。

## 执行结果（离线部分）

| 项 | 结果 |
|---|---|
| 主链路编译 | `mvn.cmd -q -o compile` 通过 |
| 定向测试 | 75 个用例全部通过（SubtaskRunCoordinatorTest 45、SubtaskDelegationLiveRunnerTest 9、SubtaskDelegationEvidenceTest 3、PromptCatalogTest 7、ReActAgentServiceTest 11） |
| 回灌结构 | `resultJson` 现输出 `facts[]` + `factsComplete`，`summary` 已剥离 FACTS 块，旧「整合提醒」前缀已删除 |
| 提示词登记 | `tool-subtasks@v1` 的新 SHA-256 已写入 `prompts/index.json`，`PromptCatalogTest` 校验通过 |
| 兼容性 | 未输出 FACTS 块时 `facts=[]`、`factsComplete=false`，退化为 G2 行为；`SubtaskSpec` 补回 6 参兼容构造，修复既有 `ReActAgentServiceTest` 的编译不兼容 |

## 执行结果（第一轮，历史）

- 报告：`eval/runtime-reports/g1-subtask-delegation-20261203-183052-361.json`（model=qwen-plus，24/24 完成）
- 对照基线：`g1-subtask-delegation-20261203-174703-085.json`（同模型、同 8 个 case）

| 指标 | G2 基线 | G3 实测 | 门槛 | 结论 |
|---|---|---|---|---|
| single 质量通过 | 8/8 | **8/8** | 8/8 | 达标 |
| serial 质量通过 | 4/8 | **6/8** | ≥6/8 | 达标 |
| parallel 质量通过 | 2/8 | **6/8** | ≥6/8 | 达标 |
| C 类（漏 ≥3 项） | 4 个 | **0 个**（最大漏 2） | ≤2 | 达标 |
| single 平均 token | 6 392 | 6 418（+0.4%） | ≤+15% | 达标 |
| serial 平均 token | 26 945 | 35 763（**+32.7%**） | ≤+15% | **未达标** |
| parallel 平均 token | 26 820 | 35 861（**+33.7%**） | ≤+15% | **未达标** |

补充观测：

- `factsParsed` 每例 3–6 条；24 次运行 `parentRereadAfterDelegate` 全为 `false`，父 Agent 没有回头重读，转录依赖已被消除。
- token 增量集中在 child 侧：同一 case 对比 `g1-l1-billing/serial`，child prompt 18 471→25 290（+37%）、child completion 1 304→571（−56%）；父侧 prompt 8 815→9 121（+3.5%）、completion 1 036→514（−50%）。即父 Agent 变省，child 多跑了调查轮次。
- 证据口径缺陷已修：父答案按契约写成 `@ line 2`，旧 `LINE_EVIDENCE` 只认中文行号与 `path:2`，导致 `evidencePassed=false`。已补 `\bline\s*\d+` 规则与单测，按新规则重算 24 次运行：single 8/8、serial 6/8、parallel 4/8（evidence 8/6/6）。

### T19 瘦身复测（第二轮，已回退）

报告：`eval/runtime-reports/g1-subtask-delegation-20261203-184634-895.json`
改动：FACTS 契约压缩、分析性叙述 ≤300 字、禁止为核对重复 `read_file`。

| 指标 | G2 基线 | 第一轮（当前保留） | 第二轮（瘦身） |
|---|---|---|---|
| serial 质量 | 4/8 | 6/8 | **2/8** |
| parallel 质量 | 2/8 | 6/8 | **2/8** |
| 最大漏项 | 5 | 2 | **8** |
| serial 平均 token | 28 570 | 35 763 | **37 669** |
| parallel 平均 token | 29 320 | 35 861 | **36 633** |

结论：压缩 FACTS 契约并限制分析叙述后，child 的事实覆盖率显著下降（漏项最多 8 条），token 反而更高，是负优化。已回退 `buildSubtaskPrompt` 到第一版措辞，`.tmp` 保留两份报告便于复核。

**结论（G3-05 修正后）**：token 问题已定位并修好，不是靠压缩提示词。根因是只读 child 先输出答案、计划步骤尚未标记 completed，触发「计划未完成拦截」又跑一轮推理（每个 child +1 轮 ≈ +3.2k prompt）。改为「先 update_plan 标记 completed，再输出最终答案」后，全量 24 次复测全部门槛达标。

## 执行结果（最终，G3-06 后）

- 报告：`eval/runtime-reports/g1-subtask-delegation-20261203-204629-642.json`（qwen-plus，8 case × 3 arm = 24/24）
- 对照基线：`g1-subtask-delegation-20261203-174703-085.json` 的同 8 个 case

| 指标 | G2 基线 | G3 最终 | 门槛 | 结论 |
|---|---|---|---|---|
| single 质量 | 8/8 | **8/8** | 8/8 | 达标 |
| serial 质量 | 4/8 | **8/8** | ≥6/8 | 达标 |
| parallel 质量 | 2/8 | **8/8** | ≥6/8 | 达标 |
| 漏项最大条数 | 5 | **0** | ≤2（C 类） | 达标 |
| single 平均 token | 6 390 | 6 422（+0.5%） | ≤+15% | 达标 |
| serial 平均 token | 26 945 | 28 766（**+6.8%**） | ≤+15% | 达标 |
| parallel 平均 token | 26 820 | 28 902（**+7.8%**） | ≤+15% | 达标 |

- 24 次运行 `success`/`quality`/`evidence` 全部通过，`missingFacts` 全为 0。
- L3（`g1-l3-payment`、`g1-l3-observability`）：修复前委派 arm 漏 1-2 项、4 次全失败；修复后 6/6 通过、0 漏（报告 `g1-subtask-delegation-20261203-203614-474.json`，其中 payment/serial 因表格证据规则未覆盖判失败，规则补齐后同口径通过）。
- 定向回归：`SubtaskRunCoordinatorTest` 45、`SubtaskDelegationLiveRunnerTest` 9、`SubtaskDelegationEvidenceTest` 4 共 58 例全绿。
- 全量回归：`mvn -o test` 934 例、0 失败 0 错误、18 跳过，BUILD SUCCESS。

