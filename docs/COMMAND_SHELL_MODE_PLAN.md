# 命令执行对齐 shell 方案（P1 已完成）

> 更新日期：2026-12-06。状态：P1 已完成（P1-1～P1-5）；P2 沙箱已完成（桌面端默认 `workspace-write`，选型与验收见 [SANDBOX_PLAN.md](SANDBOX_PLAN.md)）；P3 审批体验已收口，交付命令动作标识与完整命令复制。
> 关联文档：[architecture/03-tools-approval-sandbox.md](architecture/03-tools-approval-sandbox.md)、[architecture/09-security.md](architecture/09-security.md)、[decisions-remediation-and-positioning.md](decisions-remediation-and-positioning.md)、[operations.md](operations.md)。

## 背景

当前 `run_command` 采用「**不起 shell + 程序名白名单**」模型，与 Cursor / Trae / Claude Code / Codex 的「**真 shell + 审批 + 允许列表 + 沙箱**」模型差异明显：

| 维度 | 金月现状 | 主流 Agent |
|---|---|---|
| 执行方式 | `ProcessBuilder` 直接起进程，token 化参数 | 整条命令交给 `bash/zsh/PowerShell/cmd` |
| 安全边界 | 程序名白名单 + 禁元字符 + 路径校验 + 禁 eval 参数 | 审批 + 命令允许/拒绝列表 + 沙箱 + 权限档位 |
| 管道/串联 | 一律拒绝 | 允许 |
| `python -c` / `node -e` | 一律拒绝 | 允许（受审批与沙箱约束） |
| 审批粒度 | 每条工具调用审批；命令与写文件分开 | 每条命令审批，权限档位决定自动执行 |
| 用户可见开关 | 目前无 | **没有 shell 开关**；只有审批档位、允许/拒绝列表、沙箱 |

关键结论：**「shell 模式开关」不是行业产品形态，而是我们尚未迁到 shell 的过渡产物**。主流产品默认就用 shell，不存在「非 shell 模式」可选；用户能控制的是「哪些命令可以自动执行、哪些永远拒绝、要不要沙箱」。本方案据此调整：不新增模式开关，直接把执行方式统一到 shell，把可配置项收敛到允许/拒绝列表与审批档位。

## 目标与非目标

### 目标

1. 执行方式统一为真 shell，能力对齐主流 Agent：管道、串联、内联脚本、重定向均可用。
2. 不引入用户可见的「shell 模式」开关；设置页只提供与主流一致的**允许列表 / 拒绝列表**。
3. 审批沿用现有权限档位（手动 / 自动 / 完全），命令在需要确认的档位下逐条审批。
4. 审批卡片完整展示命令原文，避免「批准了才报错」。
5. 为第二阶段（沙箱）留出清晰接口。

### 非目标（本阶段不做）

- 不在设置页暴露「shell / 非 shell」选择；`restricted` 仅作为服务端兜底配置保留。
- 不在本阶段实现文件系统/网络级沙箱（Windows AppContainer、Docker 全量接管等）。
- 不做按前缀「始终允许并自动执行」的记忆。
- 不改 MCP 工具、文件工具的审批语义。

## 现状事实（代码位置）

- 执行与校验：[CommandService.java](../src/main/java/com/capsule/agentkey/service/CommandService.java)
  - 白名单 `workspace.command.allowed`（npm/mvn/git/python…）；
  - `SHELL_META`、`SHELL_WRAPPERS`、`INTERPRETERS` / `EVAL_FLAGS`、`SENSITIVE_PATH_PREFIXES`；
  - Docker 沙箱（C3，Windows 跳过）、`ProcessSandbox`（Windows Job Object）。
- 预检：`RunCommandTool.preflight` → `CommandService.validate`（审批前拦截确定性错误）。
- 审批判定：[ApprovalGate.java](../src/main/java/com/capsule/agentkey/agent/tool/ApprovalGate.java)、[ToolApprovalRegistry.java](../src/main/java/com/capsule/agentkey/service/ToolApprovalRegistry.java)
  - `run_command` 风险等级 `EXECUTE`，是否审批由 `AgentPolicy.Permission.requiresApproval` 决定；
  - 权限档位：`MANUAL` / `AUTO` 下命令需确认，`FULL` 下自动执行（与 Cursor「全部自动」、Codex「完全放开」同义）；
  - 批量审批只覆盖低风险写操作，命令仍是逐条审批。
- 审批展示：`ReActAgentService.buildApprovalPreview` 对 `run_command` 返回**完整命令原文**（未截断），前端 [ApprovalCard.vue](../frontend/src/components/ApprovalCard.vue) 直接渲染。
- 用户设置：[UserSetting.java](../src/main/java/com/capsule/agentkey/entity/UserSetting.java)、[SettingsController.java](../src/main/java/com/capsule/agentkey/controller/SettingsController.java)。

## 总体方案

| 阶段 | 内容 | 安全底座 |
|---|---|---|
| P1 | shell 统一执行 + 允许/拒绝列表 + 权限档位审批 | 审批 + 列表 |
| P2 | 沙箱（进程/文件/网络隔离）与「工作区可写」档位 | 沙箱 |
| P3 | 审批体验：命令动作标识、完整命令复制 | 用户知情 |

## P1 详细设计

### 1. 配置与持久化

**执行方式不进用户设置**，只作为服务端配置：

| 配置键 | 默认值 | 说明 |
|---|---|---|
| `workspace.command.mode` | `restricted` | `shell` / `restricted`；`application-desktop.yml` 覆盖为 `shell`，Web/多租户/测试保持 `restricted` |
| `workspace.command.shell-type` | `cmd` | Windows 下 `cmd` / `powershell`；POSIX 固定 `/bin/sh` |
| `workspace.command.allow` | 空 | shell 模式的允许规则（换行或逗号分隔）；留空使用内置默认列表 |
| `workspace.command.deny` | 空 | shell 模式的额外拒绝规则；内置拒绝项始终生效 |

用户级设置只新增两个字段（与「对话默认」同一张表）：

| 字段 | 类型 | 默认值 | 说明 |
|---|---|---|---|
| `command_allow` | text | 空 | 逗号或换行分隔的允许规则；空表示使用内置默认列表 |
| `command_deny` | text | 空 | 额外拒绝规则，始终优先于允许列表；内置拒绝项不可删 |

- Flyway `V35__add_command_allowlist.sql` 增加两列；dev 环境 `ddl-auto=update` 自动补列。
- `SettingsController` 增加 `GET/PUT /api/settings/command`，返回允许列表、用户拒绝列表、内置拒绝列表（只读）。
- 现有 `workspace.command.allowed` 保留，作为 `restricted` 模式的白名单来源与 shell 模式默认允许列表的来源。
- Web/多租户沿用 `application.yml` 的 `restricted` 默认，不提供 UI 修改入口。

### 2. 命令策略（新增 `ShellCommandPolicy`）

职责：决定「这条命令是否允许进入执行/审批」，纯函数、可单测。

**规则语法（v1，刻意简单）**

- 每条规则一行（或逗号分隔），忽略空行与 `#` 注释；
- 末尾 `*` 表示前缀匹配，按空白边界对齐：`npm *` 匹配 `npm test`、`npm run build`，不匹配 `npminstall`；
- 无 `*` 表示整条命令精确匹配（归一化连续空白后）；
- 所有匹配大小写不敏感（Windows 语义）；
- `*` 只允许出现在末尾，其他位置视为非法规则并拒绝保存。

**判定顺序**

1. 长度上限 4000 字符；
2. 内置拒绝项 + 用户拒绝列表命中 → 拒绝（先于允许列表）；
3. 允许列表命中 → 通过，进入权限判定与审批；
4. 都未命中 → 拒绝，返回「未在允许列表内」并提示去 设置 → 命令执行 追加规则（如 `python *`）。

**内置拒绝列表（best-effort 字面子串，大小写不敏感）**

`rm -rf /`、`rm -rf ~`、`rm -rf $home`、`del /s /q`、`format `、`shutdown`、`reboot`、`mkfs`、`dd if=`、`reg delete`、`reg add`、`git push --force`、`git push -f`、`git reset --hard`、`git clean -`、`git checkout -f`、`chmod 777 /`、`| sh`、`|sh`、`| bash`、`|bash`、`iex(`、`-encodedcommand`。

说明：子串拒绝只能降低风险，不能作为安全边界；真正的边界是审批与 P2 沙箱。

**默认允许列表（用户未配置时）**

沿用现有白名单程序，映射为 `程序 *`：`npm *`、`npx *`、`node *`、`pnpm *`、`yarn *`、`git *`、`mvn *`、`mvnw *`、`java *`、`javac *`、`gradle *`、`gradlew *`、`python *`、`python3 *`、`pip *`、`pip3 *`、`pytest *`、`go *`、`dotnet *`、`cargo *`、`make *`、`cmake *`、`tsc *`、`vite *`。

`git *` 的危险子命令由内置拒绝列表兜底（`push --force`、`reset --hard`、`clean`、`checkout -f`）。

### 3. 执行

桌面端 `CommandService.run` 默认走 shell（代码默认 `restricted`，由 `application-desktop.yml` 覆盖）：

- Windows：`new ProcessBuilder("cmd.exe", "/d", "/s", "/c", command)`（`workspace.command.shell-type=powershell` 时改为 `powershell -NoProfile -NonInteractive -Command command`）；
- POSIX：`new ProcessBuilder("/bin/sh", "-c", command)`；
- 保留：工作目录必须在工作区内、超时、输出上限与截断、进程取消、`ProcessSandbox`（Windows Job Object 回收进程树）、Docker 分支（Linux 容器内执行 `/bin/sh -c`）；
- 输出解码需覆盖 Windows 代码页（GBK）与 UTF-8，沿用现有解码逻辑并补回归用例；
- `workspace.command.mode=restricted` 时保持现有 token 化 + 白名单逻辑，零行为变化（供 Web/测试使用）。

### 4. 审批

- 命令是否需要审批，继续由现有权限档位决定：
  - `MANUAL` / `AUTO`：命令逐条审批（与 Cursor 默认、Claude Code default 一致）；
  - `FULL`：命令自动执行（与 Cursor「全部自动」、Codex danger-full-access 同义）。切换到该档位时必须弹出确认，提示语固定为「**金月将拥有完全权限**」，并补充一句说明「可自动执行命令、修改文件，无需逐条确认」。
- 批量审批保持现状：命令不进入「允许全部低风险」。
- 审批卡片沿用现有完整命令展示，note 前缀「Shell 模式」提示命令由系统 shell 解释。

### 5. 预检

`CommandService.validate` 按模式分派：

- `shell`：长度 → 内置/用户拒绝列表 → 允许列表，不启动进程；
- `restricted`：现有校验链。

目的仍是「注定失败的命令不打扰用户」；shell 模式下运行期失败（退出码非 0、依赖缺失）仍会如实返回。

### 6. 工具描述与提示词

- `RunCommandTool` 描述按模式生成：`shell` 为「支持管道、串联与内联脚本，命令需命中允许列表」；`restricted` 保留现有「不支持管道/串联/`-c`」说明。
- 系统提示词不写死模式差异，由工具描述承担，避免提示词版本分叉。

### 7. 前端

设置页新增「命令执行」区块（建议放在「对话默认」之后），**不提供模式开关**：

- 允许列表：多行文本框 + 语法示例 + 保存校验；
- 拒绝列表：多行文本框，展示内置拒绝项（只读）与用户追加项；
- 风险说明：命令由系统 shell 解释，Agent 可执行管道、串联与内联脚本；自动执行仅建议在「完全权限」下使用；
- 保存后提示「下一轮对话生效」。

审批卡片（`ApprovalCard.vue`）复用现有完整命令展示，shell 模式由后端 preview note 标注「Shell 模式」，前端未额外加标签。

## P2：沙箱（进行中）

选型与分阶段设计见 [SANDBOX_PLAN.md](SANDBOX_PLAN.md)。结论：Windows 用户态同时做文件 + 网络隔离只有 AppContainer 可行，Job Object 继续作为进程回收底座，Docker 继续服务 Linux/macOS。

- P2-1（已完成）：沙箱档位 `read-only` / `workspace-write` / `full` 的枚举、配置、启动日志与文案标注，执行路径未改；
- P2-2（已完成）：Windows AppContainer 启动器（profile/SID/ACL 授权/自建管道/`CREATE_SUSPENDED` 后挂 Job），失败抛错由调用方回退 Job Object；12 例 Windows 测试通过；
- P2-3（已完成）：按档位接入执行链；沙箱内放宽允许列表为任意命令；失败回退宿主并标注；桌面端默认仍为 `full`（工具链未兼容，见 P2-6）；
- P2-4（已完成，服务端开关）：网络默认关闭（AppContainer 无 `internetClient`、Docker `--network=none`），`workspace.command.sandbox.network=true` 放开；项目级开关后续单独做；
- P2-5（已完成）：全量回归 1056 例通过；验收清单结果入档；`restricted` 评估结论为暂不移除（保留一个版本周期）；
- P2-6（已推翻）：给工具链装目录授 AppContainer 包 SID 的方案不可行——管理员所有的目录授不了，且包 SID ACE 会让低完整性进程读不到该目录；授权已回收（`scripts/sandbox-revoke-grants.ps1`）；
- P2-7（已完成）：改用低完整性（Low IL）启动器，`java`/`mvn`/`node` **原地可用、零目录授权**；AppContainer 降为 `windows-launcher=appcontainer` 的严格模式且不再授权工具链目录；
- P2-8（已完成）：桌面端默认档从 `full` 切到 `workspace-write`；修复 `markLow` 的 WO 回退触发条件（icacls `/C` 部分失败退出码仍为 0）；真机冒烟 `git`/`mvn` 在 Low IL 下可用，全量 1074 例通过。

## P3：审批体验（已收口）

- 交付范围：参考 Roo Code、OpenCode、Continue、Cline、Codex 的审批前知情原则，命令卡片展示「执行命令」动作标识，并支持复制完整命令；复用现有 `preview.command` 与剪贴板工具，不改后端契约。
- 历史回看/回放不做：使用场景偏小，现有审批记录满足当前需求，不为此扩展历史接口或 preview 快照。
- 持久前缀及项目级精确命令授权不做：主要价值是减少手动审批档的重复确认，对当前产品的通用收益有限，保留现有权限档位即可。
- 风险细分不在本阶段扩展；现有权限档位、审批语义与沙箱行为保持不变。P3 不留后续实施待办。

## 安全与风险

1. **Prompt injection**：shell 模式下模型可被诱导执行任意命令；P1 靠允许/拒绝列表 + 逐条审批，P2 靠沙箱。
2. **「完全权限」自动执行**：与 Cursor / Codex 的完全放开档同义，属于用户显式选择；切换时必须有风险提示。
3. **拒绝列表可绕过**：空格、变量、编码变体都能绕；它只是体验优化，不是安全边界。
4. **Windows 引号与转义**：`cmd /s /c` 对引号处理特殊，禁止把不可信输入拼进命令；命令原文按不可信处理。
5. **敏感路径**：shell 模式下现有绝对路径校验失效，需要拒绝列表 + 沙箱共同兜底。
6. **默认值**：desktop 默认 `shell`；Web、多租户部署默认 `restricted`，且不提供 UI 修改入口。

## 测试与验收

### 后端

| 测试 | 覆盖 | 结果 |
|---|---|---|
| `ShellCommandPolicyTest` | 前缀/精确匹配、空白与大小写归一化、非法规则、拒绝优先、默认列表、超长命令 | 17 例通过 |
| `CommandServiceShellModeTest` | `cmd /c` 串联命令真实执行、引号内分号、`python -c` 通过预检、内置拒绝优先、未命中允许列表、输出截断、超时终止、restricted 不受影响 | 8 例通过 |
| `CommandServiceTest` | restricted 模式原有白名单、元字符、路径与 `-c` 拦截回归 | 22 例通过 |
| `CommandSettingsServiceTest` | 未配置展示默认、保存即生效、清空回落、非法规则不写库、restricted 下 `shellMode=false` | 5 例通过 |
| `SettingsController*Test` | `GET/PUT /api/settings/command` 的 `ApiResponse` 契约、默认值、模型列表、联网搜索 | 4 类 13 例通过 |
| `RunCommandToolDescriptionTest` | 工具描述与 `command` 参数说明随模式切换 | 3 例通过 |
| `ReActAgentServiceTest` | 审批卡片 preview note（Shell 标注）与既有 ReAct 行为回归 | 11 例通过 |

### 前端

- `vue-tsc --noEmit` 通过；`vitest run` 21 文件 / 168 例通过。
- 设置页不再展示冗余的「命令执行」区块；后端策略与接口保留。
- `ApprovalCard.test` 10 例覆盖命令风险标识、完整命令复制及既有审批行为；Edge `approval.spec.ts` 6 例通过，已验证剪贴板读回、控制台无错误并留存截图。

### 手工验收清单

| # | 场景 | 覆盖方式 | 状态 |
|---|---|---|---|
| 1 | 默认 shell：`python -c "print('hi')"` 弹审批，允许后输出 `hi` | `CommandServiceShellModeTest` 覆盖预检放行与真实 shell 执行路径；端到端聊天未跑 | 部分（待端到端） |
| 2 | `npm test && npm run build` 弹一次审批，按序执行 | 策略层覆盖串联放行；端到端聊天未跑 | 部分（待端到端） |
| 3 | 拒绝列表命令（`git push --force`）审批前被拒，不弹窗 | `CommandServiceShellModeTest#内置拒绝列表仍然优先` + 预检用例 | 自动化已验证 |
| 4 | 未命中允许列表的命令审批前被拒，并提示如何追加规则 | `CommandServiceShellModeTest#未命中允许列表时拒绝` | 自动化已验证 |
| 5 | 审批中拒绝：模型收到拒绝文案，不重复弹同一条命令 | 需真实模型会话 | 待手工 |
| 6 | `完全权限` 下命令不再逐条确认，但拒绝列表仍生效 | 规则层自动化覆盖；`FULL` 自动放行依赖既有审批测试；端到端未跑 | 部分（待端到端） |

> 端到端项需要真实模型 Key 与桌面聊天会话，留待后续手工回归，不影响 P1 逻辑完成度。

## 批次与进度

| 子项 | 状态 | 已完成内容 | 剩余 |
|---|---|---|---|
| P1-1 策略内核 | 已完成 | `ShellCommandPolicy`：规则解析与校验、空白/大小写归一化、前缀与精确匹配、内置拒绝优先、默认允许列表；`ShellCommandPolicyTest` 17 例 | — |
| P1-2 执行分支 | 已完成 | `CommandService` 新增 shell 分支：`cmd.exe /d /s /c`、`/bin/sh -c`、PowerShell 可选、Docker 容器内 `sh -c`；环境变量与超时/取消/截断复用原有逻辑；`application-desktop.yml` 默认 `shell`；`CommandServiceShellModeTest` 8 例 | — |
| P1-3 审批接线 | 已完成 | `run_command` 描述与 `command` 参数说明按模式动态生成；审批卡片 note 标注「Shell 模式」；`FULL` 切换三处（会话下拉 / 设置默认 / 工作区默认）统一二次确认，提示语「金月将拥有完全权限」；`RunCommandToolDescriptionTest` 3 例 | — |
| P1-4 设置与迁移 | 已完成 | `V35` 迁移两列；`GET/PUT /api/settings/command`；设置页「命令执行」区块（允许/拒绝列表 + 内置拒绝只读展示 + 保存即校验）；执行侧经 `WorkspaceContext.userId` 读取用户规则，无记录时回落内置默认；`CommandSettingsServiceTest` 5 例 | — |
| P1-5 文档与验收 | 已完成 | 验收清单按「自动化已验证 / 待端到端」分列；`operations.md` 新增命令执行章节、4 个环境变量、V33～V35 迁移记录；`STATUS.md` 记录 P1 完成与能力边界 | — |
| P2 沙箱 | 已完成（桌面端默认 `workspace-write`） | P2-1 档位模型；P2-2 AppContainer 启动器；P2-3 接入执行链；P2-4 网络默认关闭 + 服务端开关；P2-5 全量回归 1056 例通过、`restricted` 暂不移除；P2-6 授权方案被推翻并回收；P2-7 低完整性启动器，`java`/`mvn`/`node` 原地可用；P2-8 桌面端默认档切 `workspace-write`，真机 `git`/`mvn` 验证通过，全量 1074 例通过 | 项目级网络开关 |
| P3 审批体验 | 已完成并收口 | 命令审批动作标识、完整命令复制；前端 168 例与 Edge 审批 E2E 6 例通过 | —；历史回看、持久命令授权与风险细分均不做 |

## 已定决策

| 项 | 结论 |
|---|---|
| Windows 默认 shell | `cmd`；PowerShell 作为可选配置（`workspace.command.shell-type=powershell`） |
| 「完全权限」与 shell | 允许自动执行；切换档位时提示语固定为「金月将拥有完全权限」 |

## 待定问题

1. ~~Windows 沙箱落地方式~~：已定 AppContainer 为主方案，Job Object 继续做进程回收，Docker 只服务 Linux/macOS，详见 [SANDBOX_PLAN.md](SANDBOX_PLAN.md) §3～§4。
2. 允许规则是否需要参数级约束（如 `git commit *`）？v1 只做前缀，后续按需扩展。
3. `restricted` 兜底模式在 P2 完成后是否移除？建议先保留一个版本周期用于回滚。
