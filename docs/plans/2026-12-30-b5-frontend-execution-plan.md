# B5 前端设计定稿与分批任务单（B5a + B5b）

> **日期**：2026-12-31
> **唯一需求来源**：[2026-12-30-b5-product-contract.md](./2026-12-30-b5-product-contract.md)（下称「契约」）
> **视觉规范**：`DESIGN.md` + `frontend/src/styles/tokens.css`（暗色：灰壳 `--bg-app #18181b` + 深黑面板 `--surface #0f0f11`，**不回退旧层级**）
> **前置**：B4b 已提交 commit 封箱；B5a 验收通过后再开 B5b；契约 §3 的两项留到 B6，B5 **不写代码**（见 §5）。

---

## 0. 动工前必须知道的 6 处契约与代码出入（已逐条核对源码）

| # | 契约原文 | 代码事实 | B5 处理 |
|---|---|---|---|
| 1 | §2.1 `GET /api/file-changes?sessionId=` | `api/fileChanges.ts` 实际传 `projectId + status=PENDING`；`accept-all` / `revert-all` 按**项目**生效 | **不改路径**。「全部保留」继续用 `chat.acceptChanges(ids)`（逐条、只针对本会话），「全部撤回」继续用 `chat.revertTask()`（`revert-session`），与 `PendingChangesCard` 现有逻辑一致 |
| 2 | §1「导出 Markdown」标为新增 | `WorkbenchDock.vue` 的 `exportSessionMd()`（第 674–793 行）已实现，入口藏在「追踪 → 运行详情」里 | B5b 改为**迁移**：抽成工具函数，入口移到会话 ⋯ 菜单，删除旧按钮 |
| 3 | §2.2 命令安全规则接口「已存在」 | 后端接口存在，但**前端 `api/settings.ts` 没有封装** | B5b 新增 2 个封装函数；字段名必须先读后端 `CommandSettingsState` 定义核对（只读，不改后端） |
| 4 | §2.3 上下文水位数据源 | 每轮用量在 `UiMessage.usage`（含 `cacheReadTokens`）；模型上下文窗口在 `ModelInfo.contextWindowTokens` | 胶囊只用这两个已有数据源，**不新增请求** |
| 5 | DESIGN「语义色 = 文字色 + `-bg` 浅底」 | `tokens.css` 两套主题都**没有 `--warning-bg`** | B5a 补上（审批徽标要用） |
| 6 | DESIGN「面板 = `--surface`」 | `style.css` 第 642 行 `.message.user` 的背景也是 `--surface`，按 token 推断，提问气泡与面板同色（**待截图确认**） | B5b 改为 `--surface-3` |

---

## 1. B5 设计语言（在 B0–B4 基础上新增，不改已有规则）

### 1.1 面板内的四类表面

| 类别 | 背景 | 边框 / 阴影 | 圆角 | 用于 |
|---|---|---|---|---|
| 面板底 | `--surface` | — | — | 对话区、工作台、编辑器外框 |
| 内嵌块 | `--surface-2` | 可选 `--border-subtle` | `--radius-md` | 「文件已更改」块、统计格、引用来源 |
| **Agent 气泡家族** | **`--bg-app`** | 无边框 + `--shadow-pop` | `--radius-lg`（桌宠气泡保留专用形状） | 桌宠发言气泡（已有）、**审批卡、询问卡、待审查入口** |
| 浮层 / 抽屉 | `--bg-overlay` | `--border` + `--shadow-pop` | `--radius-md` | 待审查抽屉、下拉菜单、胶囊悬停提示 |

- 规则一句话：**Agent 主动找你（请求审批、提问、提醒审查）的东西一律用灰色气泡，和桌宠是同一个家族**。用户自己的提问气泡用 `--surface-3`，靠右对齐，靠位置和形状区分。
- 代码块、diff、编辑器 = `--bg` + `--font-mono`。
- 「每个视图最多 1 个实心强调元素」在对话区的落地方式：
  - 空闲时：唯一实心元素是**发送按钮**；
  - 有审批待处理时：发送按钮处于停止态（不是实心橙），唯一实心元素是**当前选中审批卡的「允许」**；
  - 待审查入口、询问卡里的其他按钮一律 default 或 text 风格。

### 1.2 统一用词（全站，含测试断言）

| 统一后 | 替换掉 |
|---|---|
| **保留 / 撤回 / 全部保留 / 全部撤回 / 不支持撤回** | 撤销、全部撤销、不支持撤销 |
| **扩展工具 (MCP)** | 插件管理、扩展工具（单独出现时）、MCP Servers |
| **追踪** | 不变（降级为图标按钮后，`aria-label` 仍为「追踪」） |

### 1.3 新增 token（只在 `tokens.css` 里加，暗色和浅色逐项对应）

| Token | 浅色 | 暗色 | 批次 |
|---|---|---|---|
| `--warning-bg` | `#fff4e0` | `#3a2c12` | B5a |
| `--radius-bubble` | `20px` | 同左 | B5b（**唯一的圆角例外**：仅限桌宠气泡的整体圆角；小尖角那侧用 `--radius-md`） |

---

## 2. 通用执行规则（沿用 B0–B4，补充 3 条）

1. 不改后端，不改 REST/SSE 路径，不新增 npm 依赖；只改本单列出的文件，需要扩大范围先停下说明。
2. 门禁顺序：`npm run build` → `npm test` → `npm run test:e2e`，全部通过。
3. **新增 1**：被改动文件的 `styleGuard.baseline.json` 计数必须降到本单给出的目标值，并在同一提交里下调基线。
4. **新增 2**：按钮规范——会触发业务动作的按钮（保留、撤回、全部…、保存、恢复）一律用 `el-button`；标签页和纯图标的头部按钮可以保留原生元素，但样式只能用 token。
5. **新增 3**：凡是改了用词的，同步 grep `src/**/*.test.ts` 和 `e2e/**/*.spec.ts` 里的断言。
6. 回执格式沿用 B0：改动文件清单 / 测试数 a→b / styleGuard 前后计数 / 改写的用例及原因 / 截图目录 / 已知遗留问题。

---

## 3. B5a：工作台重塑 + 单文件保留/撤回闭环

### 3.1 改动文件清单

| 类型 | 文件 | 改动 |
|---|---|---|
| 修改 | `components/WorkbenchDock.vue` | 删「资料」；「追踪」改为图标；变更列表加操作；接入胶囊；视觉对齐 |
| 修改 | `components/FileEditorPane.vue` | 头部加入当前文件的保留/撤回；按钮换成 `el-button`；清魔法数字 |
| 修改 | `components/PendingChangesCard.vue` | **只做两件事**：改用共享 composable、统一用词（视觉在 B5b 做） |
| 修改 | `stores/chat.ts` | `dockTab` 类型去掉 `'docs'`（第 169、372 行）；其余逻辑不变 |
| 修改 | `styles/tokens.css` | 新增 `--warning-bg` |
| 新增 | `composables/usePendingReview.ts` + `.test.ts` | 待审查数据和动作的唯一来源 |
| 新增 | `components/WorkbenchStatusCapsule.vue` + `.test.ts` | 上下文 / 缓存微胶囊 |
| 新增 | `e2e/workbench-review.spec.ts` | 见 §3.7 |
| 修改 | `e2e/fixtures/api.ts` | 补 `POST /api/file-changes/{id}/revert`、带 `usage` 的消息、带 `contextWindowTokens` 的模型 |
| 修改 | `e2e/visual-baseline.spec.ts` | 新增截图场景 V14–V17 |
| 修改 | `e2e/changeset-delivery.spec.ts`、`e2e/m3-revert.spec.ts`、`e2e/pending-unsupported.spec.ts`、`components/PendingChangesCard.test.ts` | 只改用词断言（撤销→撤回） |
| 修改 | `DESIGN.md` | 写入 §6 中的 B5a 条目 |

### 3.2 工作台头部（标签 + 右侧工具区）

```
┌ wb-header ────────────────────────────────────────────────────────────────────┐
│ 变更 ② │ 📄 App.java ● × │ 📄 pom.xml × │      上下文 28% · 缓存 79%  [⚡①] [⤢] [×] │
└───────────────────────────────────────────────────────────────────────────────┘
   ↑ 主标签：只有「变更」+ 打开的文件         ↑ 胶囊      ↑ 追踪图标 + 待审批徽标
```

- **删除「资料」**：删掉标签（第 9–12 行）、模板分支（第 59–72 行）、`attachments` 计算属性（第 802–810 行），`select()` 的参数类型去掉 `'docs'`。`chat.sessionAttachments` 和 `pendingChips` 在其他地方仍有使用，**不要删**。
- **主标签样式**：
  - 未选中：`--text-secondary`、`--fs-sm`；
  - 选中：`--text` + 底部 2px `--primary` 指示条，不填底色；
  - 计数徽标：`--surface-3` 底、`--fs-xs`、`tabular-nums`、`--radius-pill`。
- **追踪图标按钮**（使用 `activity` 图标）：
  - `aria-label="追踪"`，title 为「追踪（N 项待审批）」；
  - 有待审批时右上角显示数字徽标：`--warning` 文字 + `--warning-bg` 底；
  - 激活（`dockTab === 'trace'`）时：`--surface-active` 底 + `--primary` 图标色；
  - 切换行为：点击进入追踪；在追踪视图中再点一次，回到进入前的视图（组件内记住 `lastMainTab`：有打开的文件就回 `'file'`，否则回 `'changes'`）。
- **网页端**（没有 `LOCAL_WORKSPACE`）：不显示「变更」标签；如果 `dockTab === 'changes'` 且没有打开的文件，自动切到 `'trace'`。

### 3.3 上下文 / 缓存微胶囊（`WorkbenchStatusCapsule.vue`）

- **数据**（全部来自现有数据源）：
  - `last` = 当前会话 `chat.messages` 中**最后一条带 `usage` 的 assistant 消息**；
  - `ctxPct = round(last.usage.promptTokens / model.contextWindowTokens × 100)`。`model` 取当前会话所用的模型，从模型选择器已有的模型列表里查找；如果这个列表只存在于 `ChatView` 的局部状态，就迁到 `chat` store，**由原来的同一个请求填充，不新增请求**；
  - `cachePct = round(cacheReadTokens / promptTokens × 100)`，口径与 `WorkbenchDock` 现有的 `cacheHitPercent` 一致：缓存 ≤ 0 时视为没有数据。
- **显示规则**：
  - 两个数各自有值才显示：`上下文 28% · 缓存 79%`、只显示 `上下文 28%`、或只显示 `缓存 79%`；
  - 两个都没有时整个胶囊不渲染，**绝不显示 0% 假数据**。
- **样式**：`--fs-xs`、`tabular-nums`、`--text-secondary`，没有底色；悬停时 `--surface-hover`，`--radius-pill`。上下文 ≥ 80% 时百分比用 `--warning`，≥ 95% 时用 `--danger`。
- **悬停提示**（`el-tooltip`，浮层样式）：
  ```
  本轮输入     12.4k tokens
    其中缓存命中  9.8k（79%）
  本轮输出      1.2k
  上下文窗口    128k（已用 28%）
  本会话累计    输入 86k · 输出 9k        ← 对 chat.messages 中各条 usage 求和
  ```
- 点击胶囊 = 进入追踪视图（与追踪图标行为相同）。

### 3.4 共享 composable `usePendingReview()`

把 `PendingChangesCard.vue` 第 19–47 行的待审查逻辑抽出来，`PendingChangesCard`、`WorkbenchDock`、`FileEditorPane` 三处共用：

```ts
pending: ComputedRef<ReviewChange[]>        // changeSet ? changeSet.changes 中的 PENDING : chat.pendingChanges
byPath(path): ReviewChange | null
statusOf(path): 'PENDING' | 'ACCEPTED' | 'REVERTED' | null   // 有 changeSet 时取它的状态，否则只能判断是否 PENDING
totals / hasUnsupported / revertDisabledTitle
acceptOne(id) → chat.acceptChange(id)
revertOne(change) → 有 revertUnsupportedReason 时直接返回 false；否则调用 chat.revertChange(id)（单条不弹确认）
acceptAll() → chat.acceptChanges(pending 的 id 列表)
revertAll() → 弹确认框（沿用现有文案，把「撤销」改为「撤回」）→ chat.revertTask()
```

成功和失败的提示**沿用 store 现有逻辑**，不新增提示文案。

### 3.5 「变更」列表与编辑器头部

```
 2 个待审查 · +38 −12                                  [全部撤回] [全部保留]
 ─────────────────────────────────────────────────────────────────────────
 ✎ src/App.java              +30 −10   待审查             [撤回] [保留]
 ＋ src/Big.bin                        待审查  不支持撤回   [撤回⊘] [保留]
 ✎ README.md                 +2 −1     已保留
```

- **汇总栏**：只在有 PENDING 时出现。
  - 「全部保留」用 `el-button` default（**工作台不放实心橙**，实心橙留给编辑器的「保存」）；
  - 「全部撤回」用 `el-button text type="danger"`，存在不支持撤回的变更时置灰，tooltip 显示 `revertDisabledTitle`。
- **行**：高 28px，悬停 `--surface-hover`，`--radius-sm`；点击行内空白处仍然打开文件并定位到第一个 hunk（保留现有 `openChange` 行为）。
  - PENDING 行常驻两个 `el-button text size="small"`：「撤回」（danger）和「保留」。
  - 有 `revertUnsupportedReason` 的行：「撤回」置灰，tooltip 显示原因，同时显示「不支持撤回」标签（`--warning` 文字 + `--warning-bg` 底，`--radius-xs`）。
  - 非 PENDING 行：按 `statusOf` 显示「已保留」（`--text-tertiary`）或「已撤回」（`--text-tertiary` + 删除线），没有状态信息时不显示。
- **编辑器头部**（`FileEditorPane`，由 `byPath(path)` 驱动）：
  ```
  📄 src/App.java  未保存        待审查 +30 −10  [撤回] [保留]  │  ⟳  [保存]  ×
  ```
  - 只有当前文件有 PENDING 变更时才显示「待审查」标签和两个按钮；
  - 「保存」只在有未保存修改时是 primary，其余时候是 default 并置灰；
  - 撤回前，如果编辑器有未保存修改，先确认「未保存的修改会丢失」；
  - 撤回成功后调用组件内的 `reload()`；如果被撤回的是新建文件（`action === 'create'`），则关闭这个标签页；
  - 保留成功后，`change` 属性会自然变为 null，diff 行装饰随之消失，**不写额外清理逻辑**。

### 3.6 视觉对齐（WorkbenchDock 与 FileEditorPane）

- **空状态**：图标 22px、`--text-tertiary`，正文 `--fs-sm`，副标题 `--fs-xs`。
- **追踪视图**：**只改样式，不改 DOM 类名**（因为 e2e 依赖 `.trace-details`、`.trace-card`、`.trace-approval-history`）。
  - 区块之间用 `--border-subtle` 分隔线；
  - 统计格改为 `--surface-2` 底 + `--radius-md`，不加边框，数值用 `--fs-lg`、600 字重、`tabular-nums`；
  - diff 预览用 `--bg` + `--border-subtle` + `--radius-sm` + `--font-mono`、`--fs-xs`；
  - 「MCP Servers」标题改为「扩展工具 (MCP)」。
- **FileEditorPane**：
  - `.fe-btn` 全部换成 `el-button size="small"`；
  - 状态栏 `--fs-xs`、`--text-tertiary`、`tabular-nums`；
  - CodeMirror 主题里的 `fontSize: '12px'` 改为 `'var(--fs-xs)'`，字体用 `var(--font-mono)`，唯一的十六进制色值换成 token；
  - diff 行装饰使用现有的 `--diff-add-bg` / `--diff-del-bg`。

### 3.7 测试

| 类型 | 文件 | 必须覆盖 |
|---|---|---|
| 新增 | `usePendingReview.test.ts` | 有 changeSet 和没有 changeSet 两种来源；`byPath` 和 `statusOf`；`revertOne` 遇到不支持撤回时不调用；`acceptAll` 传本会话 id 列表；`revertAll` 取消确认时不调用，确认后调用 `revertTask` |
| 新增 | `WorkbenchStatusCapsule.test.ts` | 没有 usage 时不渲染；只有上下文；只有缓存；两者都有；≥80% 和 ≥95% 的颜色类；tooltip 中的数字（含累计） |
| 新增 | `e2e/workbench-review.spec.ts` | ① 标签栏没有「资料」，「追踪」是图标按钮，徽标数字正确，可以来回切换；② 行内「保留」触发 `POST /{id}/accept`，该行状态变为「已保留」；③ 不支持撤回的行「撤回」置灰；④ 编辑器头部「撤回」触发 `POST /{id}/revert` 后重新加载内容；⑤ 胶囊文字正确，没有 usage 时不显示 |
| 改用词 | `PendingChangesCard.test.ts`、`changeset-delivery.spec.ts`、`m3-revert.spec.ts`、`pending-unsupported.spec.ts` | 「撤销」→「撤回」；类名在 B5a 保持不变 |
| 核对 | `approval.spec.ts:164`、`execution-summary.spec.ts:140` | 「追踪」按钮按可访问名称查找，应当不用改；如果失败，只调整定位方式，不改断言含义 |

### 3.8 styleGuard 基线目标

| 文件 | 当前（hex / radius / fontSize） | B5a 目标 |
|---|---|---|
| `components/WorkbenchDock.vue` | 0 / 0 / 21 | **0 / 0 / 0** |
| `components/FileEditorPane.vue` | 1 / 2 / 7 | **0 / 0 / 0** |
| `components/PendingChangesCard.vue` | 0 / 5 / 4 | 不升（B5b 清零） |
| 新增文件 | — | 0 / 0 / 0 |

### 3.9 截图（暗色和浅色各一套，`visual-baseline.spec.ts`）

| 编号 | 场景 | 视口 |
|---|---|---|
| V14 | 工作台「变更」：2 条 PENDING（其中 1 条不支持撤回）+ 1 条已保留，胶囊可见 | 1280×800、1024×700 |
| V15 | 文件标签打开一个 PENDING 文件：头部保留/撤回 + diff 装饰 + 未保存状态 | 1280×800 |
| V16 | 追踪视图：图标激活 + 徽标 1 + 展开运行详情 | 1280×800 |
| V17 | 胶囊悬停提示展开 | 1280×800 |

### 3.10 B5a 验收清单

- [ ] 三项门禁全绿；回执写明 Vitest 和 Playwright 的用例数变化。
- [ ] 全仓库 grep 不到 `'docs'` 这个 dockTab 值，也不到「全部撤销」「不支持撤销」。
- [ ] 基线目标达成，并已在同一提交里下调。
- [ ] **暗色**：
  - 工作台头部底色是 `--surface`（深黑），与对话面板顶部对齐；
  - 选中的标签只有底部橙线，没有橙色或棕色色块；
  - 胶囊没有底色；
  - 工作台视图里没有实心橙按钮（编辑器有未保存修改时的「保存」除外）。
- [ ] **浅色**：标签、徽标、「不支持撤回」标签、胶囊提示的文字都清晰可读；`--warning-bg` 上的 `--warning` 文字可读。
- [ ] 1024×700 下胶囊和标签不重叠，标签区可以横向滚动，右侧工具区不被挤出。
- [ ] 回归：待审查入口与输入框同高同排（DESIGN 既有约束），抽屉位置不变。

---

## 4. B5b：对话区与核心卡片视觉统一 + 小功能收口

### 4.1 改动文件清单

| 类型 | 文件 | 改动 |
|---|---|---|
| 修改 | `views/ChatView.vue` | 审批队列、流状态、空状态、桌宠气泡形状改用 token、按钮 |
| 修改 | `components/ChatMessage.vue` | 操作按钮、用量、「文件已更改」块、失败提示、引用来源 |
| 修改 | `components/ApprovalCard.vue` | 归入 Agent 气泡家族、按钮规范 |
| 修改 | `components/AskUserCard.vue` | 去掉橙色边框、选项改为列表行样式 |
| 修改 | `components/ExecutionTimeline.vue` | 去掉卡片底，改为左侧竖线时间轴 |
| 修改 | `components/PendingChangesCard.vue` | 归入 Agent 气泡家族；按钮换成 `el-button` |
| 修改 | `styles/style.css` | **只改**对话相关规则（列表见 §4.4）以及确认无引用的遗留规则 |
| 修改 | `styles/tokens.css` | 新增 `--radius-bubble` |
| 修改 | `components/WorkbenchDock.vue` | 只删「导出 .md」按钮和 `exportSessionMd`，改为调用新工具函数 |
| 新增 | `utils/exportMarkdown.ts` + `.test.ts` | 从 WorkbenchDock 迁出的纯函数和下载辅助函数 |
| 修改 | `layouts/AppLayout.vue` | 设置导航「插件管理」→「扩展工具 (MCP)」（第 467 行）；会话 ⋯ 菜单加「导出为 Markdown」 |
| 修改 | `views/SettingsView.vue` | 标题改为「扩展工具 (MCP)」（第 97 行）；在「对话默认」页挂载命令安全规则组件 |
| 新增 | `components/CommandRulesSection.vue` + `.test.ts` | 命令安全规则 UI |
| 修改 | `api/settings.ts` | 新增 `getCommandSettings()` / `updateCommandSettings()` |
| 修改 | `e2e/fixtures/api.ts`、`e2e/visual-baseline.spec.ts` | 补 `/api/settings/command` 的 mock，以及 V18–V24 所需数据 |
| 新增 | `e2e/session-export.spec.ts` | 见 §4.6 |
| 修改 | `PendingChangesCard.test.ts`、`pending-unsupported.spec.ts` 等 | 按钮换成 `el-button` 后的选择器（见 §4.6） |
| 修改 | `DESIGN.md` | 写入 §6 中的 B5b 条目 |

### 4.2 对话区视觉规格

| 元素 | 规格 |
|---|---|
| 提问气泡 `.message.user` | 背景 `--surface-3`，文字 `--text`，`--radius-lg`，右下角 `--radius-xs`，无边框；宽度规则不变（DESIGN 720px 约束） |
| 回答正文 | 字号统一用 `--chat-font-size`（`.ai-answer` 原来写死的 15px 删除）；`.md-content a[href^="file://"]` 的 `#6ea8fe` 改为 `--primary` |
| 行内代码 / 代码块 | `--bg`、`--border-subtle`、`--font-mono`；行内代码 `--radius-xs`，代码块 `--radius-md`；复制按钮用纯图标，`--radius-sm` |
| 消息操作和用量 | 图标按钮 `--text-tertiary`，悬停变 `--text`；用量 `--fs-xs`、`tabular-nums`、`--text-tertiary` |
| 「文件已更改」块 | 单层内嵌块：`--surface-2` + `--border-subtle` + `--radius-md`，行高 28px；来源标签 `--radius-xs` + `--surface-3`。仍随正文宽度变化（既有约束） |
| 失败提示 | `--danger` 文字 + `--danger-bg` 底的行内条，重试按钮用 `el-button text` |
| 引用来源 | 标签 `--surface-2` + `--radius-xs`；展开内容 `--bg` + `--radius-md` |
| 思考链 / 执行时间线 | 汇总行：`--fs-sm`、`--text-secondary` + 箭头，**没有边框和底色**（汇总文案规则不变）。展开后：左侧 2px `--border-subtle` 竖线，步骤行 24px，状态只体现在图标颜色上（success / danger / 进行中用 `--primary`），工具名用 `--font-mono` + `--fs-xs`，压缩节点用 `--text-tertiary` + 小标签；命令输出和诊断用 `--bg` 块。**不再出现卡片套卡片** |
| 审批卡 `ApprovalCard` | `--bg-app` 底、无边框、`--shadow-pop`、`--radius-lg`；左侧 2px 指示条：待处理 `--warning`、破坏性操作 `--danger`、已处理时消失且透明度 0.7。选中卡不再描橙边，改为 `--surface-active` 叠加，「允许」用 `el-button type="primary"`；**未选中卡的「允许」用 default**；「拒绝」用 default，「更多」用 text |
| 询问卡 `AskUserCard` | 去掉 `1px solid var(--primary)` 边框，改为 `--bg-app` + `--shadow-pop` + `--radius-lg`；标题图标用 `--primary`，文字用 `--text`。选项改为列表行：`--radius-sm` + `--border-subtle`，悬停 `--surface-hover`，选中时 `--surface-active` + 左侧 2px `--primary`；「推荐」标签 `--primary-light` 底 + `--primary` 文字 + `--radius-xs`；「提交」是卡内唯一的 primary |
| 待审查入口 `PendingChangesCard` | 入口：`--bg-app` + `--radius-lg` + 无边框（与桌宠气泡同族，**同高同排的约束不变**）。抽屉：`--bg-overlay` + `--border` + `--shadow-pop` + `--radius-md`，高度上限规则不变。「全部保留」用 default，「全部撤回」用 text danger，「继续修复」用 text |
| 桌宠气泡 `.composer-bubble` | 保持 `--bg-app`；`20px` 改为 `--radius-bubble`，小尖角那侧的 `8px` 改为 `--radius-md`，`::before` 的 `2px` 改为 `--radius-xs` |
| 发送 / 停止 / 附件按钮 | 发送：`--primary-strong` + `--on-primary` + `--radius-md`；停止：`--surface-3` 底 + `--danger` 图标；附件：text 风格。字号 15px 改为 `--fs-base`，各种 9/10/12/14px 圆角改为 `--radius-md` |
| 附件标签 | `--radius-pill`，缩略图用 `--radius-xs` |
| 审批队列头、流状态、回到底部按钮、空状态 | 只换 token，不改结构；空状态图标用 `--primary`（`--brand-gold` 仍然只给桌宠用） |

### 4.3 小功能收口

**A. 「扩展工具 (MCP)」统一命名**：AppLayout 设置导航、SettingsView 页面标题、（B5a 已改的）追踪区块标题，三处同名。

**B. 命令安全规则**（`CommandRulesSection.vue`，放在「对话默认」页「默认工作权限」之后，分组标题沿用该页已有的分组样式）

```
命令安全规则
 执行模式        [restricted]  ← 只读标签（--font-mono + --surface-3 + --radius-xs），悬停显示后端返回的说明
 允许规则        ┌──────────────────────────────┐
                 │ mvn test                     │  textarea，--font-mono，4–10 行自适应
                 │ npm run *                    │  占位提示：每行一条；星号只能放在末尾
                 └──────────────────────────────┘
 拒绝规则        ┌──────────────────────────────┐
                 └──────────────────────────────┘
                 ⚠ 规则 "*" 无效：星号不能单独使用   ← 400 错误：--danger、--fs-xs，输入内容保留
 [查看内置默认规则]（text 按钮，展开一个只读的 --bg 等宽块）
                                              [恢复]  [保存]
```

- 数据：`GET /api/settings/command` 加载，`PUT` 请求体是 `{ allow, deny }`。已核对后端 `CommandSettingsService.State` 精确字段为：
  ```ts
  export interface CommandSettingsState {
    mode: string;            // 如 "restricted" / "shell"
    shellType: string;       // 如 "cmd" / "powershell"
    shellMode: boolean;      // true 表示当前为 shell 模式
    allow: string;           // 用户配置的允许规则原文（空表示沿用内置默认）
    deny: string;            // 用户追加的拒绝规则原文
    defaultAllow: string[];  // 内置默认允许规则（只读）
    builtinDeny: string[];   // 内置拒绝规则（只读，不可删除）
  }
  ```
  - 交互补充：当 `shellMode === false`（restricted 模式）时，在允许/拒绝规则上方给出一行只读说明（「当前为受限模式，以下规则在桌面 shell 模式下生效」），仍可查看或预编辑；「查看内置默认规则」同时展示 `defaultAllow` 与 `builtinDeny`。
- 交互：
  - 「保存」用 primary，没有修改或正在保存时置灰；「恢复」用 text，没有修改时置灰，点击回到最近一次加载的值；
  - 保存成功后提示 `ElMessage.success('命令安全规则已保存')`，并用响应刷新本地值；
  - GET 失败时，在本区块内显示错误和「重试」text 按钮，不影响页面其他部分。
- 这是本页唯一需要手动保存的区块（其他设置项改完自动保存），所以按钮放在区块内部，不放到页面底部。

**C. 导出为 Markdown**

- 把 `WorkbenchDock.vue` 第 674–793 行抽到 `utils/exportMarkdown.ts`：
  - `buildSessionMarkdown(title, messages, now)`：纯函数，返回字符串；
  - `exportFileName(title, now)`；
  - `downloadMarkdown(name, md)`。
- 输出格式与现有实现**逐字节一致**；内部用到的 `fmtMs` 一起迁走，如果 `utils/format` 里已有等价函数就复用。
- 入口：AppLayout 会话 ⋯ 菜单新增 `command="export"`「导出为 Markdown」，**只在当前会话的菜单里出现**（其他会话的消息没有加载，为了不新增请求，不提供这个入口）；正在生成回答时置灰，title 为「生成结束后可导出」。
- 删除追踪「运行详情」里的「导出 .md」按钮和 WorkbenchDock 中的旧函数。

### 4.4 `style.css` 的处理范围（只碰这些）

- **对话相关规则（要清魔法数字）**：`.message.user`、`.thinking-box`、`.steps-toggle`、`.step-detail`、`.progress-toggle`、`.fc-summary`、`.file-change-list`、`.fc-source`、`.ai-answer`、`.md-content a[href^="file://"]`、`.md-content code`、`.md-content pre`、`.code-block`、`.copy-code-btn`、`.msg-action-btn`、`.input-bar textarea`、`.input-bar-footer .chat-pill`、`.btn-mini`、`.btn-send*`、`.btn-attach*`、`.btn-stop*`、`.source-chip`、`.source-content`、`.suggest-btn`、`.attachment-chip*`、`.message.attachment-hint`。合计 28 处 px 圆角、4 处 px 字号、1 处十六进制色值。
- **遗留规则（grep 全仓库确认没有引用才能删）**：`.doc-*`、`.steps-toggle`、`.btn`、`.btn-small`、`.form-row*`、`.key-badge`、`.toggle-slider`、`.card h3`、`.folder-pick`、`.folder-icon`、`.ws-file-item`、`.ws-back-btn`、`.empty-state-icon`。有引用的保留不动，并在回执里列出。

### 4.5 styleGuard 基线目标

| 文件 | 当前（hex / radius / fontSize） | B5b 目标 |
|---|---|---|
| `views/ChatView.vue` | 0 / 11 / 4 | **0 / 0 / 0** |
| `components/ChatMessage.vue` | 0 / 4 / 2 | **0 / 0 / 0** |
| `components/ApprovalCard.vue` | 0 / 2 / 1 | **0 / 0 / 0** |
| `components/AskUserCard.vue` | 0 / 4 / 4 | **0 / 0 / 0** |
| `components/ExecutionTimeline.vue` | 0 / 7 / 13 | **0 / 0 / 0**（11px 改为 `--fs-xs`） |
| `components/PendingChangesCard.vue` | 0 / 5 / 4 | **0 / 0 / 0** |
| `styles/style.css` | 1 / 43 / 12 | **0 / ≤15 / ≤8**（删除遗留规则后应更低，按实际值下调） |
| `views/SettingsView.vue` | 6 / 0 / 0 | 不升（这 6 个十六进制色值如果是外观页的主题预览色块，属于合理例外，回执里说明） |
| `layouts/AppLayout.vue`、`components/WorkbenchDock.vue`、新增文件 | 0 / 0 / 0 | 保持 0 |

### 4.6 测试

| 类型 | 文件 | 必须覆盖 |
|---|---|---|
| 新增 | `utils/exportMarkdown.test.ts` | 标题回退为「会话-{id}」；跳过 hint；失败轮次的文案；思考、工具、变更三个 `<details>` 区块；文件名里的非法字符被替换并截断到 40 字符；**与旧实现输出逐字节一致**（用固定的 `now`） |
| 新增 | `CommandRulesSection.test.ts` | 加载后显示模式标签和两个输入框；没有修改时保存置灰；保存时 PUT 请求体正确；400 错误显示在区块内且输入内容保留；恢复回到加载值；GET 失败时显示重试 |
| 新增 | `e2e/session-export.spec.ts` | 当前会话的 ⋯ 菜单里有「导出为 Markdown」，点击后触发 `download`，文件名以 `.md` 结尾，内容包含会话标题；**其他会话的菜单里没有这一项**；追踪面板里不再有「导出 .md」 |
| 改选择器 | `PendingChangesCard.test.ts`、`pending-unsupported.spec.ts`（`.pfc-head-btn.danger`）、`changeset-delivery.spec.ts`、`m3-revert.spec.ts` | 改为按可访问名称定位「全部撤回」「全部保留」，断言含义不变 |
| 核对 | `ApprovalCard.test.ts`（`.approval-more-btn`）、`AskUserCard` 相关测试、`ChatMessage.test.ts`（`.typing-inline`） | 这些类名**保留**；纯样式改动不应该让它们失败 |

### 4.7 截图（暗色和浅色各一套）

| 编号 | 场景 |
|---|---|
| V18 | 完整一轮对话：提问气泡 + 思考链展开 + 代码块 + 「文件已更改」块 + 用量 |
| V19 | 审批队列 2 张卡（选中 / 未选中，其中一张为破坏性操作），发送按钮处于停止态 |
| V20 | 询问卡：有推荐项、有选中项、自由输入框 |
| V21 | 待审查入口 + 抽屉展开（含不支持撤回的行），桌宠气泡同屏 |
| V22 | 设置 →「对话默认」→ 命令安全规则（正常态 + 400 错误态，各 1 张） |
| V23 | 侧栏当前会话 ⋯ 菜单展开（含「导出为 Markdown」） |
| V24 | 设置侧栏显示「扩展工具 (MCP)」+ 对应页面标题 |
| 回归 | V1–V4（对话页各视口）重新截图 |

### 4.8 B5b 验收清单

- [ ] 三项门禁全绿；基线达到 §4.5 的目标并已下调。
- [ ] 全仓库 grep 不到「插件管理」、`exportSessionMd`、`.trace-export-btn`。
- [ ] **暗色**：
  - 提问气泡在深黑面板上清晰可见；
  - 审批卡、询问卡、待审查入口和桌宠气泡是同一种灰色，没有橙色描边；
  - 空闲时全屏只有发送按钮是实心橙，有审批时只有选中卡的「允许」是实心橙；
  - 思考链展开后没有框套框。
- [ ] **浅色**：`--bg-app` 灰卡片在白色面板上有明显区分；`--surface-3` 提问气泡可见；`--primary` 链接、推荐标签、400 错误文字都清晰可读。
- [ ] DESIGN 既有约束回归：
  - 拖动 480 / 720 / 960 三档时，提问气泡右边界贴住回答右边界；
  - 待审查入口与输入框同高同排，抽屉从入口右侧展开；
  - 思考链汇总文案和耗时位置不变。
- [ ] 导出的 `.md` 用编辑器打开，结构与旧版一致。

---

## 5. B6 预留设计（契约 §3；B5 不写代码，B6 前后端联调时实现）

> [!NOTE]
> 为什么 B5 不先写：后端还没落地时，前端如果提交 `customModels`，会被后端静默忽略，用户会误以为已经保存；Git 微标在 B5 期间也只会一直是隐藏状态。两者先写只会产生死代码，违反 DESIGN「不加兼容垫片」的约束。

### 5.1 自定义模型 ID（`KeysView.vue`）

- **表单位置**：「Base URL」之后新增一行「自定义模型 ID（可选）」。
  - 控件：`el-select multiple filterable allow-create default-first-option`，不提供预设选项，回车生成标签；提交时 `join(',')` 写入 `customModels`；
  - 说明（单行）：「上游不提供 /models 时手动填写，会与自动拉取的列表合并去重」。
- **Key 列表行**：有自定义模型时显示 `自定义 N 个` 标签（`--surface-3` + `--radius-xs`），悬停列出 ID。
- **模型选择器**：后端已合并去重，前端**不做区分展示**。
- **降级**：列表响应里没有 `customModels` 字段时按 `null` 处理，标签不显示；保存失败沿用现有错误提示。

### 5.2 标题栏 Git 分支微标（`AppLayout.vue`）

```
☾ Lunar Gold  ⟨⟩ │ cloudalibaba-yc  ⎇ main · 3 / 能不能触发一下审批…           ▤ ☀ │ — □ ×
```

- **接口路径**（与 `WorkspaceController` 现有基路径对齐，详见 [2026-12-31-b6-backend-execution-plan.md](./2026-12-31-b6-backend-execution-plan.md)）：`GET /api/projects/{projectId}/workspace/git-summary`。

- **位置**：面包屑中工作区名之后；`--fs-xs`，图标和计数用 `--text-secondary`，分支名用 `--font-mono`，最大宽度 160px，超出显示省略号。
- **样式**：没有底色，悬停时 `--surface-hover` + `--radius-pill`。必须设为 `-webkit-app-region: no-drag`，否则拖动区会吞掉悬停事件，tooltip 出不来。
- **tooltip**：「Git 分支 main · 3 个未提交改动（只读）」；`dirtyCount === 0` 时只显示分支，不显示「· 0」。
- **不可点击**（契约：不做 Git GUI）；窗口宽度 < 1024 时隐藏计数，只保留图标和分支名。
- **刷新时机**（契约 §3.2，**不轮询**）：切换工作区；`chat.isProcessing` 从 true 变为 false；单条或批量保留/撤回完成。
- **降级**：`isGitRepo === false`、接口 404、网络错误时一律静默隐藏，不弹提示、不重试；需要新增 `git-branch` 图标（B6 加到 `Icon.vue`）。

---

## 6. DESIGN.md 增补条目（B5a 和 B5b 各自在本批写入对应部分）

```markdown
## 工作台（B5a 起）
- 主标签只有「变更」+ 打开的文件；「资料」已删除；「追踪」是头部右侧的图标按钮（带待审批徽标，可来回切换）。
- 头部右侧依次是：上下文/缓存胶囊 → 追踪 → 全屏 → 收起。胶囊只用每轮 usage 和模型 contextWindowTokens 计算，没有数据时不渲染，不显示 0%。
- 审阅闭环：「变更」行内和编辑器头部都提供「保留 / 撤回」；批量操作沿用本会话范围（逐条保留、revert-session）；不支持撤回时置灰并给出原因。
- 用词：保留 / 撤回 / 全部保留 / 全部撤回 / 不支持撤回（不再使用「撤销」）。

## 对话区表面家族（B5b 起）
- Agent 主动找用户的元素（桌宠气泡、审批卡、询问卡、待审查入口）= `--bg-app` + `--shadow-pop` + 无边框，桌宠气泡用 `--radius-bubble`，其余用 `--radius-lg`；抽屉和菜单 = `--bg-overlay`。
- 提问气泡 = `--surface-3`；内嵌块（文件已更改、统计格）= `--surface-2`，只有一层；代码 = `--bg` + `--font-mono`。
- 对话区的实心橙元素：空闲时只有发送按钮；有审批待处理时只有选中卡的「允许」。
- 思考链和执行时间线没有卡片底，展开后是左侧细竖线时间轴。
- 设置分类统一叫「扩展工具 (MCP)」；导出 Markdown 的入口只在当前会话的 ⋯ 菜单里。
```
