# Lunar Gold 产品功能收口与 B5 前后端契约（定稿草案）

> **日期**：2026-12-30  
> **定位**：非商用、桌面端优先的开源 Java Coding Agent（Agent-first：对话与任务是主角，文件与工作台是辅助）  
> **用途**：先锁定所有「删 / 改 / 增」的功能边界与接口契约；**先交给 Claude 输出 B5 前端视觉与交互执行单**（省额度、零返工），再对照本契约的 §3 输出后端轻量改造规划，最后由 TRAE 分批实现。  
> **前置**：B0–B4 已验收通过；请先提交 B4b commit 封箱后再基于本契约开 B5。

---

## 0. 为什么现在觉得「对比大厂略显简陋」？（先对齐根因）

核对源码后发现：**后端能力并不简陋**（ReAct 循环、审批、WAL + Blob 原子撤回、L0–L3 上下文压缩、LSP、MCP、SQLite、11/11 Coding Bench 已齐备），体感落差主要来自 3 点：
1. **新旧视觉混搭**：B0–B4 翻新了外壳、侧栏、文件树和设置页，但用户 90% 时间盯着的核心区（`ChatView` 消息流、`ApprovalCard`、`AskUserCard`、`ExecutionTimeline`、`PendingChangesCard`、`WorkbenchDock`、`FileEditorPane`）还是旧样式；
2. **审阅闭环断层**：后端已有单文件保留/撤回接口和命令白名单接口，但前端工作台还挂着无用的「资料」tab、编辑器头部缺单文件保留/撤回按钮、设置页没把命令安全规则接出来；
3. **硬核能力藏得太深**：你的前缀缓存命中率（~79%）、上下文压缩水位、只读 Git 感知等亮点都藏在日志或次级面板里，用户首屏感知不到。

---

## 1. 功能增删改总清单（全部已对照现有代码确认不重复造轮子）

> 核实已具备、无需重做：`MarkdownContent.vue` 代码块一键复制、`ComposerFace.vue` 桌宠 5 种任务状态表情与跟鼠标眼神、`FileEditorPane.vue` CodeMirror 红绿 Diff 行高亮、`FileReviewController` 单文件保留/撤回接口、`SettingsController` 命令白名单/拒绝列表接口。

| 模块 | 动作 | 具体内容 | 后端改动 |
|---|---|---|---|
| **工作台「资料」tab** | **删除** | 移除 `dockTab === 'docs'`；聊天附件保留在消息气泡与输入框附件条即可 | 无 |
| **工作台「追踪」tab** | **降级重构** | 从主标签栏移出，改为工作台头部右侧图标按钮（带待审批数字徽标，点击切入/切出追踪视图）；主标签栏只留 **`变更` + 打开的文件们** | 无 |
| **工作台「变更」+ 编辑器审阅闭环** | **增强** | 1) 「变更」列表每行支持快捷「保留 / 撤回」，顶部支持「全部保留 / 全部撤回」；2) `FileEditorPane` 头部在文件存在 `PENDING` 变更时显示**当前文件「保留 / 撤回」按钮** | 无（复用已有接口） |
| **对话区 & 核心交互组件视觉统一（B5 核心）** | **重设计** | 将 `ChatView`、`ChatMessage`、`ApprovalCard`、`AskUserCard`、`ExecutionTimeline`、`PendingChangesCard`、`WorkbenchDock`、`FileEditorPane` 统一对齐灰壳黑面板 + 克制橙色 + 无框套框视觉体系（保留 `DESIGN.md` 720px 拖拽宽度、待审查抽屉与思考链汇总规则） | 无 |
| **设置页命名与命令安全规则** | **补齐** | 1) 侧栏「插件管理」与标题「扩展工具」统一为 **「扩展工具 (MCP)」**；2) 在「对话默认」页新增「命令安全规则」分区，对接后端已有的 `GET/PUT /api/settings/command` | 无（接口已存在） |
| **导出对话为 Markdown** | **新增** | 会话 `⋯` 菜单增加「导出为 Markdown」，一键下载当前会话 `.md` | 无（纯前端） |
| **创新亮点：上下文水位 & 缓存命中微胶囊** | **新增** | 在工作台追踪图标旁（或追踪顶部）提供极简状态胶囊（如 `上下文 28% · 缓存 79%`），悬停显示本会话 Token / Cache 明细，直观呈现 `ContextCondenser` 与前缀缓存效果 | 无（复用现有 stats/SSE usage） |
| **第三方网关「自定义模型 ID」** | **新增（轻量）** | 解决部分中转站/私有网关关闭 `/models` 接口导致选不到模型的问题：允许在模型服务卡片上可选填自定义模型 ID 列表 | **小改后端（见 §3.1）** |
| **工作区 Git 分支微标 & Agent 只读 Git 工具** | **新增（可选 P1）** | 1) 标题栏面包屑旁展示只读 Git 分支与未提交改动数微标（非 Git 目录静默隐藏）；2) 后端为 Agent 补充只读 `git_status` / `git_diff` / `git_log` 工具 | **小改后端（见 §3.2）** |

### 明确不做（防膨胀边界）
- 不恢复文档知识库 / 向量检索；
- 不做完整 Git GUI 客户端（不画 commit / push / branch 合并界面）；
- 不做内嵌交互式终端（PTY）；
- 不做多用户 / 云端 SaaS 页面改造。

---

## 2. 现有 REST / SSE 契约速查（纯前端 B5 直接复用，禁止私自改路径）

### 2.1 文件审查与撤回（`FileReviewController`）
- `GET /api/file-changes?sessionId={id}`：获取当前会话待审查变更列表（含 `id`, `filePath`, `action`, `source`, `additions`, `deletions`, `status`, `turnId`, `runId`, `revertUnsupportedReason`）。
- `POST /api/file-changes/{id}/accept`：保留单条变更。
- `POST /api/file-changes/{id}/revert`：撤回单条变更（若 `revertUnsupportedReason` 非空，前端置灰并 tooltip 提示原因）。
- `POST /api/file-changes/accept-all` / `POST /api/file-changes/revert-all`：整会话批量保留 / 撤回（撤回前必须弹确认框，提醒不覆盖外部修改）。
- `POST /api/file-changes/revert-turn` / `POST /api/file-changes/revert-run`：按轮 / 按 Run 撤回。

### 2.2 命令安全规则（`SettingsController`）
- `GET /api/settings/command` → `ApiResponse<CommandSettingsState>`：
  - 返回当前命令模式（只读展示：`shell` / `restricted`）、`allow`（字符串，逗号/换行规则）、`deny`（字符串）及默认规则说明。
- `PUT /api/settings/command`：
  - 请求体：`{ "allow": string, "deny": string }`
  - 校验失败（如星号不在末尾、裸星号）后端返回 400 + 明确错误信息，前端在输入框下方展示错误提示。

### 2.3 上下文水位 & 缓存命中（已有数据源）
- 会话追踪统计与 SSE `usage` 事件已包含 `promptTokens`、`completionTokens`、`cacheReadTokens`；前端据此计算：
  - `cacheHitRate = promptTokens > 0 ? Math.round((cacheReadTokens / promptTokens) * 100) : null`；
  - 若当轮未返回缓存字段或无调用记录，胶囊优雅隐藏（不显示 `0%` 假数据）。

---

## 3. 需后端配套的新增契约（共 2 项，前端先按此契约设计，后端单独排期落地）

### 3.1 第三方网关「自定义模型 ID」
- **场景**：用户配置自定义 OpenAI 兼容网关时，若上游未开放 `/v1/models` 或返回为空，仍可手填模型 ID 使用。
- **契约约定**：
  - `user_api_key` 表新增可空列 `custom_models TEXT`（Flyway `V2__add_custom_models.sql`，逗号分隔模型 ID）。
  - 保存 Key 接口请求体新增可选字段 `customModels?: string`；列表返回新增 `customModels?: string | null`。
  - `GET /api/settings/models`：拉取远端 `/models` 后，与该 provider 的 `customModels` 合并去重返回（保持原有 `{ id, name, provider, available, ... }` 结构不变）。
  - **前端降级**：在后端未落地前，前端表单先按此契约留好设计位，待后端合入后一并启用联调。

### 3.2 工作区只读 Git 摘要 & 只读 Git 工具（可选 P1）
- **UI 摘要接口**：`GET /api/workspace/git-summary?projectId={id}`
  - 响应：`ApiResponse<{ isGitRepo: boolean; branch: string | null; dirtyCount: number }>`
  - 非 Git 目录或未安装 git 时返回 `{ isGitRepo: false, branch: null, dirtyCount: 0 }`（不报 500），标题栏静默不显示微标。
  - 触发刷新时机：切换工作区、单轮 Agent 执行 `done`、文件保留/撤回完成（不轮询）。
- **Agent 只读工具（纯后端）**：新增只读、可并行工具 `git_status`、`git_diff`、`git_log`（受工作区沙箱约束，输出长度受控），不涉及前端变更。

---

## 4. 建议拆分与交付顺序（省额度、低风险）

1. **B5a（纯前端 · 工作台重塑与审阅闭环）**：
   - 删「资料」tab；「追踪」降级为头部图标 + 上下文/缓存微胶囊；「变更」列表 + `FileEditorPane` 接通单文件「保留 / 撤回」；`WorkbenchDock` 与 `FileEditorPane` 视觉对齐新设计系统。
2. **B5b（纯前端 · 对话区与核心交互卡片视觉统一 + 小功能收口）**：
   - `ChatView` / `ChatMessage` / `ApprovalCard` / `AskUserCard` / `ExecutionTimeline` / `PendingChangesCard` 对齐新视觉体系（清魔法数字、下调 `styleGuard` 基线）；
   - 设置页统一「扩展工具 (MCP)」命名 + 接入 `GET/PUT /api/settings/command`；
   - 会话 `⋯` 菜单新增「导出为 Markdown」。
3. **B6（前后端联调 · 轻量后端契约落地）**：
   - 落地 §3.1 自定义模型 ID（SQLite V2 迁移 + `KeysView` 表单联调）；
   - 落地 §3.2 只读 `git_status` / `git_diff` / `git_log` 工具 + `/api/workspace/git-summary` 标题栏分支微标。
4. **最终封箱**：合并 `master` → 构建安装版做一次真实 Electron 40px 标题栏 + 全链路验收 → 录 60 秒 GIF 放进 GitHub README！
