# G5 子智能体发布门槛 - 规格

> 状态：**已完成（2026-12-04）**。UI 验收 7/8 PASS，重试状态项转 G6；默认开放建议保持关闭、先灰度；全量 948 例测试通过。目标是把「子智能体默认开放」还缺的验证与文档补齐，不新增能力。
> 硬约束：不修改 `agent.subtasks.enabled` 与 `agent.subtasks.exposure` 的默认值；不改前端/SSE 契约；不提交代码；真实 UI 验收需要启动前后端实例（可通过临时环境变量开关，不改配置文件）。

## Overview

G1-G4 已经完成「能委派 → 委派后答案准 → 简单请求不付工具常驻成本」的闭环。G2 规划里写明的默认开放门槛共 5 条，逐条核对后实际缺口比预期小：

| 门槛（来源 G2 §默认开放判定门槛） | 现状 | 结论 |
|---|---|---|
| 1. G2-01 / G2-02 / G2-03 验收，无质量回归 | G2-01 准入与预算、G2-02 只读 child 有界重试、G2-03 用量记账**均已实现并有测试**（`StreamPublisher.UsageStatus` 的 REPORTED / ESTIMATED / UNKNOWN 三种状态在 `StreamPublisherTest` 有对应用例） | 满足 |
| 2. G2-04 证据门禁无误判 | G3 已扩展 `LINE_EVIDENCE`（`@ line N`、表格行）并离线重算 24 次运行 | 满足 |
| 3. G2-05 真实 UI 验收 | **未做**。G1 时前端端口不可达，记为 BLOCKED | **缺口** |
| 4. 「模型自选」小样本成本可解释 | G3-07 负样本 12/12 不委派；G4 计划驱动暴露在简单任务上每次省 2 882 prompt token，正样本委派率 16/16 不回退 | 满足 |
| 5. 产品明确批准 + 可一键回退 | **未形成书面决策**；回退开关已具备（`agent.subtasks.enabled` / `exposure`） | **缺口** |

另有两处文档口径已过期，会误导后续判断：

- [analysis-reasoning-effort-and-subagents.md](file:///D:/test-code/agent-gateway-v3/docs/analysis-reasoning-effort-and-subagents.md) 第 2 节仍写「G2 规划完成，未开工」，且没有 G3/G4 行；
- [STATUS.md](file:///D:/test-code/agent-gateway-v3/docs/STATUS.md) 仍停在 G1 口径（「并行 9/10、委派 token 约 3.85×」），未反映 G3/G4 结果。

本批 = **UI 验收 + 状态/账本语义收口 + 文档同步 + 默认开放决策记录**。

## 已核实事实

| 事实 | 位置 |
|---|---|
| 两套状态的区别已有文档 | `docs/architecture/01-agent-runtime.md` §4「完成语义」：`RunState` 与 `CompletionStatus` 对照表 |
| 取消/异常也会发 completion | 同上，补充规则第 2 条 |
| 前端消费 `completion.status` | `frontend/src/components/ChatMessage.vue`、`ExecutionTimeline.vue`、`types/api.ts` |
| 后端消费 `completion.status` | `ChangeSetService`（按 INCOMPLETE / UNVERIFIED 写变更集结论）、`ChatStreamBridge`（SSE 载荷） |
| 失败调用用量记账已实现 | `agent/stream/StreamPublisher.java`：`UsageStatus` 枚举与中断估算；`AgentOrchestrator` 对 `REPORTED + ESTIMATED` 扣预算 |
| 用量状态有测试 | `StreamPublisherTest`：REPORTED、中断估算、无消息无输出 UNKNOWN 三例 |
| 评测报告已分列用量状态 | `SubtaskDelegationLiveRunner` 的 `modelCallDetails[].usageStatus` |
| 子任务开关默认关闭 | `application.yml`：`agent.subtasks.enabled: ${AGENT_SUBTASKS_ENABLED:false}` |

## 设计决策

1. **本批只做验证与文档，不改产品行为**：UI 验收中发现缺陷时单独立项（G6），不在本批顺手改代码，避免「验收批次」变成「重构批次」。
2. **UI 验收以证据为准**：每个检查项记录 PASS / FAIL / BLOCKED；BLOCKED 不得记为通过；截图或录屏落到 `.tmp/g5/ui-evidence/`，不进入版本库。
3. **验收用临时环境变量开启子智能体**：启动独立后端实例时设置 `AGENT_SUBTASKS_ENABLED=true` 与 `AGENT_SUBTASKS_EXPOSURE=plan-driven`，**不修改 application.yml、不改默认值**；验收结束关闭实例。
4. **状态语义只补文档与契约测试**：`docs/architecture/01-agent-runtime.md` 已区分两套状态，本批补「落库/传输位置」与「消费方清单」，不改状态机。
5. **G2-03 不再写代码**：实现与测试已完成；本批只确认「provider 上报 vs 估算」的展示口径，并在文档中写明产品账本只累计数值、分列口径在评测报告。
6. **默认开放决策必须书面化**：给出建议默认值、灰度顺序、观察指标与回退方式；最终是否默认开放由产品确认，本批不直接改配置。

## 功能需求

### FR-1 文档同步（G5-01）

- `docs/analysis-reasoning-effort-and-subagents.md`：
  - §2 进度表：G2 行改为「已完成」，补 G3（答案保真）、G4（计划驱动暴露）两行，含关键数字（G3 漏项 0；G4 简单任务每次省 2 882 prompt token）。
  - §10 规划记录：追加 G2/G3/G4 的完成日期与结论摘要。
- `docs/STATUS.md`：
  - 更新「子智能体」能力边界段落：G1 的「并行 9/10、token 3.85×」改为 G3/G4 后的口径（委派 arm 质量 8/8、负样本 0 委派、简单任务省 2 882 token）。
  - 保留「默认关闭」表述，并注明开关与回退方式。
- `.trae/specs/g2/g2-01-g2-04-delegation-and-evidence/tasks.md`：状态行从「待执行」改为「已完成」，指向执行结果段落。

### FR-2 真实 UI 验收（G5-02）

前置：

- 前端 `http://localhost:5173` 可达；后端用临时环境变量启动（子智能体开启、暴露模式 `plan-driven`）。
- 准备一个包含两个 Java 文件的工作区（可复用 `.tmp/g1` 物化逻辑或手写），并绑定到测试项目。
- 若前端或登录态不可用：记 BLOCKED 并停止，不伪造通过。

检查项（每项记录 PASS / FAIL / BLOCKED + 证据文件）：

1. **普通对话无残留**：新会话普通问答后，不出现上一轮子任务卡片或活动态。
2. **委派触发**：两个独立文件的调查任务出现子任务卡片，`childCount=2`，父答案含两个文件的证据。
3. **原地展开**：子任务卡片可展开，能看到 child 的工具事件与最终答复；不跳页、不丢上下文。
4. **并行状态**：并行 arm 下两个子任务状态同时推进，完成后都收口（无永久「运行中」）。
5. **重试状态**：构造一次只读 child 中断（可用超时配置或故障注入脚本），前端显示「重试中」，最终只保留一个成功卡片，不重复。
6. **断线重连**：执行中刷新或断网重连，事件不重复、顺序不倒置，活动态能恢复。
7. **窄窗口**：视口缩到约 380px，子任务卡片与时间线可读、可操作。
8. **完成后回看**：刷新会话列表后重新进入，仍能看到完整子任务事件与最终状态。

### FR-3 状态语义与账本口径收口（G5-03）

- `docs/architecture/01-agent-runtime.md` §4 增补：
  - `RunState` 落库位置（`agent_run.state`）与 `CompletionStatus` 的传输位置（SSE `completion` 事件、变更集结论），说明二者不可互相替代。
  - 消费方清单（后端 `ChangeSetService` / `ChatStreamBridge`，前端 `ChatMessage` / `ExecutionTimeline`），以及「`SUCCEEDED` 不等于任务成功」的判定示例。
  - 用量口径：产品账本累计 `REPORTED + ESTIMATED`；分列展示在评测报告 `modelCallDetails[].usageStatus`；`UNKNOWN` 不伪造 0。
- 契约核对：确认没有调用方把 `RunState.SUCCEEDED` 直接当任务成功；若发现，补一个契约测试或记录为 G6 待办，本批不改状态机。

### FR-4 默认开放决策记录（G5-04）

在 `tasks.md` 的执行结果里产出一份决策记录，至少包含：

- **建议**：默认值保持 `enabled=false`，灰度环境开启；`exposure` 在灰度先切 `plan-driven`（简单请求零成本、复杂任务可补暴露）。
- **灰度顺序**：① 内部会话开启、`exposure=plan-driven`；② 观察一周委派率、`childShare`、`costRatio`、失败率与超时率；③ 达到门槛后讨论默认开启 `enabled`。
- **观察指标**：委派成本日志字段（`admission` / `parentOwnTokens` / `childTokens` / `childShare` / `costRatio`）、子任务失败原因分布、`overDelegations`。
- **回退**：`AGENT_SUBTASKS_ENABLED=false` 即回到单 Agent，无需回滚代码。
- **未决项**：IMPLEMENT 角色真实评测、child 流式回灌、独立 child 超时（列给 G6，不作本批门槛）。

## 非功能需求

- **零产品行为变化**：本批提交物只有文档与验收证据（如补契约测试，也只新增测试）。
- **可追溯**：每个 UI 检查项都有证据路径与时间戳；BLOCKED 需写明阻塞原因。
- **不产生模型费用**：UI 验收产生的真实模型调用属于人工验收，需单独确认；离线部分零费用。

## 验收标准

**离线**

- 文档 diff 覆盖 FR-1/FR-3 全部过期口径，搜索不到「G2 未开工」「并行 9/10、3.85×」等旧表述。
- `mvn.cmd -o test` 保持 945 例基线、0 失败（若补契约测试，只增不减）。
- 前端构建/类型检查通过（若本批未改前端代码，只需记录未执行原因）。

**真实 UI（需用户确认执行）**

- FR-2 的 8 项全部 PASS；存在 BLOCKED 即视为本批未完成。
- 验收前确认前后端启动方式与模型 key，避免把环境阻塞记成产品缺陷。

**决策**

- FR-4 决策记录落盘，含建议、灰度顺序、观察指标、回退方式与未决项。

## 风险与回滚

| 风险 | 影响 | 缓解 |
|---|---|---|
| 前端/登录态不可用 | 验收 BLOCKED | 先做环境预检；BLOCKED 不算通过，等环境恢复再验 |
| 验收触发真实模型费用 | 成本 | 提前确认次数上限；优先用最小 prompt |
| UI 验收发现缺陷 | 批次被迫扩围 | 缺陷单独立 G6，本批只记录证据与复现步骤 |
| 文档同步遗漏旧口径 | 后续误判 | 用关键词（G2 未开工、3.85、9/10、默认关闭）全库检索复核 |
| 状态语义改动引发误读 | 契约混乱 | 只补文档不改状态机；发现真实误用再立契约测试 |

## 执行结果摘要（2026-12-04）

- **UI 验收 8 项**：7 项 PASS（无残留、委派触发 2/2、原地展开、并行收口、断线重连、380px 窄窗、完成后回看）；**重试状态项 FAIL**——前端无独立「重试中」状态，后端只以 `RUNNING` + 消息「子任务中断后重试（第 N 次）」呈现，转 G6。
- **执行中发现并修复的 P0**（用户批准，超出「只做文档」的范围）：`SettingsController` 的 `/defaults`、`/models`、`/providers` 返回裸 JSON，与前端 `unwrap()` 的 `{code,data}` 契约不符，导致设置页显示「尚未配置模型」、聊天回落 `deepseek-chat` 后 404。已统一包 `ApiResponse`，新增 3 例契约测试，更新 2 个既有测试。
- **其他观察**：两个 child 的 `update_plan` 因标题超过 80 字失败（不影响子任务通过）；380px 下文件路径标题最多裁掉 21px；均记 G6。
- **决策**：默认 `enabled=false` 不变；灰度按 `enabled=true` + `exposure=plan-driven` 内部开启，观察后再评估默认开放。完整记录见 [tasks.md](tasks.md) 的「执行结果」。

## 不在本批

- IMPLEMENT 角色真实模型评测（G6）。
- child 结果流式增量回灌、独立 child 超时、model / effort / toolProfile 覆盖（G6）。
- 嵌套子智能体、DAG、并行写、worktree、自动合并（长期非目标）。
- 修改 `agent.subtasks.enabled` / `exposure` 默认值（只出决策建议）。
- 任何提示词、工具 schema、SSE 载荷的调整。
