# 文档索引与书写规则

> 更新日期：2026-12-01。文档已收敛为四类：**项目现状 / 定位方案 / 架构 / 坑与解决**。
> 历史归档（原 `COMPLETED_WORK.md`、`UPDATE_PLAN.md`、`design.md`、`handover-*.md`、`phases/`）已删除，可在 git 历史中检索。

## 主线文档（docs/ 根目录）

| 文档 | 用途 |
|---|---|
| [handover.md](handover.md) | **交接入口**：当前进度、未提交改动、下一任务、启动命令与环境坑 |
| [STATUS.md](STATUS.md) | **项目现状**：测试基线、主线进度、能力边界、已知限制 |
| [POSITIONING_PLAN.md](POSITIONING_PLAN.md) | **定位与路线图**：侧重点、架构图、首启、撤回、评测投入、遗留事项 |
| [TESTING.md](TESTING.md) | **评测方法**：数据集构成、基线数字、判定口径、评测侧踩坑 |
| [operations.md](operations.md) | **坑与解决**：启动、构建、环境变量、运维、发布排障 |
| [decisions-remediation-and-positioning.md](decisions-remediation-and-positioning.md) | 决策记录 D1–D26（为什么这么定） |
| [agent-subtasks-summary.md](agent-subtasks-summary.md) | **子智能体实现总结（G1–G6）**：功能、里程碑、踩坑与解决、实测效果与技术栈 |
| [agent-rules-files.md](agent-rules-files.md) | **Agent 指令文件化**：规则文件来源、注入顺序、DB 迁移与批次进度 |
| [COMMAND_SHELL_MODE_PLAN.md](COMMAND_SHELL_MODE_PLAN.md) | **命令执行对齐 shell 方案**：统一 shell 执行、允许/拒绝列表、审批与沙箱三阶段规划 |
| [README.md](README.md) | 本索引与书写规则 |

## 架构现状文档

| 文档 | 用途 |
|---|---|
| [architecture/README.md](architecture/README.md) | 总架构：全景、模块边界、任务生命周期、设计取舍 |
| [architecture/01-agent-runtime.md](architecture/01-agent-runtime.md) | Agent Runtime：ReAct 循环、完成语义、无进展检测、Run 状态 |
| [architecture/02-model-gateway.md](architecture/02-model-gateway.md) | 模型接入：客户端抽象、流式调用、超时重试熔断、BYOK 与 token |
| [architecture/03-tools-approval-sandbox.md](architecture/03-tools-approval-sandbox.md) | 工具、审批、文件/命令沙箱与 MCP |
| [architecture/04-context-rag.md](architecture/04-context-rag.md) | 文档入库、pgvector 检索、上下文组装与提示词版本化 |
| [architecture/05-api-sse.md](architecture/05-api-sse.md) | 控制器清单、SSE 事件协议、断线续传与能力门控 |
| [architecture/06-frontend.md](architecture/06-frontend.md) | 前端页面、Store、SSE 消费、恢复路径与组件 |
| [architecture/07-desktop-deployment.md](architecture/07-desktop-deployment.md) | Electron 壳、侧车、内嵌运行时、打包、更新回滚与诊断 |
| [architecture/08-data-persistence.md](architecture/08-data-persistence.md) | 数据选型、迁移版本、实体关系与恢复策略 |
| [architecture/09-security.md](architecture/09-security.md) | 威胁模型、认证授权、租户隔离、沙箱与密钥隐私 |
| [architecture/10-quality-evaluation.md](architecture/10-quality-evaluation.md) | 三层验证、Runtime 评测、指标口径、双门禁与 CI |
| [architecture/11-method-call-graph.md](architecture/11-method-call-graph.md) | M4 设计：方法级调用图、追踪接口、数据边与跨端桥接 |

## 排障

| 文档 | 用途 |
|---|---|
| [troubleshooting/windows-nsis.md](troubleshooting/windows-nsis.md) | Windows NSIS 打包与安装排障 |
| [lessons/subtask-run-budget-recovery.md](lessons/subtask-run-budget-recovery.md) | 子 Run 共享预算、续跑恢复、结果复用与终态一致性修复记录 |

## 事实归属（避免重复）

| 事实 | 唯一归属 |
|---|---|
| 测试数、主线进度、能力边界 | STATUS.md |
| 定位、侧重点、排期、评测投入节奏、遗留事项 | POSITIONING_PLAN.md |
| 评测方法、基线数字、评测侧坑 | TESTING.md |
| 决策理由 | decisions-remediation-and-positioning.md |
| 当前类名、模块边界、数据表、SSE 协议 | architecture/ |
| 构建命令、环境变量、运维与发布排障 | operations.md |

出现冲突时以「唯一归属」为准，其余文档只保留链接或一句结论。

## 书写规则

1. **状态标记**：标题末尾统一写 `（已完成）`、`（部分完成）`、`（未开始）`、`（暂不做）`；标题不写日期。
2. **部分完成要写剩余**：在小节内或进度表里列出「剩余：…」，未完成原因一并写清；「已完成」只留结论与关键文件，不复述实现过程。
3. **标题层级**：`##` 章节，`###` 任务项，`####` 子项。
4. **文档开头**：写明更新日期、状态、关联文档，避免读者先猜归属。
5. **命名与位置**：主线文档用大写文件名放在 `docs/` 根目录；排障文档放 `docs/troubleshooting/`。**不再新增 `docs/phases/` 阶段目录**——阶段完成后结论并入 STATUS / POSITIONING_PLAN / TESTING，过程证据留在 git 历史与提交说明里。
6. **链接**：一律相对路径；不要写绝对路径。
7. **进度表**：统一列为「子项 | 状态 | 已完成内容 | 剩余」，同一张表状态写法保持一致。
8. **不重复实现**：标为「已完成」的条目再次被提及时，先读原结论与文件位置，不重做。
9. **单一事实源**：同一事实只在一处维护；其他文档写结论并链接，不复制细节。
