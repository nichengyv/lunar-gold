# 命令沙箱方案（P2 选型与设计）

> 更新日期：2026-12-06。状态：P2-1～P2-5 已完成；P2-6 工具链兼容部分完成（`java` 可用，`node`/`mvn` 受阻，见 §4.2 / §8）。本文回答 [COMMAND_SHELL_MODE_PLAN.md](COMMAND_SHELL_MODE_PLAN.md) 的待定问题 1。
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
| Restricted Token + Low IL + ACL | 中（按 ACL / 完整性标签） | 无 | 普通用户可用性待验证（`CreateProcessAsUser` 需要特权，`CreateProcessWithTokenW` 需要 `SeImpersonatePrivilege`） | 大（自建进程启动 + 管道） | 备选 |
| AppContainer | 强（默认拒绝，按包 SID 授权） | 强（默认断网，可显式加能力） | Win8+；启动方式与权限需原型验证 | 大（自建进程启动 + 管道） | **推荐** |
| Windows Sandbox | 强（独立 VM） | 强 | Pro/Enterprise，需开启 Hyper-V 并重启 | 大且重 | 不采用（无法逐条命令、工作区只能只读映射） |
| Docker Desktop（Windows） | 强（容器） | 强（`--network=none`） | 需 Docker Desktop | 中 | 不采用（Linux 容器跑不了宿主 `.exe/.cmd` 工具链；Windows 容器需切 daemon 模式与专用镜像） |
| WDAC / AppLocker | 无（只管能运行什么） | 无 | 管理员策略 | 大 | 不采用 |

补充事实：

- **Job Object 不能限制目录写入**。它只提供进程数、内存、CPU、UI 限制和 `KILL_ON_JOB_CLOSE` 回收，扩展它解决不了「只能写工作区」。
- **Restricted Token 单独用不够**：限制 SID 是 deny-only，文件访问仍由用户原有 ACL 决定；要叠加 Low 完整性级别并给工作区打 Low 标签，但这样一来同机其他 Low 进程也能写工作区，隔离粒度弱于 AppContainer。
- **AppContainer 是唯一在用户态同时给出文件 + 网络隔离、且不要求管理员/Hyper-V 的机制**。代价是要自己用 JNA 调 `CreateProcess`（自建管道拿 stdout/stderr、`CREATE_SUSPENDED` 后再挂 Job），并解决工具链在受限身份下的可用性。

## 4. 推荐路线

**AppContainer 作为 Windows 执行隔离主方案，Job Object 继续做进程回收，Docker 继续做 Linux/macOS 方案；分阶段落地，先档位、后隔离。**

理由：

1. 档位模型是产品语义，先落地才能让配置、提示词、审批文案、验收标准稳定下来；
2. AppContainer 是唯一满足「不要求管理员、能断网、能限定写目录」的机制；
3. 自建进程启动风险高（管道、编码、权限、工具链可用性），必须单独一批做原型，不能和档位混在一起；
4. Job Object 已经稳定，任何阶段失败都能回退到「Job Object + 允许列表」，不会把产品打挂。

### 4.1 阶段划分

| 批次 | 内容 | 风险 |
|---|---|---|
| P2-1 档位模型 | `SandboxTier` 枚举 + 配置 + 启动日志 + 工具描述/审批 note 标注 + 测试；**不改执行路径** | 低 |
| P2-2 AppContainer 原型 | `WindowsAppContainerSandbox`：建 profile、授 ACL、自建管道启动、`CREATE_SUSPENDED` 后挂 Job；失败自动回退 Job Object | 高（需实测） |
| P2-3 接入执行链 | `CommandService` 按档位选择启动器；沙箱内放宽允许列表为「任意命令」；`read-only` 不授工作区写 ACL | 中 |
| P2-4 网络开关 | AppContainer 默认不加 `internetClient` 能力 = 断网；按项目开启时追加能力；Docker 侧对应 `--network` 开关 | 低 |
| P2-5 文档与回归 | 验收清单、operations、STATUS；评估 `restricted` 移除时机（保留一个版本周期） | 低 |

### 4.2 关键设计

**启动器接口**：在 `ProcessSandbox` 旁新增 `SandboxLauncher`（`launch(LaunchSpec)` 返回 `Process` + `Handle`），`CommandService` 只依赖接口：

```text
LaunchSpec { argv, workDir, tier, inheritEnv }
  ├─ JobObjectLauncher（现状，所有平台）
  ├─ AppContainerLauncher（Windows，tier != full）
  └─ DockerLauncher（Linux/macOS，已有）
```

`AppContainerLauncher` 内部步骤：

1. `CreateAppContainerProfile("jinyue-sandbox")`（幂等），拿到包 SID；
2. 授权：`workspace-write` 给工作区 + `%TEMP%` 授包 SID 读写；`read-only` 只授临时目录；工具链缓存（`%APPDATA%\npm`、`%USERPROFILE%\.m2`、`%USERPROFILE%\.gradle`）按需授只读；
3. 建匿名管道作为 stdin/stdout/stderr，`CreateProcess` 带 `STARTUPINFOEX` + `PROC_THREAD_ATTRIBUTE_SECURITY_CAPABILITIES`（`CREATE_SUSPENDED | CREATE_NO_WINDOW`）；
4. `AssignProcessToJobObject` 后 `ResumeThread`——顺带修掉现有「先启动后 attach」的竞态；
5. 用管道句柄包成 `Process` 供上层读取（或直接复用现有输出读取逻辑）。

**回退**：profile 创建失败、`CreateProcess` 失败、工具链不可用（探测 `git --version` 失败）→ 记 warning，回退 Job Object + 允许列表，不阻断命令；`sandbox.windows-launcher=job-object` 可强制回退。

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

### 4.3 配置

| 配置键 | 默认值 | 说明 |
|---|---|---|
| `workspace.command.sandbox.mode` | `full` | `read-only` / `workspace-write` / `full`；桌面端也默认 `full`，需显式开启（`node`/`mvn` 未打通，见 §4.2 P2-6） |
| `workspace.command.sandbox.network` | `false` | 隔离生效时是否允许联网（服务端开关；项目级开关后续再做）；`full` 下无意义 |
| `workspace.command.sandbox.windows-launcher` | `auto` | `auto` / `appcontainer` / `job-object` |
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
| `CommandServiceSandboxModeTest` | `full` 不走沙箱启动器；`workspace-write` 走沙箱（mock launcher）；隔离不可用时回退允许列表 |
| `WindowsAppContainerLauncherTest`（Windows） | 结构体布局、命令行引号、启动并读回输出、`workspace-write` 写工作区（含 `D:\` 路径）、`read-only` 写失败、不能写用户目录、`java` 在沙箱内可运行；15 例（2 例按环境跳过：`node`/`npm` 授权、`mvn` 待排查）——需在普通终端运行，工具沙箱内会 `E_ACCESSDENIED` |
| `ToolchainAccessTest` | 工具链目录解析（JDK/Maven/Node/npm/缓存/TEMP）、缺失目录跳过、PATH 查找顺序、额外目录参与查找 |
| 既有回归 | `WindowsJobObjectSandboxTest`、`CommandServiceShellModeTest`、`ShellCommandPolicyTest` |

### 手工验收（Windows）

| # | 场景 | 期望 |
|---|---|---|
| 1 | `workspace-write` 下 `echo hi > out.txt` | 工作区生成 `out.txt` |
| 2 | `workspace-write` 下写 `%USERPROFILE%\jinyue-test.txt` | 拒绝，文件不存在 |
| 3 | `read-only` 下写工作区 | 拒绝 |
| 4 | `read-only` / `workspace-write` 下 `curl https://example.com` | 失败（断网） |
| 5 | 同上但 `sandbox.network=true` | 成功 |
| 6 | `npm run build` / `mvn -v` / `git status` | 正常执行（工具链可用） |
| 7 | 超时与取消 | 进程树被 Job 回收，无残留 |
| 8 | `windows-launcher=job-object` | 回到现状行为 |
| 9 | `mode=full` | 无隔离，行为与 P1 一致 |

P2-5 验收结论：1～5、7、9 已有自动化用例覆盖并通过（工作区可写、拒绝写用户目录、只读档拒写、默认断网、联网可取页面、Job 回收、`full` 不套沙箱）；第 8 项由 `windows-launcher=job-object` 分支保证，未单独跑。<br>回归：后端全量 `mvn -o test` 1056 例通过（18 例为既有跳过）。<br>P2-6 更新：第 6 项仍未整体通过——`java` 已可用；`node`/`npm` 受「安装目录属于 SYSTEM、当前用户无 `WRITE_DAC`」限制；`mvn` 在 AppContainer 内启动失败待排查。因此桌面端默认档**保持 `full`**。

## 7. 风险与未决

1. **权限不确定性**：已实测普通用户可用 `CreateProcessW + SECURITY_CAPABILITIES` 启动 AppContainer；不需要 `CreateProcessAsUser` 或管理员权限。
2. **工具链可用性（P2-6 部分解决）**：`java` 已在沙箱内可用；`node` 安装在 `D:\NodeJs`（SYSTEM 所有），普通用户无法改 ACL，需要管理员一次性授权或换安装位置；`mvn` 3.9.16 在 AppContainer 内启动失败（classworlds / logger null），根因未明。桌面端默认在全部打通前保持 `full`。
3. **编码**：自建管道后仍需 UTF-8/GBK 双解码（沿用现有 `decode`）。
4. **AppContainer 兼容性**：依赖命名管道/服务的工具（部分 CLI、Docker CLI）可能不可用，需在验收里单列。
5. **`read-only` 的临时目录**：完全不给临时目录会让多数工具直接失败；P2-3 用沙箱专用 TEMP + 环境块解决，不污染用户 `%TEMP%`。
6. **网络按项目开启**：P2-4 先落服务端开关（`sandbox.network`）；项目级覆盖需要 `Project` 新字段 + 迁移 + API + 设置页开关，单独一批再做。
7. **ACL 传播成本**：`icacls` 的可继承 ACE 会向已有子对象传播，大仓库（`node_modules`）首次授权可能耗时数秒；授权结果按目录缓存，避免每条命令重复。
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
| P2-6 工具链兼容 | 部分完成 | `ToolchainAccess` 解析并授权 JDK/Maven/Node 安装目录（只读）、`~/.m2/repository` 与 npm 缓存（可写）、独立 TEMP；祖先目录 `(X)` 遍历授权；icacls 假成功回读校验；`java` 沙箱内实测通过；`node`/`mvn` 受阻，明细见 §4.2；`ToolchainAccessTest` 4 例 + 启动器用例更新 |
| P2-7 工具链收尾 | 未开始 | 排查 Maven 3.9 在 AppContainer 内的启动失败（classworlds / logger null）；为管理员所有的工具链目录提供一次性授权引导（检测 + 提示 + 可复制命令）；两项完成后把桌面端默认切 `workspace-write` |

## 9. 已确认（2026-12-05）

1. 落地路线：先档位模型（P2-1），再做 AppContainer 原型（P2-2），不跳过档位直接写启动器。
2. 沙箱隔离生效后，允许列表放宽为「任意命令」，内置拒绝列表仍生效。
3. 目标平台隔离不可用时降级继续执行（Job Object + 允许列表），审批 note 与工具描述标注「未强制」。
