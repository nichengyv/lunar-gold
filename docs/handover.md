# Lunar Gold（金月）· 交接入口（2026-12-10）

> 本文件是接手入口：当前状态、未提交改动、下一步任务与启动命令。详细设计统一收敛到本目录其它文档。

## 一、当前进度

| 板块 | 状态 |
|---|---|
| 子智能体 G1–G6 | **已完成并收口**：功能、真实模型验收、UI 修复包全部通过；`agent.subtasks.enabled` 默认 `true`（只读并行默认 1） |
| 命令执行 P1 | **已完成并提交**：桌面端默认 `shell` 模式（cmd/sh），管道/串联/内联脚本可用；`ShellCommandPolicy` 预检；允许/拒绝策略保留后端，设置页不展示规则编辑 |
| 命令沙箱 P2-1～P2-9 | **已完成并提交**：低完整性（Low IL）启动器替代 AppContainer 授权方案；桌面端默认 `workspace-write` 档；项目级网络开关 `.lunargold/sandbox.json` |
| 命令审批 P3 | **已完成并收口**：命令卡片展示「执行命令」并支持复制完整命令；历史回看与持久命令授权经评估后决定不做 |
| 测试基线 | 后端 `mvn -o test` **1076 例 / 0 失败 / 18 skipped**；前端 **168 例** + `vue-tsc --noEmit` 通过；Edge 审批 E2E **6 例**通过 |
| 代码提交 | **P2 沙箱系列已提交**（commits `03abe99`、`0e57b31`）。设置页冗余区块移除与 P3 第一批尚未提交；`SBOM.json`、`desktop/*`、`frontend/src/stores/theme.*`、`McpServerRuntime*` 等无关脏文件不要一起提交 |
| 下一步 | **M2 首启体验与 M3 撤回完整性已收口（2026-12-10）**。M2 保持原聊天空态；无 Key 时输入框替换为「你还没有配置 key 哦，点击开始配置你的模型」，点击直达 `/settings?tab=models`；内置 demo 仓库与一键示例任务经产品决策取消。M3 已让命令文本增删改/移动进入现有审查撤回链，使命令后的旧验证失效，并在 UI 明示外部及未快照副作用不可撤回。**下一步**：有可用模型配置后补一次真实模型 + shell 的改—看—撤浏览器验收，再按 POSITIONING_PLAN.md §8 推进后续里程碑。M2 记录见 [.trae/specs/m2/first-run-experience/tasks.md](.trae/specs/m2/first-run-experience/tasks.md)，M3 记录见 [.trae/specs/m3/revert-integrity/tasks.md](.trae/specs/m3/revert-integrity/tasks.md) |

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

## 一·补二、P3 审批体验（2026-12-06 收口，未提交）

- **参考结论**：Roo Code、OpenCode、Continue、Cline、Codex 都强调审批前展示确切命令或 diff；本批只增强知情与核对，不新增设置板块。
- **改动**：`ApprovalCard.vue` 在命令正文上方显示「执行命令」和「复制完整命令」；复制成功内联反馈，失败提示，不触发展开；复用 `preview.command` 与 `copyToClipboard`，后端契约不变。
- **验证**：前端 21 文件 / 168 例、`vue-tsc --noEmit`、Edge `approval.spec.ts` 6 例均通过；E2E 读回剪贴板核对完整命令，检查控制台无错误，截图为 `frontend/test-results/p3-command-approval.png`。
- **收口决策**：历史回看/回放使用场景偏小，不做；持久前缀及项目级精确命令授权主要减少手动档重复确认，AUTO/FULL 下通用收益有限，不做。风险细分不再扩展，P3 不留后续实施待办，现有权限档位、审批语义与沙箱行为保持不变。

## 一·补三、M3 撤回完整性（2026-12-10 收口，未提交）

- **命令快照**：`RunCommandTool` 在执行前后扫描工作区，识别文本新建、修改、删除；移动按旧路径 `delete` + 新路径 `create` 记录。可撤回内容、diff、来源与 Run/会话归属写入现有 `PendingFileChange`，单文件、`revert-run`、`revert-session` 和外部修改冲突保护全部复用。命令非零退出、超时、取消或执行异常后也会收集已经发生的文件副作用。
- **验证新鲜度**：命令变更继续发出现有 `FileChange`，主循环据此递增 `changeEpoch`；候选完成仍统一执行最终验证。集成用例观察到命令后的验证版本为 `changeEpoch=2 / verifiedEpoch=1`，写入、命令副作用、收尾共验证 3 次，旧 PASSED 不会覆盖新变更。
- **用户边界**：`ToolResult.sideEffectNotice` 已贯通实时 SSE、消息 trace、持久 Run 事件、断线恢复与子任务事件。命令详情明确提示：网络、数据库、外部服务、工作区外及未安全快照的内容不可撤回。
- **快照限额**：深度 6、4000 文件、最多 60 条可跟踪变更；单文件文本不超过 512 KiB，单次快照总内容不超过 16 MiB。符号链接跳过；二进制、超限或不可读内容保留元数据用于检测，但不生成可撤回记录。超过 60 条或落库失败时追加明确提示。
- **验证证据**：后端 M3 定向 6 个测试类、42 例通过；排除 `ExternalRepositorySmokeTest`、`WindowsAppContainerLauncherTest`、`P28RealWorkspaceSmokeTest` 后，180 个测试类、1123 例通过（0 失败 / 0 错误 / 25 跳过）。前端 `vue-tsc --noEmit`、23 文件 / 171 例单测通过；Edge `e2e/m3-revert.spec.ts` 通过，控制台无页面错误，截图依次为 `frontend/test-results/m3-revert-warning.png`、`m3-revert-review.png`、`m3-revert-integrity.png`。
- **验证口径**：Playwright 拦截 `/api/**`，以确定性 SSE/API 夹具驱动真实 Vue 组件，验证提示、3 文件审查、确认弹窗、`revert-session?sessionId=1` 请求与撤回后卡片消失；文件内容恢复由后端真实临时文件系统测试证明。该浏览器用例不执行真实模型或 shell。本机 `/api/settings/models` 无可用模型，因此真实模型驱动的页面命令执行与撤回仍未验收。
- **环境失败**：未排除的完整离线套件有 4 项环境失败：外部 petclinic 目录缺失 1 项，Windows AppContainer 启动器本机 ACL/写行为 3 项；M3 用例不在失败项中。桌面后端已用更新后的 jar 重启并保留运行。

## 一·补四、定向项目简报（2026-12-11 已完成）

- **入口**：项目资源管理器顶部输入工作区相对/绝对路径、目录或 `http(s)` URL，点「生成简报」；左侧编辑器工具栏的 `↑` 可把当前文件路径直接填入输入框。
- **落盘**：`ProjectBriefService` 把简报写入 `<workspace>/.lunargold/briefs/<目标名>-<哈希>.md`，同一目标重复生成覆盖同一份；前端生成成功后通过现有 `open-in-editor` 在右侧工作台按普通文件打开，不新增专用 md 查看器。
- **追问**：资源管理器只保留追问输入；回答由后端追加进同一份 md 的 `## 追问记录`，前端通过 `chat.reloadFile(path)` 让编辑器重新读取。未保存改动时不强行覆盖，只提示。
- **隔离**：每张卡只保存简报正文、最近 3 轮问答、360 字滚动短记忆和网页正文；不读写 `ChatSession`/`ChatMessage`；不进入 ReAct 工具循环，只由后端执行读文件、列目录、读清单、关键词搜索、抓网页。内存卡片 30 分钟 TTL、最多 24 张。
- **提示词**：面向 30 秒快速上手，固定六段结构；素材不足时允许「推断」但必须标注；追问 ≤300 字，引用文件用「路径:行号」。
- **资源管理器编辑器化**：只读预览换成 `FileEditorPane`；方法/前端链路右键入口、链路面板与代码区链路菜单已移除，后端 `/architecture/file-chain` 保留。
- **验证**：后端 `ProjectBriefServiceTest` 4 例、前端 25 文件 / 177 例、`vue-tsc --noEmit` 通过；Edge 实测上箭头填入、右侧打开 `.lunargold/briefs/*.md`、追问追加 `## 追问记录` 均无报错。真实模型调用使用桌面端现有密钥完成。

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

Lunar Gold 是面向学生与个人开发者的陌生仓库接手工具，本地优先、可控、可验证仍是工程底座。子智能体专项（G1–G6）已收口并默认开启；命令沙箱（P2-1～P2-9）已收口，桌面端默认 `workspace-write` 档；P3 审批体验已收口。后续按 R9 新顺序执行 M5 自我认知校准与 M6 接手垂直切片，体验保持接近成熟 AI 编程工具，不另建学习门户。
