# 部署运维手册（Agent Gateway v3）

> 当前状态与测试基线以 [STATUS.md](STATUS.md) 为准；定位与路线图看 [POSITIONING_PLAN.md](POSITIONING_PLAN.md)，当前实现看 [architecture/](architecture/README.md)。

---

## 1. 快速启动（开发环境）

### 1.1 前置依赖

| 依赖 | 版本要求 | 说明 |
|---|---|---|
| Java | 21 | `java -version` |
| Maven | 3.9+ | 用 Trae 内置 `C:\Users\16680\.trae-cn\tools\maven\latest\bin\mvn.cmd` |
| Node | 18+ | `node -v` |
| PostgreSQL | 15+ | localhost:5432 |
| npx | 可用（可选） | MCP filesystem 需要 |

### 1.2 后端（dev）

```powershell
$env:JAVA_HOME = 'C:\Users\16680\.jdks\ms-21.0.11'
$env:DB_URL = 'jdbc:postgresql://localhost:5433/agentkey_vector'   # 本机 5433
$env:DB_USERNAME = 'postgres'
$env:DB_PASSWORD = '<本地数据库密码>'
$env:JWT_SECRET = '<至少 32 字节的随机密钥>'
$env:AES_MASTER_KEY = '<Base64 编码的 16/24/32 字节随机密钥>'
$env:DEEPSEEK_API_KEY = 'sk-your-key'

cd d:\test-code\agent-gateway-v3
& 'C:\Users\16680\.trae-cn\tools\maven\latest\bin\mvn.cmd' spring-boot:run
# 启动成功：Started AgentkeyApplication in X.XXs
```

### 1.3 前端（dev）

```powershell
cd d:\test-code\agent-gateway-v3\frontend
npm install     # 首次
npm run dev     # http://localhost:5173, 代理 /api → 8080
```

### 1.4 后端（desktop 桌面模式，PR-06 / PR-07）

桌面模式不需要预先安装 PostgreSQL 与 Redis：启动时由 `DbLifecycleManager` 在进程内拉起内嵌 PostgreSQL + pgvector，数据默认落在 `~/.lunargold/desktop/db`，首次启动自动建库并执行 Flyway V1~V23。

**运行时清单与构建（P2-08，Windows x64）**：Maven 依赖内置的 zonky 二进制不含 pgvector，需先用脚本注入扩展。

| 组成 | 版本 | 来源 |
|---|---|---|
| PostgreSQL | 16.11.0 | 依赖 `io.zonky.test.postgres:embedded-postgres-binaries-windows-amd64:16.11.0` 内的 `postgres-windows-x86_64.txz` |
| pgvector | 0.8.7 | 社区预编译 `vector.v0.8.7-pg16.zip`（pgvector 官方不发布 Windows 二进制），脚本按固定 SHA-256 校验 |

```powershell
# 产物：build\pg-runtime\pg-runtime-windows-x64-pg16.11.0-vector0.8.7.txz（约 22 MiB；build/ 不入 Git）
powershell -ExecutionPolicy Bypass -File scripts\build-pg-runtime.ps1
```

脚本会校验内置包结构（`bin/`、`lib/`、`share/` 必须直接位于压缩包根目录，符合 zonky 解压约定），把 `vector.dll` 放进 `lib/`、`vector.control` 与升级脚本放进 `share/extension/`，重新打包并打印 SHA-256。升级 pgvector 时同步修改脚本中的版本、URL 与哈希，三者不一致会直接中止。

**一键启动（P2-06，推荐）**：

```powershell
powershell -ExecutionPolicy Bypass -File scripts\dev-desktop.ps1
# 可选参数：-JavaHome <JDK21>、-MavenCmd <mvn.cmd>、-NoOpen、-SkipInstall
```

脚本会自动定位 JDK/Maven（PATH → `MAVEN_HOME` → IDEA 自带）、运行时缺失时先构建、把开发用 AES 密钥持久化到 `build\dev-desktop-data\aes.key`、在独立窗口启动后端并等 `/actuator/health` 就绪，再启动 Vite（5173 已监听则复用）。启动失败会打印 `build\dev-desktop-data\backend.log` 末尾，便于定位端口占用或运行时缺失。

**手工启动（与脚本等价）**：

```powershell
$env:JAVA_HOME = 'C:\Users\16680\.jdks\ms-21.0.11'
# 桌面端用本地令牌替代 JWT，不再需要 JWT_SECRET；API Key 落盘加密仍需要 AES 主密钥
$env:AES_MASTER_KEY = '<Base64 编码的 16/24/32 字节随机密钥>'
# 含 pgvector 的 PostgreSQL 运行时压缩包；未配置时使用依赖内置二进制（不含 pgvector，V3 迁移会失败）
$env:DESKTOP_PG_RUNTIME = (Resolve-Path 'build\pg-runtime\pg-runtime-windows-x64-pg16.11.0-vector0.8.7.txz').Path
$env:DESKTOP_DATA_DIR = 'D:\lunargold-data'      # 可选，默认 ~/.lunargold/desktop
$env:DESKTOP_SERVER_PORT = '8080'               # 可选
$env:DESKTOP_DB_PORT = '0'                      # 0 = 每次启动自动挑空闲端口

& 'C:\Users\16680\.trae-cn\tools\maven\latest\bin\mvn.cmd' spring-boot:run '-Dspring-boot.run.profiles=desktop'
```

**本地身份（PR-07）**：首次启动自动创建本地单用户（默认 `local`，不开放注册），并在 `<data-dir>/local-token` 生成随机令牌；启动日志会打印令牌与文件路径（`DESKTOP_LOG_TOKEN=false` 可关闭）。之后任意请求带上 `Authorization: Bearer <token>`（或 `X-Local-Token`）即可，没有令牌访问受保护接口返回 401。

浏览器开发模式（Vite 5173）有两种配对方式：
1. 前端路由守卫会自动请求 `GET /api/desktop/token` 换取令牌（该接口只接受回环地址、且 `Origin` 必须在 `APP_CORS` 白名单内）；
2. 直接设置 `DESKTOP_DEV_TOKEN=<固定值>`，前端在 localStorage 写入该值即可，适合反复调试。

验证：`GET /api/meta` 应返回 `mode=DESKTOP`、`authMode=LOCAL_SINGLE_USER`，能力集中不含 `DOWNLOAD`；`GET /actuator/health` 为 `UP`；不带令牌访问 `/api/projects` 返回 401；`POST /api/auth/register` 返回 404（桌面端关闭注册）。日志中不应出现任何 Redis 连接记录。

边界：桌面端账号 UI 已隐藏（`mode=DESKTOP` 时不显示账号与安全 tab、用户名和退出入口，`/profile` 重定向到对话），登录/改密接口仍留在路由上但本地用户密码是一次性随机值，实际不可用。一键启动（P2-06）与工作区加固（P2-07）已完成。pgvector 运行时（P2-08）已由 `scripts/build-pg-runtime.ps1` 产出并验证，用 `-Pwith-pg-runtime` 打包时会内置到 jar（见 1.5）；既未内置又未配置 `DESKTOP_PG_RUNTIME` 时 V3 迁移仍会失败。桌面数据库集成测试 `DesktopPgVectorIntegrationTest` 在设置 `DESKTOP_PG_RUNTIME` 时参与 `mvn test`，否则整类跳过。

### 1.5 打包成自包含单 jar（P3-00）

前端与含 pgvector 的数据库运行时都能打进同一个 jar，运行时不依赖 `DESKTOP_PG_RUNTIME`：

```powershell
# 1) 构建含 pgvector 的运行时（同时产出固定名 build\pg-runtime\pg-runtime.txz 供打包使用）
powershell -ExecutionPolicy Bypass -File scripts\build-pg-runtime.ps1

# 2) 构建前端
cd d:\test-code\agent-gateway-v3\frontend
npm run build                       # 产出 frontend/dist

# 3) 打包（两个 profile 可分开使用）
cd ..
$env:JAVA_HOME = 'C:\Users\16680\.jdks\ms-21.0.11'
& 'D:\IDEA\IntelliJ IDEA 2024.1\plugins\maven\lib\maven3\bin\mvn.cmd' -q '-Pwith-frontend,with-pg-runtime' -DskipTests package
# 产物：target\agent-gateway-1.0.0.jar（约 242 MB）
#   BOOT-INF/classes/static/            前端页面与 assets
#   BOOT-INF/classes/desktop/pg-runtime.txz   PostgreSQL 16.11 + pgvector 0.8.7
```

运行只需要 AES 主密钥：

```powershell
$env:AES_MASTER_KEY = '<Base64 编码的 16/24/32 字节随机密钥>'
java -jar target\agent-gateway-1.0.0.jar --spring.profiles.active=desktop
# 浏览器打开 http://127.0.0.1:8080/ ，路由守卫会自动跳到 /chat
```

`with-frontend` 在 `prepare-package` 阶段把 `frontend/dist` 拷进 `classpath:/static`；`with-pg-runtime` 把 `build/pg-runtime/pg-runtime.txz` 拷进 `classpath:/desktop/`。两者都不激活时行为不变（dev 用 Vite、cloud 用 Nginx、桌面端仍可用 `DESKTOP_PG_RUNTIME` 指定外部运行时，且该变量优先级高于内置副本）。后端对无扩展名的非接口路径回 `index.html`（SPA 深链），`/api/**`、`/actuator/**`、`/v3/**`、`/swagger-ui/**` 保持原语义；`/chat`、`/settings` 等 7 条前端路由在安全链中放行，页面权限仍由前端守卫与接口鉴权决定。

实测（Windows x64）：单 jar 以 desktop profile 启动 12 秒就绪，日志为「使用 jar 内置 PostgreSQL 运行时」；全新数据目录执行 V1~V15（`Successfully applied 15 migrations ... now at version v15`，其中 V3 的 `CREATE EXTENSION vector` 成功即证明扩展可用）；`/`、`/chat`、`/settings`、`/login` 返回 200 的 SPA 页面，`/assets/*.js` 200，缺失静态资源 404，`/api/meta` 返回 `DESKTOP`，无令牌 401、本地令牌 200；真实浏览器打开后自动进入 `/chat` 且会话/设置接口正常。

边界：内置运行时只对应构建时的平台（当前仅 Windows x64），跨平台需为每个平台构建各自的 jar；`DESKTOP_EXPOSE_TOKEN_ENDPOINT` 仍为 `true`（前端仍靠该接口换取本地令牌），关闭它需要壳侧注入令牌，属于后续任务。

### 1.6 桌面壳（P3-01 骨架，Electron）

前置：先按 1.5 产出 `target\agent-gateway-1.0.0.jar`（壳查找顺序：`LUNARGOLD_JAR` → 打包后的 `resources/sidecar` → 仓库内 `target/`）。

```powershell
cd d:\test-code\agent-gateway-v3\desktop
npm install          # 首次；需要能下载 Electron 二进制
npm start
```

壳的行为：单实例锁 → 在 127.0.0.1 上选空闲端口拉起侧车（`--spring.profiles.active=desktop --server.port=<port>`，日志追加到 `<data-dir>/sidecar.log`）→ 轮询 `/actuator/health` 直到 200（期间日志一旦出现 `APPLICATION FAILED TO START` / `already in use` 等典型失败会立即报错并附带日志末尾，不必等满 120 秒）→ 加载 `http://127.0.0.1:<port>/`。首次启动自动生成 `<data-dir>/aes.key` 并复用；`JAVA_HOME`、`DESKTOP_DATA_DIR`、`AES_MASTER_KEY` 均可覆盖。

退出与崩溃：关窗或退出时终止侧车整棵进程树；由于内嵌 PostgreSQL 的 postmaster 由 pg_ctl 分离拉起、不在 java 进程树内，会额外按 `<data-dir>/db/postmaster.pid` 单独终止，避免残留进程把数据目录锁死。运行中侧车意外退出会弹「重启本地服务 / 退出」对话框，重启会先补杀游离的 postmaster 再重新拉起（同一数据目录可直接复用）。

验证边界：`desktop/sidecar.js` 已用 node 直驱真实 jar 验证（动态端口、`/api/meta=DESKTOP`、崩溃检测、原地重启 14 秒就绪、终止后 java 与 postmaster 均无残留）；当前自动化环境无交互桌面会话，Electron 窗口本身无法拉起（最小示例退出码 1），需在本机桌面执行 `npm start` 人工确认窗口渲染与双开时的单实例行为。`DESKTOP_EXPOSE_TOKEN_ENDPOINT` 仍为 `true`（前端仍靠该接口换取本地令牌），关闭它需要壳侧注入令牌，属于后续任务。

### 1.7 裁剪私有 JRE（P3-03，jlink）

桌面端安装包不假设用户机器装有 Java，用 jlink 从 JDK 21 裁剪一份约 49 MiB 的私有运行时：

```powershell
# 产物：build\desktop-runtime\jre（build/ 不入 Git）
powershell -ExecutionPolicy Bypass -File scripts\build-desktop-runtime.ps1
```

脚本自动定位 JDK 21（JAVA_HOME 指向其他主版本时回退到本机默认安装位置），模块清单（19 个，含 `jdk.crypto.ec`、`jdk.localedata` + `--include-locales=zh,en`）写在脚本参数里，漏模块会以 `NoClassDefFoundError` 形式快速失败，补齐后重跑即可。桌面壳打包态优先使用 `resources/jre/bin/java.exe`（由 electron-builder extraResources 复制，P3-04），开发态仍走 `JAVA_HOME`/PATH。

冒烟（裁剪 JRE 直跑自包含 jar）：历史实测 12 秒就绪、当时 Flyway 至 V15、`/actuator/health` UP、`/` 返回 SPA。注意：本机曾因安全软件/文件过滤驱动干扰导致 `initdb` 在 bootstrap 阶段必现 `could not create lock file "postmaster.pid": File exists`，与 JRE 无关；2026-11-19 在全新 GUID 的 `target` 隔离目录复跑 P7-01 定向测试仍为 6 errors、0 条进入业务断言，排除旧临时目录或残留 pid。应在干净 CI/机器复跑，或由安全软件管理员排查/放行隔离目录；不要修改业务断言绕过。若新机器首启失败，先按 `sidecar.log` 确认是否卡在 initdb。

---

## 2. 环境变量完整清单

| 变量 | 默认值 | 说明 |
|---|---|---|
| `DEEPSEEK_API_KEY` | — | **必须** |
| `DB_URL` | `jdbc:postgresql://localhost:5433/agentkey_vector` | JDBC URL |
| `DB_USERNAME` | `postgres` | 数据库用户 |
| `DB_PASSWORD` | 空 | dev 也必须显式配置，不保存默认密码 |
| `JPA_DDL_AUTO` | `validate` | dev profile 覆盖为 `update`，prod 固定 `validate` |
| `JWT_SECRET` | 无 | dev/prod **必须**，UTF-8 至少 32 字节；desktop 不需要（本地令牌替代） |
| `AES_MASTER_KEY` | 无 | **必须**，Base64 解码后为 16/24/32 字节 |
| `MCP_ENABLED` | `false` | 默认关闭；关闭时不创建 MCP client、不注册 MCP 工具 |
| `MCP_FS_TMPDIR` | `java.io.tmpdir` | stdio 初始安全根目录；项目工作区通过 MCP Roots 动态追加 |
| `MCP_FILESYSTEM_PACKAGE` | `@modelcontextprotocol/server-filesystem@2.2.0` | 固定包版本，避免拉取不可审计的最新代码 |
| `TAVILY_API_KEY` | — | web_search，可选；配置兜底。正常入口是 设置 → 模型服务 保存 `TAVILY` Key 并打开「联网搜索」开关（默认关闭） |
| `SERVER_PORT` | `8080` | |
| `WORKSPACE_COMMAND_TIMEOUT_SECONDS` | **120** | 默认命令超时（已从 60 升级）|
| `WORKSPACE_COMMAND_MAX_TIMEOUT_SECONDS` | **600** | Agent 可传的最大 timeout（已从 300 升级）|
| `WORKSPACE_COMMAND_ALLOWED` | npm,node,git,mvn,... | restricted 模式白名单；shell 模式的默认允许列表与之同源 |
| `WORKSPACE_COMMAND_MODE` | `restricted` | `shell` / `restricted`；desktop 在 `application-desktop.yml` 覆盖为 `shell`，Web/多租户保持 `restricted` |
| `WORKSPACE_COMMAND_SHELL_TYPE` | `cmd` | 仅 Windows：`cmd` / `powershell`；POSIX 固定 `/bin/sh` |
| `WORKSPACE_COMMAND_ALLOW` | 空 | shell 模式允许规则兜底（换行/逗号分隔）；用户在设置页保存后优先用用户规则 |
| `WORKSPACE_COMMAND_DENY` | 空 | shell 模式额外拒绝规则；内置拒绝项始终生效 |
| `WORKSPACE_COMMAND_SANDBOX_MODE` | `full`（服务端）/ `workspace-write`（桌面端） | 沙箱档位：`read-only` / `workspace-write` / `full`；桌面端 P2-8 起默认 `workspace-write`（低完整性，工具链零授权） |
| `WORKSPACE_COMMAND_SANDBOX_NETWORK` | `false` | 隔离生效时是否允许联网（服务端全局开关；项目级可在工作区 `.lunargold/sandbox.json` 用 `{"network": true}` 覆盖）；`full` 档无意义；低完整性启动器不按此开关断网 |
| `WORKSPACE_COMMAND_SANDBOX_WINDOWS_LAUNCHER` | `auto` | Windows 启动器：`auto` / `lowil`（默认低完整性）、`appcontainer`（严格模式）、`job-object`（不隔离） |
| `WORKSPACE_COMMAND_SANDBOX_RELAX_ALLOWLIST` | `true` | 沙箱隔离生效时允许列表放宽为任意命令（内置/用户拒绝列表仍生效） |
| `WORKSPACE_JAVA_HOME` | C:/Users/16680/.jdks/ms-21.0.11 | 找不到 java 时的兜底 |
| `WORKSPACE_MAVEN_HOME` | D:/IDEA/.../maven3 | 找不到 mvn 时的兜底 |
| `DESKTOP_PG_RUNTIME` | 空 | 仅 desktop：含 pgvector 的 PostgreSQL 运行时压缩包路径，由 `scripts/build-pg-runtime.ps1` 产出；留空则用依赖内置二进制（不含 pgvector） |
| `DESKTOP_DATA_DIR` | `~/.lunargold/desktop` | 仅 desktop：本地数据根目录，数据库在 `<data-dir>/db` |
| `DESKTOP_DB_PORT` | `0` | 仅 desktop：内嵌库端口，`0` 表示每次启动自动挑空闲端口 |
| `DESKTOP_SERVER_PORT` | `8080` | 仅 desktop：HTTP 端口 |
| `DESKTOP_LOCAL_USERNAME` | `local` | 仅 desktop：本地单用户用户名，首次启动自动建号 |
| `DESKTOP_DEV_TOKEN` | 空 | 仅 desktop：额外的固定令牌，供浏览器开发模式配对 |
| `DESKTOP_LOG_TOKEN` | `true` | 仅 desktop：启动日志是否打印本地令牌 |
| `DESKTOP_EXPOSE_TOKEN_ENDPOINT` | `true` | 仅 desktop：是否开放 `GET /api/desktop/token`（仅回环地址 + 来源白名单）；打包发布应置 `false` |

> `REDIS_*` 与 `DB_URL` 只对 `dev`/`prod` 生效；`desktop` 排除了 Redis 自动配置并自行创建数据源，这两组变量会被忽略。
>
> 联网搜索默认关闭。用户在 设置 → 模型服务 保存 Tavily Key（provider `TAVILY`）后，开关才可打开；只有「开关已开 + Key 可用」时模型才能看到 `web_search` / `fetch_webpage`。环境变量 `TAVILY_API_KEY` 仅作运维兜底，用户 Key 优先。

---

## 3. 端口与健康检查

| 端口 | 用途 |
|---|---|
| `8080` | 后端 HTTP + SSE + Actuator |
| `5173` | 前端 Vite dev |
| 自动分配（desktop） | 内嵌 PostgreSQL，仅监听 `127.0.0.1`，端口见启动日志「本地数据库已启动」 |

| 端点 | 认证 | 说明 |
|---|---|---|
| `GET /actuator/health` | 匿名 | UP = 容器 + DB 都通 |
| `GET /actuator/prometheus` | 匿名 | Prometheus metrics |
| `GET /api/meta` | 匿名 | 部署模式、能力集合与下载声明 |
| `GET /api/agent/metrics` | 需登录 | 当前用户工具调用统计，可按 projectId 过滤 |
| `GET /api/mcp/status` | 需登录 + `MCP_READ` | MCP server 熔断状态；cloud 返回 404 |

---

## 4. 数据库迁移

dev 环境关闭 Flyway，以 `ddl-auto=update` 自动建表；prod 与 desktop 启动时自动执行 Flyway，并以 `ddl-auto=validate` 校验实体。

当前迁移到 **Flyway V35**：
- V13 为 `pending_file_change` 增加 `turn_id`，支持按轮次撤回；V14 补建该表，V15 为 `user.email` 增加唯一索引。
- V16/V17/V18 增加 `agent_run`、`agent_run_event`、`tool_approval` 与 Run token 统计。
- V19/V21 增加审批决策来源与客户端标识，V20 增加 API 客户端凭证。
- V22 增加 `agent_run.plan_json`（计划快照）；V23 增加 `agent_run.checkpoint_json`（Run 断点续跑）。
- V33 增加 `agent_rule.migrated`（规则文件迁移标记）；V34 清理已并入系统提示的内置规则；V35 增加 `user_setting.command_allow/command_deny`（命令执行允许/拒绝列表，见 [COMMAND_SHELL_MODE_PLAN.md](COMMAND_SHELL_MODE_PLAN.md)）。
- **全新库顺序缺陷已修复**：原始 V13 会先于 V14 对不存在的表执行 ALTER。PR-06 新增 `PendingFileChangePrecheckCallback`，在 `beforeMigrate` 一次幂等预检中按 V14 最终结构预建该表，随后 V13/V14 均为空操作；存量库不受影响，已执行迁移未被修改。
- **Boot 4 依赖要求**：必须使用 `spring-boot-starter-flyway`。只引 `flyway-core` 时 Flyway 自动配置不会加载，启动会跳过迁移并直接被 JPA `validate` 报 `missing table`。

其他关键表：
- `agent_mcp_server_status` — MCP 熔断状态
- `agent_rule` — Agent 指令库（含会话自动提炼结果）

---

## 5. MCP 开关与熔断恢复

MCP 默认关闭：`MCP_ENABLED=false` 时不创建 MCP client、不注册工具；启用 client 后，`McpGlobalSwitch` 运行时开关默认仍为关闭，需要在设置页显式启用。写入、编辑、创建目录、移动和删除类 MCP 工具必须审批，`AUTO` / `FULL` 也不能默认绕过。

熔断触发：某 server 连续 3 次失败 → 标记 DOWN，默认冷却 5 分钟（`MCP_COOLDOWN_MS`）。
冷却期间：该 server 的 MCP 工具调用直接拒绝（不降级到内置等价工具）。
恢复：等冷却到期后放行探测调用；健康监控默认每 30 秒探活（`MCP_PROBE_INTERVAL_MS`）。

---

## 6. 常见问题速查

| 现象 | 排查 |
|---|---|
| 后端启动 8080 被占用 | `Stop-Process -Id <PID> -Force` |
| 前端"网络连接不稳定" | CorsFilter allowedMethods 补 PATCH |
| CodeMirror 绿标记错位 | 编辑后 diff 过时（预期行为），重新生成 diff |
| vue-tsc `DecorationSet only refers to a type` | `Decoration.set(entries, true)` 第二个参数 instance |
| Agent 试 `cmd /c mvn` 被拦 | `restricted` 模式的预期行为，看后端友好错误提示让 Agent 直接用 `mvn`；桌面 shell 模式（默认）允许，但会进入审批 |
| Agent 审批卡批准后下一张不显示 | **已修复**，刷新前端即可（加了 `!a.resolved` 过滤）|
| 监控面板 P95 显示 0 | **已修复**，需要 Timer 配 `publishPercentiles` 且有足够样本 |
| `SessionMemoryAdvisor` 不生效 | 必须 `@Bean` 注册到 Spring AI advisor 链 |

---

## 7. 冒烟测试 Checklist（一页纸）

> 改完代码至少跑这些。dev 环境先重启后端（ddl-auto=update 会自动建新表）。

| # | 测试 | 命令 / 操作 | 预期 |
|---|---|---|---|
| 1 | 后端健康 | `curl http://localhost:8080/actuator/health` | `"status":"UP"` |
| 2 | 接口列表 | `curl http://localhost:8080/v3/api-docs` | 200 + JSON |
| 3 | 编译+测试 | `mvn compile test -q` | 退出码 0 |
| 4 | 前端类型 | `cd frontend && node node_modules/vue-tsc/bin/vue-tsc.js --noEmit` | 退出码 0 |
| 5 | 对话正常 | 发 "列出 src 下所有 .java 文件" | Agent 调 list_dir / search_files |
| 6 | 审批流 | 发 "写一个 test.txt 文件，内容 hello" | Agent 要 approve → 批准卡出现 → 点批准 → **下一张审批卡也能正常出现** |
| 7 | 文件审查 | 审批通过后看输入框上方 | "1 个文件改动待审查" → 点展开看 inline diff |
| 8 | 监控面板 | 右侧 dock 点「监控」tab | 有 overview 卡片 + 工具排行表（刚跑过工具调用）|
| 9 | 追踪面板 | 右侧 dock 点「追踪」tab | Overview 轮次 ≥ 1、工具调用 ≥ 1 |
| 10 | 命令规则 | 设置页「命令执行」保存 `npm *`，再让 Agent 跑 `npm test` | shell：进入审批并执行；命令未命中允许列表时**审批前**就返回提示；`git push --force` 在审批前被拒 |

---

## 8. 命令执行（shell 模式与允许列表）

> 设计、批次与验收见 [COMMAND_SHELL_MODE_PLAN.md](COMMAND_SHELL_MODE_PLAN.md)；沙箱选型见 [SANDBOX_PLAN.md](SANDBOX_PLAN.md)。

| 项 | 说明 |
|---|---|
| 执行模式 | `workspace.command.mode`：`shell` 把整条命令交给平台 shell（desktop 默认）；`restricted` 走 token 化 + 程序白名单（Web/多租户/测试）。设置页不暴露该开关 |
| Windows shell | `workspace.command.shell-type=cmd`（默认）或 `powershell`；POSIX 固定 `/bin/sh -c` |
| 允许列表 | 用户级 `user_setting.command_allow`，设置页「命令执行」维护；留空使用内置默认（`ShellCommandPolicy.defaultAllow()`） |
| 拒绝列表 | 用户级 `command_deny` 追加在内置拒绝项之后；内置项（`rm -rf /`、`git push --force`、`| sh` 等）不可删除 |
| 审批 | `MANUAL`/`AUTO` 逐条审批，shell 模式在审批卡标注「Shell 模式」；`FULL` 自动执行，切换时二次确认「金月将拥有完全权限」 |
| 预检 | 模式、元字符（restricted）、允许/拒绝列表中的确定性错误在创建审批**之前**返回模型，不会出现「批准后才报错」 |
| 沙箱档位 | `workspace.command.sandbox.mode`：`read-only` / `workspace-write` / `full`；服务端默认 `full`，桌面端 P2-8 起默认 `workspace-write`。Windows 默认用**低完整性**隔离：命令令牌降到 Low，工作区与缓存目录标 Low，因此 `java`/`mvn`/`node` 装在哪儿都能用、不需要任何授权；失败自动回退宿主并在输出尾部标注「沙箱未生效」；隔离未生效时审批卡与工具描述写「未强制」 |
| 沙箱网络 | 全局 `workspace.command.sandbox.network`（默认 false）；项目级可在工作区 `.lunargold/sandbox.json` 写 `{"network": true}` 覆盖。默认断网只在 `appcontainer` 下成立（不追加 `internetClient`）；Docker 用 `--network=none`，network=true 时 `--network=bridge`。低完整性启动器不拦网络 |
| 沙箱严格模式 | `windows-launcher=appcontainer` 时改用 AppContainer：默认断网、按包 SID 逐目录授权，但不再自动给工具链目录授权（会在目录 ACL 留下包 SID，导致低完整性模式读不到该目录）；切回默认前执行 `scripts/sandbox-revoke-grants.ps1 -Apply` 回收 |
| 排查 | 后端日志 `CommandService` 记录命令、退出码、耗时、超时/取消；规则被拒时错误文案包含命中的规则或「未在允许列表内」 |
| 多租户 | 规则按 `userId` 存储，工具执行时经 `WorkspaceContext.userId` 读取；系统后台命令无用户上下文时回落 yml 配置 |
