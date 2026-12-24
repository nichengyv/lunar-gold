# P1-3/M4 安全与权限护栏（2026-12-22）

## 范围与结论

按规划 P1-3 补齐四类护栏：提示注入边界、危险命令分类审批与风险摘要、敏感信息脱敏、路径与符号链接越界防护。保持“正常 coding 任务审批打扰不增加、危险操作不静默执行”，不恢复写入隔离、不新增遥测、不改 Flyway 迁移、无前端改动。

## 改动

### 1. 提示注入边界

- 新增 `src/main/java/com/capsule/agentkey/util/UntrustedContent.java`：
  - `HEADER_PREFIX` / `FOOTER` / `SYSTEM_RULE` 常量统一文案。
  - `wrap(source, content)` 给工具/文件/命令/MCP/子任务输出加不可信边界；已包裹不重复；来源清洗换行与括号；正文伪造的结束/开始标记会转义，避免提前闭合边界。
- `ReActAgentService.buildMessages`：所有场景 system prompt 追加 `SYSTEM_RULE`；repo_map 注入文案声明为不可信项目内容。
- `AgentOrchestrator`：普通工具结果、普通子任务委派结果、断点恢复委派结果写入 `role=tool` 前统一 `UntrustedContent.wrap`。

### 2. 命令风险分类与审批摘要

- 重写 `src/main/java/com/capsule/agentkey/util/CommandRisk.java` 为确定性纯函数（不调用模型）：
  - `Assessment(destructive, category, reason, summary)`、`analyze(command)`、`isDestructive(command)`。
  - 顶层按 `&& || ; |` 换行拆段（忽略引号内）；剥离前置环境变量赋值与 `sudo/doas`；识别 `cmd /c`、`sh/bash -c`、PowerShell 包装并递归分析；PowerShell 编码命令直接判高风险。
  - 覆盖：递归删除（`rm -r`、`find -delete`、`xargs rm`、`del/rd /s`、`Remove-Item -Recurse`）、破坏性 Git（强推/硬重置/clean/强制切换）、数据库 `drop/truncate`、根目录 chmod/chown、下载即执行（`curl|sh` 等，在拆管道前整体判断）、网络外传（`curl -d @file` 等）、磁盘格式化/关机重启。
  - `mvn test`、`npm run build`、`git status`、`git diff`、`git push origin main`、普通 `curl`、限定路径 `rm target/tmp.txt` 不误报。
- `ReActAgentService.withRiskNote`：审批预览 note 追加风险原因（破坏性命令用 `CommandRisk.analyze` 的 reason，后台进程启动/交互与递归删除/其他 DESTRUCTIVE 给出说明），并与原 note 合并；普通命令保持原样。
- 现有 `ApprovalGate` / `AgentPolicy` 策略不变：自动档下 `EXECUTE + 破坏性命令` 仍需审批，普通命令继续放行；完全权限与 MCP 强制审批等既有契约不变。

### 3. 敏感信息脱敏

- 新增 `src/main/java/com/capsule/agentkey/util/SensitiveDataRedactor.java`：
  - 凭据规则：Bearer、`sk-`/`gh*_`/`github_pat_`/`AKIA`/`xox*`、JSON 引号键值、`KEY=VALUE`/`key: value`（支持 `DB_PASSWORD`、`GITHUB_TOKEN` 等变量名前缀）。
  - 私有路径规则：Windows `C:\Users\<user>`、POSIX `/home/<user>` 与 `/Users/<user>`。
  - `redact(text)` = 凭据 + 私有路径（日志/SSE/摘要/审批预览）；`redactSecrets(text)` = 仅凭据（命令输出，保留工作区路径）。
- 接入点：
  - `ChatStreamBridge`：`onToolCall` args、`onToolResult` content/error（含 traceTools 摘要、SSE、Run 事件落库）、`onFileChange` diff、`onApprovalRequired` command/diff/note 脱敏。
  - `AgentOrchestrator`：工具调用日志参数脱敏；子智能体委派拦截日志参数脱敏。
  - `CommandService`：执行日志命令脱敏、失败输出 tail 日志完整脱敏、返回给模型的输出仅脱敏凭据。
  - `BackgroundCommandService`：创建/超时日志命令完整脱敏；后台增量输出返回前仅脱敏凭据。
  - `RunCommandTool.format`：命令与输出仅脱敏凭据。

### 4. 路径与符号链接越界

- `CodeIndexService.snapshot`：子目录扫描前校验 `candidate.toRealPath().startsWith(realRoot)`，越界返回空索引。
- 其余文件读写/编辑/删除/搜索、命令 cwd、后台命令 cwd 继续复用 `WorkspaceFileService.resolveInWorkspace`（normalize + realpath + 最近已存在祖先校验）。
- 进程级防护沿用 `CommandService` 白名单/Shell 策略与 `ProcessSandbox`，未新增容器或文件写入隔离。

## 测试与验证

新增测试类：

- `UntrustedContentTest`：边界包装、来源清洗、重复包装去重、伪造 FOOTER 转义、系统规则存在。
- `SensitiveDataRedactorTest`：Bearer/供应商 token、JSON/KV 密码（含 `DB_PASSWORD`）、用户目录脱敏、仅凭据脱敏保留路径、普通文本不变与幂等。
- `CommandRiskClassificationTest`：串联/管道绕过、Windows/PowerShell、下载执行/外传、普通命令不误报、审批说明分类与摘要。

扩展测试：

- `ScriptedAgentLoopTest`：第二轮模型 system 含 `SYSTEM_RULE`、tool 消息带不可信边界且伪造结束标记转义；`withRiskNote` 对破坏性命令追加原因并合并原 note、普通命令不变。
- `ApprovalGateTest`：自动档下串联危险命令/数据库破坏/强推需审批，普通测试与 `git status` 放行。
- `ChatStreamBridgeTest`：tool_call 参数、tool_result 内容与 approval_required 预览在 SSE/事件摘要中脱敏。
- `CodeIndexServiceTest`：子树快照拒绝 `../` 与软链接目录逃逸。
- `CommandServiceTest`：`validate` 拒绝 cwd `../` 与软链接目录逃逸。

最终定向回归 32 个测试类退出码 0：

```powershell
mvn -q "-Dtest=UntrustedContentTest,SensitiveDataRedactorTest,CommandRiskTest,CommandRiskClassificationTest,ApprovalGateTest,ToolExecutorTest,ScriptedAgentLoopTest,ChatStreamBridgeTest,CodeIndexServiceTest,CommandServiceTest,CommandServiceShellModeTest,CommandServiceTimeoutTest,WorkspaceFileServiceTest,BackgroundCommandServiceTest,BackgroundCommandToolTest,RunCommandToolTest,RunCommandToolDescriptionTest,DeleteFileToolTest,ReActToolCallProtocolTest,ReActRepoMapInjectionTest,ReActDiagnosticsIntegrationTest,ReActVerifyIntegrationTest,ReActAgentServiceTest,ReActLongTaskCompressionIntegrationTest,ContextCondenserTest,ContextAssemblerTest,ContextPipelineTest,AgentOrchestratorSubtaskResumeTest,AgentOrchestratorTokenLimitTest,SubtaskExposureRevealTest,PromptCatalogTest,ScopeConstraintServiceTest" test
```

## 调试中发现并修正的问题

1. `CommandRisk` 原先把管道拆开后，`curl ... | bash` 无法在单段中看到管道；改为拆段前先对完整命令判断 `PIPE_TO_SHELL`。
2. `SensitiveDataRedactor` 的 KV 规则以 `\b` 开头导致 `DB_PASSWORD=` 不匹配（`_` 属于单词字符）；改为允许标识符前缀。
3. `CommandService` 输出直接应用含私有路径的完整脱敏，导致 `CommandServiceShellModeTest.子进程环境保留完整系统PATH` 中临时目录被替换成 `C:\Users\***` 而断言失败，也会破坏编译/报错路径；拆分为 `redact`（日志/展示）与 `redactSecrets`（命令输出保留路径）。

## 已知限制与无关失败

- `AgentPolicyTest.指定推理强度时由强度决定内部执行预算` 为既有失败：产品代码已统一默认 `AUTO/STANDARD`、不再支持手动推理强度，测试仍期望 `LOW→FAST`，与 P1-3 改动无关。
- `ToolApprovalRegistryTest` 历史挂起、`FlywayV18MigrationAcceptanceTest` 依赖 `DESKTOP_PG_RUNTIME`，未纳入本次离线回归。
- 提示词边界是软防护，硬边界仍是审批与工作区作用域；命令风险分类基于确定性规则，无法覆盖所有混淆形式（如自定义脚本内部逻辑），仅在审批层提供可见风险提示。
- 本次无前端改动，未执行浏览器验证。
