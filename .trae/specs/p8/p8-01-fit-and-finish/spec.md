# P8-01 去强绑定与产品收口 - Product Requirements Document

> 状态：**待批准**。范围已与用户逐条确认（2026-11-24）：
> 不强绑工作区、删除聊天机器人提示词、coding 场景收敛工具、修复版本与应用信息、模型未配置引导。
> **空态保持现状**（金月图标 + 欢迎语），不做底部固定「验证」行，不默认打开右侧变更 tab。

## Overview

- **Summary**：让 Lunar Gold 从「一个需要用户先绑文件夹的通用聊天机器人」收口为「开箱即用的本地编程 Agent」：默认工作区落在软件数据目录，可随时改绑但不再强制；删除与产品定位冲突的聊天机器人人格提示词，统一使用 coding 提示词；模型侧不再暴露天气/时间/计算器；应用版本统一为 GitHub 已发布的 `0.1.4`，应用信息只保留「应用版本」。
- **Purpose**：当前实现存在四个直接可感知的问题——新建工作区强制选文件夹、无工作区时走「天气/新闻/100-500字」的聊天机器人人格、设置页版本显示「未知」且信息冗余、默认模型下拉为空。它们共同导致产品定位模糊、首启体验差。
- **Target Users**：桌面端本地单用户；Web 端使用者共享同一套后端行为。

## 已核实的事实（避免重复调查）

| 事实 | 位置 |
|---|---|
| 默认项目创建时不设置 `workspacePath` | `service/ProjectService.java:60-72` |
| 新建工作区弹窗把文件夹标为必填并阻断提交 | `frontend/src/layouts/AppLayout.vue:300-310`、`:883-891` |
| 桌面数据目录统一为 `app.desktop.data-dir` | `src/main/resources/application-desktop.yml:35` |
| 桌面本地用户初始化入口（`@Profile("desktop")`） | `service/desktop/LocalUserService.java:24-54` |
| 部署模式由是否激活 `desktop` profile 决定 | `service/CapabilityService.java:31-36` |
| 场景选择：无工作区 → `agent` 人格 | `service/ReActAgentService.java:935` |
| agent 提示词登记与必需段落 | `src/main/resources/prompts/index.json:3-10`、`service/PromptCatalog.java:43` |
| agent 版本配置 | `src/main/resources/application.yml:213-218` |
| 工具清单唯一出口（模型可见） | `tool/ToolRegistry.java:140-150`、`:284-297` |
| 无关工具名 | `tool/WeatherTool.java:47-48`（`get_current_weather`）、`tool/CurrentTimeTool.java:15-16`（`get_current_time`）、`tool/CalculatorTool.java:17-18`（`calculator`） |
| 应用版本仅被 `/api/meta` 使用 | `controller/MetaController.java:21-23`、`application.yml:328-329` |
| 桌面壳已发布版本 | `desktop/package.json:3`（`0.1.4`，GitHub `nichengyv/lunar-gold`） |
| 设置页版本兜底为「未知」，应用信息有 5 行 | `frontend/src/views/SettingsView.vue:336-339`、`:252-302` |
| 设置页模型下拉无值、无占位 | `SettingsView.vue:31-48`、`:424-453` |
| 聊天页模型候选只保留 available 项 | `frontend/src/views/ChatView.vue:514-525` |
| 空态结构（保持不动） | `ChatView.vue:21-24` |

## Goals

1. 首启即可用：桌面模式下默认项目自动获得 `<data-dir>/workspace`；新建工作区不再强制选文件夹。
2. 只保留一套人格：删除 agent 场景提示词与全部引用，所有对话统一走 coding 提示词。
3. 编程场景不向模型暴露天气、当前时间、计算器三个无关工具。
4. 版本号在任何入口都不显示「未知」，应用信息只剩「应用版本」，值为 `0.1.4`。
5. 设置页默认模型不再空白；聊天页在无可用模型时给出轻量配置入口。
6. 空态（金月图标 + 「您好，想和金月聊些什么」）与原视觉完全一致。

## Non-Goals

- 不新增「底部固定验证行」（用户认为视觉臃肿）。
- 不默认打开右侧变更 tab。
- 不改造空态、不新增任务列表/快捷键提示。
- 不做工作区解绑接口、不做多默认工作区、不做迁移脚本。
- 不删除天气/时间/计算器的工具实现（仅对模型隐藏，仍保留注册与 dispatch 能力，避免影响 MCP/fallback 与既有测试）。
- 不调整云端多用户路径与账号安全 tab。

## 设计决策

1. **默认工作区位置用 `app.desktop.data-dir`，而不是安装目录**：安装目录在 Program Files 下通常不可写；`<data-dir>/workspace` 与数据库同根，卸载/备份语义一致，符合「就在软件目录下」。
2. **只补默认值，不做强绑定**：仅当默认项目 `workspacePath` 为空时写入；已有用户选择绝不覆盖。新建工作区允许不选文件夹，后续可在「工作区设置」补绑。
3. **提示词单一化**：删除 `agent` 场景后，`PromptCatalog` 不再登记该场景，`ReActAgentService` 固定使用 `coding`，避免「有无工作区两套人格」。
4. **工具隐藏放在 `ToolRegistry` 出口**：`buildRankedToolCallbacks` 与 `buildToolCallbacks` 同时过滤，模型永远看不到；`dispatch` 不做拦截，保证已有会话/直接调用仍可执行。
5. **版本单一来源**：以后端 `app.version` 作为应用版本（默认 `0.1.4`），桌面壳注入的 `appVersion` 查询参数仍优先；缺失时回落 `meta.info.version`，不再出现「未知」。
6. **模型引导不新增空态元素**：只在聊天输入区底部、模型候选为空时把模型胶囊替换为「配置模型」按钮，跳转设置页。

## Functional Requirements

### FR-1 默认工作区（不强制绑定）

- 新增 `src/main/java/com/capsule/agentkey/config/DesktopWorkspaceInitializer.java`：
  - `@Component`、`@Profile("desktop")`、`implements ApplicationRunner`、`@Slf4j`。
  - 依赖 `LocalUserService`、`ProjectService`、`@Value("${app.desktop.data-dir:${user.home}/.lunargold/desktop}") String dataDir`。
  - `run(ApplicationArguments args)`：
    1. `Path workspace = Path.of(dataDir).toAbsolutePath().normalize().resolve("workspace")`；
    2. `Files.createDirectories(workspace)`；
    3. `Project p = projectService.ensureDefault(localUserService.localUserId())`；
    4. 仅当 `p.getWorkspacePath()` 为 `null`/空白时调用 `projectService.setWorkspacePath(userId, p.getId(), workspace.toString())` 并 `log.info`；
    5. 整体 `try/catch`，失败只 `log.warn`，不阻断启动。
- `frontend/src/layouts/AppLayout.vue`：
  - `:300` 去掉必填星号，label 改为「工作区文件夹（可选）」；`:310` 提示改为「留空也可以，之后可在工作区设置里再绑定」。
  - `saveWorkspace()` 删除 `wsPath` 必填校验（`:888-891`）；仅在 `wsPath` 非空时调用 `project.setWorkspacePath(...)`；成功提示按是否绑定区分（「已创建工作区「X」」/「已创建工作区「X」并绑定文件夹」）。

### FR-2 删除聊天机器人提示词

- 删除文件 `src/main/resources/prompts/agent/system-v1.md`。
- `src/main/resources/prompts/index.json` 删除 `agent-system` 条目（仅此条，`coding`/`tool-mcp`/`tool-terminal` 原样保留，sha256 不变）。
- `src/main/java/com/capsule/agentkey/service/PromptCatalog.java:43` 的 `REQUIRED_MARKERS` 删除 `"agent"` 键。
- `src/main/resources/application.yml:215-216` 删除 `agent:` 及其 `version` 配置，保留 `coding`/`tool-*`。
- `src/main/java/com/capsule/agentkey/service/ReActAgentService.java:935` 改为固定 `String promptScenario = "coding";`，删除无工作区分支；同步更新该行上方注释（不再描述双场景）。
- 测试资源 `src/test/resources/prompts-test/*` 与 `PromptCatalogTest` 保持不动（其使用独立测试索引，不依赖生产 agent 条目）。

### FR-3 编程场景工具收敛

- `src/main/java/com/capsule/agentkey/tool/ToolRegistry.java`：
  - 新增常量 `private static final Set<String> NON_CODING_TOOLS = Set.of("get_current_weather", "get_current_time", "calculator");`
  - `buildToolCallbacks()` 与 `buildRankedToolCallbacks()` 的候选循环中跳过 `NON_CODING_TOOLS`，注释说明「编程会话不暴露生活类工具，仍保留注册以兼容既有调用」。
- 在 `src/test/java/com/capsule/agentkey/tool/ToolRegistryTest.java` 增加断言：注册这些工具后，`buildToolCallbacks` 与 `buildRankedToolCallbacks` 均不包含上述三个名字，且仍包含 `read_file`/`write_file`。

### FR-4 版本与应用信息

- `src/main/resources/application.yml:329` 改为 `version: ${APP_VERSION:0.1.4}`。
- `frontend/src/views/SettingsView.vue`：
  - `displayVersion`：DESKTOP 分支改为 `meta.desktopAppVersion || meta.info?.version || '—'`，删除「未知」。
  - 「应用信息」卡片只保留「应用版本」一行（`:260-263`）；删除后端版本、部署模式、后端状态、运行时长四行（`:264-283`）；`section-desc` 改为「查看当前应用版本」。
  - 删除因此不再使用的 `health`、`loadHealth()`、`formatUptime()` 与 `HealthInfo` 导入（若 `advanced` 面板不引用）。
  - 默认模型：`el-select` 增加 `placeholder="尚未配置模型"`；`onMounted` 改为 `await Promise.all([loadDefaults(), loadModels()])` 后，如 `local.defaultModel` 为空或不在 `models` 中，则取第一个 `available` 的模型写入 `local.defaultModel` 与 `chat.defaultModel`（不主动回写后端，避免静默改用户设置）。

### FR-5 模型未配置引导

- `frontend/src/views/ChatView.vue`：
  - 在 `input-bar-footer` 中，当 `modelOptions.length === 0` 时渲染一个 `chat-pill chat-pill-btn` 按钮「配置模型」，`title="尚未配置模型，前往 设置 → 模型服务 添加 API Key"`，点击 `router.push('/settings')`；否则维持现有模型下拉。
  - 不改动 `:21-24` 的空态 DOM 与样式。

## 影响面与兼容性

| 文件 | 改动性质 |
|---|---|
| `config/DesktopWorkspaceInitializer.java` | 新增 |
| `service/ProjectService.java` | 无改动（复用 `ensureDefault`/`setWorkspacePath`） |
| `frontend/src/layouts/AppLayout.vue` | 新建工作区文件夹改为可选 |
| `prompts/agent/system-v1.md` | 删除 |
| `prompts/index.json` | 删除 agent 条目 |
| `service/PromptCatalog.java` | 删除 agent 必需段落 |
| `application.yml` | 删除 agent 场景配置；`app.version` 默认 `0.1.4` |
| `service/ReActAgentService.java` | 固定 coding 场景 |
| `tool/ToolRegistry.java` | 过滤三个无关工具 |
| `frontend/src/views/SettingsView.vue` | 版本兜底、应用信息精简、模型默认值 |
| `frontend/src/views/ChatView.vue` | 无模型时显示配置入口 |
| `tool/ToolRegistryTest.java` | 新增过滤断言 |

- 无数据库迁移、无接口协议变化。
- 旧库中已有 `workspacePath` 的项目不受影响；只有空白默认项目会被补上默认目录。
- 删除 agent 提示词后，若环境中残留 `AGENT_PROMPT_AGENT_VERSION` 不会报错（该配置键已移除）。

## 验证计划

1. `mvn -o -q compile`。
2. `mvn -o -q test`：0 失败、0 错误；如桌面 PG 运行时缺失导致跳过，如实记录数量。
3. `cd frontend && npx vue-tsc --noEmit`；`npm test -- --run`。
4. 浏览器验证（后端 8080 + Vite 5173，桌面 profile）：
   - 侧边栏底部显示 `Lunar Gold 0.1.4`，不再是「未知」。
   - 设置 → 应用信息只有「应用版本」一行，值 `0.1.4`。
   - 设置 → 对话默认：模型下拉有值；无可用模型时显示「尚未配置模型」占位。
   - 聊天页空态与改动前截图/DOM 一致（logo + 欢迎语），无模型时底部出现「配置模型」胶囊。
   - 新建工作区弹窗不选文件夹也能创建成功。
5. 检查 `/api/projects` 默认项目 `workspacePath` 指向 `<data-dir>/workspace`，且目录已创建。
6. 在 `docs/UPDATE_PLAN.md` 追加本批次完成记录（改动文件与验证结论）。

## 风险与回滚

- **风险 1**：默认工作区目录不可写（权限/磁盘）→ 初始化捕获异常并降级，不影响启动。
- **风险 2**：`app.version` 改为 `0.1.4` 后，健康检查/客户端若展示后端版本会随之变化；已核实仅 `/api/meta` 使用。
- **风险 3**：删除 agent 提示词后旧会话仍可继续（历史消息不依赖提示词文件）；出问题回滚本次提交即可。
