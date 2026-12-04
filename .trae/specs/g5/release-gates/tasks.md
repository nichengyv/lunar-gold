# G5 子智能体发布门槛 - 任务清单

> 详情与验收见 [spec.md](spec.md)。状态：**方案完成，未开工**。
> 硬约束：不改 `agent.subtasks.enabled` / `agent.subtasks.exposure` 默认值；不改前端/SSE 契约；不提交代码。
> 说明：原计划的 G2-03（失败用量记账）经核实**已在代码中完成并有测试**（`StreamPublisher` 的 REPORTED / ESTIMATED / UNKNOWN），本批只做口径确认，不再实现。

## 阶段 1：文档同步（零模型成本，先做）

- [x] T1 `docs/analysis-reasoning-effort-and-subagents.md` §2 进度表：G2 行改为已完成；新增 G3（答案保真）、G4（计划驱动暴露）两行，写关键数字（G3 漏项 0、委派 arm 8/8；G4 简单任务每次省 2 882 prompt token、正样本委派 16/16）。
- [x] T2 同一文档 §10 规划记录：追加 G2/G3/G4 完成日期与一句结论；更新文首「部分完成」的表述；同步 §4 G2 小节标题与 G2-06 状态。
- [x] T3 `docs/STATUS.md`：替换「G1 并行 9/10、委派 token 约 3.85×」旧口径为 G3/G4 结果；更新后端测试数为 945；保留「默认关闭」并写明两个开关与回退方式。
- [x] T4 `.trae/specs/g2/g2-01-g2-04-delegation-and-evidence/tasks.md`：状态行改为「已完成」，并指向 G5 承接 G2-05/06。

## 阶段 2：状态语义与账本口径（零模型成本）

- [x] T5 `docs/architecture/01-agent-runtime.md` §4：修正「P5-05/P5-06 未落地」过期表述；新增 §4.1 落库/传输位置、§4.2 消费方清单与核对结论、§4.3 用量口径（REPORTED / ESTIMATED / UNKNOWN）。
- [x] T6 契约核对：检索 `RunState.SUCCEEDED` 全部消费方，未发现「按 Run 状态直接判任务成功」的调用；结论记入架构文档 §4.2（`RunTermination` 的子 Run 检查属执行生命周期，子任务验收由 `SubtaskResult.SUCCEEDED` 表达；前端 `chat.ts` 的 `SUCCEEDED` 仅表示传输恢复），无需补契约测试，也未产生 G6 待办。

## 阶段 3：真实 UI 验收（需环境与授权）

- [x] T7 环境预检：改用 `desktop` profile + 内嵌 PG（`.tmp/g5/desktop-data`）起后端，临时环境变量 `AGENT_SUBTASKS_ENABLED=true`、`AGENT_SUBTASKS_EXPOSURE=plan-driven`；前端 5173；工作区 `.tmp/g5/workspace`（`StockLedger.java` + `ReorderPolicy.java`）绑定项目 3；provider 走评测代理，base-url 必须带 `/v1`。
- [x] T8 验收项 1-4：PASS。两次真实运行均为 2/2 子任务、EXPLORE、15s 与 24s 完成；父答案含两文件常量与行号（`LOW_STOCK_THRESHOLD` 行 6、`REORDER_WINDOW_DAYS` 行 5 等）；子任务卡片可原地展开，两个 child 各自显示文件路径与 `read_file` / `update_plan` 活动；无「需人工」。
- [x] T9 验收项 6-8：PASS。发送后 5 秒刷新，无重复消息/重复子任务，最终 2/2 完成且答案完整；380px 下卡片与按钮可达、表格不溢出（仅文件路径标题最多裁掉 21px）；离开会话再从侧栏返回，事件与答案完整无重复。**验收项 5（重试状态）未通过**：前端没有独立「重试中」状态，后端重试只以 `RUNNING` + 消息「子任务中断后重试（第 N 次）」呈现，且真实链路无法稳定注入瞬时中断，记 BLOCKED（详见执行结果）。
- [x] T10 证据归档：截图存 `.tmp/g5/ui-evidence/`（`t8-delegation-2children.jpg`、`t8-subtasks-expanded.jpg`、`t9-reconnect-after-reload.jpg`、`t9-narrow-380px.jpg`）；后端日志 `.tmp/g5/backend.log`。

## 阶段 4：决策与收尾

- [x] T11 默认开放决策记录：见下方「决策记录」。结论为**保持默认关闭**，按灰度顺序内部开启，重试可见性补齐后再评估默认开放。
- [x] T12 复核：全库检索确认没有把旧口径当作现状的表述（历史证据段落保留并标注 2026-12-03 批次）；`mvn.cmd -o test` 全量 **948 例**（0 failure / 0 error / 18 skipped，BUILD SUCCESS；较 G4 的 945 例新增 3 例设置接口契约测试）；文档状态已回写。

## 依赖关系

```
T1 → T2 → T3 → T4
T5 → T6
T7 → T8 → T9 → T10
T6 + T10 → T11 → T12
```

- T1-T6 可离线完成，零模型成本，建议先做。
- T7-T10 依赖前端与登录态；BLOCKED 时暂停并回报，不伪造证据。
- T11 的最终默认值需产品确认；本批只给建议，不改配置。

## 执行前需要确认

| 事项 | 为什么需要 |
|---|---|
| 是否允许启动带 `AGENT_SUBTASKS_ENABLED=true` 的临时后端实例 | UI 验收必须真的触发委派，但不能改默认配置 |
| 前端 dev server 与登录账号是否可用 | G1 时曾因端口不可达记 BLOCKED |
| UI 验收允许的模型调用次数/预算 | 每个检查项都会产生真实模型调用 |

## 执行结果（2026-12-04）

### 环境

- 后端 `desktop` profile + 内嵌 PG，数据目录 `.tmp/g5/desktop-data`；临时环境变量 `AGENT_SUBTASKS_ENABLED=true`、`AGENT_SUBTASKS_EXPOSURE=plan-driven`，未修改 `application.yml`。
- 前端 `http://localhost:5173`；项目 `G5 UI Acceptance`（id=3）绑定工作区 `.tmp/g5/workspace`（两个 Java 文件）。
- provider 走评测代理；**base-url 必须带 `/v1`**，否则 OpenAI 兼容 SDK 拼出 `/chat/completions` 返回 404。

### 验收矩阵

| 检查项 | 结果 | 证据 |
|---|---|---|
| 1 普通对话无残留 | PASS | 新会话只包含当前消息，无上一轮子任务卡片 |
| 2 委派触发 | PASS | 两次运行均 2/2 子任务（EXPLORE，15s / 24s）；父答案含两文件常量与行号，无「需人工」 |
| 3 原地展开 | PASS | 展开父卡片后两个 child 各自可见文件路径、`read_file` / `update_plan` 活动与「已通过 · 7s」 |
| 4 并行收口 | PASS | 两个 child 同时推进并全部收口，无永久「执行中」 |
| 5 重试状态 | FAIL / BLOCKED | 前端无独立「重试中」状态；后端重试仅以 `RUNNING` + 消息「子任务中断后重试（第 N 次）」呈现；真实链路无法稳定注入瞬时中断 |
| 6 断线重连 | PASS | 发送后 5 秒刷新：无重复消息、无重复子任务，最终 2/2 完成、答案完整 |
| 7 窄窗口 | PASS（有轻微裁剪） | 380px 下卡片/按钮可达、表格不溢出；文件路径标题最多裁掉 21px |
| 8 完成后回看 | PASS | 离开会话再从侧栏返回，2 个子任务与两份常量表完整、无重复 |

截图证据：`.tmp/g5/ui-evidence/`（4 张）；后端日志 `.tmp/g5/backend.log`；补充观察：浏览器截图能力首轮不可用、后续恢复，DOM 文本作为兜底证据。

### 发现的缺陷

| 级别 | 问题 | 处理 |
|---|---|---|
| P0 | `SettingsController` 的 `/defaults`、`/models`、`/providers` 返回裸 JSON，前端 `unwrap()` 期望 `{code,data}`，导致设置页「尚未配置模型」、聊天回落 `deepseek-chat` 后 404 | **本批已修**（用户批准）：四个接口统一包 `ApiResponse`，新增 `SettingsControllerContractTest` 3 例，更新 2 个既有测试；未改其他行为 |
| P1 | 两个 child 的 `update_plan` 均因「第 1 步标题超过 80 字」失败（子任务仍通过） | **G6 已修**：child 提示词要求标题 ≤20 字；工具侧超长标题截断到 80 字并留提示，不再整次失败 |
| P2 | 380px 下文件路径标题被 `text-overflow: clip` 裁掉最多 21px | **G6 已修**：≤420px 子任务目标两行展示、工具路径标题补 `title` 并允许换行；真实 UI 复验无裁切 |
| P2 | 重试对用户不可见（无独立状态/标签） | **G6 已修**：新增 `RETRYING` 状态（后端事件 + 前端「重试中」），单测覆盖；真实链路注入仍 BLOCKED |

### 决策记录

- **建议默认值**：`agent.subtasks.enabled` 保持 `false`（本批不改）；灰度环境显式开启，并把 `agent.subtasks.exposure` 设为 `plan-driven`。
- **灰度顺序**：① 内部会话开启 `enabled=true` + `plan-driven`；② 观察 1-2 周委派率、成本结构与失败分布；③ 重试可见性等 P1/P2 项收口后，再评估默认开启 `enabled`。
- **观察指标**：委派成本日志（`admission` / `parentOwnTokens` / `childTokens` / `childShare` / `costRatio`）、子任务失败原因分布、`overDelegations`、父答案证据命中率。
- **回退**：`AGENT_SUBTASKS_ENABLED=false` 即回到单 Agent；`exposure=always` 可随时恢复常驻暴露；均无需回滚代码。
- **未决项**：IMPLEMENT 角色真实评测、child 结果流式回灌、独立 child 超时、重试可见性、`update_plan` 标题长度、窄窗标题裁剪。

### 结论

发布门槛 3（UI 验收）**基本达成但有 1 项未过**（重试状态）；门槛 5（产品批准）已形成本决策记录，建议先灰度、不默认开放。G2-05 可标记为「通过（重试项转 G6）」，G2-06 已由架构文档 §4 收口。
