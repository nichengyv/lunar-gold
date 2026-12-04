# Agent 指令文件化（已完成）

> 更新日期：2026-12-04。状态：批次 1–7 已全部实现并验证（见文末进度表）。
> 关联文档：[README](README.md)、[architecture/01-agent-runtime.md](architecture/01-agent-runtime.md)、[decisions-remediation-and-positioning.md](decisions-remediation-and-positioning.md)。

## 背景与目标

现状：Agent 指令全部存 DB，设置页用「全局/项目/会话」三层分组 + 原生 `prompt()` 弹窗逐条编辑；项目级仓库指令文件由 `WorkspaceInstructionLoader` 读取 AGENTS.md / CLAUDE.md / .cursorrules / copilot-instructions.md **全部合并**注入。

目标（对标 Trae / Claude Code / Cursor 的规则体系）：

1. 用户可见的规则落成**文件**：全局规则放 `<数据目录>/rules/` 目录（可多份 md），项目规则放各工作区，相互独立、可用任意编辑器维护；
2. 仓库已有的 AGENTS.md / CLAUDE.md 直接兼容，与自有文件**择一生效，不合并**（防重复注入）；
3. DB 里用户自建的三层规则一次性迁移到文件，内置 7 条规则并入系统提示词（不再作为可开关的 DB 规则），SESSION 会话规则保留在 DB；
4. 设置页「Agent 指令」tab 极简化为：全局规则多文件列表 + 选中编辑、项目规则**只读**位置展示；会话规则改走聊天输入框 `/rules` 斜杠命令。

## 最终决策（已与产品确认）

| 决策点 | 结论 |
|---|---|
| 内置规则 | **并入系统提示词**：删掉 DB 种子与开关 UI；「当前项目技术栈」删除（层级错误，属项目级），其余 4 条风格规则 + 「先读后改」写进 `classpath:prompts/` 固定文本 |
| 项目规则来源 | 适应用户已有格式，全部识别并拼接：`.lunargold/rules/*.md` → `.cursor/rules/**/*.mdc|*.md` → `.cursorrules` → `AGENTS.md` → `CLAUDE.md` → `.github/copilot-instructions.md`；内容重复的文件只注入一次 |
| 全局规则存储 | `<app.desktop.data-dir>/rules/` 下任意多份 md；注入按文件名排序拼接；首次使用自动建 `global.md` 模板；删光后全局规则不注入（UI 提示）；文件名白名单校验防路径穿越 |
| 项目规则存储 | `<workspace>/.lunargold/rules/` 下任意多份 md，设置页与全局规则同一套「文件列表 + 选中编辑 + 新建/删除」；删光后回落到仓库自带文件 |
| 注入顺序 | 系统提示词（含内置风格规则）→ 全局规则文件（多份拼接）→ 项目文件 → 会话规则(DB)；后者覆盖前者 |
| DB 数据处理 | GLOBAL 用户规则 → 全局文件（启动时一次性）；PROJECT → 各工作区 `.lunargold/rules.md`（打开工作区时懒迁移）；SESSION 留 DB 不迁；内置种子由 Flyway `V34` 删除（仅 GLOBAL，SESSION 的 builtin 记忆规则保留）；导出成功才标 `migrated`；DB 数据不物理删（回滚保险） |
| 避免双轨 | 已迁移（`migrated=true`）的用户规则不再从 DB 注入；文件不存在/导出失败时回落 DB 注入 |
| 文件监听 | 首版不做；注入侧每轮构建 system prompt 时读文件（IO 毫秒级，外部改动即时生效） |
| 会话规则入口 | 聊天输入框 `/rules` 斜杠命令，弹窗管理 DB SESSION 规则 |
| 每条规则的开关 | **不做** frontmatter 开关——要停用就删文件或注释掉对应内容 |


已知取舍：多用户 Web 部署下 `global.md` 是机器级共享文件，与多租户语义冲突；桌面单用户（产品定位）不受影响，Web 模式的用户级规则仍走 DB 回落。

## 规则来源与注入顺序

每轮构建 system prompt（`ReActAgentService.buildMessages`）按以下顺序拼接，后注入者可覆盖前者：

| 顺序 | 来源 | 存储 | 开关 |
|---|---|---|---|
| 0 | 系统提示词（含内置风格规则） | `classpath:prompts/`（coding / qa） | 随提示词版本，用户不可编辑 |
| 1 | 全局规则 | `<data-dir>/rules/*.md`，按文件名排序拼接，总量 20k 字符截断 | 删文件 / 注释内容 |
| 1b | DB 用户 GLOBAL 回落 | 仅 `migrated=false` 且 enabled | 随迁移消失 |
| 2 | 项目规则 | 上述全部来源按优先级拼接（同名内容去重） | 删文件 / 注释内容 |
| 2b | DB 用户 PROJECT 回落 | 仅 `migrated=false` 且 enabled | 随迁移消失 |
| 3 | 会话规则 | DB SESSION（`/rules` 管理） | `/rules` 弹窗开关 |

之后仍是既有骨架（场景提示词、项目自定义要求、工作权限、RAG 上下文等），顺序不变。

## 文件发现与格式

- 全局规则：`rules/` 目录下**单层** md 文件，文件名白名单（`^[\p{IsHan}A-Za-z0-9._()\- ]{1,64}\.md$`）防路径穿越；单文件 256KB、注入总量 20k 字符上限，超长截断并标注。
- 项目规则：不要求用户按我们的命名建文件，工作区里已有的常见规则格式全部识别——
  `.lunargold/rules/*.md`（自有，单层）→ `.cursor/rules/**/*.mdc|*.md`（Cursor，支持子目录，最多 4 层）→
  `.cursorrules` → `AGENTS.md` → `CLAUDE.md` → `.github/copilot-instructions.md`。
  全部按优先级拼接注入，内容完全相同的文件只注入一次；单文件 8000 字符、总量 20k 字符上限，超长截断并标注。
- 不读取嵌套子目录里的 AGENTS.md（只读工作区根目录）；Cursor 规则的 frontmatter（globs / alwaysApply）
  暂不参与条件生效，找到即注入。
- 规则文件本身不递归、不跟随符号链接、路径必须落在工作区内。
- `.lunargold/rules.md` 是纯 Markdown 自由文本；`@文件` 引用语法随二批检测提示一起设计。

## 后端改动

- `WorkspaceInstructionLoader`：`ruleFiles()` 按优先级发现工作区全部规则文件（自有目录 / Cursor 目录 / .cursorrules / AGENTS.md / CLAUDE.md / copilot-instructions），`load()` 拼接注入并做内容去重、单文件与总量截断。
- `AgentRulesFileService`：
  - `listGlobalFiles()` / `readGlobalFile(name)` / `writeGlobalFile(name, content)` / `deleteGlobalFile(name)`：全局多文件读写，临时文件 + `ATOMIC_MOVE`；首次使用（`rules/` 目录不存在）自动建 `global.md` 模板，目录存在但为空不重建；
  - `readGlobalQuietly()`：注入侧按文件名排序拼接全部 md，异常降级为空串；
  - `readProjectRules(workspacePath)`：列出工作区全部可识别规则文件 `{workspacePath, files}`，name 为相对路径；
  - `writeProjectFile(workspacePath, relativePath, content)` / `deleteProjectFile(workspacePath, relativePath)`：只放行 `.lunargold/rules/*.md`、`.cursor/rules/**/*.md|*.mdc`、`.cursorrules`、`AGENTS.md`、`CLAUDE.md`、`.github/copilot-instructions.md`，其余路径拒绝；
  - `migrateGlobalIfNeeded()`（ApplicationRunner，启动时）：取全部 `scope=GLOBAL && builtin=false && migrated=false` 的规则追加到 `global.md` 后标记；enabled=false 的规则导出为注释块；
  - `migrateProjectRulesIfNeeded(workspacePath, projectId)`：构建注入时发现有未迁移 PROJECT 规则且工作区可用才导出到 `.lunargold/rules/migrated.md`（追加，不覆盖已有内容）。
- `AgentRule` 实体加 `migrated` 布尔列；Flyway `V33__add_agent_rule_migrated.sql`、`V34__delete_builtin_global_rules.sql`（删除 GLOBAL 的 builtin 行，保留 SESSION 记忆规则）。
- `AgentRuleController`：
  - `GET /api/agent/rules/global-files` → 文件列表 `[{name, path, content, chars}]`（首次自动建模板）；
  - `PUT /api/agent/rules/global-files` → `{name, content}` 新建/保存，超限（256KB）拒绝；
  - `DELETE /api/agent/rules/global-files?name=` → 删除单份文件；
  - `GET /api/agent/rules/project-files?projectId=` → `{workspacePath, dir, files, fallback}`；
  - `PUT /api/agent/rules/project-files` → `{projectId, name, content}`；`DELETE /api/agent/rules/project-files?projectId=&name=`；
  - 去掉 builtin 分支。
- `buildMessages` 注入接线：全局规则拼接内容 → 项目规则（多文件或回退）→ DB 回落 → 会话规则；不加额外查询。
- 内置规则并入提示词：`prompts/coding/system-v2.md` 新增【编码与文档规范】段（命名/常量/Javadoc/单测/中英混排），`prompts/qa/system-v1.md` 补语言要求，`prompts/index.json` 同步 SHA-256。

## 前端改动

- 设置页 rules tab（`RulesPanel.vue` + 共用 `RulesFileEditor.vue`）：
  - 「全局规则」与「项目规则」共用同一个编辑器组件（`RulesFileEditor.vue`）：左侧文件列表（名称 + 字符数，单击选中编辑、双击资源管理器打开）+ 右侧路径/复制/打开 + 编辑区 + 保存/删除；新建走 `ElMessageBox.prompt`，同名文件直接选中；
  - 编辑区复用与工作台同源的 CodeMirror（`MarkdownCodeEditor.vue`：Markdown 高亮、行号、查找、深浅色主题跟随），不使用 textarea；
  - 项目规则块天然列出用户已有的 Cursor / AGENTS / Copilot 规则（相对路径），可直接编辑保存；新建仍落在 `.lunargold/rules/`，不污染仓库约定；
  - 页面上不再有任何注入顺序 / 优先级说明文字。
- 桌面壳：`preload.js` 暴露 `lunarFiles.revealPath(path)`；`main.js` 的 `files:reveal` 放宽为「路径真实存在即可」（文件则目录中选中，目录则直接打开）——全局规则在数据目录、项目规则在工作区任意盘符，不能再按数据目录白名单限制；网页模式隐藏「打开」按钮。
- 聊天页（批次 3）：`SLASH_COMMANDS` 加 `/rules`，打开新组件 `SessionRulesDialog.vue`（SESSION 规则的增删 + 开关，走现有 agent API）。


## 迁移安全

- 导出失败（磁盘不可写等）不标 `migrated`，DB 注入继续生效，下次启动/下轮重试；
- 导出成功才标 `migrated=true`；DB 数据保留不删，回滚 = 删文件 + 把列置回 false；
- 会话中已停用的规则：GLOBAL/PROJECT 导出为注释块（内容不丢，取消注释即恢复）；SESSION 停用规则留 DB。

## 批次划分

| 批次 | 内容 | 验收 |
|---|---|---|
| 1 | 设置页 tab 瘦身（内置开关列表 + 全局文件编辑区 + 桌面壳打开按钮） | vue-tsc 通过；手工验证路径显示/保存/重读；相关前端测试 |
| 2 | 后端三文件择一发现 + 注入接线 + V33 + 启动/懒迁移 + 三个新接口 + 项目来源卡片 | `WorkspaceInstructionLoaderTest` 更新、`AgentRulesFileServiceTest` 新增；mvn 相关测试通过；实测 system prompt 顺序 |
| 3 | `/rules` 斜杠命令 + SessionRulesDialog | 手工验证增删/开关/注入 |
| 4 | 项目规则可编辑（已回退为只读入口，见批次 5） | vue-tsc + 前后端测试 |
| 5 | tab 极简化：内置规则并入系统提示词、项目规则只读、全局规则多文件 | 前端 7 + 后端 22 相关测试；浏览器验收 |
| 6 | 项目规则改成与全局同款多文件（`.lunargold/rules/`）+ 删掉所有注入顺序/优先级说明文案 | 前端 8 + 后端 33 相关测试；浏览器验收 |

## 进度表

| 子项 | 状态 | 已完成内容 | 剩余 |
|---|---|---|---|
| 规格文档 | （已完成） | 本文档 | — |
| 批次 1：设置页瘦身 | （已完成） | RulesPanel 重写；AgentRuleController 统一 ApiResponse 包装（修复 unwrap 静默失败）；desktop 壳 `files:reveal` IPC + 前端 `lunarFiles` 桥；vue-tsc + 12 个前端测试过 | — |
| 批次 2：后端文件化 | （已完成） | WorkspaceInstructionLoader 三文件择一 + source()；AgentRulesFileService（读写/模板/迁移/来源发现）；AgentRule.migrated + V33；buildMessages 注入接线 + PROJECT 懒迁移 + 启动迁移 runner；13 处测试构造更新；后端 79 个相关测试过 | — |
| 批次 3：/rules 命令 | （已完成） | SessionRulesDialog 组件 + ChatView /rules 接入 | — |
| 批次 4：项目规则可编辑 | （已完成，批次 5 回退） | `readProjectRules` / `writeProjectRules` + project-file GET/PUT + 设置页编辑区；前端 6 + 后端 26 测试过，浏览器验收 PASS | 写入接口与编辑区已在批次 5 删除，改为只读入口 |
| 批次 5：tab 极简化 | （已完成） | 删内置规则种子/开关 UI/相关接口 + `V34` 清理 builtin GLOBAL；4 条风格规则并入 coding v2 / qa v1 提示词并同步哈希；全局规则改 `rules/` 多文件（列表/选中编辑/新建/删除、按文件名排序拼接、20k 截断、文件名白名单）；项目规则改只读位置展示；桌面壳 `files:reveal` 放宽为存在即打开；前端 `RulesPanel.test` 7 个、后端 `AgentRulesFileServiceTest` 22 个通过 | — |
| 批次 6：项目规则多文件化 | （已完成） | `WorkspaceInstructionLoader` 先读 `.lunargold/rules/` 多文件（排序拼接）再回退 AGENTS.md；`AgentRulesFileService` 增加项目文件增删改；接口换为 `project-files`；抽取共用 `RulesFileEditor.vue`，全局/项目同一套 UI；删除注入顺序、优先级、仓库共享等全部说明文案；前端 `RulesPanel.test` 8 个、后端 33 个相关测试通过 | — |

| 批次 7：适配用户已有规则格式 | （已完成） | 识别 `.cursor/rules/**/*.mdc|*.md`、`.cursorrules`、`.github/copilot-instructions.md`、`AGENTS.md`、`CLAUDE.md` 与自有目录，按优先级拼接并去重；设置页项目规则展示并可直接编辑这些已有文件；后端 34 / 前端 8 个相关测试通过 | — |

实测记录：批次 7 后设置页「项目规则」列出工作区内所有可识别规则文件（含 Cursor 的 `.mdc` 与 AGENTS.md），可直接编辑保存；对当前工作区实测返回 0 个规则文件，与仓库根目录确实没有任何规则文件一致。全局与项目规则均按名字排序/优先级拼接注入。

二批遗留（本版本不做）：检测到 AGENTS.md / CLAUDE.md 时的「是否引用」引导提示与 `@文件` 引用语法；多用户 Web 模式的 per-user 全局规则目录。
