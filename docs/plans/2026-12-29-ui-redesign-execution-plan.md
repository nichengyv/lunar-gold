# Lunar Gold UI 重设计：定稿与 TRAE 执行包 v1

> **状态**：定稿（2026-12-29）  
> **说明**：本文件整合了前期诊断讨论稿（量化统计 + 5 大痛点 + 线框结构）与最终锁定决策，**全文自包含，不再依赖任何外部草稿路径**，可直接作为 TRAE 执行与多方验收的唯一事实来源。  
> **前置提醒**：启动 B0 之前，请先把当前工作区已有的 8 个 Prompt Token 瘦身 Java 文件及 `docs/lessons/2026-12-28-prompt-token-overhead-optimization.md` 单独提交，再切出独立分支（如 `feat/ui-redesign`）按批次推进。

---

## 0. 背景诊断摘要与已锁定决策

### 0.1 现状量化问题（来自前期静态统计）

| 项 | 现状 | 影响 |
|---|---|---|
| 组件内硬编码十六进制色值 | **147 处**（不含 `hljs`） | `tokens.css` 声明的禁止魔法色值未落地 |
| `border-radius: Npx` 硬编码 | **160 处**（10 种值：3/4/5/6/8/9/10/12/14/16） | 圆角不统一，视觉拼凑感强 |
| `font-size: Npx` 硬编码 | **191 处** | 字号层级混乱 |
| **引用了未定义 token** | `--bg-secondary` / `--bg-tertiary` / `--text-primary` / `--shadow-sm`（约 30 处，集中在 `LspServersPanel.vue`、`McpServersPanel.vue`、`SettingsView.vue`） | **真 Bug**：变量解析失败，背景变透明、文字色回退继承 |
| Element Plus 皮肤 | `tokens.css` 仅映射 `--el-color-primary-*` | 输入框、下拉、单选、开关等仍是 EP 默认灰，与自写控件割裂 |
| 死 CSS | `AppLayout.vue` 的 `.side-switch*` 与整段 `.mcp-*` | 模板中已无对应元素 |

### 0.2 五大核心痛点（决定本次改造边界）
1. **明暗层级倒置 + 框套框**：暗色下外壳（`--surface #1a1a1d`）反而比内容区（`--bg #101012`）更亮，主区域像挖了个黑洞；设置页「Agent 指令」叠了 4 层边框。
2. **强调色泛滥且暗色发浑**：暗色 `--primary-light: #d9520a33` 叠黑底呈泥棕色；单屏多处橙色抢焦点；品牌金 `#f5c451` 与 UI 橙混用。
3. **顶部与侧栏信息架构冗余**：36px 标题栏 + 46px topbar 占 82px；低频导航「对话/设置」占顶部黄金位，高频「新建任务」藏在工作区行 hover `+` 里。
4. **资源管理器「窗中窗」且编辑器重复**：`ProjectExplorerDialog` 非模态浮窗压在对话区上，还自带一份 `FileEditorPane`，与右侧工作台文件编辑器冲突。
5. **设置页窄栏 + 重复标题 + 控件不统一**：900px 居中窄栏、7 个横向 tab 易折行、`h1 → tab → h2 → h3` 标题叠床架屋、按钮风格不统一。

### 0.3 已锁定的决策

| # | 决策 | 结果 |
|---|---|---|
| 1 | 强调色 | **橙色**（暗色和浅色均重新校准对比度，见 B1）；品牌金 `--brand-gold` 只给桌宠用 |
| 2 | 面板模型 | 外壳最暗（`--bg-app`），内容面板浮起（`--surface` + `--radius-lg` + `--border-subtle`） |
| 3 | 标题栏 | 顶栏并入标题栏；`desktop/main.js` 里的 overlay 高度从 36 改为 **40** |
| 4 | 资源管理器 | 方案 A：侧栏「任务 \| 文件」切换；**浮窗及其自带编辑器删除**（见 B3） |
| 5 | 设置页 | 方案 A：进入设置后由侧栏显示「← 返回对话 + 设置分类」 |
| 6 | 侧栏 | 去掉「对话」导航项，「设置」移到侧栏底部 |
| 7 | 主题验收 | **每批暗色、浅色同时验收**：暗色看美观，浅色看「没坏 + 对比度达标」 |
| 8 | 参考 | Trae / Antigravity（侧栏、文件树密度、浮起面板）+ Codex（任务按工作区分组、会话区留白） |
| 9 | 守卫 | 用 Vitest 扫描测试约束魔法数字与未定义变量，不新增 npm 依赖 |

### 0.4 总路线图

```mermaid
flowchart LR
    B0["B0 基线与清债"] --> B1["B1 设计系统 + EP 皮肤"]
    B1 --> B2["B2 外壳 + 侧边栏"]
    B2 --> B3["B3 资源管理器并入侧栏"]
    B2 --> B4["B4 设置页（4a / 4b）"]
    B3 --> B5["B5 对话区/工作台跟进（下一期）"]
    B4 --> B5
```

---

## 1. 给 TRAE 的通用规则（每张任务单都适用）

1. **不改后端，不改 REST/SSE 契约，不新增 npm 依赖。** 唯一允许改的桌面壳文件是 `desktop/main.js`，且只能改任务单写明的那几行。
2. **只改任务单列出的文件。** 需要扩大范围时先停下来，说明原因再继续。
3. **删冗余，不加兼容垫片**：不保留旧 token 别名，不留注释掉的代码，不写 `var(--x, 兜底值)`。
4. 每批结束必须在 `frontend/` 下依次跑通：`npm run build`（含 `vue-tsc`）→ `npm test` → `npm run test:e2e`（本机无内置 Chromium 时用 `E2E_CHANNEL=chrome npx playwright test`）。用例数可以变化，但每个被删除或改写的用例都要在回执里说明，原有的行为覆盖不能丢。
5. **截图**：用 B0 新增的 `e2e/visual-baseline.spec.ts` 生成暗色和浅色两套截图；B1/B2 起涉及桌面壳颜色/高度变动时，附一张打包态（或真实 Electron 窗体）的标题栏截图。
6. **魔法数字清理原则**：只在每批碰到的文件里清理，不在 B1 做全仓库替换，避免单批 diff 失控；`styleGuard` 以 B0/B1 计数为上限，之后只降不升。
7. **交付回执**（每批一份，验收通过后再提交本批 commit，再开下一批）：
   ```text
   批次 / 改动文件清单（新增·修改·删除）/ 测试数（Vitest a→b，Playwright c→d）
   styleGuard 计数变化（hex / radius / font-size：前→后）
   删除或改写的用例及原因 / 截图目录 / 已知遗留问题
   ```

---

## 2. DESIGN.md 更新稿（在 B0 写入）

在 B0 将以下内容写入 `DESIGN.md`，替换原「`# 界面设计约束`」的标题区，**原有聊天区宽度、待审查抽屉、思考链汇总、耗时展示条目保留在其下方**，不得删除：

```markdown
# 视觉设计系统（2026-12 重设计；标注了批次的条目从该批次起生效）

## 层级
- 外壳（标题栏、侧栏、面板之间的缝）= `--bg-app`，全站最暗。
- 内容面板（对话、工作台、设置内容区）= `--surface`，圆角 `--radius-lg`，与外壳间隔 8px，用 `--border-subtle` 细边（B2 起）。
- 面板内的二级/三级填充 = `--surface-2` / `--surface-3`；编辑器和代码区 = `--bg`；输入框 = `--input-bg`；浮层 = `--bg-overlay`。
- 分区优先靠明度差；只有明度差不够时才加边框。**带边框的容器最多嵌套 1 层**，里面只用分隔线或留白。

## 强调色（橙）
- `--primary`：强调文字、图标、焦点环、进度。`--primary-strong`：实心填充（白字对比度 ≥ 4.5:1）。
- 每个视图最多 1 个实心强调元素（该视图的主操作）。
- 选中/当前态 = `--surface-active` 中性填充，可加 2px `--primary` 指示条或 `--primary` 文字；**禁止大面积橙色或棕色填充**。
- success/warning/danger 只以“文字色 + 对应 `-bg` 浅底”的形式出现。
- `--brand-gold` 只给桌宠用。

## 圆角、字体、密度
- 圆角只用 4 档：`--radius-xs` 4（tag、kbd）/ `--radius-sm` 6（按钮、输入框、列表行）/ `--radius-md` 8（卡片、菜单）/ `--radius-lg` 12（面板、对话框），另有 `--radius-pill`。
- 字体：`--font-ui` / `--font-mono`。界面文字 13px（`--fs-sm`），会话正文 `--chat-font-size`，标题 16/20；字重只用 400/500/600。
- 行高：侧栏行 28px，文件树行 24px，控件 32px（small 28px）；图标 16px；时间和大小用 `font-variant-numeric: tabular-nums`。

## Element Plus
- EP 变量的映射和对 EP 内部结构的覆写**只能写在 `styles/element-theme.css`**；组件里禁止新增 `:deep(.el-*)`。
- 按钮统一用 `el-button`（default / primary / text / danger），不再新增自写按钮类。

## 由测试执行的硬规则（`src/styles/styleGuard.test.ts`）
- 组件内的十六进制色值、px 圆角、px 字号按文件计数，**只减不增**（基线：`styleGuard.baseline.json`）。
- 所有 `var(--x)` 引用的变量必须已定义（`--el-*` 除外）。

## 外壳布局
- 标题栏 40px，合并原顶栏：左侧品牌和收起按钮，中间面包屑（可拖动窗口），右侧图标按钮，最右留 140px 给系统窗口按钮（B2 起）。
- 侧栏：新建任务 / 搜索 / 「任务 | 文件」切换 / 工作区分组列表 / 底部设置；收起后是 56px 图标轨（B2–B3）。
- 文件在侧栏「文件」视图里浏览，**在右侧工作台打开**；不再有资源管理器浮窗（B3 起）。
- 设置：进入设置路由后，侧栏换成「← 返回对话 + 分类列表」（B4 起）。
```

同时**删除**以下过时注释：
- `tokens.css` 头注释里「`--fs-*` 会被 `theme.setFont()` 覆盖」（已失效，**B0 删**）；
- `style.css` 中「区域之间用同色留白分隔、不画竖线、顶层同色」相关注释（`L110`、`L117`、`L138`，**B2 落地时删**）。

---

## 3. B0：建立基线、清理技术债（完整任务单）

**目标**：不改任何视觉设计，只修未定义变量 Bug、删死代码，并建立守卫测试和截图基线工具。

| # | 任务 | 文件 | 细则 |
|---|---|---|---|
| 0.1 | 修复未定义变量 | `McpServersPanel.vue`、`LspServersPanel.vue`、`SettingsView.vue` 以及守卫扫出的其他文件 | 映射：`--bg-secondary`→`--surface-2`，`--bg-tertiary`→`--surface-3`，`--text-primary`→`--text`，`--shadow-sm`→`--shadow`。同时去掉 token 引用里的兜底值（如 `var(--workbench-bg, #0d0d0f)` 改成 `var(--workbench-bg)`） |
| 0.2 | 删除死 CSS | `AppLayout.vue` 的 `.side-switch*` 和整段 `.mcp-*`；`SettingsView.vue` 中模板未引用的类 | 每个类名先 grep 确认全仓库没有引用再删；`.ws-section-plain`、`.ws-sessions.flat` 仍在用，**保留** |
| 0.3 | 修正 `tokens.css` 头注释 | `frontend/src/styles/tokens.css` | 删掉 `--fs-*` 运行时覆盖的说法；改为写明 `--chat-font-size` 是唯一会被运行时覆盖的变量 |
| 0.4 | 守卫测试 | 新增 `frontend/src/styles/styleGuard.test.ts` + `frontend/src/styles/styleGuard.baseline.json` | 见下文规格 |
| 0.5 | 截图 spec | 新增 `frontend/e2e/visual-baseline.spec.ts`；按需补充 `frontend/e2e/fixtures/api.ts` | 见下文规格 |
| 0.6 | 写入 `DESIGN.md` | `DESIGN.md` | 写入 §2 更新稿 |

### 3.1 守卫测试规格（0.4）
- 扫描 `frontend/src/**/*.vue` 和 `frontend/src/**/*.css`，排除 `tokens.css`、`element-theme.css`；忽略包含 `hljs` 的行。
- 按文件统计 3 项：
  - 十六进制色值：`(?<![&\w])#[0-9a-fA-F]{3,8}\b`
  - px 圆角：`border-radius:\s*[^;]*\d+px`
  - px 字号：`font-size:\s*\d+(\.\d+)?px`，以及 TS 对象写法 `fontSize: 'Npx'`
- 断言：每个文件的每一项 ≤ 基线值；**新文件基线视为 0**。
- 未定义变量检查：
  - 「已定义」集合 = 所有 CSS 里 `--name:` 的声明 + `.vue`/`.ts` 中以 `'--name'` 字符串形式设置的变量。
  - 允许 `--el-*`；用一个带注释的 `ALLOWLIST` 数组登记动态变量。
  - 断言未定义引用数 = 0。
- 计数低于基线时测试不失败，只输出提示「可下调基线」。基线 JSON 用 `UPDATE_STYLE_BASELINE=1 npm test` 分支生成（写在测试文件内）。

### 3.2 截图 spec 规格（0.5）
- 不做像素断言，只用 `page.screenshot` 输出到 `frontend/test-results/visual/<dark|light>/`。浅色通过 `addInitScript` 写入 `localStorage.theme='light'`、`themeVersion='2'`。
- 场景（暗色和浅色各一套，共 26 张）：

| 编号 | 场景 |
|---|---|
| V1 | `/chat` 空会话 1280×800 |
| V2 | `/chat` 打开工作台 1280×800 |
| V3 | `/chat` 1024×700 |
| V4 | `/chat` 900×700（侧栏收起态） |
| V5 | 资源管理器打开（B3 起改为侧栏「文件」视图） |
| V6 | 侧栏工作区 `⋯` 下拉展开 + 工作区设置对话框 |
| V7–V13 | `/settings` 桌面态可见的 7 个 tab（`chat`、`models`、`rules`、`mcp`、`lsp`、`appearance`、`about`），各 1 张，1280×800 |

- `mockApi` 缺少的接口（API Key 列表、规则文件、MCP、LSP、工作区文件树）在 `frontend/e2e/fixtures/api.ts` 里补**最小**数据，至少 1 条记录，确保列表态能渲染出来。

### B0 验收清单
- [ ] `npm run build` / `npm test` / `playwright` 全绿；Vitest 多 1 个文件，Playwright 多出截图用例。
- [ ] 守卫测试：未定义变量 = 0；回执给出基线三项的全站总数。
- [ ] 26 张截图已生成（13 场景 × 2 主题），且与改动前观感一致（MCP/LSP 面板因修复未定义变量出现的正常变化需在回执中说明）。
- [ ] `DESIGN.md` 已更新。

---

## 4. B1：设计系统与 Element Plus 皮肤（完整任务单）

**目标**：只换皮，不动布局。`responsive.spec.ts` 里所有关于尺寸和位置的断言保持原样并通过。

### 4.1 `tokens.css` v2 取值

| Token | 暗色 | 浅色 | 状态 |
|---|---|---|---|
| `--bg-app` | `#0f0f11` | `#f4f4f5` | 新增 |
| `--surface` | `#161618` | `#ffffff` | 改值 |
| `--surface-2` | `#1c1c1f` | `#f6f6f7` | 改值（与 surface 差一档） |
| `--surface-3` | `#242428` | `#ececee` | 改值 |
| `--surface-hover` | `rgba(255,255,255,.045)` | `rgba(0,0,0,.04)` | 改为半透明 |
| `--surface-active` | `rgba(255,255,255,.08)` | `rgba(0,0,0,.065)` | 新增 |
| `--bg` | `#121214` | `#fafafa` | 改值（凹陷区：编辑器/代码） |
| `--input-bg` | `#121214` | `#ffffff` | 新增 |
| `--bg-overlay` | `#1f1f22` | `#ffffff` | 新增；`--overlay-bg` 改为基于它做 `color-mix` |
| `--border-subtle` / `--border` / `--border-strong` | `#212124` / `#2a2a2e` / `#3a3a3f` | `#ededef` / `#e4e4e7` / `#d4d4d8` | 新增 / 改值 / 改值 |
| `--text` / `--text-secondary` / `--text-tertiary` | `#ededef` / `#a1a1a8` / `#6c6c74` | `#18181b` / `#52525b` / `#71717a` | 改值 |
| `--text-disabled` | `#48484e` | `#a1a1aa` | 新增 |
| `--primary` / `--primary-hover` | `#f28a3c` / `#f6a066` | `#c2410c` / `#9a3412` | 浅色改值（原 `#d9520a` 在白底上 4.07:1 不达标） |
| `--primary-strong` / `--primary-strong-hover` | `#c94a0c` / `#d9560f` | `#c94a0c` / `#b0410a` | 改值 / 新增（白字对比度 4.71:1 ≥ 4.5） |
| `--primary-light` | `rgba(242,138,60,.14)` | `rgba(194,65,12,.08)` | 改值（修复暗色泥棕色） |
| `--shadow-overlay` | 补充暗色值 `0 16px 40px rgba(0,0,0,.5), 0 2px 8px rgba(0,0,0,.3)` | 不变 | 补全 |
| `--radius-xs` / `-sm` / `-md` / `-lg` | 4 / 6 / **8** / **12** | 同左 | 新增 / 不变 / 原 10 / 原 14 |
| `--font-ui` | `"Segoe UI Variable Text", "Segoe UI", -apple-system, "PingFang SC", "Microsoft YaHei UI", "Microsoft YaHei", sans-serif` | 同左 | 新增；`body` 改为引用它 |
| `--font-mono` | `"JetBrains Mono", "Cascadia Code", Consolas, monospace` | 同左 | 新增 |
| **删除** | `--workbench-bg`（引用改为 `--surface`/`--bg`）、`--radius`（引用改为 `--radius-lg`），以及引用数为 0 的 token（如 `--code-bg`，删前 grep 确认） | | |

- **外壳上色**：`.app`、`.sidebar`、`.sidebar-header`、`.topbar`、以及 `body` 的背景改为 `--bg-app`，其余布局属性一律不动。
- `--surface-hover` 改成半透明后，grep 全部用法：凡是用作 **sticky、浮层等需要不透明底**的地方，改为 `--surface-2`。

### 4.2 新增 `frontend/src/styles/element-theme.css`
- `frontend/src/main.ts` 引入顺序：EP `index.css` → EP `dark/css-vars.css` → `tokens.css` → **`element-theme.css`** → `style.css`。
- 把 `tokens.css` 第 158–180 行的 EP 主色映射，以及 `style.css` 第 1766–1795 行的 popper/dialog/drawer 覆写**迁移**进来并删除原处；`.el-dialog` 的 `18px` 圆角改为 `var(--radius-lg)`。
- 在 `:root` 和 `html[data-theme="dark"]` 两处均映射：

| EP 变量 | 映射到 |
|---|---|
| `--el-bg-color` / `-page` / `-overlay` | `--surface` / `--bg-app` / `--bg-overlay` |
| `--el-text-color-primary` / `-regular` / `-secondary` / `-placeholder` / `-disabled` | `--text` / `--text` / `--text-secondary` / `--text-tertiary` / `--text-disabled` |
| `--el-border-color` / `-light` / `-lighter` / `-extra-light` / `-dark` / `-darker` / `-hover` | `--border` / `--border` / `--border-subtle` / `--border-subtle` / `--border-strong` / `--border-strong` / `--border-strong` |
| `--el-fill-color` / `-light` / `-lighter` / `-extra-light` / `-dark` / `-darker` / `-blank` | `--surface-2` / `--surface-2` / `--surface-hover` / `--surface-hover` / `--surface-3` / `--surface-3` / `--input-bg` |
| `--el-disabled-bg-color` / `-text-color` / `-border-color` | `--surface-2` / `--text-disabled` / `--border-subtle` |
| `--el-color-success` / `-warning` / `-danger`（含 `light-3/5/7/8/9`、`dark-2`） | 对应语义色，用 `color-mix` 生成，写法同 primary |
| `--el-color-info` | `--text-secondary` |
| `--el-border-radius-base` / `-small` / `-round` | `--radius-sm` / `--radius-xs` / `--radius-pill` |
| `--el-font-size-base` / `-small` / `-extra-small` | `--fs-sm` / `--fs-xs` / `--fs-xs` |
| `--el-font-family` | `--font-ui` |
| `--el-component-size` / `-small` | `32px` / `28px` |
| `--el-box-shadow-light` / `--el-box-shadow` | `--shadow-pop` / `--shadow-overlay` |

- `.el-button--primary`：`--el-button-bg-color`、`--el-button-border-color` 改用 `--primary-strong`；hover/active 用 `--primary-strong-hover`；文字色用 `--on-primary`（避免暗色 `#f28a3c` + 白字对比度仅 ~2.5:1）。

### 4.3 标题栏颜色同步
- `frontend/src/stores/theme.ts` 的 `syncTitleBarOverlay` 改为读取 `--bg-app`（原 L42 读 `--surface`），同步修改 `theme.test.ts` 的断言。
- `desktop/main.js`：将暗色初始背景和 `titleBarOverlay.color` 从 `#101012` 改为 `#0f0f11`（核实涉及位置：`L162` 闪屏、`L414` 主窗体 `backgroundColor`、`L417` `titleBarOverlay.color`、`L472` 暗色回退底色；**overlay `height: 36` 在 B2 再改**）。

### 4.4 对比度测试
新增 `frontend/src/styles/tokens.contrast.test.ts`：解析 `tokens.css` 中亮暗两套主题块里的十六进制取值，计算 WCAG 对比度并断言：

| 前景 | 背景 | 要求 |
|---|---|---|
| `--text` | `--surface`、`--bg-app` | ≥ 7 |
| `--text-secondary` | `--surface`、`--surface-2`、`--bg-app` | ≥ 4.5 |
| `--text-tertiary` | `--surface` | ≥ 3 |
| `--primary` | `--surface`、`--bg-app` | ≥ 4.5 |
| `--on-primary` | `--primary-strong` | ≥ 4.5 |

### B1 验收清单
- [ ] 三项门禁全绿；`responsive.spec.ts` 断言**未经修改**即通过。
- [ ] 守卫测试：基线不升；被改动文件计数下降且已同步下调基线。
- [ ] `tokens.contrast.test.ts` 两套主题全部通过。
- [ ] 截图 V1–V13（两套主题）：外壳比内容区暗；暗色无泥棕色块；V6/V8 中 EP 控件与自写控件底色/边框统一；浅色无白字落浅底或消失的边框。
- [ ] 打包态/实机 Electron：系统窗口按钮区与标题栏同色，无色差。

---

## 5. B2–B4 冻结设计、范围与验收标准

> [!NOTE]
> **分批展开原则**：B1 会改变大量样式与行号，因此 B2–B4 在此处锁定**冻结设计、文件范围、测试迁移契约与验收清单**；每完成上一批并验收通过后，再由主规划方基于最新代码展开当批的行级执行任务单。

---

### 5.1 B2：外壳 + 侧栏

#### 线框结构
```text
┌ 标题栏 40px（可拖动，最右留 140px 给系统窗口按钮）──────────────────────┐
│ ☾ Lunar Gold  ⟨收起⟩ │  workspace-name / 当前会话标题…     │ ▤ ☀ │ — □ × │
├──────────────────┬──────────────────────────────────────────────────────┤
│ ＋ 新建任务       │ ╭──────────────────────────────────────────────────╮ │
│ 🔍 搜索…          │ │                                                  │ │
│                  │ │        内容面板（--surface，圆角 --radius-lg）     │ │
│ 工作区        ＋  │ │        与外壳及右侧工作台间隔 8px，细边 subtle     │ │
│ ▾ project-a      │ │                                                  │ │
│  ▍当前会话…  15h │ │                                                  │ │
│   历史会话    2d │ │                                                  │ │
│ ▸ project-b      │ │                                                  │ │
│                  │ ╰──────────────────────────────────────────────────╯ │
│ ⚙ 设置            │                                                      │
└──────────────────┴──────────────────────────────────────────────────────┘
```

#### 冻结设计
- **标题栏 40px**：
  - `desktop/main.js` 中 `titleBarOverlay` 高度从 `36` 改为 `40`（`L72` `setTitleBarOverlay` 及 `L417` 初始化处两处同步）。
  - `tokens.css` 新增 `--titlebar-height: 40px`（替代旧 `--header-height: 46px`）；`.app` 的 `padding-top` 引用它。
  - 删除 `.topbar`；原顶栏右侧按钮移入标题栏（显式设 `-webkit-app-region: no-drag`），中间放面包屑「工作区 / 会话标题」（可拖动窗口），最右留 `140px` 给系统窗口按钮。
- **浮起内容面板**：
  - `.main` 和 `.workbench` 均做成浮起面板（`--surface`、`--radius-lg`、`--border-subtle`），与外壳、彼此之间、底部均间隔 `8px`。
  - 删除 `style.css` 中 `L110`/`L117`/`L138` 旧「同色留白、不画竖线」注释，以及 `.dock-resizer` 上「贯穿顶栏」的处理注释。
- **侧栏重构**：
  - 顶部主操作：「＋ 新建任务」（default 风格按钮）→ 常驻搜索框 → 分组标题「工作区 ＋」。
  - 去掉「对话」导航项（点会话或新建任务即进入 `/chat`）；「设置」固定在侧栏底部。
  - 工作区行只加粗、不填主色；会话行选中态 = `--surface-active` + 左侧 `2px --primary` 指示条；时间使用 `--text-tertiary`、`12px`、`font-variant-numeric: tabular-nums`。
  - 行内操作统一收进右侧 hover 出现的 `⋯` 菜单，**删除只放在菜单里，不再常驻行内**。**不新增快捷键。**
- **收起态 56px 图标轨**：新建任务 / 搜索 / 任务 / 文件（预留或 B3 接入）/ 设置。

#### 预期涉及文件与测试迁移
- **源码**：`desktop/main.js`（仅 2 处 overlay 高度）、`frontend/src/styles/tokens.css`、`frontend/src/styles/style.css`、`frontend/src/layouts/AppLayout.vue`。
- **测试迁移**：`frontend/e2e/responsive.spec.ts`（原 L107–L145 依赖 `.topbar` 与 `4px` 间距的断言改写为「工作台面板顶部与对话面板顶部对齐、间距 `8px`」；其余窄屏/900px 折叠/无横向溢出断言语义不变）；同步检查 `composer.spec.ts` / `desktop-sse.spec.ts` 是否引用旧 `.topbar` 选择器。

#### B2 验收清单
- [ ] 三项门禁全绿；`styleGuard` 计数只降不升（并下调 `AppLayout.vue` / `style.css` 基线）。
- [ ] 截图 V1–V6（暗/浅）：顶部单层 40px 标题栏，无双顶栏；内容区与工作台均为圆角浮起面板、间隔 8px；侧栏无「对话」项、「设置」在底部、删除操作不常驻。
- [ ] V4（900×700）：56px 收起轨图标齐整、无横向溢出。
- [ ] 打包态/实机 Electron 截图：40px 标题栏与 Windows 右上角最小化/最大化/关闭按钮垂直居中对齐，拖动区域与按钮点击互不冲突。

---

### 5.2 B3：资源管理器并入侧栏（删除浮窗）

#### 冻结设计
- **删除浮窗与重复编辑器**：
  - 删除 `ProjectExplorerDialog.vue`、`ProjectExplorerPanel.vue`、`ProjectExplorerPanel.test.ts`，以及标题栏上的旧资源管理器按钮。
- **侧栏「任务 \| 文件」切换**：
  - 侧栏顶部加入「任务 \| 文件」分段切换；「文件」视图直接承载 `WorkspaceFileTree.vue`。
  - 单击文件 → 调用 `chat.openFile(path)` 并切到 `/chat` 路由（在右侧工作台文件 tab 打开，全站只保留这一套编辑器）。
  - 文件树顶部工具栏去掉路径原文，路径放入 tooltip（点击仍可打开工作区设置）；行高 `24px`；文件大小只放在 tooltip 中。
- **定向简报迁移**：
  - 新增 `frontend/src/stores/brief.ts`，接管 `cardId` 与生命周期：生成新简报、点击「结束」、切换工作区时 `release`（后端 TTL 兜底）。
  - 入口 1：文件/目录右键菜单「生成简报」（直接以该路径为目标，取代原「上箭头填路径」）。
  - 入口 2：文件树工具栏的 `✦` 按钮，弹出小浮层，支持输入路径或 `https` 链接。
  - 追问条：当右侧工作台当前打开的文件就是简报的 `filePath` 时，在文件 tab 顶部展示「追问输入框 + 追问 + 结束」。

#### 预期涉及文件与测试迁移
- **源码**：删除 `ProjectExplorerDialog.vue` / `ProjectExplorerPanel.vue`；新增 `frontend/src/stores/brief.ts`（及追问条轻量组件）；修改 `AppLayout.vue`、`WorkspaceFileTree.vue`、`WorkbenchDock.vue`。
- **测试迁移**：
  - 删除 `ProjectExplorerPanel.test.ts`，把其原有 **4 个核心行为**（指定路径目标、生成后交给工作台打开、追问后重新读取、结束时释放）完整迁移至 `frontend/src/stores/brief.test.ts` 与追问条组件测试，**4 个行为覆盖零丢失**。
  - `e2e/visual-baseline.spec.ts` 中 V5 同步改为截取侧栏「文件」视图（含展开多级目录与右键/简报入口）。

#### B3 验收清单
- [ ] 三项门禁全绿；`styleGuard` 只降不升（新增文件 `brief.ts` / 新组件基线为 0）。
- [ ] 原 `ProjectExplorerPanel` 的 4 个简报行为均在新单测中保持绿灯覆盖。
- [ ] 全仓 grep 不再有 `ProjectExplorerDialog` / `ProjectExplorerPanel` 残留引用。
- [ ] 截图 V2、V5（暗/浅）：侧栏「任务 \| 文件」切换清晰；文件树行高 24px、无文件大小噪音；单击文件正常在右侧工作台打开；简报追问条仅在命中简报文件时显示。

---

### 5.3 B4：设置页重设计（建议拆为 B4a / B4b 两批）

#### 冻结设计
- **侧栏接管导航**：
  - `route.name === 'settings'` 时，左侧侧栏内容切换为「← 返回对话」+ 当前模式可见的分类列表（桌面态 7 项：`chat` / `models` / `rules` / `mcp` / `lsp` / `appearance` / `about`）。
  - 当前 tab 通过 URL `?tab=` 同步，侧栏与 `SettingsView.vue` 共用同一路由状态；去掉设置页内旧的横向 `.settings-nav`（及其复用 `.nav-item` 造成的样式耦合）。
- **内容区统一规范**：
  - 内容面板内表单区最大宽度 `720px`，靠左对齐，内边距 `32px`。
  - **每页只保留 1 个页面标题**（删除顶层 `h1「设置」` 与面板内重复的 `h2`）。
  - 简单设置项采用两栏行布局：左侧标签 + 一行说明，右侧控件（宽度 ≥ `240px`）。
  - 列表类内容（API Key、MCP、LSP）改用分隔线列表，禁止卡片套卡片（带边框容器最多嵌套 1 层）。
  - 短字段限宽（如服务商、别名、端口）；长说明收敛为单行或放入 `?` tooltip。
- **Agent 指令页（`RulesPanel.vue`）**：
  - 左侧文件列表 `200px` + 右侧编辑器，外层仅保留 1 层边框；列表选中态改用 `--surface-active` 中性高亮（不再整块实心橙填充）；按钮仅「保存」为 `primary`，「删除」用 `text` 风格的 `danger` 按钮。
- **拆分批次**：
  - **B4a（框架 + 基础设置）**：侧栏设置态切换 + `SettingsView.vue` 壳 + 对话默认（`chat`）+ 模型服务（`KeysView.vue`）+ 外观（`appearance`）+ 应用信息（`about`）。
  - **B4b（扩展与指令面板）**：Agent 指令（`RulesPanel.vue` / `RulesFileEditor.vue`）+ 扩展工具（`McpServersPanel.vue`）+ 语言服务（`LspServersPanel.vue`）。

#### 预期涉及文件与测试迁移
- **B4a 源码**：`AppLayout.vue`、`SettingsView.vue`、`KeysView.vue`。
- **B4b 源码**：`RulesPanel.vue`、`RulesFileEditor.vue`、`McpServersPanel.vue`、`LspServersPanel.vue`。
- **测试迁移**：
  - `frontend/e2e/diagnostics.spec.ts` L40 的 `.settings-nav` 选择器迁移到侧栏设置分类导航。
  - 核对 `frontend/e2e/reasoning-effort.spec.ts`（访问 `/settings` 操作「默认工作权限」卡片）与 `ChatMessage.vue` 跳转 `/settings?tab=models` 在新导航下全部通过。

#### B4 验收清单（4a / 4b 分别验收）
- [ ] 三项门禁全绿；`styleGuard` 只降不升（被改动的设置页与子面板计数显著下降并更新基线）。
- [ ] `diagnostics.spec.ts`、`reasoning-effort.spec.ts`、配置失败跳转 `?tab=models` 全部绿灯。
- [ ] 截图 V7–V13（暗/浅）：无重复标题；无框套框（边框嵌套 ≤ 1 层）；`global.md` 等列表选中态不再大面积实心橙填充；短字段已限宽；每个页面最多 1 个实心橙主按钮；暗/浅两套对比度清晰。

---

## 6. B5 后续规划与待验证遗留项（下一期，不在本次 B0–B4 范围内）

1. **B5 视觉跟进范围**：`ChatView.vue` 对话区与输入栏、`WorkbenchDock.vue` 审批/变更/执行细节样式、弹窗对话框统一对齐新设计语言（保留 `DESIGN.md` 中既有 720px 可拖拽正文、待审查抽屉、思考链汇总约束）。
2. **待验证观察项（来自前期截图诊断）**：空会话状态下输入框曾被挤窄并停在左侧中部、未与中间 hero 对齐。**不在 B0–B4 顺手乱改**，先在 B0 的 V1 截图里确认是否稳定复现，若复现则单独提一张小修单定位原因。

---

## 7. 执行与验收协作节奏（给你的操作速查）

1. **开干前（1 分钟）**：让 TRAE 先提交当前工作区的 8 个 Prompt Token 瘦身文件 + `2026-12-28-prompt-token-overhead-optimization.md`，然后新建分支 `feat/ui-redesign`。
2. **每批固定循环（B0 → B1 → B2 → B3 → B4a → B4b）**：
   - 把**本批章节** + **§1 通用规则**发给 TRAE 执行；
   - TRAE 按 §1 第 7 条贴回交付回执 + 截图目录；
   - 把回执和关键截图（暗色 + 浅色）丢给我（或 Claude）按当批验收清单逐项过一遍；
   - 验收通过 → TRAE 更新 `HANDOFF.md` / `docs/worklog.md` 并打一个**单批 commit** → 再展开并启动下一批。
3. **绝对禁止**：把两个批次混在一次未提交改动里做，或没跑完 `build + vitest + playwright + 截图` 就宣布完成。
