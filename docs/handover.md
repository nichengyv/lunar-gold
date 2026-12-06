# Lunar Gold（金月）· 交接入口（2026-12-06）

> 本文件是接手入口：当前状态、未提交改动、下一步任务与启动命令。详细设计统一收敛到本目录其它文档。

## 一、当前进度

| 板块 | 状态 |
|---|---|
| 子智能体 G1–G6 | **已完成并收口**：功能、真实模型验收、UI 修复包全部通过；`agent.subtasks.enabled` 默认 `true`（只读并行默认 1） |
| 命令执行 P1 | **已完成并提交**：桌面端默认 `shell` 模式（cmd/sh），管道/串联/内联脚本可用；`ShellCommandPolicy` 预检；设置页允许/拒绝列表 |
| 命令沙箱 P2-1～P2-9 | **已完成并提交**：低完整性（Low IL）启动器替代 AppContainer 授权方案；桌面端默认 `workspace-write` 档；项目级网络开关 `.lunargold/sandbox.json` |
| 测试基线 | 后端 `mvn -o test` **1076 例 / 0 失败 / 18 skipped**；前端 **165 例** + `vue-tsc --noEmit` 通过 |
| 代码提交 | **P2 沙箱系列已提交**（commits `03abe99`、`0e57b31`）。工作区剩余无关脏文件：`SBOM.json`、`desktop/*`、`frontend/src/stores/theme.*`、`McpServerRuntime*`，不要一起提交 |
| 下一步 | 可选：P3 审批体验（风险标注/前缀记忆/历史回放），或 R9 定位建设（架构图语义缩放 UI） |

子智能体完整总结（做了什么、踩坑、指标、技术栈、剩余边界）：**[agent-subtasks-summary.md](agent-subtasks-summary.md)**。

## 一·补、命令沙箱系列交接（P2-1～P2-9，2026-12-06 完成）

> 设计与决策细节见 [SANDBOX_PLAN.md](SANDBOX_PLAN.md)，执行档与审批档的交互见本文 §一·补·3。

### 1. 核心结论

- **P2-6 被推翻**：原方案要求给工具链目录授 AppContainer 包 SID，等价于「让用户把 node/mvn 装到合适位置」，不可接受。
- **P2-7 改用低完整性（Low IL）启动器**：复制当前用户令牌 → `SetTokenInformation(TokenIntegrityLevel=25)` → `CreateProcessAsUserW`。Low 进程天然能读 Medium 对象（工具链装哪儿都能用），写被「禁止向上写」限制在标注为 Low 的目录。**零授权、零特权**。
- **P2-8 桌面端默认档 `full` → `workspace-write`**：智能体命令以 Low IL 运行，只能写工作区，工具链原地可用（`git`/`mvn`/`java`/`node` 真机冒烟通过）。
- **P2-9 项目级网络开关**：工作区 `.lunargold/sandbox.json` 写 `{"network": true}` 允许该项目联网，未配置回退全局 `sandbox.network`（默认 false）。
- AppContainer 保留为**显式严格模式**（`windows-launcher=appcontainer`），不再给工具链授权。

### 2. 关键文件

| 作用 | 文件 |
|---|---|
| Low IL 启动器 | `src/main/java/com/capsule/agentkey/service/sandbox/WindowsLowIntegrityLauncher.java` |
| JNA 声明 | `src/main/java/com/capsule/agentkey/service/sandbox/LowIntegrityNative.java` |
| 启动器路由 | `src/main/java/com/capsule/agentkey/service/sandbox/SandboxLauncherRouter.java` |
| 项目级配置 | `src/main/java/com/capsule/agentkey/service/sandbox/ProjectSandboxConfig.java` |
| 沙箱设置 | `src/main/java/com/capsule/agentkey/service/sandbox/SandboxSettings.java` |
| 命令执行入口 | `src/main/java/com/capsule/agentkey/service/CommandService.java`（`resolveNetworkAllowed`、`useSandboxLauncher`） |
| 工作区标注 Low | `WindowsLowIntegrityLauncher.markLow()`（icacls /setintegritylevel，失败时先授 WRITE_OWNER 重试） |

### 3. 两个正交档位（易混淆，务必对齐）

| 维度 | 配置 | 档位 | 决定 |
|---|---|---|---|
| **审批档** | `AgentPolicy.Permission` | MANUAL / AUTO / FULL | 命令执行前**要不要问用户** |
| **沙箱档** | `workspace.command.sandbox.mode` | read-only / workspace-write / full | 进程跑在**什么隔离环境** |

两者独立。沙箱生效（非 full 档且启动器可用）时，命令白名单会放宽为「任意命令」（OS 级隔离兜底，只保留拒绝列表）。

### 4. 工作区完整性标签的副作用

P2-8 把整个工作区标成 Low 后，**开发工具（vite/esbuild）会因 Low IL 读不了上级目录而启动失败**。处理：把 `frontend/` 目录恢复 Medium（`icacls frontend /setintegritylevel (OI)(CI)M /T /C /Q`）。智能体执行的命令不受影响（它们在 Low IL 下跑，工作区是 Low 可写）。

### 5. 内嵌 PG 与离线环境

desktop profile 依赖 zonky embedded postgres，但**离线环境无 PG 二进制缓存**。P2-9 提交里加了开发用旁路：设 `APP_DESKTOP_EXTERNAL_DB_URL=jdbc:postgresql://localhost:5433/agentkey_vector` 可跳过内嵌 PG 连外部库。正式发布用 `DESKTOP_PG_RUNTIME` 指向打包的 PG 运行时。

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

### 4.1 有内嵌 PG 运行时（正式路径）

```powershell
# 后端（Windows 内嵌 PG；AES key 必须是 Base64，JWT 任意长随机串）
$env:SPRING_PROFILES_ACTIVE='desktop'
$env:DESKTOP_DATA_DIR='D:\test-code\agent-gateway-v3\.tmp\ui\desktop-data'
$env:DESKTOP_PG_RUNTIME='D:\test-code\agent-gateway-v3\build\pg-runtime\pg-runtime-windows-x64-pg16.11.0-vector0.8.7.txz'
$env:DESKTOP_DEV_TOKEN='ui-acceptance-token'
$env:AES_MASTER_KEY='MDEyMzQ1Njc4OWFiY2RlZjAxMjM0NTY3ODlhYmNkZWY='   # 32 字节的 Base64
$env:JWT_SECRET='ui-acceptance-jwt-secret-0123456789abcdef'
$env:AGENT_SUBTASKS_ENABLED='true'
$env:AGENT_SUBTASKS_EXPOSURE='plan-driven'
mvn.cmd -o spring-boot:run "-Dspring-boot.run.profiles=desktop"

# 前端
Set-Location frontend; npm install; npm run dev   # http://localhost:5173
```

### 4.2 离线环境无内嵌 PG（开发旁路）

设 `APP_DESKTOP_EXTERNAL_DB_URL` 指向本机已有的 PostgreSQL（5433 端口），跳过内嵌 PG：

```powershell
$env:AES_MASTER_KEY='MDEyMzQ1Njc4OWFiY2RlZjAxMjM0NTY3ODlhYmNkZWY='
$env:APP_DESKTOP_EXTERNAL_DB_URL='jdbc:postgresql://localhost:5433/agentkey_vector'
$env:SPRING_FLYWAY_ENABLED='false'            # 外部库已有表结构，不跑 Flyway
$env:SPRING_JPA_HIBERNATE_DDL_AUTO='update'    # 用 Hibernate 自动同步表结构
mvn.cmd -o spring-boot:run "-Dspring-boot.run.profiles=desktop"
```

> 注意：工作区被标成 Low 后，`frontend/` 下的 vite/esbuild 会因读不了上级目录而启动失败。启动前把 frontend 恢复 Medium：`icacls frontend /setintegritylevel (OI)(CI)M /T /C /Q`。

### 已知环境坑

| 现象 | 原因 | 处理 |
|---|---|---|
| 启动报 `Missing embedded postgres binaries` | 未指定 PG 运行时且无缓存 | 设 `DESKTOP_PG_RUNTIME`，或离线用 `APP_DESKTOP_EXTERNAL_DB_URL` 旁路 |
| 启动报 `AES_MASTER_KEY 不是合法 Base64` | Key 含 `-` 等非 Base64 字符 | 用 32 字节 Base64 字符串 |
| 前端 vite 报 `Cannot read directory ".."` | 工作区 Low 完整性限制 | `icacls frontend /setintegritylevel (OI)(CI)M /T /C /Q` |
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
| **命令沙箱设计与决策（P2 全系列）** | [SANDBOX_PLAN.md](SANDBOX_PLAN.md) |
| **命令执行模式（P1 shell 模式 + 审批档）** | [COMMAND_SHELL_MODE_PLAN.md](COMMAND_SHELL_MODE_PLAN.md) |
| 架构实现 | [architecture/README.md](architecture/README.md) |
| 子智能体运行时口径 | [architecture/01-agent-runtime.md](architecture/01-agent-runtime.md)（§4） |
| 预算与恢复教训 | [lessons/subtask-run-budget-recovery.md](lessons/subtask-run-budget-recovery.md) |
| 启动、环境变量、排障 | [operations.md](operations.md) |
| 决策理由（D1–D26） | [decisions-remediation-and-positioning.md](decisions-remediation-and-positioning.md) |
| 文档索引与书写规则 | [README.md](README.md) |

## 一句话定位

Lunar Gold 是本地优先、可控、可验证的 AI 编程工作台。子智能体专项（G1–G6）已收口并默认开启；命令沙箱（P2-1～P2-9）已收口，桌面端默认 `workspace-write` 档；当前可进入 P3 审批体验或 R9 定位建设。
