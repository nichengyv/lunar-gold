# M2 执行环境与验证体系泛化（2026-12-20）

## 目标
按 `docs/plans/2026-12-20-general-coding-agent-plan.md` P0-3：
1. 项目环境探测（Python 虚拟环境/解释器、包管理器、构建包装器），只生成白名单固定命令，不执行不可信脚本；
2. 验证正确性（Python 项目解释器、pytest 配置/依赖识别、unittest 0 测试保护、多步验证、保留 `.lunargold/verify.json` 优先级）；
3. 后台命令管理（开发服务器/watch/交互式命令：启动、查询、增量日志、停止、清理子进程与端口）；
4. 失败可恢复（超时/截断/环境缺失结构化提示）。

## 实现要点

### 项目环境探测（`verify/ProjectEnvironment`）
- Python 优先级：`.venv`/`venv`/`env` 项目解释器（Windows `Scripts/python.exe`、POSIX `bin/python`）→ `uv.lock`（`uv run python`）→ `poetry.lock` + `[tool.poetry]`（`poetry run python`）→ 系统 `python`。
- Node 包管理器：`pnpm-lock.yaml` → `pnpm`；`yarn.lock` → `yarn`；`package-lock.json`/`npm-shrinkwrap.json` → `npm`；默认 `npm`。
- 识别 `mvnw`/`mvnw.cmd`/`gradlew`/`gradlew.bat`，但遵循“不执行工作区脚本”约束，只在环境缺失提示里说明并继续使用白名单 `mvn`/`gradle`。
- `ProbeToolchainTool` 输出项目环境摘要，便于模型了解为什么选中某命令。

### 验证命令与 0 测试保护
- `VerifyCommandDetector`：
  - npm 项目多步：存在 `typecheck` 先跑 `typecheck`，否则 `build`，然后若存在 `test` 再跑 `test`；仅允许固定脚本名（不执行 `deploy` 等任意脚本）；上限仍为 3 条。
  - Python：`requirements*.txt`/`Pipfile`/`pyproject.toml`/`setup.cfg`/`pytest.ini`/`conftest.py` 含 pytest 时优先 `-m pytest -q`；命令前缀使用探测到的项目解释器。
- `CommandService`：
  - 白名单默认增加 `poetry`、`uv`（`application.yml` 同步）；
  - 仅允许工作区内 `.venv`/`venv`/`env` 的固定 python 解释器路径（正则限定，禁止 `..` 与其他工作区相对脚本），同时保证 restricted 与 shell 模式都能运行验证命令。
- `VerifyResult.CommandOutcome` 新增 `truncated`、`issue` 字段与 `failed()`，保留 9 参旧构造兼容。
- `VerifyService.reportsZeroTests`：针对 unittest 命令识别 `Ran 0 tests` / `NO TESTS RAN`，即使 `exitCode=0` 也判 FAILED、写入 `issue` 并进入指纹；unittest 输出 0 tests 时不再假通过。
- `formatForPrompt`：0 测试、超时、输出截断分别给出可操作提示；UNAVAILABLE 追加安装/目录/verify.json 覆盖/调大 timeoutSeconds 建议；`enrichUnavailable` 在缺程序/白名单错误时附项目环境探测与包装器说明。

### 后台命令管理
- `CommandService.startBackground(workspaceRoot, command, cwd)`：复用 `run()` 的启用开关、白名单/Shell 策略、工作区目录校验与软沙箱；不设超时、不关闭 stdin；返回进程与沙箱句柄；后台仅宿主模式（不走 Docker 容器）。
- `BackgroundCommandService`：
  - 任务按 `bg-N` 编号，按工作区隔离；每工作区最多 8、全局最多 16，自动清理已结束任务；已结束日志保留 10 分钟；运行中超过 30 分钟自动停止；`@PreDestroy` 全部回收。
  - 读取线程持续把 stdout+stderr 写入有界环形缓冲（默认 65536 字符），逻辑偏移单调递增，支持从上次 `nextOffset` 增量读取并标记“早期输出已丢失/仅返回末尾”。
  - stdin 支持 `input`（自动补换行、最多 4000 字符）；`stop`/过期/关闭时先杀后代进程再 `destroyForcibly`，随后关闭沙箱句柄（Windows Job Object 内核回收残留后代），等待读取线程收尾，端口随之释放。
  - 从最近输出提取 localhost URL / `port N` / `port` 关键词等端口，任务快照返回；自然退出记录 exitCode 与 EXITED 状态。
- `background_command` 工具：单工具多动作 `start`/`logs`/`status`/`list`/`input`/`stop`，所有动作限制在当前工作区项目；`start` 在 `preflight` 复用校验；输出附 `sideEffectNotice` 提醒不可自动撤回且必须 stop。
- 审批与权限：`ToolRegistry.EXECUTE_TOOLS` 加入 `background_command`；`ToolApprovalRegistry.riskOf(tool,args)` 仅对 `start`/`input`/`stop` 返回 `EXECUTE`，`logs`/`status`/`list` 免审批；`terminal-v1` 提示词新增第 6 条并同步 `prompts/index.json` 的 SHA-256。

### 配置（`application.yml`）
- `workspace.command.allowed` 增加 `poetry,uv`。
- `workspace.background.*`：`max-per-workspace:8`、`max-total:16`、`max-buffer-chars:65536`、`max-lifetime-seconds:1800`、`stop-timeout-ms:3000`、`max-log-chars:8000`。
- `agent.verify.auto-detect:true`、`auto-detect-timeout-seconds:300`。

## 验证证据
- 单测/真实夹具：
  - `VerifyCommandDetectorTest` 21 例、`VerifyServiceTest` 24 例通过。
  - `RealFixtureVerifyIntegrationTest` 5 例（真实 node/npm/python/mvn）通过：
    - Node 项目：自动 `npm run typecheck` → `npm run test`，PASSED，来源 `package.json`；
    - Python unittest：PASSED（`python -m unittest discover -v`，231ms）；
    - 真实 `python -m venv --without-pip .venv` 项目：`.venv\Scripts\python.exe -m unittest discover -v` PASSED（235ms）；
    - Python 0 测试项目：真实进程 exit=0、输出 `Ran 0 tests`，结果 FAILED 且 `issue`/指纹/提示齐全；
    - Java Maven 项目：`mvn -B -q -DskipTests compile` PASSED（约 5.4–8.9s），生成 `target/classes/demo`。
  - `BackgroundCommandServiceTest` 5 例（真实 Node HTTP 服务 + 子进程）通过：
    - 启动后探测端口并真实可连接；从 `nextOffset` 增量读取只返回新日志；`input` 后回显 `ECHO:hello`；
    - `stop` 后父进程与子进程均退出、端口连接失败、日志仍可读、重复 stop 幂等；
    - 自然退出状态 EXITED / exitCode=0；跨工作区查询/日志/停止被拒绝；`shutdown` 终止全部任务；
    - 输出缓冲逻辑偏移/丢失标记/截断、端口提取去重。
  - `BackgroundCommandToolTest` 7 例通过（动作分发、参数映射、提示、审批风险分类、preflight 仅校验 start）。
  - 定向回归 15 个测试类通过（含 `ReActVerifyIntegrationTest`、`PromptCatalogTest`、`CommandService*Test`、`ProbeToolchainToolTest`、`ToolRegistryTest`、`ReadOnlyToolBatchTest` 等）。

## 踩坑与边界
- Python `unittest discover` 在 `tests/` 缺少 `__init__.py` 时会静默 `Ran 0 tests` 且退出码 0；M2 的 0 测试保护会判 FAILED 并提示，真实夹具用 `tests/__init__.py` 区分“有测试通过”与“0 测试失败”。
- 回归时发现既存 `ToolApprovalRegistryTest.等待超过截止时间按超时记录来源` 期望超时但当前 `ToolApprovalRegistry.await` 按设计无超时持续等待，会挂起；与 M2 无关，本次未修改，后续单独处理测试或补超时语义。
- 后台输出按 UTF-8 解码（Node/Python 常规输出）；Windows cmd 原生 GBK 中文输出可能显示异常，可按需后续改进编码探测。
- 后台命令不纳入文件变更集/自动撤回；模型须在结束后 `stop`，此外有 30 分钟自动回收与进程关闭回收兜底。
- 未做：Docker 容器内后台命令、跨重启任务持久化、前端后台任务管理 UI、pytest 0 测试之外的其他测试框架 0 用例推断。
