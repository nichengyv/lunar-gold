# 2026-12-27 过期 Playwright 用例修复与附件上传提示

## 背景

前端经过推理强度入口移除、任务态横幅/阶段进度条下线、失败展示收口为气泡内标记、执行时间线默认折叠、侧栏 252px 与工作台 1px 左边线等改版后，Playwright 全量出现 11 个过期用例失败；同时附件上传仅支持 txt/md/图片，但前端未限制文件选择类型、上传入口缺少支持类型提示。

## 根因与逐项修复

| 用例 | 过期原因 | 修复 |
| --- | --- | --- |
| `composer.spec.ts` | 预期 4 个 `.pill-chevron` 且存在推理强度下拉（已移除） | 改为 3 个，断言无推理强度入口；补断言上传按钮 title 与 file input `accept` |
| `reasoning-effort.spec.ts`（2 个） | 仍断言设置页默认推理强度卡片与聊天页四档下拉 | 改为断言设置页无推理卡片、工作权限保存持久化且 `reasoningEffort` 保持 AUTO；聊天页无推理强度/执行预算且流请求下发 `reasoningEffort=AUTO` |
| `long-task-progress.spec.ts`（2 个） | `.task-progress` / `.failure-tag` / `.failed-hint` 已下线 | 改为等待首包期间的三点动画 `.typing` + `.typing-action` + `.btn-stop`；配置失败改查 `.failed-inline-btn[aria-label="去设置"]` 与 `.failed-inline-mark[title]` |
| `execution-summary.spec.ts` | 摘要行与工作详情都含「搜索代码 1 次」等文案，触发 strict mode | 将重复计数断言限定在 `.work-details` 区域内 |
| `desktop-sse.spec.ts`（2 个） | 时间线完成后默认折叠；`.failed-text` 已移除 | 先点 `.progress-toggle` 再点 `.work-details-toggle` 查计划；失败原因改查 `.failed-inline-mark[title]` 与按钮 `aria-label="重试这一轮"` |
| `responsive.spec.ts`（2 个） | 侧栏宽度 token 改为 252px；工作台恢复 1px 左边线 | 断言侧栏约 252px、工作台 `border-left-width: 1px` |
| `task-state-banner.spec.ts` | 任务态横幅功能已下线 | 删除用例，并清理前端未使用的 `getTaskState/clearTaskState/TaskStateInfo` 与夹具 taskState 路由 |

## 附件上传与文案

- `ChatView.vue`：隐藏 file input 增加 `accept=".txt,.md,.jpg,.jpeg,.png,.gif,.bmp,.webp"`，与后端 `FileUploadValidator` 白名单一致；保留 `aria-label="上传文件"` 供无障碍与 E2E 定位。
- 提示文案统一为「支持 txt / md / 图片」：上传按钮 title、拖拽浮层、`WorkbenchDock.vue` 附件空态。
- 顺手清理输入框 title、引用面板标题、设置页快捷键说明里残留的「资料」「推理档位」。

## 追加清理（同一批次）

- `ChatMessage.vue` 配置类失败「去设置」原跳转 `?tab=model`，但设置页有效 tab 是 `models`，实际会落到默认页；已改为 `?tab=models`，同步更新 `ChatMessage.test.ts`，E2E 断言进入「模型服务」页。
- `taskStages.ts` 的 `MAX_TOOL_ROUNDS` 失败提示不再引导用户「调高推理强度」（该入口已移除），改为「已达到工具轮次上限，请拆分任务或缩小修改范围后重试。」，并在 `chat.test.ts` 锁定文案。
- `ChatView.vue` 移除切模型时的「当前模型不支持推理强度，已切换为自动」toast（界面已无该控件，静默回到 AUTO 即可）。
- 全量搜索 `frontend/src` 的「推理强度」剩余项：工作台追踪面板两处用于解释内部执行预算与模型 wire 参数，属当前诊断信息，保留；`types/chat.ts` 的 `REASONING_EFFORT_OPTIONS` 及若干注释仅内部/未使用死代码，不面向用户。

## 验证

- `npm run build`（vue-tsc --noEmit + vite build）通过。
- Vitest：全量 27 文件 / 185 用例通过；追加修复后定向 `ChatMessage.test.ts` + `chat.test.ts` 37 用例通过。
- Playwright 全量重跑：46 tests，45 passed / 1 skipped / 0 failed。
- 查看 Playwright 生成的真实渲染截图，确认输入区控件与工作台布局无异常。

## 说明

- 未改后端与 Flyway；未提交 git（等待用户确认）。
- 未发现产品回归；11 个失败均为改版后未同步的测试预期。
