# Lunar Gold（金月）

免费、开源的 Windows 本地 AI 编程智能体：命令需审批，改动可按轮撤回。

> English version: [README.en.md](README.en.md)

Lunar Gold 运行在你的 Windows 桌面，在项目工作区里读写文件、执行命令、运行验证，并通过 MCP 工具与 LSP 诊断扩展能力。命令执行受审批与策略约束，文件改动支持 diff 查看与按轮撤回。桌面端无需账号，使用你自己的模型 Key；当前聚焦 Windows 桌面端。

## 界面预览

| 对话与任务流 | 工作台逐文件审查 | 模型设置 |
|---|---|---|
| ![对话与任务流](docs/images/chat-overview.png) | ![工作台逐文件审查](docs/images/workbench-review.png) | ![模型设置](docs/images/settings-models.png) |

## v0.2.0 新增能力

- **工作台逐文件审查/撤回闭环** — 工作台按文件列出本轮改动，支持逐文件 diff 审查与单文件撤回，并保留按轮撤回能力。
- **Shell 三级安全策略与精简审批卡片** — 命令按允许 / 询问 / 拒绝三级策略预检，审批卡片用白话说明风险与影响，减少工程术语干扰。
- **第三方网关自定义模型 ID** — 添加第三方 OpenAI 兼容网关时，可手动填写自定义模型 ID，模型列表随 Key 一同保存。
- **工作区只读 Git 能力** — 标题栏展示当前工作区只读 Git 分支微标，智能体可调用 `git_status` / `git_diff` / `git_log` 只读工具查看仓库状态，不修改你的 Git 历史。

## 核心特性

- **本地优先** — 内置本地 SQLite 数据库（Flyway 管理迁移）和私有 Java 运行时，无需外部数据库进程。项目、对话、运行记录、变更快照与模型 Key 都保存在本机；没有遥测，也不会上传崩溃报告。
- **可控、可撤回** — 命令执行受审批与风险规则约束，删除/写入等操作有明确边界；改动内容以内容寻址快照保存在本地，支持 diff 对比与按轮撤回，兼容你自己的 Git 工作流。
- **编程与验证闭环** — ReAct 智能体循环可并行读取文件、搜索代码、执行命令、维护计划，并在修改后通过 `.lunargold/verify.json` 或自动探测的命令重新验证；失败结果会回到下一轮继续修复，同时具备循环保护与上下文压缩。
- **多模型接入（BYOK）** — 内置 DeepSeek、OpenAI、智谱 GLM、Moonshot、SiliconFlow、Ollama 等预设，并支持任意 OpenAI 兼容端点；API Key 本地加密保存，只发送给对应服务商。
  - 自定义 Base URL 需要包含版本路径前缀，例如 `https://api.deepseek.com/v1` 或智谱的 `/api/paas/v4`；不同厂商前缀不同，应用不会自动补 `/v1`。
- **扩展与诊断** — 可接入 MCP 服务器工具；LSP 诊断优先探测本机语言服务器，缺失时自动降级到搜索、Java AST 与轻量代码索引。
- **桌面体验** — 桌面壳 Electron 43 + Vue 3/TypeScript 界面，启动自动拉起本地后端；可选内置联网工具（网页搜索、天气、网页抓取）。

## 评测与工程数据

以下数据来自 2026-12-28 的真实运行与测试，仅代表当前版本和给定模型下的实测结果：

| 验证项 | 结果 |
|---|---|
| `coding-bench` 真实模型全量 | **11/11 PASS**；Python/JavaScript/Java 5 类任务；prompt 461,135 / total 478,995 tokens；**cacheHitRate 79.41%**；平均 4.82 轮 |
| Prompt 固定开销重复 A/B | 旧代码 vs 优化后各 3 次 × 7 题：**两边均 21/21 PASS**；首轮 prompt 固定下降 **1,018 tokens（-11.85%）**；prompt/轮 **-9.27%** |
| 后端测试 | `mvn test`：**1,373** 个测试通过，0 失败（14 个跳过） |
| 前端单元测试 | Vitest：**253** 个用例通过 |
| 前端端到端/视觉回归 | Playwright：**73** 个用例通过 |

- `coding-bench` 位于 [`eval/coding-bench/`](eval/coding-bench/)：11 个隔离夹具任务，每个任务有独立验证命令、受保护文件与期望改动，支持零模型成本的离线 `gate` 校验与真实模型对比基线。
- 仓库还包含长会话真实模型评测、离线评测门禁与前端 Playwright E2E 套件；分层说明、运行命令与已知限制见 [docs/TESTING.md](docs/TESTING.md)。

## 快速开始

从 [GitHub Releases](https://github.com/nichengyv/lunar-gold/releases) 下载 `LunarGold-Setup-x.y.z.exe` 和 `SHA256SUMS.txt`。系统要求：Windows 10/11 x64。

### 1. 校验下载

```powershell
Get-FileHash .\LunarGold-Setup-x.y.z.exe -Algorithm SHA256
```

输出的哈希必须与 `SHA256SUMS.txt` 和 Release 说明中的值一致。不一致时请删除文件并重新下载。

### 2. 运行安装器

安装器默认按当前用户安装（无需管理员权限），安装时可自行选择目录。

**当前安装包未签名。** Windows SmartScreen 可能提示「未知发布者」；请先完成上面的 SHA-256 校验，再选择「更多信息 → 仍要运行」。我们申请过 [SignPath Foundation](https://signpath.org/foundation) 的免费开源签名计划，但当前因项目公开可见度不足被拒；后续会随项目成长重新申请。

### 3. 首次启动与模型配置

首次启动会自动创建本地 SQLite 数据库，无需账号。应用会在启动约 8 秒后检查 GitHub Releases 是否有新版本，下载前一定会征求你的同意。

本地数据位置：

- 应用数据：`%USERPROFILE%\.lunargold\desktop`（可用 `DESKTOP_DATA_DIR` 环境变量覆盖），包含 SQLite 数据库、加密密钥、`local-token`、日志和诊断报告。
- 更新器日志：`%USERPROFILE%\.lunargold\updater.log`。
- 变更快照：`%APPDATA%\lunargold\blobs`（可用 `agent.blob.dir` 配置覆盖），用于 diff 与按轮撤回。
- 聊天附件（如有）：安装目录下的 `uploads/chat-attachments`。

在设置页添加模型服务商与 API Key，即可开始对话；自定义 OpenAI 兼容端点时，Base URL 请带版本路径前缀，例如 `https://example.com/v1`。

### 卸载与彻底清理

在 Windows 设置 → 应用 中卸载会删除程序文件、私有运行时以及安装目录下的聊天附件；以下本地数据会保留：

- `%USERPROFILE%\.lunargold`（数据库、加密密钥、`local-token`、日志、诊断报告、升级备份）
- `%APPDATA%\lunargold`（文件变更快照）

如需彻底清除所有本地痕迹，请在卸载后手动删除以上两个目录。

## 隐私与网络行为

桌面版没有遥测、统计分析或崩溃上传。只有以下情况会访问网络：

- 向 GitHub Releases 检查更新；
- 调用你配置的模型服务商（API Key 本地加密保存，只发送给该服务商）；
- 你主动调用内置联网工具（网页搜索、天气、网页抓取）；
- 你添加的 MCP 服务自行联网。

本地诊断报告只写入磁盘；导出诊断包时会让你选择保存位置，不会自动上传。详见 [PRIVACY.md](PRIVACY.md)（[English](PRIVACY.en.md)）。

## 架构概览

```mermaid
flowchart LR
  UI["桌面界面<br/>Electron + Vue 3 + TypeScript"] -->|"HTTP / SSE"| API["本地后端<br/>Spring Boot + Java 21"]
  API --> LOOP["ReAct 智能体<br/>工具编排 / 审批 / 上下文管理"]
  LOOP --> TOOLS["内置工具<br/>文件 / 搜索 / 命令 / 计划 / 验证"]
  LOOP --> EXT["MCP 工具 / LSP 诊断"]
  LOOP --> LLM["模型服务商<br/>OpenAI 兼容 / BYOK"]
  API --> DB[("SQLite + Flyway")]
  TOOLS --> WS["你的项目工作区"]
```

- 桌面端：Electron 43、electron-builder（NSIS）、electron-updater。
- 前端：Vue 3、TypeScript、Vite 6；Vitest 单测与 Playwright E2E。
- 后端：Spring Boot 4.1.2、Java 21、Spring AI、SQLite JDBC + Flyway；包含 ReAct 编排、审批门、命令沙箱、上下文管线、自动验证、MCP 桥接与 LSP 降级链。
- 数据：单文件 SQLite 本地库 + 内容寻址文件快照，桌面运行无需独立的数据库服务。

## 从源码构建与测试

环境要求：Windows x64、JDK 21、Maven、Node.js 22。

```powershell
powershell -ExecutionPolicy Bypass -File scripts/build-desktop-installer.ps1
```

脚本会构建前端、运行后端测试、裁剪私有 JRE、打包 Electron 外壳，并在 `release/installer/` 下生成 NSIS 安装器。构建结束会把 `release/` 的完整性级别恢复为 Medium——命令沙箱会把工作区标成 Low，不恢复的话安装器无法写入任何中完整性目录（详见 `docs/troubleshooting/windows-nsis.md` §2.4），因此**请始终用这个脚本打包，不要绕过它直接跑 `npm run dist`**。私有 JRE 由 `scripts/build-desktop-runtime.ps1` 构建；SQLite 数据库为本地单文件库，无需额外数据库进程。

```powershell
# 后端全量测试
mvn test

# 前端单元测试
cd frontend; npm test

# coding-bench 离线门禁（0 模型成本）
python eval/coding-bench/run_bench.py gate
```

真实模型评测需要先启动本地后端并配置 Key，入口与运行方式见 [docs/TESTING.md](docs/TESTING.md)。

依赖变化后重新生成合规产物（Java SBOM、前端/桌面/运行时 SBOM、第三方许可合集）：

```powershell
powershell -ExecutionPolicy Bypass -File scripts/build-compliance.ps1
```

（CycloneDX 会一并解析 test 作用域，因此 `SBOM.json` 中有少量测试专用构件；它们不会随安装包发布。）

## 故障排查

如果应用无法启动，或窗口显示了诊断卡片：

1. **在卡片上导出诊断包**（或复现问题后从下一次卡片导出）。ZIP 只含白名单字段的 `report.json` 和脱敏后的日志尾部。
2. 直接查看日志：
   - 后端：`%USERPROFILE%\.lunargold\desktop\sidecar.log`
   - 更新器：`%USERPROFILE%\.lunargold\updater.log`
   - 诊断报告：`%USERPROFILE%\.lunargold\desktop\diagnostics\reports\`
3. 常见情况：
   - **提示「未知发布者」/ SmartScreen 拦截** — 当前未签名版本的正常现象；校验 SHA-256 后允许运行。
   - **窗口立即关闭或一直停在加载页** — 后端启动失败；查看 `sidecar.log` 末尾，并使用卡片上的「重试」。
   - **端口不可用** — 重试时应用会重新选择本地端口；确认安全软件没有拦截 `127.0.0.1`。
   - **数据库初始化失败** — 检查数据目录所在磁盘空间和写入权限后重试。
   - **安装器被杀毒软件拦截** — 先校验哈希，再从隔离区恢复，或为安装器添加排除项。
   - **重置应用** — 退出后删除 `%USERPROFILE%\.lunargold`、`%APPDATA%\lunargold`，以及安装目录下的 `uploads`（如需删除聊天附件）。

## 文档与合规

文档：

- [测试总览](docs/TESTING.md)
- [Windows 打包排障](docs/troubleshooting/windows-nsis.md)

合规：

- [LICENSE](LICENSE) — Apache-2.0
- [PRIVACY.md](PRIVACY.md) — 隐私政策、网络边界与数据保留（[English](PRIVACY.en.md)）
- [TERMS.md](TERMS.md) — 服务条款（[English](TERMS.en.md)）
- [NOTICE](NOTICE) — 第三方组件与许可证（[English](NOTICE.en)）
- [SBOM.json](SBOM.json) — CycloneDX 软件物料清单（Java 后端 243 个组件）
- 安装包 `resources/legal` 与每个 Release 还提供 `SBOM.frontend.json`（前端生产依赖）、`SBOM.desktop.json`（桌面壳生产依赖）、`SBOM.runtime.json`（Electron、裁剪 JRE 实际运行时）和 `THIRD-PARTY-LICENSES.txt`（完整第三方许可证与版权文本）。

每个 GitHub Release 同时提供安装器、`latest.yml`、用于差分更新的 blockmap、`SHA256SUMS.txt` 以及上述合规文件。

## 许可证

[Apache-2.0](LICENSE) — Copyright 2026 杨俊懿 (Junyi Yang)
