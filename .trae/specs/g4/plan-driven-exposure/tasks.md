# G4 计划驱动工具暴露 - 任务清单

> 详情与验收见 [spec.md](spec.md)。状态：**全部完成；28 次真实模型验收全部达标**。
> 硬约束：`agent.subtasks.enabled` 保持 `false`；新开关默认 `always`（行为与 G3 一致）；不提交代码。

## 阶段 1：门控（G4-01）

- [x] T1 新增 `agent/subtask/SubtaskExposureGate.java`：`shouldExpose(String prompt, List<PlanStep> planSteps)`；路径扩展名白名单 + 去重计数；`MIN_DISTINCT_PATHS=2`；`extractPaths` 包级可见。
- [x] T2 新增 `SubtaskExposureGateTest`：两路径/单路径/无路径/重复路径；计划步骤补第二个路径；行号后缀、反引号、引号、中文标点；URL 不误计。

## 阶段 2：起始与运行中暴露（G4-01 / G4-02）

- [x] T3 `ReActAgentService`：新增 `agent.subtasks.exposure`（`always|plan-driven`，默认 `always`）；起始 `delegationVisible` 同时控制工具注册与 system 准入提示；日志记录模式与路径数。
- [x] T4 `AgentOrchestrator.Invocation` 增加 `SubtaskExposure`（`tool` / `admissionNote` / `shouldExposeNow`）；每轮模型调用前补暴露并注入一次准入提示；已暴露不回收；新增 `SubtaskExposureRevealTest` 覆盖「起始不暴露 → 下一轮补入」与「始终不满足 → 全程不暴露」。
- [x] T5 `always` 路径保持逐字不变：工具与准入提示仍在进入循环前装配，`SubtaskExposure` 为 null，orchestrator 不进入补暴露分支。

## 阶段 3：评测与验收（G4-03）

- [x] T6 `SubtaskDelegationLiveRunner`：新增 `G1_SUBTASK_EXPOSURE`（默认 `always`）与 `G1_ARMS`（默认三臂全跑，用于把付费次数压到授权范围）；preflight、`runs[]` 与报告头记录 `subtaskExposure`。
- [x] T7 定向回归：`SubtaskExposureGateTest`(9) + `SubtaskExposureRevealTest`(2) + `AgentOrchestratorSubtaskResumeTest`(2) + `ReActAgentServiceTest`(11) + `ScriptedAgentLoopTest`(18) 共 42 例全绿。
- [x] T8 全量回归 `mvn.cmd -o test`：945 例（934 基线 + 11 新增）、0 失败 0 错误、18 跳过，BUILD SUCCESS。
- [x] T9 真实模型验收（qwen-plus，28 次，已授权）：负样本 4×3 `plan-driven` 12/12 通过、0 委派、prompt 每次 5 470/5 466/5 466/5 481（较 `always` 基线 8 352/8 348/8 348/8 363 降 2 882）；正样本 8×2 `plan-driven` 16/16 通过、委派 16/16、质量与证据 16/16、漏项 0、token 28 902/28 807 对基线 28 766/28 902（+0.5% / −0.3%）。
- [x] T10 回写本文档执行结果与最终状态（见下）。

## 依赖关系

```
T1 → T2
T1 → T3 → T4 → T5 → T7 → T8 → T9 → T10
T4 → T6 → T9
```

- T9 是唯一需要真实模型的任务，执行前必须获得授权并确认 case 数量。

## 执行结果（离线）

| 项 | 结果 |
|---|---|
| 门控 | `SubtaskExposureGate`：prompt + 计划标题合并去重，不同路径数 ≥2 才暴露；URL、版本号不误计；Windows 分隔符归一 |
| 起始判定 | `ReActAgentService`：`delegationVisible` 同时控制工具注册与 system 准入提示；`always` 模式不变 |
| 运行中补暴露 | `AgentOrchestrator.revealSubtaskExposure`：每轮模型调用前按最新计划重判；工具与准入提示同进同退；已暴露不回收；续跑路径同样接入 |
| 配置 | `agent.subtasks.exposure: always`（默认）/ `plan-driven`；`application.yml` 已登记 `AGENT_SUBTASKS_EXPOSURE` |
| 评测开关 | `G1_SUBTASK_EXPOSURE=plan-driven`；preflight、`runs[]` 与报告头记录 `subtaskExposure` |
| 新增单测 | `SubtaskExposureGateTest` 9 例、`SubtaskExposureRevealTest` 2 例 |
| 定向回归 | 42 例全绿（含 `ScriptedAgentLoopTest` 18、`ReActAgentServiceTest` 11、`AgentOrchestratorSubtaskResumeTest` 2） |
| 全量回归 | `mvn.cmd -o test`：945 例、0 失败 0 错误、18 跳过，BUILD SUCCESS（基线 934 + 新增 11） |

## 执行结果（真实模型，qwen-plus FAST，28 次）

报告：
- 负样本：`eval/runtime-reports/g1-subtask-delegation-20261203-214110-510.json`（4 case × 3 arm = 12 次）
- 正样本：`eval/runtime-reports/g1-subtask-delegation-20261203-214950-964.json`（8 case × serial/parallel = 16 次）

### 负样本：成本收益（`plan-driven` vs G3 `always`）

| case | arm | 委派 | 质量 | prompt（plan-driven） | prompt（always 基线） | 节省 |
|---|---|---|---|---|---|---|
| g1-n1-timeout | serial / parallel | 0 / 0 | 通过 / 通过 | 5 470 | 8 352 | **2 882** |
| g1-n2-flag | serial / parallel | 0 / 0 | 通过 / 通过 | 5 466 | 8 348 | **2 882** |
| g1-n3-retry | serial / parallel | 0 / 0 | 通过 / 通过 | 5 466 | 8 348 | **2 882** |
| g1-n4-eviction | serial / parallel | 0 / 0 | 通过 / 通过 | 5 481 | 8 363 | **2 882** |

- 12/12 运行 `success=true`、`qualityPassed=true`、`childCount=0`、`overDelegations=0`。
- 单文件任务上工具与准入提示均未出现（`always` 的固定成本被完全摘掉），单次调用节省 2 882 token，是门槛（≥1 000）的 2.9 倍。
- `single` arm 与基线一致（本来就没有委派工具）。

### 正样本：委派能力不回退

| 指标 | G3 `always` 基线 | G4 `plan-driven` | 门槛 | 结论 |
|---|---|---|---|---|
| serial 质量 | 8/8 | **8/8** | ≥7/8 | 达标 |
| parallel 质量 | 8/8 | **8/8** | ≥7/8 | 达标 |
| 委派率（serial / parallel） | 8/8 / 8/8 | **8/8 / 8/8** | 16/16 | 达标 |
| 证据通过 | 8/8 / 8/8 | **8/8 / 8/8** | 不降低 | 达标 |
| 漏项（missingFacts） | 0 | **0** | 0 | 达标 |
| serial 平均 token | 28 766 | **28 902**（+0.5%） | ≤+15% | 达标 |
| parallel 平均 token | 28 902 | **28 807**（−0.3%） | ≤+15% | 达标 |

- 正样本提示词本身点名两个路径，起始轮即判定暴露，因此与 `always` 口径一致；改造没有影响委派率、答案保真度与成本。
- 16 次运行全部 `PASS`，无 `PASS_WITH_JUSTIFICATION`，说明模型在该批都执行了要求的委派。

### 结论

- 简单请求（单文件/单问题）不再为委派工具付固定成本，每次调用省约 2.9k prompt token；复杂任务的委派能力与 G3 持平。
- 默认仍为 `always`，线上灰度把 `agent.subtasks.exposure` 改为 `plan-driven` 即生效，回滚只改配置。
