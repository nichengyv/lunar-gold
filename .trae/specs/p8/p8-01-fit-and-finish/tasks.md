# P8-01 任务清单

> 详情与验收标准见 [spec.md](spec.md)。状态：**已完成**。

## 实现

- [x] T1 新增 `config/DesktopWorkspaceInitializer.java`（`@Profile("desktop")`）：创建 `<data-dir>/workspace`，仅当默认项目未绑定时写入；失败仅告警。
- [x] T2 `frontend/src/layouts/AppLayout.vue`：新建工作区文件夹改为可选（label、提示、`saveWorkspace()` 校验与提示语）。
- [x] T3 删除 `prompts/agent/system-v1.md`；`prompts/index.json` 删除 `agent-system`；`PromptCatalog.REQUIRED_MARKERS` 删除 `agent`；`application.yml` 删除 agent 场景配置；`ReActAgentService:935` 固定 `coding`。
- [x] T4 `tool/ToolRegistry.java`：新增 `NON_CODING_TOOLS` 并在 `buildToolCallbacks` / `buildRankedToolCallbacks` 过滤；`ToolRegistryTest` 增加断言。
- [x] T5 `application.yml` `app.version` 默认改为 `0.1.4`；`SettingsView.vue` 版本兜底、应用信息只留应用版本、清理无用 health 代码、模型默认值兜底与占位。
- [x] T6 `ChatView.vue`：模型候选为空时显示「配置模型」胶囊并跳转设置，不改空态。

## 验证

- [x] T7 `mvn -o -q compile` 通过。
- [x] T8 `mvn -o -q test` 全绿（109 个报告 / 652 用例，0 失败 0 错误，18 跳过）。
- [x] T9 `frontend`：`npx vue-tsc --noEmit` + `npm test -- --run` 通过（16 文件 / 118 用例）。
- [x] T10 浏览器复核：设置页侧边栏 `Lunar Gold 0.1.4`、应用信息仅「应用版本 0.1.4」、模型下拉占位「尚未配置模型」、空态（金月图标 + 欢迎语）不变、新建工作区文件夹为「（可选）」且无必填星号。
- [x] T11 默认工作区：`build/dev-desktop-data/workspace` 已创建；`DesktopWorkspaceInitializerTest` 覆盖「空值写入 / 已有绑定不覆盖」。现有开发库的默认项目此前已绑定 `p5-trace-ws`，按设计保留不覆盖。

## 文档

- [x] T12 `docs/UPDATE_PLAN.md` 追加本批次完成记录（文件清单 + 验证结论）。
