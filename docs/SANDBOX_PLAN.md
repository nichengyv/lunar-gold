# 命令沙箱方案（P2 选型与设计）

> **已废弃（2026-12-13）**：文件隔离（P2-2 起的 Low IL / AppContainer 启动器、`SandboxLauncher`、`ToolchainAccess`、`WorkspaceOwnership`、`SandboxTier`）整条链路已删除。现行策略为路线三：命令以当前用户身份执行，只保留 Job Object 进程级防护（进程树回收 + 内存/进程数限额），写入边界由审批与允许列表决定。本文仅作历史选型记录，**不要按文中描述去找已删除的类或配置项**。
>
> 更新日期：2026-12-06。状态：P2-1～P2-9 已完成；P2-6 的「给工具链目录授包 SID」被推翻并回收（见 §4.2 P2-7），默认启动器改为**低完整性（Low IL）**，`mvn`/`node`/`java` 在沙箱内原地可用；桌面端默认档已切到 `workspace-write`（P2-8）；项目级网络开关已落地（P2-9，`.lunargold/sandbox.json` 的 `network` 字段可覆盖全局值）。本文回答 [COMMAND_SHELL_MODE_PLAN.md](COMMAND_SHELL_MODE_PLAN.md) 的待定问题 1。
> 关联：[architecture/03-tools-approval-sandbox.md](architecture/03-tools-approval-sandbox.md)、[architecture/09-security.md](architecture/09-security.md)、[operations.md](operations.md)。

## 1. 背景

P1 已经把执行方式统一到真 shell，安全边界是「审批 + 允许/拒绝列表」。这套边界能挡住误操作，但挡不住**被 prompt injection 诱导的命令**：
拒绝列表只是字面子串，空格、变量、编码变体都能绕。P2 要补的是**执行隔离**——即使命令是恶意的，也只能在限定的文件与网络边界内活动。

约束：

- 桌面端是单机单用户，不能要求管理员权限、不能要求开启 Hyper-V；
- 用户日常命令（npm / mvn / git）必须照常可用，隔离不能把工具链废掉；
- `restricted` 模式（无 shell、程序白名单）是 Web/多租户的兜底，P2 完成前**不删除**，且继续零行为变化。

## 2. 档位语义

档位是「执行隔离」档，与现有「审批档」（`AgentPolicy.Permission`）正交：

| 沙箱档位 | 文件系统 | 网络 | 典型用途 |
|---|---|---|---|
| `read-only` | 工作区与系统均只读（仅进程私有临时目录可写） | 关闭 | 只读分析、代码审查 |
| `workspace-write` | 工作区 + 临时目录可写，系统其他位置只读 | 默认关闭，按项目开启 | 日常开发（默认） |
| `full` | 不限制 | 不限制 | 用户显式选择，等价现状 |

与主流对照：

| 产品 | 对应物 |
|---|---|
| Codex CLI | `read-only` / `workspace-write` / `danger-full-access` |
| Claude Code | 权限模式 + 平台沙箱（Linux bubblewrap / macOS Seatbelt） |
| Cursor | 终端沙箱（macOS Seatbelt / Linux Landlock） |
| 金月 | 本节的三个档位；`Permission` 继续只负责「要不要审批」 |

三个正交概念，不要混：

| 概念 | 取值 | 作用 |
|---|---|---|
| 审批档 `Permission` | MANUAL / AUTO / FULL | 是否弹审批、谁能自动执行 |
| 执行方式 `workspace.command.mode` | shell / restricted | 是否交给系统 shell 解释 |
| 沙箱档 `sandbox.mode` | read-only / workspace-write / full | 命令能碰哪些文件、能不能联网 |

`full` 与审批档 `FULL` 不是同一件事：前者放开隔离，后者放开审批；两者都放开才是真正的「完全权限」，UI 文案需要分别说明。

## 3. Windows 落地方式对比

Windows 没有开箱即用的「进程级文件 + 网络隔离」，候选如下。

| 方案 | 文件隔离 | 网络隔离 | 权限要求 | 工程量 | 结论 |
|---|---|---|---|---|---|
| Job Object（已有） | 无 | 无 | 无 | 已完成 | 保留，作为进程回收底座 |
| Restricted Token + Low IL + ACL | 中（按完整性标签） | 无 | 普通用户可用（复制自身令牌 + 降 IL + `CreateProcessAsUser`，实测无需特权） | 大（自建进程启动 + 管道） | **默认**：工具链装哪儿都能用 |
| AppContainer | 强（默认拒绝，按包 SID 授权） | 强（默认断网，可显式加能力） | Win8+；启动方式与权限需原型验证 | 大（自建进程启动 + 管道） | 可选严格模式（`windows-launcher=appcontainer`） |
| Windows Sandbox | 强（独立 VM） | 强 | Pro/Enterprise，需开启 Hyper-V 并重启 | 大且重 | 不采用（无法逐条命令、工作区只能只读映射） |
| Docker Desktop（Windows） | 强（容器） | 强（`--network=none`） | 需 Docker Desktop | 中 | 不采用（Linux 容器跑不了宿主 `.exe/.cmd` 工具链；Windows 容器需切 daemon 模式与专用镜像） |
| WDAC / AppLocker | 无（只管能运行什么） | 无 | 管理员策略 | 大 | 不采用 |

补充事实：

- **Job Object 不能限制目录写入**。它只提供进程数、内存、CPU、UI 限制和 `KILL_ON_JOB_CLOSE` 回收，扩展它解决不了「只能写工作区」。
- **低完整性够用且零授权**：把进程令牌降到 Low 后，「禁止向上写」天然把写入限制在同级/更低级对象上；读 Medium 对象是允许的，所以 JDK / Maven / Node 装在用户目录、`D:\NodeJs` 还是 Program Files 都能直接用，不需要改安装位置，也不需要管理员。代价是工作区要标成 Low（同机其他 Low 进程也能写工作区），网络不受限。
- **AppContainer 的代价是「必须授权才能用」**：访问检查是「用户 ACL ∩ 包 SID」，工具链目录必须显式授包 SID；实测 `D:\NodeJs` 属 SYSTEM，当前用户无 `WRITE_DAC`，只能靠管理员一次性授权。更严重的是，P2-7 实测发现**目录 DACL 里只要存在包 SID 的 ACE，普通 Low IL 进程读该目录即「拒绝访问」**——也就是 appcontainer 模式会把默认的 lowil 模式弄坏，所以 P2-6 给工具链目录打的授权必须回收（`scripts/sandbox-revoke-grants.ps1`）。

## 4. 推荐路线

**Windows 默认用低完整性（Low IL）启动器：不需要给工具链装目录任何授权，用户装哪儿都能用；AppContainer 保留为显式可选的严格模式（额外默认断网、按目录授权）；Job Object 继续做进程回收，Docker 继续做 Linux/macOS 方案。**

理由：

1. 档位模型是产品语义，先落地才能让配置、提示词、审批文案、验收标准稳定下来；
2. 低完整性是唯一满足「不要求管理员、不要求把 node/mvn 装到指定位置」的机制：读 Medium 对象天然允许，写入被「禁止向上写」限制在 Low 对象里；
3. AppContainer 隔离更强（默认断网、默认拒绝访问），但每加一个工具链目录都要授权，且会在目录 ACL 里留下包 SID——这类 ACE 会让低完整性进程反而读不了该目录，因此只能作为可选严格模式；
4. 自建进程启动风险高（管道、编码、权限、工具链可用性），必须单独一批做原型，不能和档位混在一起；
5. Job Object 已经稳定，任何阶段失败都能回退到「Job Object + 允许列表」，不会把产品打挂。

### 4.1 阶段划分

| 批次 | 内容 | 风险 |
|---|---|---|
| P2-1 档位模型 | `SandboxTier` 枚举 + 配置 + 启动日志 + 工具描述/审批 note 标注 + 测试；**不改执行路径** | 低 |
| P2-2 AppContainer 原型 | `WindowsAppContainerSandbox`：建 profile、授 ACL、自建管道启动、`CREATE_SUSPENDED` 后挂 Job；失败自动回退 Job Object | 高（需实测） |
| P2-3 接入执行链 | `CommandService` 按档位选择启动器；沙箱内放宽允许列表为「任意命令」；`read-only` 不授工作区写 ACL | 中 |
| P2-4 网络开关 | AppContainer 默认不加 `internetClient` 能力 = 断网；按项目开启时追加能力；Docker 侧对应 `--network` 开关 | 低 |
| P2-5 文档与回归 | 验收清单、operations、STATUS；评估 `restricted` 移除时机（保留一个版本周期） | 低 |
| P2-6 工具链兼容 | 给工具链装目录授包 SID；**结论被推翻**：管理员所有的目录授不了，且包 SID ACE 会让低完整性进程读不到该目录 | 高（已回收） |
| P2-7 低完整性启动器 | `WindowsLowIntegrityLauncher`：复制令牌 + 降 IL + `CreateProcessAsUser`；工作区/缓存标 Low；默认启动器切到 lowil，AppContainer 降为可选严格模式 | 中 |

### 4.2 关键设计

**启动器接口**：在 `ProcessSandbox` 旁新增 `SandboxLauncher`（`launch(LaunchSpec)` 返回 `Process` + `Handle`），`CommandService` 只依赖接口；`SandboxLauncherRouter` 是容器里唯一的实现，按 `windows-launcher` 选具体启动器：

```text
Spec { argv, workDir, tier, networkAllowed, environment, readOnlyDirs, writableDirs }
  ├─ WindowsLowIntegrityLauncher（默认：auto / lowil）
  ├─ WindowsAppContainerLauncher（显式：appcontainer，严格模式）
  ├─ docker run（Linux/macOS 或 Windows 且 Docker 可用，已有）
  └─ 宿主 ProcessBuilder（full 档或启动器不可用，已有）
```

`WindowsLowIntegrityLauncher` 内部步骤：

1. `OpenProcessToken` → `DuplicateTokenEx(TokenPrimary)` → `SetTokenInformation(TokenIntegrityLevel, S-1-16-4096)`，把命令令牌降到 Low；
2. 工作区（`workspace-write`）、缓存目录与沙箱 TEMP 用 `icacls /setintegritylevel (OI)(CI)L /T` 标成 Low——Low IL 进程只能写 Low 对象；`read-only` 档不标工作区，命令自然写不进去；
3. 改标签需要对象的 `WRITE_OWNER`，而属主只隐含 `WRITE_DAC`，所以二次盘符/继承 ACL 上会 `Access is denied`；此时先给自己的账号补一个 `(WO)` 访问项再重试，仍失败则显式报错（不静默降级）；
4. 建匿名管道 + `PROC_THREAD_ATTRIBUTE_HANDLE_LIST`，`CreateProcessAsUserW` 带 `CREATE_SUSPENDED | CREATE_NO_WINDOW`；
5. 挂起态先挂 Job（`attachByPid`）再 `ResumeThread`；管道句柄包成 `NativeProcess`（两个启动器共用）。

`WindowsAppContainerLauncher` 步骤（严格模式）：建 profile 拿包 SID → 只给工作区授 ACE（不再给工具链目录授权）→ 祖先目录授 `(X)` → `CreateProcessW + SECURITY_CAPABILITIES` → 挂 Job 后 Resume。

**回退**：profile 创建失败、改标签失败、`CreateProcess` 失败 → 记 warning，回退宿主进程 + 允许列表，不阻断命令；`sandbox.windows-launcher=job-object` 可强制回退。

**允许列表**：沙箱生效时（tier != full 且隔离可用），shell 模式放宽为「任意命令」，内置拒绝列表仍生效；隔离不可用时继续按允许列表执行——即「沙箱内放开、沙箱外收紧」。

**失败策略**：`read-only` / `workspace-write` 在隔离不可用时**不阻断**，按 best-effort 执行并在审批 note 与工具描述里标注「未隔离」。理由：桌面端在受限环境（精简系统、无 userenv）仍需可用；真正的安全边界只在隔离生效时成立，不能靠文案假装。

补充：运行期回退前会按**未隔离规则复检**命令——放宽允许列表的前提是命令真的进了沙箱，回退到宿主后不在允许列表内的命令直接拒绝，避免把「沙箱内放开」变成「宿主上放开」。

**P2-2 实测结论（2026-12-05，Windows 10 用户态）**：

- `CreateAppContainerProfile` 普通用户可用，但需要写 `%LOCALAPPDATA%\Packages`；在 IDE 或工具沙箱里跑测试会返回 `E_ACCESSDENIED(0x80070005)`，必须在普通终端运行。
- `CreateProcessW + STARTUPINFOEXW + SECURITY_CAPABILITIES` 能创建 AppContainer 进程；`cb` 必须写 `sizeof(STARTUPINFOEXW)=112`，写成 104 会返回 `ERROR_INVALID_PARAMETER(87)`。
- 访问检查是**交集**：用户自身 ACL 放行不代表沙箱能写，包 SID 必须显式授权。实测 `workspace-write`（包 SID F）可写工作区，`read-only`（包 SID RX）写工作区被拒，沙箱进程写用户目录被拒。
- `icacls` 加可继承 ACE 会向已有子对象传播：首次给 `%TEMP%` 根授权耗时约 8 秒且污染整个临时目录，因此**不给 `%TEMP%` 根授权**，P2-3 改为给沙箱单独 TEMP 并通过环境块传入。
- 项目工作区在 `D:\...` 时祖先目录遍历正常；`%TEMP%` 下也正常（`cwd` 由 CreateProcess 持有）。
- 网络能力 `internetClient` 的 SID 是 `S-1-15-3-1`；误用包 SID（`S-1-15-2-*`）会让 `CreateProcess` 返回 `ERROR_INVALID_PARAMETER(87)`。P2-4 已用真实 curl 验证：默认断网失败，`sandbox.network=true` 时可取到 `https://example.com`。
- **工具链兼容性（P2-5 实测）**：AppContainer 内 `git` 可用，但 `mvn` / `java` / `node` 不可用——它们分别位于 `%USERPROFILE%\.trae-cn`、`%USERPROFILE%\.jdks`、`D:\NodeJs`，包 SID 没有读权限。因此桌面端默认档**暂保持 `full`**，沙箱需显式开启；工具链目录授权列为 P2-6。
- 自定义环境块必须包含 `PATH` / `SystemRoot` / `ComSpec` 等基础变量，否则 `CreateProcess` 直接返回 `ERROR_ENVVAR_NOT_FOUND(203)`；启动器已内置基线兜底，调用方只传业务变量即可。
- 运行期失败（profile、`CreateProcess`、ACL 任一环节）会回退宿主进程，并在命令输出尾部追加「[沙箱未生效，已回退宿主进程]」，同时后续文案改标「未强制」。

**P2-6 工具链实测结论（2026-12-06）**：

- 授权清单由 `ToolchainAccess` 解析：JDK（`java-home` / `JAVA_HOME`）、Maven（`maven-home` / `MAVEN_HOME` / `M2_HOME` / 从 PATH 的 `mvn.cmd` 反推）、Node（PATH 里的 `node.exe`）、npm 全局目录、Maven `settings.xml`（只授文件本身）；可写目录为 `~/.m2/repository`、`%LOCALAPPDATA%\npm-cache`、沙箱独立 TEMP（同时覆盖 `TEMP`/`TMP`）。
- **祖先目录遍历**：`mvn.cmd` 会从 cwd 逐级 `cd ..` 找 `.mvn`，祖先目录没有遍历权限时每级都报 `Access is denied.`。启动器改为给工作区的祖先目录授 `(X)`（只许穿过，不许列目录/读文件），盘根与 `C:\Users` 这类非当前用户所有的目录无法授权，失败只告警。
- **`icacls` 假成功**：在无权改 DACL 的目录上，`icacls` 可能返回 0 但实际输出 `Access is denied.` 且没写入 ACE。启动器现在会读回 ACL 校验包 SID，并输出「需管理员一次性授权」的告警。
- 实测结果：`java -version` 在沙箱内通过；`node` 因安装在 `D:\NodeJs`（SYSTEM 所有，当前用户无 `WRITE_DAC`）无法授权，需要管理员执行一次 `icacls "D:\NodeJs" /grant *<包SID>:(OI)(CI)RX /C`，或把工具链装到 Program Files / 用户目录；`mvn`（Maven 3.9.16）在 AppContainer 内启动失败——classworlds 打印 realm 清单后 `CLIReportingUtils` 因 logger 为 null 抛 NPE，绕开 `mvn.cmd` 直接用 `java -classpath plexus-classworlds Launcher` 同样复现，暂列为 P2-7 待排查。
- 缓存首次授权成本：`%LOCALAPPDATA%\npm-cache` 约 3.5s、`~/.m2/repository` 约 4s（每个进程首次，之后按路径缓存）；JDK/Maven 安装目录各约 0.1～0.2s。

**P2-7 低完整性实测结论（2026-12-06，同一台机器）**：

- **令牌**：`CreateRestrictedToken` 出来的令牌在 `CreateProcessAsUserW`/`CreateProcessWithTokenW` 下一律 `1314`（缺 `SeIncreaseQuota`/`SeImpersonate`）；正确做法是 `OpenProcessToken` → `DuplicateTokenEx(TokenPrimary)` → `SetTokenInformation(TokenIntegrityLevel, S-1-16-4096)` → `CreateProcessAsUserW`，同一用户无需任何特权，实测可用。
- **工具链原地可用**：`java 24.0.1`（`%USERPROFILE%\.jdks\temurin-24`）、`mvn 3.9.16`（`%USERPROFILE%\.trae-cn\tools\maven\latest`）、`node v24.21.0`（`D:\NodeJs`）在 Low IL 下都能直接跑，**不需要任何目录授权**；`node` 所在目录属 SYSTEM、当前用户无 `WRITE_DAC`，在 AppContainer 下拿不到，正是 P2-6 卡住的那一项。
- **包 SID ACE 的副作用**：目录 DACL 里只要存在 AppContainer 包 SID 的 ACE，普通 Low IL 进程读该目录即「拒绝访问」（加/删对照可复现，用户 SID 有 F 也没用）。因此 `scripts/sandbox-revoke-grants.ps1 -Apply` 回收 P2-6 打下的 6 处授权，且 AppContainer 启动器不再给工具链目录授权。
- **改完整性标签要 `WRITE_OWNER`**：属主只隐含 `WRITE_DAC`，二次盘符上 `icacls /setintegritylevel` 报 `Access is denied`。先 `icacls <dir> /grant <用户SID>:(WO) /T` 再标即可（属主天然能改 DACL）；标完读回校验，失败显式报错。
- **成本**：1000 个对象 `(WO)` 授权 + 标标签约 1.5s；实测 `~/.m2/repository` 首次约 25s、`npm-cache` 约 28s、普通工程目录 <0.1s。之后按路径缓存，重启后先用 `icacls` 读回标签确认已 Low 再跳过，不再重复扫描。
- **mvn.cmd 的一行噪音**：工作区是 Low，`mvn.cmd` 的 base-dir 搜索从 cwd 逐级 `cd ..` 到 Medium 父目录被拒，会打印一行 `Access is denied.`（不影响执行结果）。`CommandService` 现在按同样规则先算出 `MAVEN_BASEDIR`（cwd 到工作区根之间最近的 `.mvn`，没有就是 cwd）直接传给 mvn，这行噪音消失。

### 4.3 配置

| 配置键 | 默认值 | 说明 |
|---|---|---|
| `workspace.command.sandbox.mode` | `full`（服务端）/ `workspace-write`（桌面端） | `read-only` / `workspace-write` / `full`；桌面端 P2-8 起默认 `workspace-write`（低完整性，工具链无需授权） |
| `workspace.command.sandbox.network` | `false` | 隔离生效时是否允许联网（服务端全局开关；项目级可在 `.lunargold/sandbox.json` 用 `network` 字段覆盖）；`full` 下无意义；低完整性启动器不按此开关断网 |
| `workspace.command.sandbox.windows-launcher` | `auto` | `auto` / `lowil`（默认，低完整性）、`appcontainer`（严格模式，需自行解决工具链可读）、`job-object`（不做隔离） |
| `workspace.command.sandbox.relax-allowlist` | `true` | 隔离生效时是否放宽允许列表为任意命令 |

环境变量：`WORKSPACE_COMMAND_SANDBOX_MODE` / `_NETWORK` / `_WINDOWS_LAUNCHER` / `_RELAX_ALLOWLIST`。

不进用户设置页（与 P1 的「执行方式不进用户设置」保持一致）；按项目切换网络留到 P2-4 再评估。

## 5. 与现有模型的关系

- `workspace.command.mode=restricted`：保持现有校验链，不套 AppContainer（白名单已经足够窄），P2 完成后仍保留一个版本周期用于回滚。
- `Permission.FULL`：只放开审批，不自动放开沙箱；用户要「完全权限」需同时把沙箱档设为 `full`（或在设置页给一次显式确认）。
- 现有 `ProcessSandbox`（Job Object）：不替换，作为所有启动器的公共回收层。
- Docker 分支：Linux/macOS 继续用；Windows 继续跳过（容器跑不了宿主工具链）。
- `restricted` 移除评估（P2-5）：**暂不移除**。它仍是 Web/多租户不暴露 shell 的兜底；移除前提是沙箱在非桌面场景同样可用，且至少保留一个版本周期观察回滚需求。

## 6. 测试与验收

### 自动化

| 测试 | 覆盖 |
|---|---|
| `SandboxTierTest` | 档位解析（大小写、非法值回落）、配置映射、`relaxAllowlist` 判定 |
| `CommandServiceSandboxModeTest` | `full` 不走沙箱启动器；`workspace-write` 走沙箱（mock launcher）；隔离不可用时回退允许列表；真实低完整性端到端、`mvn -v` 不再打印 `Access is denied.` |
| `WindowsLowIntegrityLauncherTest`（Windows） | 结构体布局、工作区新建文件、**已有文件可覆盖**、`read-only` 写失败、不能写用户目录、工作区外不能建目录、沙箱 TEMP 可写、环境变量注入、`java`/`node`/`mvn` 原地可用（不授工具链目录）、启动器模式选择；12 例 |
| `WindowsAppContainerLauncherTest`（Windows） | 结构体布局、命令行引号、启动并读回输出、`workspace-write` 写工作区（含 `D:\` 路径）、`read-only` 写失败、不能写用户目录、默认断网 / 允许联网；12 例——需在普通终端运行，工具沙箱内会 `E_ACCESSDENIED` |
| `ToolchainAccessTest` | 工具链目录解析（JDK/Maven/Node/npm/缓存/TEMP）、缺失目录跳过、PATH 查找顺序、额外目录参与查找 |
| 既有回归 | `WindowsJobObjectSandboxTest`、`CommandServiceShellModeTest`、`ShellCommandPolicyTest` |

### 手工验收（Windows）

| # | 场景 | 期望 |
|---|---|---|
| 1 | `workspace-write` 下 `echo hi > out.txt` | 工作区生成 `out.txt` |
| 2 | `workspace-write` 下写 `%USERPROFILE%\jinyue-test.txt` | 拒绝，文件不存在 |
| 3 | `read-only` 下写工作区 | 拒绝 |
| 4 | `read-only` / `workspace-write` 下 `curl https://example.com` | `appcontainer` 下失败（断网）；`lowil` 下可用（低完整性不拦网络） |
| 5 | 同上但 `sandbox.network=true` | `appcontainer` 下成功 |
| 6 | `npm run build` / `mvn -v` / `git status` | 正常执行（工具链可用）：`lowil` 已自动化覆盖，`appcontainer` 需自行解决目录可读 |
| 7 | 超时与取消 | 进程树被 Job 回收，无残留 |
| 8 | `windows-launcher=job-object` | 回到现状行为 |
| 9 | `mode=full` | 无隔离，行为与 P1 一致 |

P2-5 验收结论：1～5、7、9 已有自动化用例覆盖并通过（工作区可写、拒绝写用户目录、只读档拒写、默认断网、联网可取页面、Job 回收、`full` 不套沙箱）；第 8 项由 `windows-launcher=job-object` 分支保证，未单独跑。<br>回归：后端全量 `mvn -o test` 1056 例通过（18 例为既有跳过）。<br>P2-6 更新：第 6 项仍未整体通过（`node`/`mvn` 受阻）。<br>P2-7 更新：第 6 项在默认 `lowil` 下已通过（`java`/`node`/`mvn` 原地可用，有自动化用例）；第 4 项在 `lowil` 下不成立——低完整性不阻断网络，断网能力只在 `appcontainer` 严格模式下成立，文案已按启动器区分。回归：后端全量 `mvn -o test` 1074 例通过（18 例为既有跳过）。桌面端默认档仍保持 `full`，切换留给 P2-8。

## 7. 风险与未决

1. **低完整性的隔离粒度弱于 AppContainer**：工作区被标成 Low 后，同机其他低完整性进程（浏览器渲染进程等）也能写工作区；不限制网络。需要更强边界时显式切 `appcontainer`。
2. **工作区首次打标签有成本**：`~/.m2/repository`、`npm-cache` 这类大目录首次约 20～30s，普通工程目录 <0.1s；结果按路径缓存在进程内，重启后先用 `icacls` 读回确认。标签会落在用户目录里，属可接受的持久改动（Medium 进程仍可正常写 Low 对象）。
3. **改标签需要 `WRITE_OWNER`**：非当前用户所有的目录（管理员安装的工具链、系统目录）无法标记，此时启动器显式报错并回退宿主，不静默降级。
4. **两种 Windows 启动器不要交叉用**：`appcontainer` 会在工作区（及其祖先）留下包 SID 的 ACE，之后切回 `lowil` 会读不到该工作区，需先跑 `scripts/sandbox-revoke-grants.ps1 -Apply`。
5. **编码**：自建管道后仍需 UTF-8/GBK 双解码（沿用现有 `decode`）。
6. **`read-only` 的临时目录**：完全不给临时目录会让多数工具直接失败；P2-3 用沙箱专用 TEMP + 环境块解决，不污染用户 `%TEMP%`。
7. **网络按项目开启**：P2-4 先落服务端开关（`sandbox.network`）；项目级覆盖需要 `Project` 新字段 + 迁移 + API + 设置页开关，单独一批再做。
8. **profile 生命周期**：`JinyueCommandSandbox` 会留在 `%LOCALAPPDATA%\Packages`，当前不做删除；卸载清理留到桌面端卸载流程。

## 8. 批次与进度

| 子项 | 状态 | 内容 |
|---|---|---|
| 选型文档 | 已完成 | 本文 |
| P2-1 档位模型 | 已完成 | `SandboxTier`（read-only / workspace-write / full）、`SandboxSettings`（配置解析、启动日志、审批 note 与工具描述文案）、application.yml 三个配置键；执行路径未改，`enforced()` 恒为 false；测试 8 例（`SandboxTierTest` 4、`SandboxSettingsTest` 4）+ `RunCommandToolDescriptionTest` 新增 1 例 |
| P2-2 AppContainer 原型 | 已完成 | `SandboxLauncher` 接口、`WindowsAppContainerLauncher`（profile/SID/icacls 授权/自建管道/`CREATE_SUSPENDED` 后挂 Job/失败抛错交由调用方回退）、`AppContainerProcess`（Win32 句柄模拟 `Process`）、`AppContainerNative`（JNA 声明）；`WindowsAppContainerLauncherTest` 12 例通过 |
| P2-3 接入执行链 | 已完成 | `CommandService` 按档位分派启动器；沙箱生效时放宽允许列表；失败回退前按未隔离规则复检并在输出尾部标注；启动器内置环境变量基线兜底；`CommandServiceSandboxModeTest` 8 例（含真实 AppContainer 端到端）+ 策略放宽用例 |
| P2-4 网络开关 | 已完成（服务端） | AppContainer 默认不追加 `internetClient`（`S-1-15-3-1`），`sandbox.network=true` 时追加；Docker 默认 `--network=none`，开启时 `--network=bridge`；断网/联网均有真实用例 |
| P2-5 文档与回归 | 已完成 | 全量回归 1056 例通过；验收清单结果与工具链实测结论入档；`restricted` 评估结论为「暂不移除」；桌面端默认保持 `full`（原 P2-3 切的 `workspace-write` 已回退） |
| P2-6 工具链兼容 | 已推翻 | 曾解析并给 JDK/Maven/Node 安装目录授包 SID、给缓存授可写、祖先目录授 `(X)`；实测 `node`/`mvn` 仍受阻，且包 SID ACE 会破坏低完整性读取，P2-7 已回滚目录授权并回收 ACL（`scripts/sandbox-revoke-grants.ps1`） |
| P2-7 低完整性启动器 | 已完成 | `WindowsLowIntegrityLauncher`（复制令牌 + 降 IL + `CreateProcessAsUser`、工作区/缓存标 Low、`MAVEN_BASEDIR` 消除噪音）、`LowIntegrityNative`（JNA 声明）、`NativeProcess`（两个启动器共用）、`SandboxLauncherRouter`（`auto`/`lowil`/`appcontainer`/`job-object`）；`WindowsLowIntegrityLauncherTest` 12 例 + `CommandServiceSandboxModeTest` 10 例通过；AppContainer 启动器不再给工具链目录授权 |
| P2-8 默认档切换 | 已完成 | 桌面端 `application-desktop.yml` 把 `sandbox.mode` 从 `full` 切 `workspace-write`；修复 `markLow` 的 WO 回退触发条件（icacls `/C` 部分失败时退出码仍为 0，需额外检查根目录是否已标 Low）；真机冒烟：`git status` / `mvn --version` 在真实工作区 Low IL 下可用，首次打标签约 20s（72k 文件），`alreadyLow` 抽查命中后秒级；全量 1074 例通过 |
| P2-9 项目级网络开关 | 已完成 | 工作区 `.lunargold/sandbox.json` 的 `network` 字段可覆盖全局 `sandbox.network`；`CommandService.resolveNetworkAllowed()` 按 workspaceRoot 读取项目配置，未配置/解析失败回退全局值；Docker `--network` 与沙箱启动器都走项目级值；`CommandServiceSandboxModeTest` 新增 2 例（覆盖 true / 回退 false） |

## 9. 已确认（2026-12-05）

1. 落地路线：先档位模型（P2-1），再做 AppContainer 原型（P2-2），不跳过档位直接写启动器。
2. 沙箱隔离生效后，允许列表放宽为「任意命令」，内置拒绝列表仍生效。
3. 目标平台隔离不可用时降级继续执行（Job Object + 允许列表），审批 note 与工具描述标注「未强制」。

## 10. 已确认（2026-12-06）

1. **不再要求用户把 node/mvn 装到「包 SID 能读的位置」**：工具链可用性由低完整性解决（读 Medium 对象天然允许），默认启动器改为 `lowil`。
2. AppContainer 保留为显式严格模式（默认断网、隔离更强），但不再自动给工具链目录授权；切回 `lowil` 前用 `scripts/sandbox-revoke-grants.ps1 -Apply` 清理包 SID ACE。
