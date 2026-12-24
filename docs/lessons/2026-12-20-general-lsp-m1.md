# M1 通用 LSP（本地核心 + 内置受控目录 + 设置页管理）

> 日期：2026-12-20。关联：[通用 coding agent 规划](../plans/2026-12-20-general-coding-agent-plan.md)、[HANDOFF](../../HANDOFF.md)。

## 1. 方案演变与最终定稿

- 曾尝试“用户自行在 MCP 设置接入现成 LSP MCP server（如 `@treedy/lsp-mcp`）”路线并回退了原生 LSP 实现；验证结论是该服务注册 125 个工具、不消费 MCP Roots、需用户手动配置与 npx 下载，且内置 `find_references` / `repo_map` / 诊断无法受益。
- **最终定稿（A + B）**：
  - 架构 A：本地 LSP 核心。外部语言服务器进程直连 stdio JSON-RPC，常驻复用、多工作区/多语言隔离、LRU、超时/崩溃恢复；支持 `documentSymbol` / `definition` / `references` / `publishDiagnostics`。**不把 MCP 作为 LSP 传输**。LSP 始终为可选增强，不可用时降级到搜索、Java AST、轻量索引并简短说明。
  - 分发 B：内置受控语言服务器目录 + 自动探测 PATH/常见目录/项目本地 + 缺失时按需下载到应用数据目录（固定版本、固定 SHA-256、后台进度、可取消/卸载）；不做插件市场。
- MCP 路线保留成果：工作区 Root 注入（`McpToolBridge` / `McpServerRuntime` / `StdioMcpClientFactory` 的 roots 能力）、system【当前工作区】绝对路径与 `tool-mcp` 工作区提示，继续服务其他 MCP 工具。

## 2. 实现内容

| 模块 | 文件 | 说明 |
|---|---|---|
| 本地 LSP 核心 | `src/main/java/com/capsule/agentkey/lsp/*` | `JsonRpcConnection`（Content-Length 帧/读写锁/超时/反向请求）、`LspConnection`（进程启动、initialize/initialized、文档同步、诊断等待、符号/定义/引用、归一化路径 key）、`LspServerManager`（按 root+server+command 常驻复用、并发同 key 去重、LRU 淘汰关闭、错误记录）、`LspSemanticService`（工具/诊断/RepoMap 语义入口、冷启动引用重试、缓存） |
| 目录/探测/安装 | `LspServerCatalog`、`LspServerDetector`、`LspSettingsStore`、`LspInstallerService`、`LspServerStatusService` | 5 个内置语言；解析优先级：自定义命令 → 应用数据目录 → 项目本地 `node_modules` → PATH/常见目录；npm 类固定版本+固定包 SHA-256 校验后本地 `npm install --ignore-scripts --omit=dev`；staging 切换、失败回滚、进度/取消/卸载 |
| 设置 API | `controller/LspSettingsController.java` | `/api/settings/lsp`：状态、重新探测、启停、自定义 command/args/extensions、安装/任务查询/取消、卸载；`@RequiresCapability(Capability.LSP)` |
| 工具/诊断接入 | `CodeReferenceService`、`FindReferencesTool`、`RepoMapService`、`DiagnosticsService`、`DiagnosticsProvider`、`LspDiagnosticsProvider` | `find_references` LSP 优先并显式 `note` 降级；`repo_map` 优先 `documentSymbol`（mtime+size 缓存、条数/字符预算、降级 footer）；`agent.diagnostics.provider` 默认 `auto`（LSP 优先，Java 无服务器/失败回退 javac，其余 unavailable；保留旧单命令模式兼容） |
| 前端管理页 | `api/lsp.ts`、`components/LspServersPanel.vue`、`SettingsView.vue` | 设置新增“语言服务”页签（仅 `Capability.LSP`）：状态/版本/路径/来源/命令、启停、安装/更新进度与取消、卸载确认、重新探测、自定义命令/参数/扩展名覆盖 |
| 配置 | `application.yml`、`application-desktop.yml`、`AgentDiagnosticsProperties` | 新增 `agent.lsp` 配置块；桌面安装目录默认 `<desktop-data>/lsp`，其余 `${user.home}/.lunargold/lsp`；`agent.diagnostics.provider=auto` |

## 3. 内置目录与安装策略

- TS/JS：npm `typescript-language-server@6.1.0`（SHA-256 `7e32f3958f4ce9f6e5d7169dd091602456896d2768a62a32b5abc62ea51767b0`）+ `typescript@6.0.3`（SHA-256 `33cd0ee1beaa8c9e9d15a9da836c62ddea4c34a42d7c2d349dbc80d94165d22a`），args `--stdio`，入口 `typescript-language-server/lib/cli.mjs`。
- Python：npm `pyright@1.1.414`（SHA-256 `bf5f473f6167c0d14175492c3263d783b4489a6956e1c06c18e15228e3a3fa42`），入口 `pyright/langserver.index.js`。
- Java（`jdtls`）、Go（`gopls`）、Rust（`rust-analyzer`）：手动类别，只自动探测 PATH/常见目录或使用自定义命令，不伪造下载地址与哈希；缺失时给出官方安装提示。
- 安装校验：registry 元信息要求同 host、tarball 仅允许同 registry host（非 https 仅 registry 为 http 时）；下载流式写盘+进度+取消；对下载 tarball 计算 SHA-256 与固定值比对（缺失哈希直接拒绝）；npm 只装本地已校验 tarball，`--no-audit --no-fund --ignore-scripts --omit=dev`；入口不存在拒绝切换；旧目录备份，切换失败回滚；`uninstall` 在任务运行中拒绝。

## 4. 验证与证据

### 4.1 离线测试（不依赖网络）

- `src/test/java/com/capsule/agentkey/lsp/FakeLspServer.java`：真实子进程 fake LSP（JSON-RPC 帧、反向请求、延迟/失败/崩溃/挂起/空引用等开关）。
- `LspCoreTest` 14 例全部通过：初始化与常驻复用、多工作区、多语言路由、LRU 淘汰并校验旧进程退出、崩溃恢复、挂起超时恢复、反向请求与未知方法、诊断等待与 didChange、诊断超时不可用、`find_references` LSP 优先/空结果降级/无服务器降级、`repo_map` 优先与 footer、诊断 provider 与 auto 降级 javac（含 LSP 初始化失败回退）、设置持久化/覆盖、SHA-256 与 integrity 校验、安装器拒绝校验失败并清理、下载中取消返回 CANCELLED。
- 定向回归：`DiagnosticsServiceTest`、`LspDiagnosticsProviderTest`、`CodeReferenceServiceTest`、`RepoMapServiceTest`、`ReActDiagnosticsIntegrationTest` 等通过；前端 `npx vue-tsc --noEmit` 与 `npm run build` 通过。

### 4.2 真实服务器验证（`mvn -q -Dtest=LspRealServerLiveTest -Dlsp.live=true test`）

通过 `LspInstallerService` 真实安装到临时数据目录后验证：

- TypeScript：安装 SUCCEEDED（进度 100%，约 22–28s）；检测 INSTALLED，命令指向内置 Node + 安装目录 `cli.mjs --stdio`；冷启动+跨文件 references 1686ms（`math.ts:1:17`、`use.ts:1:10/2:30/3:30`）；诊断 1 条 ERROR（`src/use.ts:3:34 Argument of type 'string' is not assignable to parameter of type 'number'.`）；definition `math.ts:1:17`；documentSymbol `add`；`find_references` engine=lsp 声明 1/引用 3；`repo_map` 含 `add()` 且无降级 footer；诊断 provider 1 条 ERROR。
- Python：安装 SUCCEEDED（进度 100%，约 80s）；检测 INSTALLED；冷启动+诊断 998ms（2 条 error，line 4）；references（line 1/4）与 documentSymbol（greet/name/value）通过；同时 2 个常驻连接（`activeConnectionCount=2`）。

### 4.3 浏览器实测（`http://localhost:5173/settings?tab=lsp`）

- 安装 TypeScript：显示“准备安装（0%）”进度与开始/完成 toast，约 28s 后变为“已安装 v6.1.0”，命令完整显示。
- 启停开关：关闭显示“已停用”并 toast，开启恢复“已安装 v6.1.0”。
- 自定义命令：Java 输入 `not-exist-lsp` 保存 → 显示“运行异常 + 自定义命令 + 自定义命令不存在或不可执行”；清除自定义配置后恢复“未安装”。
- 重新探测：POST 返回 200，状态保持完好。
- 卸载：确认框 → toast“已卸载 TypeScript / JavaScript” → 回到“未安装”，卸载图标消失。
- 窄视口（~760px）卡片改为 `flex-wrap` 后按钮换行右对齐、状态 pill 不竖排。

## 5. 真实踩坑与处理

1. **Windows URI 归一化**：`publishDiagnostics` 回传 URI 与等待键存在盘符大小写/转义差异，导致 TS 诊断等待 90s 超时。修复：`LspConnection` 的文档与诊断统一用归一化路径 key（Windows 小写 + `keyFromUri` 解析 file URI）。
2. **tsserver 冷启动引用竞态**：首次 `references` 在项目后台索引完成前只返回当前文件。修复：`LspSemanticService.referencesAt` 在连接建立 <5s 且结果全在查询文件时，最多重试 2 次×700ms，直到出现跨文件位置。
3. **开发沙箱目录权限**：后端运行在受限写目录下，默认 `C:\Users\16680\.lunargold\lsp` 创建失败（错误仅显示路径）。修复：`application-desktop.yml` 将桌面端默认安装目录设为 `<desktop-data>/lsp`，非桌面回退 `${user.home}/.lunargold/lsp`；可用 `AGENT_LSP_DATA_DIR` 覆盖。
4. **npm 安装细节**：使用内置 Node v22 运行 `npm-cli.js`，本地 tarball 安装并加 `--ignore-scripts`；npm 元信息与包 SHA-256 均由实测核对后固定，不伪造。
5. **UI 窄视口**：面板初始在 760px 下标题/状态/按钮相互挤压；通过去重标题、`flex-wrap`、`min-width:0`、`white-space:nowrap` 状态 pill、长路径 `overflow-wrap:anywhere` 修复。

## 6. 限制与后续

- 诊断仅实现 `publishDiagnostics`，pull diagnostics（`textDocument/diagnostic`）未实现。
- Java/Go/Rust 不提供自动下载（无可靠固定官方二进制直链），依赖自动探测或用户自定义命令；缺失时提示安装方式。
- 目录外语言可通过自定义扩展名覆盖 + 内置语言 ID 回退（rb/cs/kt/php/c/cpp/vue/swift 等）接入已有语言服务器。
- 下一步按规划进入 M2（执行环境与验证体系泛化，P0-3）。
