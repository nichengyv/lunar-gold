# 子智能体（Subtask Delegation）实现总结

> 范围：G1–G6 子智能体专项。状态截至 2026-12-05。
> 结论：功能链路已收口并通过真实模型验收；`agent.subtasks.enabled` 已于 2026-12-05 验收后改为默认开启，需要回退时设 `AGENT_SUBTASKS_ENABLED=false`。
> 过程规格：`.trae/specs/g2` ～ `.trae/specs/g6`；架构口径：`docs/architecture/01-agent-runtime.md` §4。

## 1. 一句话结论

根 Agent 可以把一次任务拆给最多 4 个、深度 1 的子 Run 执行；连续只读子任务默认 1 路（可上调至 2 路并行），写任务串行；子 Run 拥有独立计划、事件、审批与预算，父 Run 只接收轻量状态与可核验的结构化事实。离线 984 例后端测试、165 例前端测试全绿，真实模型验收（G1 30 次对照、G3 24 次 A/B、G4 28 次、G6 补跑 1 次、G2 IMPLEMENT 3 例）通过，UI 8 项中 7 项直接 PASS、1 项以单测 + 事件契约收口。默认开启是完成真实评测与人工 UI 验收后的决策，不是无条件放开。

## 2. 实现了哪些功能

### 2.1 委派与执行模型

| 能力 | 说明 |
|---|---|
| 委派入口 | 根 Run 调用 `delegate_subtasks`，一次声明最多 4 个子任务；深度限制 1，子任务不能再委派 |
| 角色 | `EXPLORE` / `REVIEW` 只读，`IMPLEMENT` 可写；只读角色派生只读权限，`IMPLEMENT` 继承父权限且禁止提权 |
| 并行度 | 连续只读批有界并行，默认 1（串行）、可上调至上限 2；`IMPLEMENT` 与前后批保持串行 |
| 失败策略 | `REQUIRED` 串行失败即停；并行批内等当前批收口后阻止后续批次；`OPTIONAL` 失败隔离并继续 |
| 隔离边界 | 每个子任务一个独立 child Run（`parent_run_id + delegation_id` 唯一），计划 / 检查点 / 状态 / 用量 / 事件全部写 child runId |
| 共享约束 | 父子共享取消标记、根 deadline 与总预算；child 不能重置父预算，并有 per-child 轮次与 token 硬上限 |
| 验收口径 | `REPORT` 验收 = 正常完成 + 非空摘要；写任务可要求工件与构建验证证据；父 Run 必须在所有 REQUIRED 子任务 SUCCEEDED 后才允许完成 |

### 2.2 答案保真与证据

- 只读 child 必须输出结构化 `FACTS:` 块（`名字 = 值 @ line N @ 路径`），父上下文只回灌 `facts[] + factsComplete`，摘要剥离 FACTS 后限长 2000 字符。
- 证据门禁要求答案同时出现两个目标路径与至少一处行号证据，覆盖 `path:2`、`L2`、`第 2 行`、`行 2`、`@ line 2` 等写法。
- 父 Agent 被要求“只排列、不转录”，实测 24 次运行中 `parentRereadAfterDelegate` 全为 false。

### 2.3 恢复、预算与失败处理

- child 中断分类后有界重试（0–2 次），每次重试对用户可见（`RETRYING` +「第 N 次」），per-child 空闲超时独立于父 Run。
- 委派准入与成本边界：父委派专项预算、child 轮次/token 上限、超限原因透传，预算耗尽时回退单 Agent 而不是静默失败。
- 失败的模型调用也记账；子 Run 用量合并进父 Run 口径，`delegationChildTokens / childShare / costRatio` 可观测。

### 2.4 前端体验

- 计划、思考、工具、子任务、验证统一收进助手气泡的执行时间线；子任务按 `childRunId` 原地展开，不再单独造卡片。
- 子任务快照随消息 trace 落库：完成后、刷新后、断线重连后都能回看角色、目标、起止时间与状态。
- 审批与用户询问携带 `childRunId`，不会把父 Run 误置为等待审批/等待输入。
- 用户默认权限真正落到新会话（项目未显式设置时）；380px 窄窗下路径类标题可读。

### 2.5 暴露策略

`agent.subtasks.exposure` 支持 `always`（默认）与 `plan-driven`。计划驱动模式下，只有提示词 + 计划标题合并去重后出现 ≥2 个不同文件路径时才暴露委派工具与准入提示；运行中新增路径可补暴露，已暴露不回收。单文件请求每次节省 2 882 prompt token。

## 3. 里程碑与实测结果

| 阶段 | 做了什么 | 关键结果 |
|---|---|---|
| G1 | 10 例 × 3 臂（single / serial / parallel）真实模型对照，建立基线与成本口径 | 委派链路可用，但暴露成本与答案质量问题；结论保持默认关闭 |
| G2 | 委派准入与成本边界、只读 child 中断恢复、失败用量记账、证据门禁 | 定向 70+ 例通过；离线重算修正证据假阴性；决策不变 |
| G3 | FACTS 结构化回灌 + 父 Agent 只排列不转录；定位 token 增量根因 | 质量 8/8、6/8、6/8（单/串/并），最大漏项从 5 降到 2；`parentReread=false`；改“先 update_plan 再作答”后 token 涨幅收敛到 +6.6% / +6.9%，质量 7/8、7/8 |
| G4 | 计划驱动暴露门控 | 负样本 12/12 不委派、质量通过，单次省 2 882 prompt token；正样本委派 16/16、质量 16/16、证据 16/16、漏项 0 |
| G5 | 发布门槛：真实 UI 8 项验收 + 默认值决策 + 架构文档 | 7/8 PASS，1 项（重试可见性）转 G6；P0 设置接口契约缺陷当批修复 |
| G6 | 交互修复包 | `RETRYING` 状态、child 计划标题截断、默认权限回落、380px 路径标题；真实模型补跑 `success/quality/evidence=true`，2 child 全 SUCCEEDED，48 071 tokens / 35 s |

最终质量基线：后端 `mvn -o test` **984 例 / 0 失败 / 18 skipped**；前端 **165 例** + `vue-tsc` 通过。

## 4. 踩过的坑与解决方式

| # | 现象 | 根因 | 解决 | 验证 |
|---|---|---|---|---|
| 1 | 父 Agent 拿到 child 摘要后仍编造答案、常量值/行号出错 | 摘要被截断、事实散落在长文里，父模型只能“转录” | FACTS 契约 + `facts[]` 结构化回灌 + 证据门禁；父提示只做排列 | G3 质量 6/8→，漏项最大 2；24 次 `parentReread=false` |
| 2 | 证据判定把 `@ line 2` 判成无证据（假阴性） | `LINE_EVIDENCE` 只认中文行号与 `path:2` | 扩展正则覆盖 `line`、行区间、表格数字，并补单测 | 离线重算 24 次，evidence 8/6/6 |
| 3 | 只读 child 每次多跑一轮推理，token 涨 30%+ | 模型先输出答案、计划步骤未 completed，触发“计划未完成拦截”后再跑一轮 | 改提示词：先 `update_plan` 标记 completed，再给最终答案 | 24 次复测 token 涨幅 +6.6% / +6.9% |
| 4 | 压缩 FACTS 契约、限制分析字数后质量崩到 2/8 | 压缩的是事实覆盖率，token 反而更高（负优化） | 回退提示词；从执行顺序而非提示词长度解决成本 | 两轮报告保留在 `.tmp` 对照 |
| 5 | child 中断被当成普通失败，直接判死 | 中断/限流/超时未分类 | 失败分类 + 只读 child 有界重试（≤2）+ per-child 空闲超时 | `SubtaskRunCoordinatorTest` 45 例 |
| 6 | 子 Run 用量与父预算口径不一致，账对不上 | 预算所有权重复、累计值与剩余值直接比较、持久化视图不同步 | 父预算单一所有权、child 只消费不重置、失败调用也记账、统一用量视图 | `docs/lessons/subtask-run-budget-recovery.md` + 回归用例 |
| 7 | 子任务事件混进父流、审批卡片归属错乱 | child 事件直接复用父回调 | 父 SSE 只转发 `subtask` 轻量状态；审批/询问带 `childRunId`；child 原始事件只写 child runId | G5 验收项 3/4 PASS |
| 8 | 刷新/重连后子任务卡片重复或消失 | 前端只靠内存状态，断线无快照 | `SUBTASK` 事件落库 + 子任务快照随消息 trace 保存，按 `childRunId` 去重合并 | G5 验收项 6/8 PASS |
| 9 | 设置页提示“尚未配置模型”，聊天回落默认模型后 404 | `SettingsController` 的 `/defaults`、`/models`、`/providers` 返回裸 JSON，前端 `unwrap()` 解析失败 | 统一包 `ApiResponse`，补 3 例契约测试 | G5 P0 修复，回归通过 |
| 10 | child 的 `update_plan` 因“第 1 步标题超过 80 字”整次失败 | child 把整段目标抄成步骤标题 | 提示词要求标题 ≤20 字；工具侧超长标题截断到 80 字并留痕，不再整次失败 | G6 真实补跑两个 child 均短标题、`success=true` |
| 11 | 用户默认权限 `READ_ONLY` 不生效，UI 显示“手动审批” | `projectDefaultPermission()` 把 null 归一化成 `MANUAL`，`||` 永远短路 | 未设置时返回 `null`，调用处改 `??` 回落用户默认 | 380px 真实 UI 实测显示“只读” |
| 12 | 重试对用户不可见 | 前端无独立状态，后端只发 `RUNNING` + 消息 | 新增 `RETRYING` 状态并贯通类型、标签、tone、计时 | 事件序列 `RUNNING → RETRYING → SUCCEEDED` 单测锁定 |
| 13 | 380px 下文件路径标题被裁掉最多 21px | 单行省略 + 固定宽度容器 | ≤420px 子任务目标两行展示，工具路径标题补 `title` 并允许换行 | 真实 UI：路径 2 行完整、`clipped=false` |
| 14 | 评测环境反复起不来 | base-url 拼 `/v1`、内嵌 PG 缺 `DESKTOP_PG_RUNTIME`、`AES_MASTER_KEY` 非 Base64 | 设置端 base-url 带 `/v1`；desktop 启动显式指定 PG runtime；AES key 用 Base64 | G6 真实链路与 UI 均复现通过 |

## 5. 最终效果

**用户视角**：一次“读两个模块、分别列出常量”的请求，父 Agent 委派两个只读子任务并行调查；气泡内可展开看到每个子任务读了哪些文件、改了哪些计划、耗时多少、是否通过；答案里每条常量都带文件与行号，不再由父模型凭空补全；刷新或离开再回来仍能看到完整过程。写任务仍串行执行，审批与提问不会串台。

**数据视角**：
- 正样本委派 16/16、质量 16/16、证据 16/16、漏项 0（G4）。
- 负样本 12/12 不委派且质量不降，单次省 2 882 prompt token（G4）。
- G6 真实补跑：2 个 child 并行、`maxActive=2`、11 次模型调用、48 071 tokens、35.2 s，`factsParsed=5 / failures=0`。
- 默认开启，回退只需 `AGENT_SUBTASKS_ENABLED=false`，无需回滚代码。

## 6. 技术栈

| 层 | 技术 |
|---|---|
| 后端 | Java 21（本机 JDK 24 运行）、Spring Boot 4.1.2、Spring AI（OpenAI 兼容模型接入）、Spring Data JPA / Hibernate、Flyway |
| 数据 | PostgreSQL 16 + pgvector（desktop 内嵌，zonky Embedded Postgres 分发） |
| 流式与协议 | SSE（父流 `subtask` 轻量事件 + 引用式 `subtask_event`）、OpenAI 兼容 API（DeepSeek / Qwen 等） |
| 前端 | Vue 3.5、TypeScript 5.7、Pinia 2、Vite 6 |
| 测试 | JUnit 5 + Mockito、Vitest 3、Playwright、`vue-tsc`、Maven |
| 评测 | `SubtaskDelegationLiveRunner`（JUnit 驱动的真实模型 A/B，3 臂 × 10 例 datasets，报告落 `eval/runtime-reports/`） |

## 7. 当前边界与未决项

1. **默认开启**：`agent.subtasks.enabled=true`、`read-only-parallelism=1`。依据是 G1 完整 10 例 × 3 臂（30/30 通过）+ G2 IMPLEMENT 3 例 + 人工 UI 验收；并行相比串行只快 5%、多耗 9% token，故默认降为串行，需要并行时设 `AGENT_SUBTASKS_READ_ONLY_PARALLELISM=2`。
2. **IMPLEMENT 角色**已用 3 例真实模型冒烟验证落盘正确（新建 / 修改 / 单文件负样本不委派），但未做大规模质量对照。
3. **child 结果流式回灌**未实现（当前等子任务终态后一次性回灌）。
4. **独立 child 超时**未单独配置（依赖空闲超时与总预算）。
5. **重试真实链路注入**仍无法稳定复现，验证以单测 + 事件契约为主（与 G5 同口径）。
6. 视觉/交互层面，「思考链偏臃肿、子智能体卡片设计」作为后续专项，未纳入 G1–G6。

## 8. 相关文档

- 架构：[01-agent-runtime.md](architecture/01-agent-runtime.md) §4
- 状态与能力边界：[STATUS.md](STATUS.md)
- 预算与恢复教训：[lessons/subtask-run-budget-recovery.md](lessons/subtask-run-budget-recovery.md)
- 过程规格：`.trae/specs/g2` ～ `.trae/specs/g6`
- 评测报告：`eval/runtime-reports/`（G6 补跑报告 `g1-subtask-delegation-20261204-145752-243.json`）
