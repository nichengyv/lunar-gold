# 首屏空态、桌宠输入区、主流程与设置页收敛

日期：2026-12-28

## 背景

产品评审指出首屏空态过于聊天化、无 Key 状态打断输入、设置页双列嵌套、主流程缺少明确出路。按用户确认的设计实施第一批首屏与主流程体验改动，不涉及 Agent 主循环与工具协议。

## 完成内容

1. **空态重做**
   - 保留金月图标；去掉「您好，想和金月聊些什么」。
   - 未打开项目时显示「还没有打开项目文件夹」+「打开项目文件夹」主按钮；
   - 已打开项目时显示「在「<工作区名>」里做什么？」+ 最多 3 条仓库感知提示（按本地 `pom.xml` / `package.json` / `pyproject.toml` / `go.mod` / `Cargo.toml` 确定性判断，不调用模型），点击只填入输入框。
   - 首次打开文件夹：空的「默认项目」直接绑定并重命名为文件夹名；已有内容则新建工作区。
   - 后端补充 `PATCH /api/projects/{id}` 重命名接口。

2. **无 Key 状态**
   - 不再用灰色气泡替换输入区；输入框常驻，placeholder 显示「先配置模型服务，再开始…」；
   - 底部模型药丸保持「配置模型」入口并高亮；尝试发送时提示并跳转设置 → 模型服务。

3. **桌宠输入区**
   - `ComposerFace` 从 64px 缩小到 48px，颜色改用 `--brand-gold-*` 令牌。
   - 可在对话区内自由拖动；按住移动超过 4px 判定为拖动，拖动时输入气泡收起、松手在原位展开；位置持久化到 `localStorage['chat.petPosition']`。
   - 气泡按空间自动选择左侧 / 右侧 / 上方 / 下方，并随窗口、侧栏、工作台变化重新钳制；底部固定的待审查卡片不移动，空间不足时气泡收窄或抬到卡片上方避免遮挡按钮。
   - 眼睛映射任务状态：常态、运行中（眯眼呼吸）、等待确认（睁大眼 + 光环）、完成（笑眼 3.2s）、出错（斜眼）。
   - 审批卡、选择卡、待审查入口仍固定在底部。

4. **主流程**
   - 权限模式下拉三档各带一行说明；完全权限二次确认不变。
   - 审批卡片头部增加「等待你的确认，不会超时」。
   - 运行中切换工作区 / 任务 / 新建 / 从内容搜索结果打开时，改为确认弹窗提供「停止当前任务并切换」出路，不再只提示稍后重试；本批不做并发流路由。

5. **设置页与模型服务**
   - 设置页去掉第二列内部左侧导航，改为内容区顶部横向 tab（保留 `.settings-nav` 供现有测试选择）。
   - 模型服务页重做：空态收缩、统一卡片与 Element Plus 表单控件、自定义 Base URL 保留「必须带版本前缀」说明；已保存 Key 列表提供测试连接 / 删除；新增 `POST /api/keys/{id}/test` 用服务端已存 Key 测试连接，不解密回传前端。
   - `ApiKeyService` 把测试连接 HTTP 错误按 401/403、402、404、429、5xx、其他分别给出可操作提示。

6. **入口清理**
   - 移除侧栏工作区行重复的「项目资源管理器」按钮，只保留顶栏入口。

## 改动文件

- 后端：`ProjectController`、`ProjectService`、`ApiKeyController`、`ApiKeyService`、`ApiKeyServiceTest`
- 前端：`ChatView.vue`、`ComposerFace.vue`、`ApprovalCard.vue`、`AppLayout.vue`、`SettingsView.vue`、`KeysView.vue`、`stores/project.ts`、`api/project.ts`、`api/keys.ts`、`styles/tokens.css`、`styles/style.css`
- 测试：`e2e/composer.spec.ts`（新增桌宠拖动与持久化用例）、`e2e/changeset-delivery.spec.ts`（几何选择器由 `.composer-dock` 改为 `.composer-bubble`）

## 验证结果

- `npx vue-tsc --noEmit`：通过
- `frontend npm test`：27 文件 / 185 用例通过
- 后端 `ApiKeyServiceTest`：通过
- Playwright：受影响回归批次 29 passed（accessibility、approval、changeset-delivery、composer 含拖动持久化、m3-revert、pending-unsupported、responsive、stop）；`diagnostics`、`long-task-progress`、`reasoning-effort` 也已通过
- 真实浏览器截图核对：首屏空态、桌宠拖动中/松手后、无 Key 占位、设置页单列与模型服务空态（浅色/深色）均正常；桌宠实际尺寸 48px

## 已知限制与后续

- 桌宠只在对话页显示；不提供重置位置按钮，越界自动钳回。
- 运行中只读切换其他会话（并发流路由）未做，仅提供「停止当前任务并切换」。
- 审批卡/选择卡固定底部，桌宠拖到远处时两者位置分离，靠桌宠眼睛状态提示等待确认。

## 追加：输入气泡去边框与可调尺寸、小尖尖跟随、审批条重做（同日）

### 反馈与改动

1. **输入气泡去边界线 + 可自由调宽高**
   - `.composer-bubble` 去掉 1px border，textarea 补齐 `border: none / outline: none / resize: none` 与基础字体样式，消除失焦样式缺失带来的橙色焦点框。
   - 外角拖拽手柄 `.composer-resize-grip`（悬停显示三颗小点）：支持四角拖拽同时调宽/调高；最小 220×96，最大受对话区可用空间钳制；双击恢复默认尺寸；尺寸写入 `localStorage['chat.bubbleSize']`，刷新后保持。
   - 垂直位移 <3px 且原先没有手动高度时仍保持自动高度；手动拉高后输入区填满气泡并内部滚动（`.has-fixed-height`）。

2. **气泡小尖尖动态指向桌宠**
   - `bubbleBox` 用 ResizeObserver + 布局/桌宠坐标变化更新，计算 `--bubble-tail-x` / `--bubble-tail-y` 为桌宠中心相对气泡的偏移并钳制在圆角内；小尖尖改为无边框旋转方块，左右/上下布局都实时指向桌宠。

3. **审批卡改为 Claude Code 式单行确认条**
   - 选型：用户对比三种渲染样例后选择 **A 中性浮层 + 琥珀小图标**，形态选**单行确认条**，信息密度选**极简**。
   - 默认只展示：琥珀盾牌图标 + 动作（执行命令/修改文件等）+ 目标单行摘要（命令或目录/文件名，超长省略）；右侧 `拒绝`、`允许`、更多菜单（本会话总是允许）、详情展开箭头；关闭按钮仅悬停出现。
   - 完整命令、diff、Shell/超时/沙箱说明、可撤回边界说明、复制完整命令全部收进详情；去掉「等待你的确认，不会超时」、按钮键位提示和队列头的 J/K 提示（快捷键与 `title` 提示保留）。
   - 位置改为悬浮在输入区上方左侧（`left: 20px; bottom: 130px`），宽度 440px 上限并按 `calc(100% - 400px)` 避开右下角桌宠气泡；窄窗口（≤720px）移到桌宠气泡上方铺满可用宽度。
   - 多卡队列头部收为小型胶囊（`待审批 N 项` + 批量低风险按钮）；仅多卡时给当前项显示主色描边，单卡不再出现橙色外框。

### 改动文件

- `frontend/src/views/ChatView.vue`：气泡尺寸/小尖尖脚本与 CSS、审批队列位置与样式、单卡不显示选中态
- `frontend/src/components/ApprovalCard.vue`：单行确认条结构与样式重做
- `frontend/src/components/ApprovalCard.test.ts`、`frontend/e2e/approval.spec.ts`：适配极简单行与展开详情

### 验证结果

- `npx vue-tsc --noEmit`：通过
- 前端单测：`npm test` 全量 27 文件 / 185 用例通过；`ApprovalCard.test.ts` 10 用例通过
- Playwright：`composer.spec.ts` + `changeset-delivery.spec.ts` 10 passed；`approval.spec.ts` 6 passed；`desktop-sse.spec.ts` + `accessibility.spec.ts` 随审批批次 15 passed
- 真实浏览器核对（1024×576，深/浅色 + 多卡队列）：
  - 气泡无边框/无焦点描边；拖拽后尺寸 460×146 且刷新保持；小尖尖垂直位置 122px 与桌宠中心一致
  - 单行审批条在文件、命令、多卡队列下均正常；展开详情展示完整命令/diff 与复制按钮；亮色与深色主题均可读
- 仓库提示仅按根目录确定性的文件探测，不调用模型，也不解析子模块。
