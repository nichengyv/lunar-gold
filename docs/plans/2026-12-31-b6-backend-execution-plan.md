# B6 后端轻量扩展与前后端联调执行单（B6a + B6b）

> **日期**：2026-12-31  
> **前置**：B5a 与 B5b 已验收通过并提交；本文件严格对照 [2026-12-30-b5-product-contract.md](./2026-12-30-b5-product-contract.md) §3 与 [2026-12-30-b5-frontend-execution-plan.md](./2026-12-30-b5-frontend-execution-plan.md) §5 展开。  
> **原则**：只做契约锁定的 2 项轻量后端能力 + 前端联调；不改 `V1__init.sql`（避免破坏 Flyway 校验和）；不引入新 Maven/npm 依赖；不新增复杂 Git 写操作或重型配置。

---

## 0. 通用执行规则（给 TRAE）

1. **Flyway 纪律**：严禁修改 `V1__init.sql`；数据库 schema 增量必须通过新迁移脚本 `V2__add_custom_models.sql` 完成。
2. **工具成本纪律**：新增的只读 Git 工具描述必须控制在 **1–2 句以内**，避免显著增加每轮固定 prompt tokens；并核对 `AgentPolicy.Reasoning.toolContentLimit(toolName)` 对 `git_diff` / `git_log` 给足输出上限（`4096`，避免报错或 diff 被压成 1000 字）。
3. **安全与降级纪律**：
   - 执行 `git` 命令必须直接走 `ProcessBuilder("git", ...)`（**不经系统 shell 解释**，防命令注入），工作目录走 `WorkspaceFileService` 校验后的合法工作区根路径，且强制 5 秒超时与输出字节上限；
   - 任何非 Git 目录、未安装 `git`、空仓库（无 HEAD 提交）或超时情况，接口均优雅降级返回 `{ isGitRepo: false, ... }` 或明确错误文本，**不得返回 HTTP 500**。
4. **门禁顺序**：每批完成必须跑通后端 `mvn test`（含 `RuntimeEvalGate`、`FlywaySqliteBaselineAcceptanceTest`）+ 前端 `npm run build` / `npm test` / Playwright。

---

## 1. B6a：第三方网关自定义模型 ID（SQLite V2 + 后端 + `KeysView.vue` 联调）

### 1.1 目标
当用户接入关闭了 `/v1/models` 接口的代理网关或私有部署时，可在配置 API Key 时手动填写自定义模型 ID 列表；后端在 `GET /api/settings/models` 中将其与远端 `/models` 列表合并去重返回，聊天页和设置页模型选择器无需特殊区分即可直接选用。

### 1.2 改动文件清单

| 层 | 类型 | 文件 | 改动 |
|---|---|---|---|
| DB | 新增 | `src/main/resources/db/migration/V2__add_custom_models.sql` | `ALTER TABLE user_api_key ADD COLUMN custom_models TEXT;` |
| 后端 | 修改 | `src/main/java/com/capsule/agentkey/entity/UserApiKey.java` | 新增 `@Column(columnDefinition = "TEXT") private String customModels;` |
| 后端 | 修改 | `src/main/java/com/capsule/agentkey/service/ApiKeyService.java` | `saveApiKey` 增加带 `customModels` 重载（保留旧 5 参签名委托调用）；新增 `normalizeCustomModels(String raw)` 与 `parseCustomModels(String stored)` |
| 后端 | 修改 | `src/main/java/com/capsule/agentkey/controller/ApiKeyController.java` | `POST /api/keys` 接收可选 `customModels`；`GET /api/keys` 返回 `customModels` 字段（空时为 `null`） |
| 后端 | 修改 | `src/main/java/com/capsule/agentkey/controller/SettingsController.java` | `GET /api/settings/models` 按 provider 合并「远端 `/models` + 用户 `customModels`」，使用 `LinkedHashSet` 保序去重 |
| 前端 | 修改 | `frontend/src/api/keys.ts`、`frontend/src/types/api.ts` | `saveKey` 请求体补充 `customModels?: string`；`ApiKeyItem` 补充 `customModels?: string \| null` |
| 前端 | 修改 | `frontend/src/views/KeysView.vue` | 按 [B5 前端计划 §5.1](./2026-12-30-b5-frontend-execution-plan.md#51-自定义模型-idkeysviewvue) 落地「自定义模型 ID（可选）」多选输入与列表行 `自定义 N 个` 标签 |
| 测试 | 修改/新增 | `FlywaySqliteBaselineAcceptanceTest.java`、`ApiKeyServiceTest.java`、`SettingsControllerTest.java`（按现有命名）、`KeysView` 单测、`e2e/fixtures/api.ts` | 见 §1.4 |

### 1.3 关键实现细则
- **`normalizeCustomModels(String raw)` 校验与归一化**：
  - 支持逗号（英文/中文 `，`）与换行分隔；逐项 `trim()`、过滤空串、保序去重；
  - 单个模型 ID 长度上限 `128`，单个 Key 最多 `50` 个自定义模型；超出或含空白控制字符时抛 `BusinessException(ErrorCode.PARAM_INVALID, ...)`；
  - 全为空时归一化为 `null`（便于清空已有自定义模型）；非空时以 `","` 拼接落库。
- **`GET /api/settings/models` 合并顺序**：
  - 对每个已配置 Key 的非 `TAVILY` provider：先放入远端 `/models` 返回的 ID，再追加该 Key 的 `parseCustomModels(key.getCustomModels())`，用 `LinkedHashSet` 去重；
  - 即使远端 `/models` 返回空列表（如上游 404/关闭该端点），自定义模型仍正常返回且 `available=true`。
- **Flyway 迁移验收调整**：
  - `FlywaySqliteBaselineAcceptanceTest` 需同步更新断言：迁移版本为 `"2"`（共 2 条迁移），并验证 `user_api_key.custom_models` 列存在且可空（`TEXT`）。

### 1.4 必须覆盖的测试
- **后端**：
  1. `FlywaySqliteBaselineAcceptanceTest`：V1 + V2 迁移幂等且 `user_api_key.custom_models` 校验通过。
  2. `ApiKeyService` 单测：`customModels` 归一化（去重/去空白/中英文逗号/清空置 null/超限拒收）与持久化回读。
  3. `SettingsController` 单测：远端 `/models` 失败或为空时仍返回自定义模型；远端与自定义重名时只出现一次；`TAVILY` 不混入对话模型列表。
- **前端**：
  1. `KeysView`：输入多个自定义模型 ID 后保存请求体 `customModels` 为逗号拼接字符串；列表显示 `自定义 N 个` 标签；缺 `customModels` 字段时优雅降级不报错。
  2. `styleGuard.baseline.json`：`KeysView.vue` 保持 `0 / 0 / 0`。

### B6a 验收清单
- [ ] `mvn test` 全绿（含 `FlywaySqliteBaselineAcceptanceTest`、`RuntimeEvalGate`）；`V1__init.sql` 未被修改。
- [ ] 前端 `npm run build` + `npm test` + Playwright 全绿。
- [ ] 暗/浅截图 V8（模型服务页）：表单新增「自定义模型 ID（可选）」对齐两栏行规范；Key 列表展示 `自定义 N 个` 标签且不破坏单行布局。

---

## 2. B6b：工作区只读 Git 摘要 + Agent 只读 Git 工具 + 标题栏分支微标

### 2.1 目标
1. **给用户**：标题栏面包屑工作区名后展示极简只读 Git 分支与未提交改动数微标（非 Git 目录静默隐藏，不轮询、不可点击）。
2. **给 Agent**：提供结构化、受长度控制的只读并行工具 `git_status`、`git_diff`、`git_log`，替代模型在 `run_command` 里裸跑 git 触发截断或审批。

### 2.2 改动文件清单

| 层 | 类型 | 文件 | 改动 |
|---|---|---|---|
| 后端 | 新增 | `src/main/java/com/capsule/agentkey/service/WorkspaceGitService.java` | 封装无 shell 的只读 `git` 进程调用（summary / status / diff / log） |
| 后端 | 修改 | `src/main/java/com/capsule/agentkey/controller/WorkspaceController.java` | 新增 `GET /api/projects/{projectId}/workspace/git-summary` |
| 后端 | 新增 | `src/main/java/com/capsule/agentkey/tool/GitStatusTool.java`、`GitDiffTool.java`、`GitLogTool.java` | 3 个只读 `BaseTool`（`readOnly() = true`，`requiredCapability() = Capability.GIT`） |
| 后端 | 修改 | `src/main/java/com/capsule/agentkey/service/AgentPolicy.java` | `toolContentLimit(toolName)` 将 `git_diff`、`git_log`、`git_status` 纳入 `LONG_OUTPUT_TOOL_LIMIT`（`4096`） |
| 前端 | 修改 | `frontend/src/api/workspace.ts`、`frontend/src/types/api.ts` | 新增 `getWorkspaceGitSummary(projectId)` 及 `WorkspaceGitSummary` 类型 |
| 前端 | 修改 | `frontend/src/components/Icon.vue` | 新增 `git-branch` 图标 |
| 前端 | 修改 | `frontend/src/layouts/AppLayout.vue` | 按 [B5 前端计划 §5.2](./2026-12-30-b5-frontend-execution-plan.md#52-标题栏-git-分支微标applayoutvue) 在面包屑工作区名后渲染只读分支微标，并在「切工作区 / `chat.isProcessing` true→false / 保留或撤回完成」三个时机刷新 |
| 测试 | 新增/修改 | `WorkspaceGitServiceTest.java`、`GitToolsTest.java`、`e2e/fixtures/api.ts`、`e2e/visual-baseline.spec.ts` | 见 §2.4 |

### 2.3 关键实现细则
- **`WorkspaceGitService` 行为契约**：
  - 统一通过 `ProcessBuilder` 直接传参数数组调用 `git`，设置 `directory(workspaceRoot)`、环境变量 `GIT_OPTIONAL_LOCKS=0`（避免只读查询与用户外部 git 操作争抢 `.git/index.lock`！）、超时 `5s`、UTF-8 编码、输出硬截断上限（`git_diff` / `git_log` 64KB，防超大二进制/lockfile 撑爆内存）。
  - `summary(workspaceRoot)`：执行 `git status --porcelain=v1 -b`：
    - 非零退出码或进程异常（如未安装 `git` 或不是仓库）→ 返回 `new GitSummary(false, null, 0)`；
    - 首行 `## main...origin/main` → `branch = "main"`；`## No commits yet on master` → `branch = "master"`；`## HEAD (no branch)` → 回退 `git rev-parse --short HEAD` 返回短 SHA（如 `a1b2c3d`）；
    - `dirtyCount` = 除首行 `## ...` 外的非空状态行数（包含修改、暂存与未跟踪文件）。
  - `status(workspaceRoot)`：返回 `git status --short --branch`（无变更时返回 `"工作区干净（无未提交改动）"`）。
  - `diff(workspaceRoot, relativePath, staged)`：
    - `relativePath` 若传入，**必须先经 `WorkspaceFileService.resolveInWorkspace` 校验不越界**，并放在 `--` 之后（防止路径以 `-` 开头触发 git 参数注入！）；
    - `staged = true` 传 `--cached`；固定加 `--no-color`。
  - `log(workspaceRoot, relativePath, limit)`：
    - `limit` 钳位在 `1..30`（默认 `10`）；格式 `--oneline --no-decorate -n <limit>`；可选 `relativePath` 同样校验后放在 `--` 之后。
- **3 个只读工具参数与描述精简原则**：
  - `git_status`：无必填参数；描述 1 句：「查看工作区 Git 分支与未提交改动状态（只读）。」
  - `git_diff`：可选 `path`（工作区相对路径）、`staged`（boolean，默认 false）；描述 1 句：「查看工作区 Git 改动差异（只读，可限定单文件或暂存区）。」
  - `git_log`：可选 `limit`（1–30，默认 10）、`path`（工作区相对路径）；描述 1 句：「查看工作区最近 Git 提交历史（只读）。」
  - 均为 `readOnly() = true`、`ToolApprovalRegistry.riskOf` 返回 `null`（免审批，可并入只读并发批）。

### 2.4 必须覆盖的测试
- **后端**：
  1. `WorkspaceGitServiceTest`（用 `@TempDir` 初始化临时 git 仓库，若本机缺 git 用 `Assumptions` 跳过）：
     - 非 git 目录返回 `isGitRepo=false`；
     - 干净仓库返回 `branch` 与 `dirtyCount=0`；
     - 修改/新增文件后返回正确 `dirtyCount`；
     - `diff` / `log` 支持相对路径且对 `../` 越界与 `-` 开头参数注入拦截。
  2. `GitToolsTest`：验证 3 个工具均为 `readOnly() == true`、`requiredCapability() == Capability.GIT`，且正常调用返回 `ToolResult.ok`、非 git 仓库返回清晰 fail 不抛未捕获异常。
  3. 跑全量 `mvn test` 与 `RuntimeEvalGate`（确认新增 3 个只读工具不破坏任何既有测试与 `EvalGate`/`RuntimeEvalGate`）。
- **前端**：
  1. `AppLayout` / E2E：Git 仓库显示分支与改动数微标（`dirtyCount=0` 时不显示 `· 0`）；`isGitRepo=false` 或接口 404 时静默隐藏；`< 1024px` 隐藏计数只留图标和分支名；微标带 `-webkit-app-region: no-drag`。
  2. `styleGuard.baseline.json`：`AppLayout.vue`、`Icon.vue` 保持 `0 / 0 / 0`。

### B6b 验收清单
- [ ] `mvn test`（含 `EvalGate`、`RuntimeEvalGate`）全绿。
- [ ] 前端 `npm run build` + `npm test` + Playwright 全绿。
- [ ] 暗/浅截图 V1、V3（1024×700）核验：面包屑工作区名后显示 `⎇ main · 3` 微标，不遮挡标题栏按钮，不触发横向溢出；非 Git 场景完全隐藏。
- [ ] 核对单轮工具 schema 增量（3 个极简工具合计应 < 250 tokens）。

---

## 3. 最终封箱检查（B5 + B6 全部完成后）

1. 将 `feat/ui-redesign` 合并回 `master` 并推送 GitHub，确认 GitHub Actions 全绿。
2. 构建新版 Windows 安装包（同步 bump 版本号），做一次**真实 Electron 窗口验收**：
   - 核验 40px 标题栏与右上角系统按钮垂直居中对齐、灰色外壳 `#18181b` 无色差、Git 分支微标悬停 tooltip 不被拖动区吞掉；
   - 跑通一轮真实对话 → 审批 → 单文件审阅保留/撤回 → 导出 Markdown → 自定义模型保存。
3. 录制 60 秒高质量演示 GIF / 截图更新到 `README.md` 与 `README.en.md` 顶部！
