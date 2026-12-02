# 推理强度与子智能体实施规划（部分完成）

> 更新日期：2026-12-02。
> 状态：**RS-01、RE-01、RE-02、RE-03、SA-01、SA-02 已完成（SA-01/SA-02 离线验证，开关默认关闭）；SA-03 与 G1 未开始**；子智能体仍默认关闭。
> 关联文档：[POSITIONING_PLAN.md](POSITIONING_PLAN.md)（项目排期）、[STATUS.md](STATUS.md)（当前能力边界）、[architecture/01-agent-runtime.md](architecture/01-agent-runtime.md)、[architecture/02-model-gateway.md](architecture/02-model-gateway.md)、[architecture/05-api-sse.md](architecture/05-api-sse.md)、[architecture/06-frontend.md](architecture/06-frontend.md)、[TESTING.md](TESTING.md)。
> 本文是这两项能力的实施规划唯一事实源；其他文档只保留状态与指针，不复制任务细节。

## 0. 已确定的产品决策

| 决策 | 结论 |
|---|---|
| 用户可见控件 | **只保留一个「推理强度」选项**：自动 / 低 / 中 / 高 |
| 推理轮次 | 不提供手动修改入口；保留在服务端作为自动执行预算和死循环保护 |
| 推理强度的含义 | 必须映射到模型原生参数；不得再把增加工具轮次包装成模型推理增强 |
| 不支持的模型 | 只允许「自动」并明确说明；不伪造档位、不静默改发其他档位 |
| 供应商拒绝参数 | 给出可操作错误，不静默剥离后继续声称所选强度已生效 |
| 子智能体第一步 | 先修共享预算、恢复和终态一致性，再补角色与结果契约 |
| 子智能体并发 | 只并行只读 Explore / Review；写入和最终验证由父 Agent 串行负责 |
| 技术路线 | 复用现有 ReAct、AgentRun、RunEvent、ToolRegistry、RunBudget 与 SSE，不引入新编排框架 |
| 验证节奏 | 先离线协议、恢复和并发测试，再做小样本真实模型 smoke；不直接跑全量评测 |

### 为什么隐藏轮次，但不能删除轮次

推理轮次是 Agent 与工具交互的执行次数，不是模型内部思考深度。它仍需要解决三个内部问题：

1. 限制失控循环与异常成本；
2. 给长任务保留有界执行空间；
3. 配合无进展检测、共享 token/时间预算和停止原因完成收口。

因此本次是**取消用户手动管理轮次**，不是删除 `maxToolRounds`。首批由服务端按用户所选强度自动配合内部执行预算，但非 AUTO 档只有在模型确实支持原生推理参数时才可选；执行预算不能作为不支持模型的替代效果。

| 用户选项 | 模型原生行为 | 内部执行预算（不暴露手动控件） |
|---|---|---|
| AUTO | 使用 provider 默认行为 | STANDARD |
| LOW | 发送适配后的原生低档位 | FAST |
| MEDIUM | 发送适配后的原生中档位 | STANDARD |
| HIGH | 发送适配后的原生高档位 | DEEP |

这张表描述一次请求的内部策略组合，不新增第二个人工控制轴。以后如需根据计划剩余、无进展状态和验证结果进行自适应调整，必须另立验收，不与本批次捆绑。

## 1. 现状与必须修复的问题

### 1.1 推理强度现状

- [AgentPolicy.java](../src/main/java/com/capsule/agentkey/service/AgentPolicy.java) 的 FAST / STANDARD / DEEP 只改变工具轮次、历史消息与上下文预算。
- [AgentOrchestrator.java](../src/main/java/com/capsule/agentkey/service/AgentOrchestrator.java) 使用 `maxToolRounds` 控制主循环。
- [SpringAiAgentClient.java](../src/main/java/com/capsule/agentkey/client/SpringAiAgentClient.java) 构造模型请求时只设置模型与工具，没有供应商原生推理参数。
- 当前前端下拉因此是执行预算选择器，不是真正的推理强度选择器。

### 1.2 子智能体现有好底子

- 根 Run 可创建真实 child Run；child 有独立 state / plan / checkpoint / event。
- 已有工件或验证验收、父取消传播、共享预算、失败续跑和深度 1 限制。
- 父 Run 只有在必需子任务满足完成语义后才能完成。
- 实时审批与询问已经复用现有卡片和权限链，不重造一套审批系统。

### 1.3 已修复的子智能体 P0 缺陷

以下问题已在 RS-01 修复，详细根因与回归证据见[修复记录](lessons/subtask-run-budget-recovery.md)：

1. **共享 token 重复扣减**：`AgentOrchestrator` 已把 child usage 加入预算，`SubtaskStreamCallback` 又执行一次 `budget.addTokens`。
2. **续跑预算重置**：resume 创建新的内存 `RunBudget`，未完整恢复历史用量与原开始时间。
3. **预算口径不统一**：`StreamPublisher` 使用累计 Run 用量与传入的剩余预算比较，多轮场景需要统一“本轮上限 / 剩余总量”的语义并补回归。
4. **成功复用丢结果**：child 已成功而父进度尚未保存时，复用分支只返回“直接复用结果”，没有读回 child `resultJson`。
5. **终态与返回值可能不一致**：标记 child Run 成功失败只记录日志，随后仍可能向父 Agent 返回 `SUCCEEDED`。

审批和询问已经有独立完整事件；SA-02 仍需用端到端恢复测试确认其与轻量 `subtask` 事件组合后的行为，不能把“轻量事件不含全部字段”直接等同于“卡片无法恢复”。

## 2. 总体进度

| 子项 | 状态 | 已完成内容 | 剩余 |
|---|---|---|---|
| D0 产品与架构决策 | 已完成 | 单一推理强度控件、内部自动轮次、只读并发、复用现有基建 | — |
| RS-01 回归基线与 P0 修复 | 已完成 | 共享预算唯一扣减、续跑 token/时间恢复、成功摘要复用、终态失败一致性；定向与后端全量测试通过 | — |
| RE-01 推理数据模型与配置 | 已完成 | `ReasoningEffort` 值域与内部执行预算映射、请求/会话持久化、迁移 V30；旧 `reasoning` 字段仍兼容 | — |
| RE-02 模型能力与原生参数透传 | 已完成 | 能力注册表（内置+配置覆盖）、强类型 ModelCallOptions、Spring AI extraBody 原生透传、不支持显式报错；父子 effort 一致 | RE-03 UI 与观测 |
| RE-03 单一推理强度 UI 与观测 | 已完成 | 聊天页与设置页统一为「自动/低/中/高」；旧 `reasoning` 前后端同批删除；能力查询扩展 `/api/settings/models`；会话诊断记录请求值与实际线路参数 | 无（`providerAccepted` 与 reasoning token 未落库，见完成记录） |
| SA-01 子任务角色与验收契约 | 已完成（离线，开关默认关） | role 派生权限（Explore/Review→只读、Implement 继承且禁提权）、REQUIRED/OPTIONAL 失败隔离、REPORT 验收（非空摘要）、contextBrief 注入；874 测试全绿 | model/reasoningEffort 覆盖、toolProfile、timeout（后置）；并行见 SA-03 |
| SA-02 子任务事件与前端时间线 | 已完成（离线，开关默认关） | 引用式 `subtask_event`（childRunId + child seq + 类型，不复制载荷、不落父表）、状态条展示角色/目标/耗时并可展开 child 事件、断线恢复保留角色与起止时间 | 真实 UI 展开、取消与窄窗口验收归 G1（需开开关 + 真实模型） |
| SA-03 只读子任务并行 | 未开始 | — | 有界调度、上下文传播、取消、超时与结果汇总 |
| G1 灰度与真实模型 smoke | 未开始 | — | 小样本质量/成本/时延对照，决定是否默认开放只读委派 |

## 3. 推理强度实施设计

### RE-01 数据模型与内部执行预算拆分（已完成）

#### API 与持久化

- `ChatRequest` 新增可空 `reasoningEffort`；空值等价于 `AUTO`。
- 内部枚举先固定为 `AUTO / LOW / MEDIUM / HIGH`，不首批引入无法跨供应商统一定义的 `NONE / MAX`。
- `ChatSession` 新增 `reasoning_effort`，旧会话 `NULL` 按 `AUTO` 处理。
- 现有会话 `reasoning` 改为内部 `execution_profile`，保留旧数据用于历史展示，不再由聊天页请求设置。
- 新 Run 的执行预算由服务端按第 0 节映射自动生成，不接受客户端直接指定工具轮次或执行档位。
- Flyway 使用开工时下一可用版本，不在规划文档预占迁移号。

#### 策略对象

`AgentPolicy` 最终同时持有两个内部概念，但只有一个暴露给用户：

- `reasoningEffort`：来自用户请求 / 会话 / 默认值的优先级解析。
- `executionProfile`：服务端自动管理，包含轮次、上下文和历史限制。

模型、验证模式、用户角色等其他现有字段保持原优先级，不另建平行的可选参数系统。

#### 兼容性边界

- 前后端桌面版同批发布，旧 `reasoning` 请求字段在前端完成切换后删除，不保留长期双字段兼容层。
- 已有 checkpoint 若引用旧策略结构，必须显式迁移或在恢复时给出可读错误，禁止静默误解为模型 effort。

#### 完成记录

- `AgentPolicy.ReasoningEffort` 固定为 `AUTO / LOW / MEDIUM / HIGH`；内部执行档位沿用 `AgentPolicy.Reasoning`，本批不改名，避免 30+ 处调用点无关变动。
- `ChatRequest` 新增 `reasoningEffort`，旧 `reasoning` 字段保留到 RE-03 前端切换后删除。
- `ChatSession.reasoning` 迁移为 `execution_profile`，新增 `reasoning_effort`；迁移脚本 `V30__split_reasoning_effort_and_execution_profile.sql`。
- `AgentPolicyResolver` 优先级：请求 effort → 会话 effort → `AUTO`；未指定 effort 时仍按旧档位解析，保证未切换的前端行为完全不变。
- 本批只做数据模型与持久化，不发任何供应商原生参数，也不改前端；原生透传与能力注册表属 RE-02，界面属 RE-03。

### RE-02 模型能力与原生参数透传（已完成）

#### 模型能力注册表

建立轻量 `ModelCapabilityRegistry`，至少描述：

- provider / 连接配置与标准化 model 的匹配键；
- 是否支持 `reasoning_effort`、thinking budget 或其他原生参数；
- 支持的档位值域与线路参数名称；
- 流式、工具、温度等已知限制；
- 信息来源与配置覆盖。

规则：

1. 内置已知模型使用经过官方文档确认的元数据。
2. 任意 OpenAI 兼容第三方模型默认视为「未知」，只提供 AUTO；不得凭名称猜测能力。
3. 后续模型配置可显式声明能力和值域，服务端校验后才开放对应选项。
4. 本任务不顺便重做完整 BYOK / 多供应商项目，但禁止把实现写死成 `if deepseek`。

#### 调用链

复用现有链路：

`ChatRequest → AgentPolicyResolver → AgentPolicy → AgentOrchestrator → AgentClient → SpringAiAgentClient`

具体改动：

- 为 `AgentClient.streamChat` 增加强类型 `ModelCallOptions`，承载 reasoning effort 等模型调用参数；不得把原始 `Map<String, Object>` 扩散到编排层。
- `SpringAiAgentClient` 根据能力注册表把内部档位转换为供应商参数。
- 开工时先对实际解析的 Spring AI 版本复核可用的 options / extra-body API，再选择类型化字段或受控扩展字段。
- 子 Agent 与父 Agent 使用同一调用协议；子任务默认继承父 effort，后续角色覆盖也必须经过同一能力校验。

#### 不支持与错误处理

- 不支持：UI 仅允许 AUTO；请求构造中不附带推理字段。
- 未知：按不支持处理并显示“由模型自行决定”，不宣称已启用思考。
- 明确拒绝参数：返回“当前模型不接受所选推理强度，请改为自动或更换模型”，不静默剥离后伪装成功。
- 可重试的网络/限流错误仍走现有重试、熔断与超时体系，不为 effort 新造一套重试器。
- 高档若需要更长时间，只在现有配置上限内调整单轮超时；不得无限等待。

#### 完成记录

- 新增 `ModelCapability` / `ModelCapabilityRegistry`（`client` 包）：内置 DeepSeek 家族（`deepseek-chat`、`deepseek-reasoner` 精确匹配 + `deepseek` 前缀匹配覆盖 `deepseek-v4-*`），原生参数名 `reasoning_effort`，映射 `LOW/MEDIUM/HIGH → low/medium/high`；元数据来自 DeepSeek 官方 API 文档，本批不引入用户不可选的 `max`。
- 未内置且未配置的模型一律返回「不支持推理强度」，只允许 AUTO；绝不凭模型名里的 reasoner / thinking 猜测能力。
- 配置覆盖 `agent.model-capability.overrides.<model>`（`ModelCapabilityProperties`）：可新增第三方 OpenAI 兼容模型的能力声明，或用空 `reasoning-effort-param` 显式禁用某内置模型；覆盖优先级高于内置。
- 新增强类型 `ModelCallOptions`（record）承载 effort；`AgentClient` 三个方法均提供「带 options 的主签名」+「不带 options 的便捷重载（等价 AUTO）」，摘要/视觉等辅助任务走便捷重载，主循环走带 options 签名，避免把 `Map<String,Object>` 扩散到编排层。
- `SpringAiAgentClient` 注入注册表：AUTO / 未指定不发参数；支持则经 `OpenAiChatOptions.Builder.extraBody` 写入原生字段透传（开工时已核对实际解析的 Spring AI 1.1.5 存在 `extraBody` / `reasoningEffort`）；指定了但模型不支持或档位无映射时抛 `BusinessException`，绝不静默降级成 AUTO。
- 编排层：`AgentOrchestrator` 两处 `StreamPublisher.stream` 调用（主循环 + 最大轮次兜底收尾）均传入 `policy.reasoningEffort()`；子 Run 继承父 `AgentPolicy`，effort 父子一致，无需额外传参。
- 测试：`ModelCapabilityRegistryTest`（7 例：内置映射、前缀命中、大小写归一、未知仅 AUTO、覆盖新增、覆盖禁用、AUTO 语义）、`SpringAiAgentClientEffortTest`（3 例：支持时透传、AUTO 不发、不支持报错——用录制型 ChatModel 抓 Prompt options，不触网）。定向回归 28 tests / 0 failure；后端全量 837 tests / 1 failure（`ReActDiagnosticsIntegrationTest` 的 javac 诊断 20 秒超时，单跑 18.9 秒通过，与 RE-02 无关）/ 18 skipped。
- `SpringAiAgentClient` 新增三参构造注入能力注册表，保留两参构造供既有评测与单测使用，并在三参构造标注 `@Autowired` 消歧。
- 本批不碰前端 UI（属 RE-03）、不跑真实模型（属 G1）。

### RE-03 单一推理强度 UI 与观测（已完成）

#### 聊天页

- 原「快速 / 标准 / 深度」入口替换为「推理强度：自动 / 低 / 中 / 高」。
- 不再出现「执行预算」「推理轮次」或第二个类似档位入口。
- 当前模型不支持时，控件显示「自动」并提供简短说明；模型切换后若原选择不可用，明确提示并回到 AUTO。
- 会话切换、应用重启后恢复该会话的 effort；不同模型不混用能力状态。
- 文案只承诺“请求模型使用相应推理强度”，不承诺高档必然获得更好结果。

#### 本地观测

在现有 usage / run 诊断信息中按需记录：

- `requestedEffort`：用户或会话请求值；
- `wireParameter` / `wireValue`：实际发送的参数与值；
- `providerAccepted`：仅表示请求被接受，不等于证明模型内部实际消耗；
- provider 返回时再记录 reasoning token；未返回则明确为未知。

不记录或展示私有隐藏思维链；推理摘要与 reasoning token 是不同概念。

#### 完成记录

- **单一控件**：聊天页「快速 / 标准 / 深度」下拉替换为「推理强度：自动 / 低 / 中 / 高」；设置页「默认推理档位」改为「默认推理强度」，两处都不再出现轮次或执行预算文案。
- **旧字段彻底删除**：`ChatRequest.reasoning`、`AgentPolicyResolver` 的三参旧签名与 `executionProfile` 分支、会话列表返回的 `reasoning`、`user_setting.default_reasoning` 全部移除；`AgentPolicyResolver` 收敛为 `resolve(model, reasoningEffort, permission)`，内部执行预算由档位推导（AUTO/未知 → STANDARD）。
- **迁移**：`V31__rename_user_setting_reasoning_to_reasoning_effort.sql`，列改名并把 `FAST→LOW / STANDARD→MEDIUM / DEEP→HIGH`，默认值改 `AUTO`。dev 环境 flyway 关闭，本地库需手工执行一次。
- **能力提示**：`/api/settings/models` 每项新增 `supportsReasoningEffort` 与 `reasoningEfforts`（未知模型只给 `["AUTO"]`）；前端在模型目录能查到且明确不支持时，下拉只留「自动」并禁用其余档位，切走非自动档会提示并复位。目录查不到（未配 Key / 未加载）时不武断禁用，仍由后端在发参数时显式报错。
- **恢复**：会话切换、刷新后按 `reasoningEffort` 恢复，空值与历史脏值一律按 `AUTO`；不再读取旧的执行档位。
- **观测**：`ModelCapabilityRegistry.reasoningEffortWire(model, effort)` 用与发送侧相同的 `lookup` + `nativeEffort` 推导线路参数，`ChatSessionStats.Overview` 记录 `reasoningEffort` / `reasoningWireParameter` / `reasoningWireValue`；自动档或不支持时两个 wire 字段为 null（表示确实没发参数）。追踪面板据此显示「推理 高 · high」。
- **本批未做**：`providerAccepted` 与 reasoning token 未落库（需要给 `agent_run` 增加列），前端展示为未知；未跑真实模型对照（属 G1）。
- **测试**：后端定向 18（策略/设置默认值/模型能力）+ 15（能力注册表/线路参数/会话观测）+ 5（断线恢复验收）；后端全量 845 tests / 0 failure / 0 error / 18 skipped；前端 `vue-tsc` 通过、Vitest 124 tests / 0 failure、`e2e/reasoning-effort.spec.ts` 2 例通过。

## 4. 子智能体实施设计

### RS-01 回归基线与 P0 修复（已完成）

#### 修复项

1. 指定共享预算的唯一写入点；usage 回调只负责持久化/通知，不能再次扣减。
2. 明确 parent 自身用量、child 用量与 parent 汇总用量的关系，恢复时不能同时累加汇总值和 child 值。
3. 从已有模型调用 / Run 用量记录恢复预算，不新增第二套预算账本；执行时间恢复 checkpoint 的 `elapsedMs`，不计停机时间。
4. 统一 `StreamPublisher` 的预算参数语义，覆盖多轮 root、child、resume 和刚好耗尽边界。
5. 成功复用时从 child `resultJson` 还原已持久化摘要，并校验 subtaskId、成功状态与 summary；结果缺失不得伪造已验收摘要。
6. child 终态持久化失败时向父级返回失败，不返回 `SUCCEEDED`。
7. 保留深度 1、现有审批权限与工作区约束，不在止血批次改变功能形状。

#### P0 出口

- child 每次模型调用的 token 在共享预算中恰好扣减一次。
- 重启续跑后，预算已用量和剩余时间连续，不重新获得一整份预算。
- 故障注入导致终态写入失败时，父 Run 不会误收成功结果。
- “child 成功、父进度未保存”的恢复用例能读回原结果，且不重复执行已成功副作用。

#### 完成记录

- 已完成共享预算、累计上限换算、续跑恢复、成功摘要复用与终态一致性修复；深度 1、串行执行和默认关闭保持不变。
- 定向回归：64 tests / 0 failure / 0 error / 0 skipped；后端全量：821 tests / 0 failure / 0 error / 18 skipped。
- 修改文件、预算公式与修复前复现证据见[子 Run 预算与恢复一致性修复](lessons/subtask-run-budget-recovery.md)；真实模型验收仍归 G1。

### SA-01 子任务角色与验收契约（已完成，离线验证；开关默认关闭）

**已落地**：`role`（EXPLORE / REVIEW → 派生 `READ_ONLY`；IMPLEMENT → 继承父权限，父为只读时拒绝提权 `SUBTASK_PERMISSION_ESCALATION`，不启动子 Run）、`failurePolicy`（REQUIRED 失败即停；OPTIONAL 失败记录并继续，明细回灌父模型但不阻断委派 `allAccepted`）、`acceptance.report`（只读调查类验收＝子 Run 正常完成＋非空报告摘要，空摘要判 `SUBTASK_REPORT_EMPTY`；不走 artifact/verify 核对，不被解释为构建通过）、`contextBrief`（注入子提示词，不复制父历史）。只读强制发生在工具列表过滤层（子 Run 按派生 policy 过滤可用工具，写工具根本不进入子模型的工具清单）；父子共享 sessionId，暂不覆写 `SessionPermissionTracker`（并行时的权限隔离在 SA-03 解决）。深度固定 1，子 Run 不能再委派。

**本批明确后置**：`model` / `reasoningEffort` 覆盖（默认继承父值，已对齐）、`toolProfile`、`timeout` 独立字段、只读子任务并行（SA-03）。子智能体仍默认 `agent.subtasks.enabled=false`，仅离线测试验证，未灰度。

#### 首批角色

| 角色 | 权限 | 用途 | 是否允许并行 |
|---|---|---|---|
| Explore | 只读代码、搜索、架构与现有诊断工具 | 影响面、依赖、入口与风险调查 | 是，在 SA-03 后 |
| Review | 只读变更、测试与诊断工具 | 审查 diff、验证缺口与回归风险 | 是，在 SA-03 后 |
| Implement | 沿用受控写权限 | 特殊串行实现任务 | 否；保持功能开关保护 |

父 Agent 始终负责最终整合、写入决策和交付验证。Implement 不参与写并发；如果后续没有真实需求，可继续保留关闭，不为凑角色而开放。

#### SubtaskSpec 演进

在不改变主循环形状的前提下逐步补齐：

- `role`：Explore / Review / Implement；
- `objective`：单一、可独立判断的任务；
- `contextBrief`：父 Agent 精选事实、约束和相关文件引用，不默认复制全部父历史；
- `acceptance`：扩展 ARTIFACT / VERIFY / REPORT；
- `failurePolicy`：REQUIRED / OPTIONAL；
- `toolProfile`：首批至少支持 READ_ONLY；
- `model` / `reasoningEffort`：可继承或覆盖，但只能落在服务端允许列表和能力范围内；
- `timeout`：必须同时受根 Run 剩余时间限制。

REPORT 适用于只读调查，结构化结果至少包含：

- 结论摘要；
- 代码证据的相对路径与行号范围；
- 未决问题和置信边界；
- 工件（若有）、usage 与错误信息。

报告验收不能被解释为“项目构建通过”；ARTIFACT / VERIFY / REPORT 必须保持各自语义。

#### 权限与失败策略

- READ_ONLY 在 `ToolRegistry.dispatch` 等实际分发层强制执行，不能只写在提示词里。
- 子任务权限只能比父级更窄，不能通过指定模型、角色或工具列表提权。
- REQUIRED 失败阻止父任务完成；OPTIONAL 失败保留错误并允许其他独立任务继续。
- 首批仍不支持子任务继续派生，深度固定为 1。
- 暂不实现完整会话 fork；先验证精选 `contextBrief` 是否足够，避免复制无关历史与放大 token。

### SA-02 子任务事件与前端时间线（已完成，离线验证；开关默认关闭）

#### 事件设计

- 保留父 SSE 中轻量 `subtask` 状态，用于活动状态条和快速汇总。
- 如需实时详情，在**同一 SSE 连接**增加带 `childRunId`、child 原始 `seq` 和事件类型的引用式事件；不建立第二条连接。
- child 完整事件仍以 child Run 的事件表为事实源，父 Run 不重复保存整份工具/消息内容。
- 重连恢复通过 childRunId 和现有 Run 事件查询补齐；父事件中的顺序号用于确定委派与汇总位置。
- 审批和询问继续复用现有完整事件、权限链和卡片，补充组合恢复测试，不重复造事件。
- 前端同步更新 `StreamEvent` 类型、解析、恢复和顺序测试；若新增公开端点，再同步 API 合约守卫。

#### 前端呈现

- 活动子任务只属于当前运行中的最新 Run；发送新消息或 Run 终态后清理旧活动状态。
- 状态条展示角色、目标摘要、状态和耗时；可展开查看工具调用与关键结果。
- 失败、跳过、取消和等待审批不能共用同一种视觉状态。
- 结果摘要不简单截取流式文本前缀，应读取结构化 `SubtaskResult`。
- UI 实现后使用内置浏览器实际检查展开、失败、取消、重连与窄窗口布局，不能只做类型检查。

#### 完成记录

- 后端：`SubtaskUpdate` 增加 `role/objective/startedAt/finishedAt`；新增 `SubtaskEventRef` 与 `StreamCallback.onSubtaskEvent`；父 SSE 只下发引用（childRunId + child seq + eventType），不复制 child 载荷、不写父事件表；提权拒绝、父取消与时间预算跳过也补发终态，避免状态条停在执行中。
- 前端：`subtask` 按 subtaskId 合并（审批/询问缺省字段保留角色与目标）；`subtask_event` 只推进游标与计数；状态条展示角色、目标、状态与耗时，展开后按 childRunId 增量拉取工具调用 / 计划 / 验证 / 诊断事件；重连恢复保留角色与起止时间。
- 完成后回看：子任务快照随助手消息 `trace.subtasks` 落库，历史加载时还原；运行结束或刷新页面后仍能展开查看 child 事件，不再只存在于内存。
- 测试：后端全量 881 tests（唯一失败为 `ProviderOutageAcceptanceTest` 的重试计数波动，与本次改动无关，单独重跑 6/6 通过）；前端 `vue-tsc --noEmit` 与 130 tests 全绿。
- 真实链路冒烟：EXPLORE 子任务 3.6s 通过（约 50k token/被取消样本、短任务样本各一），刷新页面后仍显示「已通过 · 4s」并可展开工具事件；取消路径显示「已取消」，父消息提示子任务未通过验收。
- **未做**：窄窗口布局与断线重连的真实交互仍需在 G1 打开开关后用真实模型集中验收；串行委派、取消与刷新回看已完成实测。

### SA-03 只读子任务并行（未开始）

#### 调度边界

- 只允许工具画像明确为 READ_ONLY 的 Explore / Review 进入并行调度。
- 首批只支持同一批相互独立任务的 fan-out / join，不引入 DAG、工作流语言或纯 PE 主循环。
- 使用有界 Java 21 执行器，默认小并发上限为 2，服务端配置可下调；禁止无界 common pool。
- 父 Agent 等待本批全部进入终态后，按 spec 稳定顺序汇总结果，不按网络完成顺序改变语义。

#### 隔离与取消

- 每个 child 显式创建并在 finally 中清理 `WorkspaceContext`，不依赖线程池继承 ThreadLocal。
- 复用父子共享取消标记、共享预算和根 deadline；每个 child 再受自身更短 timeout 限制。
- 取消需要覆盖排队中、模型流式调用中、工具执行中和结果落盘四个阶段。
- 任一 OPTIONAL 失败不取消其他任务；REQUIRED 失败是否取消同批由明确策略决定并记录停止原因。
- 并发期间仍禁止 child 再创建子任务、扩大工具权限或改变父级配置。

#### 明确不做

- 不做并行写文件；
- 不做路径租约，因为首批并发单元全部只读；
- 不做 git worktree、自动分支、自动合并或冲突解决；
- 不为了测试方便放宽产品权限或完成判定。

### G1 灰度与真实模型 smoke（未开始）

1. 保持 `agent.subtasks.enabled=false`，先完成 RS-01、SA-01、SA-02 的离线门禁。
2. 仅对显式开启的环境开放只读自动委派；Implement 继续独立受控。
3. SA-03 通过后进行少量真实任务对照：单 Agent、串行只读委派、2 路只读委派。
4. 记录任务成功率、总 token、reasoning token（若返回）、墙钟时间、取消与恢复结果。
5. 只有正确性不回归、结果证据完整、成本可解释且用户能看清子任务过程时，才讨论默认开启只读委派。
6. 真实模型凭据与费用仍需单独确认；不自动启动全量 30 例或历史数据集重跑。

## 5. 测试与验收矩阵

| 层 | 必测场景 | 通过标准 |
|---|---|---|
| 推理协议 | 支持 / 不支持 / 未知模型；AUTO / LOW / MEDIUM / HIGH | 请求体包含且仅包含适配后的合法字段；不支持时不发送 |
| 推理错误 | provider 明确拒绝 effort、网络重试、首 chunk 后失败 | 不静默降档；不重复发送已成功副作用；错误可操作 |
| 会话与 UI | 新建、切换会话、重启、切换模型、旧会话迁移 | 只显示一个推理强度控件；状态恢复正确；能力提示真实 |
| 共享预算 | root、多 child、多轮、续跑、刚好耗尽 | 实际模型用量与预算账本一致，不双扣、不在 resume 重置 |
| 子任务恢复 | 父断点未写、child 已成功、终态写失败、重复 resume | 原结果可还原；无假成功；已成功任务不重复执行 |
| 权限 | Explore / Review 尝试写文件、执行有副作用命令或提权 | 实际工具分发层拒绝，并留下可诊断事件 |
| 失败隔离 | REQUIRED / OPTIONAL、部分取消、结果缺失 | 完成语义符合策略，父结果保留每个 child 的真实状态 |
| 事件恢复 | 工具详情、审批、询问、重连、进程重启 | 同一 SSE 与事件日志可恢复；卡片不重复、顺序不颠倒 |
| 并发 | 两个受控假任务、排队、超时、父取消、异常 | 确实发生有界重叠；最大并发不超限；所有 child 最终收口 |
| 前端 | 活动状态、展开详情、失败、重连、新消息、窄窗口 | 不显示上一轮残留活动任务；信息可读且操作可完成 |
| 真实 smoke | effort 对照与只读委派对照 | 记录质量/成本/时延，不预设高档必胜；无正确性回归 |

实现完成后按影响范围运行后端 `mvn clean test`、前端 `npx vue-tsc --noEmit`、Vitest、相关 Playwright 与内置浏览器验收。各批次只声明实际执行范围；RS-01 已执行后端定向与全量测试，前端和真实模型验收未执行，归入对应后续批次。

## 6. 执行顺序与依赖

1. **RS-01（已完成）**：已补能复现 P0 的测试，并修复预算、恢复和终态一致性。
2. **RE-01（已完成）→ RE-02 → RE-03**：完成推理强度最小闭环；可与子智能体后续设计衔接，但不依赖并发。
3. **SA-01 → SA-02**：先以串行方式验证角色、报告验收、权限和事件契约。
4. **SA-03**：只有只读权限与恢复测试稳定后才开放并行。
5. **G1**：最后做真实 smoke 和灰度决策。

允许根据依赖调整同批先后，但不能跳过 P0 直接做并发，也不能为了 UI 演示提前把子智能体默认开启。

## 7. 非目标与风险

### 本批次不做

- 手动推理轮次、手动 token 数或第二个执行预算下拉；
- 通过 system prompt 要求“多想几步”来冒充原生 effort；
- 静默 MEDIUM → HIGH 等值域映射，或失败后静默剥离参数；
- 通用多供应商管理界面的大规模重建；
- 完整父会话 fork、嵌套子智能体、DAG 工作流；
- 并行写入、worktree、自动分支与合并；
- 未经批准的真实模型全量评测。

### 风险与控制

| 风险 | 控制 |
|---|---|
| 高档增加成本但没有质量收益 | 小样本测量，展示用量，不承诺高档必胜 |
| 第三方兼容服务静默忽略参数 | 能力默认未知；只记录“已接受”，不宣称“已实际生效” |
| 高 effort 触发超时 | 复用有界超时配置，记录停止原因，不无限放宽 |
| 子任务放大 token 与事件量 | 小并发、精选上下文、共享预算、父事件只存轻量引用 |
| 只读权限被提示词绕过 | 工具分发层强制过滤与拒绝测试 |
| 并发取消后仍有迟到事件 | child Run 终态检查、原始 seq、取消与迟到事件测试 |
| 旧 checkpoint 误读新契约 | 显式版本/迁移或可读失败，不静默猜字段 |
| 规划范围再次膨胀 | 非目标清单不变；新增需求另立任务，不塞入本批次 |

## 8. 开工与交接清单

- 先复核工作区未提交改动，避免覆盖架构图、工作区资源管理器等在办工作。
- 开工前重读 `STATUS.md`、`architecture/01-agent-runtime.md`、`architecture/02-model-gateway.md` 与本文；无需重复阅读打包、发布和无关阶段历史。
- 每完成一个子项，更新本文第 2 节状态、剩余项和实际改动文件；项目排期只在 [POSITIONING_PLAN.md](POSITIONING_PLAN.md) 保留当前状态。
- 若修复暴露新的较大缺陷，按项目约定在 `docs/lessons/` 记录错误与修复；普通进度只更新本文。
- 不为服务测试修改产品完成语义、权限或模型行为。
- 真实模型测试之前先确认离线门禁全部通过。

## 9. 官方设计参考

- Aider Reasoning Models：https://aider.chat/docs/config/reasoning.html
- OpenHands Reasoning：https://docs.openhands.dev/sdk/guides/llm-reasoning
- OpenHands Sub-Agent Delegation：https://docs.openhands.dev/sdk/guides/agent-delegation.md
- OpenCode Agents：https://opencode.ai/docs/en/agents/
- goose Subagents：https://goose-docs.ai/docs/guides/subagents/
- LangGraph Subgraphs：https://docs.langchain.com/oss/python/langgraph/use-subgraphs
- LangGraph Durable Execution：https://docs.langchain.com/oss/python/langgraph/durable-execution
- DeepSeek Harness：https://www.deepseek.com/harness/en/

## 10. 规划记录

- 2026-12-01：完成现状核对、开源方案对照与实施规划；确定“只保留推理强度选项、内部自动管理轮次”；确定“只读并行、父 Agent 串行写入与验证”；代码未改，测试未运行。
- 2026-12-01：完成 RS-01。修复共享 token 双扣、累计/剩余预算口径、续跑 token 与时间重置、成功结果摘要丢失及 child 成功终态保存失败误报；64 例定向测试与 821 例后端全量测试通过。推理强度、角色、事件时间线、并发和真实模型 smoke 均未开始。
- 2026-12-01：完成 RE-01。新增 `ReasoningEffort` 与执行预算映射、请求/会话持久化与迁移 V30，旧 `reasoning` 字段继续兼容；只改后端，未发原生参数、未改前端。
