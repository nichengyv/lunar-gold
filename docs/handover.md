# Lunar Gold（金月）· 交接入口（2026-12-04）

> 本文件是接手入口：当前状态、未提交改动、下一步任务与启动命令。详细设计统一收敛到本目录其它文档。

## 一、当前进度

| 板块 | 状态 |
|---|---|
| 子智能体 G1–G6 | **已完成并收口**：功能、真实模型验收、UI 修复包全部通过；`agent.subtasks.enabled` 仍默认 `false`（灰度策略） |
| 测试基线 | 后端 `mvn -o test` **950 例 / 0 失败 / 18 skipped**；前端 **143 例** + `vue-tsc --noEmit` 通过 |
| 代码提交 | **未提交**。工作区包含 G5/G6 改动与文档更新，接手先复核再按批次拆分提交，禁止 `git add -A` 一把梭 |
| 下一步 | 新建 UI 优化任务（先功能后视觉）：思考链信息密度、子智能体卡片与执行时间线视觉 |

子智能体完整总结（做了什么、踩坑、指标、技术栈、剩余边界）：**[agent-subtasks-summary.md](agent-subtasks-summary.md)**。

## 二、接手第一步

```powershell
# 1. 复核未提交改动（按批次提交，不要把无关文件混进去）
git status --short
git diff --stat

# 2. 后端全量（离线；涉及新符号时先 clean）
mvn.cmd -o test

# 3. 前端类型与测试
Set-Location frontend; npx vue-tsc --noEmit; npm run test
```

## 三、下一任务：UI 优化（建议从这里开始）

### 3.1 已确认的问题

1. **思考链偏臃肿**：执行时间线把计划、思考、工具、子任务、验证全部铺开，信息密度低、噪声大，暴露了过多后端工程细节。
2. **子智能体卡片设计**：当前按 child 原地展开、每个 child 一张块；用户希望参考主对话的思考链形态，子智能体不必刻意造卡片。具体形态待新任务中讨论，不在 G6 范围内。

### 3.2 建议流程

1. 先启动 desktop 前后端，截取现状（普通对话 / 带子任务对话 / 380px 窄窗）。
2. 用 `de-slop` 思路做减法：列出每一项信息的“用户是否需要”，再决定删、折叠还是降级为次要信息。
3. 分批交付，每批只动一个交互面（如：思考链 → 子任务 → 时间线 → 窄窗），每批补前端单测与截图证据。
4. 不改后端契约；确需新增字段时先写进规格再动代码。

### 3.3 相关文件

- 执行时间线：`frontend/src/components/ExecutionTimeline.vue`、`frontend/src/utils/executionTimeline.ts`
- 消息与工具步骤：`frontend/src/components/ChatMessage.vue`
- 会话与权限状态：`frontend/src/stores/chat.ts`、`frontend/src/views/ChatView.vue`
- 样式：`frontend/src/styles/style.css`（注意 `.step-*`、`.exec-*` 两类选择器分属全局与 scoped）

## 四、本地启动（真实 UI 验收必读）

`.tmp` 下的临时环境已清理，需要按下面重建：

```powershell
# 后端（Windows 内嵌 PG；AES key 必须是 Base64，JWT 任意长随机串）
$env:SPRING_PROFILES_ACTIVE='desktop'
$env:DESKTOP_DATA_DIR='D:\test-code\agent-gateway-v3\.tmp\ui\desktop-data'
$env:DESKTOP_PG_RUNTIME='D:\test-code\agent-gateway-v3\build\pg-runtime\pg-runtime-windows-x64-pg16.11.0-vector0.8.7.txz'
$env:DESKTOP_DEV_TOKEN='ui-acceptance-token'
$env:AES_MASTER_KEY='MDEyMzQ1Njc4OWFiY2RlZjAxMjM0NTY3ODlhYmNkZWY='   # 32 字节的 Base64
$env:JWT_SECRET='ui-acceptance-jwt-secret-0123456789abcdef'
# 子智能体自 2026-12-05 起默认开启；这里显式写 true 只是为了验收环境可复现
$env:AGENT_SUBTASKS_ENABLED='true'
$env:AGENT_SUBTASKS_EXPOSURE='plan-driven'
mvn.cmd -o spring-boot:run "-Dspring-boot.run.profiles=desktop"

# 前端
Set-Location frontend; npm install; npm run dev   # http://localhost:5173
```

### 已知环境坑

| 现象 | 原因 | 处理 |
|---|---|---|
| 启动报 `Missing embedded postgres binaries` | 未指定 PG 运行时 | 设置 `DESKTOP_PG_RUNTIME` 指向 `build/pg-runtime/*.txz` |
| 启动报 `AES_MASTER_KEY 不是合法 Base64` | Key 含 `-` 等非 Base64 字符 | 用 32 字节 Base64 字符串 |
| 聊天 404 / 模型列表为空 | 设置里 provider base-url 少了 `/v1` | 设置端 base-url 必须带 `/v1`（如 `https://.../compatible-mode/v1`） |
| Playwright 提示未安装浏览器 | 本机无 `ms-playwright` 缓存 | `chromium.launch({ channel: 'msedge' })` 用系统 Edge；脚本导入用绝对路径 `frontend/node_modules/playwright/index.mjs` |
| 380px 下侧栏不可见 | 窄窗侧栏默认收起 | 先点 `.menu-toggle`，再点项目 `.ws-row`、会话 `.session-item .session-main` |

## 五、真实模型验收入口（按需）

```powershell
. .\.secrets\live-eval.ps1      # 本地凭据，.secrets 已 gitignore
$env:G1_MAX_CASES='1'
$env:G1_ARMS='parallel'
mvn.cmd -o "-Dtest=SubtaskDelegationLiveRunner#runLiveG1" "-DfailIfNoTests=false" test
```

报告写入 `eval/runtime-reports/`；G6 最后一次报告为 `g1-subtask-delegation-20261204-145752-243.json`（2 child、48 071 tokens、35 s、质量/证据通过）。完整 10 例 × 3 臂才是默认开放决策样本，单例只用于链路回归。

## 六、文档索引

| 目的 | 文档 |
|---|---|
| 当前状态速查（测试基线、能力边界） | [STATUS.md](STATUS.md) |
| 子智能体 G1–G6 总结 | [agent-subtasks-summary.md](agent-subtasks-summary.md) |
| 架构实现 | [architecture/README.md](architecture/README.md) |
| 子智能体运行时口径 | [architecture/01-agent-runtime.md](architecture/01-agent-runtime.md)（§4） |
| 预算与恢复教训 | [lessons/subtask-run-budget-recovery.md](lessons/subtask-run-budget-recovery.md) |
| 启动、环境变量、排障 | [operations.md](operations.md) |
| 决策理由（D1–D26） | [decisions-remediation-and-positioning.md](decisions-remediation-and-positioning.md) |
| 文档索引与书写规则 | [README.md](README.md) |

## 一句话定位

Lunar Gold 是本地优先、可控、可验证的 AI 编程工作台。子智能体专项（G1–G6）已收口并于 2026-12-05 默认开启；当前进入 UI/交互优化阶段，目标是让执行过程“可读、克制、不暴露工程细节”。
