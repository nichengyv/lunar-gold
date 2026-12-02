# Lunar Gold（金月）· 交接入口（2026-11-26）

> 本文件原为 2026-11-05「AgentKey Pro · Batch E」的交接文档，内容已整体作废（项目与架构均已更名/重构）。现重写为入口页，详细内容统一收敛到 `docs/`。

## 先读哪份

| 目的 | 文档 |
|---|---|
| 当前状态速查（测试基线、主线进度、能力边界） | [docs/STATUS.md](docs/STATUS.md) |
| 新会话完整交接（未提交批次、下一步、命令、踩坑） | [docs/handover-20261126.md](docs/handover-20261126.md) |
| 未完成计划、验收阈值与各批次落地记录 | [docs/UPDATE_PLAN.md](docs/UPDATE_PLAN.md)（第 14 节） |
| 架构实现 | [docs/architecture/README.md](docs/architecture/README.md) |
| 启动、环境变量、排障 | [docs/operations.md](docs/operations.md) |
| 已完成工作归档 | [docs/COMPLETED_WORK.md](docs/COMPLETED_WORK.md) |
| 待开工：思考强度与子智能体（分析与方案） | [docs/analysis-reasoning-effort-and-subagents.md](docs/analysis-reasoning-effort-and-subagents.md) |
| 文档索引与书写规则 | [docs/README.md](docs/README.md) |

## 现在就重要的三条

1. **工作区不干净**：分支 `master`，HEAD `d29fde9`（0.1.4 已发布）；另有 51 个已跟踪文件改动 + 36 个未跟踪文件（R8b～R8e、联网搜索产品化、P8-01，以及本轮文档更新），尚未提交。接手先复核再按批次拆分提交。
2. **测试基线**：后端最近全量 **738 tests / 1 failure / 18 skipped**（2026-11-26 17:57）；唯一失败是本机 `JavacDiagnosticsProviderTest` 进程内 javac 超时，与产品代码无关。
3. **真实模型验证缺失**：R8 各批次的真实模型 A/B 均未跑（需凭据、需用户批准费用）；上下文压缩与窗口裁剪默认关闭。

## 一句话定位

Lunar Gold 是本地优先、可控、可验证的 AI 编程工作台，桌面端是首个完整客户端。Phase 0～7 已收口，当前在 R8「会话状态与上下文治理」批次。

## 接手第一步

```powershell
# 1. 复核未提交改动
git status --short
git diff --stat

# 2. 后端全量（涉及新符号必须 clean）
mvn clean test

# 3. 前端类型与测试
Set-Location frontend; npx vue-tsc --noEmit; npm test
```

然后读 [docs/handover-20261126.md](docs/handover-20261126.md) 第 3 节确认当前在办与提交拆分建议。
