# 2026-12-27 SQLite 全量切换（全环境统一 SQLite）

分支：`feat/sqlite-migration`（基于 `master` 的 `4c2cd15`），在 spike 4/4 通过后按确认执行全量切换。
用户确认范围：**全环境统一 SQLite**（desktop/dev/prod 全部切换），**旧桌面端 PostgreSQL 数据不做迁移，直接新建空库/可删除**。

## 改动清单

### 1. Flyway 基线

- 把 spike 验证通过的候选基线提升为 `src/main/resources/db/migration/V1__init.sql`：14 张业务表 + 关键唯一约束/索引/3 个级联外键，不含已下线的 document/vector 表与 PostgreSQL 专属扩展/类型。
- 删除旧 `V2__*` ~ `V40__*`（共 39 个旧 PG 迁移）。
- 删除 `PendingFileChangePrecheckCallback`：它只在旧 `V1~V40` 顺序里为 V13 提前用 `BIGSERIAL` 建表；统一基线后不仅过时，还会在 SQLite 空库 `BEFORE_MIGRATE` 阶段抢先建表导致 V1 失败。

### 2. 配置与连接池

- `application.yml`：`jdbc:sqlite:${DB_PATH:./data/lunargold.db}?journal_mode=WAL&busy_timeout=5000&foreign_keys=on`；驱动 `org.sqlite.JDBC`；方言 `com.capsule.agentkey.config.SqliteDialect`；Hikari `maximum-pool-size=4 / minimum-idle=1`；Flyway 默认启用、`ddl-auto=validate`。
- `application-dev.yml`（本地忽略文件）：默认库 `./build/dev-db/lunargold.db`，同样 Flyway + validate（不再用 `ddl-auto=update` 让 Hibernate 在 SQLite 上改表）。
- `application-desktop.yml`：去掉 `pg-runtime` / `db-port` 配置，保留 `data-dir`；注释更新为本地 SQLite。
- `DesktopDataSourceConfig`：仅创建指向 `DbLifecycleManager.jdbcUrl()` 的 Hikari 池（`org.sqlite.JDBC`，4/1）。
- `DbLifecycleManager`：重写为 SQLite 文件定位 + 目录初始化 + 健康检查，数据库固定为 `<data-dir>/db/lunargold.db`，不再启动/关闭内嵌 PostgreSQL、不再维护 `postmaster.pid`。
- 保留 spike 引入的 `config/SqliteDialect`（仅把整数族视为等价，修正 Hibernate 7.4 `equivalentTypes(BIGINT, INTEGER)` 方向性误报）。

### 3. 依赖与构建脚本

- `pom.xml`：保留 `hibernate-community-dialects` + `sqlite-jdbc`；删除 `postgresql` 驱动、`flyway-database-postgresql`、`embedded-postgres` 及 Windows 测试二进制；删除 `with-pg-runtime` profile。
- 删除 `scripts/build-pg-runtime.ps1`。
- `scripts/build-desktop-installer.ps1`：去掉 PG 运行时构建/校验，Maven 改为 `-Pwith-frontend`，jar 必需条目只校验 `BOOT-INF/classes/static/index.html`。
- `scripts/build-compliance.ps1`：移除 PG/pgvector 许可文本与 runtime SBOM 组件。
- `scripts/licenses-config.xml`：移除 `flyway-database-postgresql` 条目。
- `scripts/dev-desktop.ps1` / `resume-e2e.ps1` / `cli-e2e.ps1`：移除 `DESKTOP_PG_RUNTIME`、PG 运行时探测与 `postmaster.pid` 清理逻辑。
- `docker-compose.yml` / `.env.example`：移除 postgres 服务与 `DB_URL/DB_USERNAME/DB_PASSWORD`，改为 `DB_PATH=/app/data/lunargold.db` + `dbdata` 卷。

### 4. 桌面端代码与文档

- `desktop/sidecar.js`：删除 `postmaster.pid` 查杀；`stopSidecar` 只终止 Java 进程树。
- `desktop/main.js` / `diagnostics.js`：错误分类 `PG_INIT_FAILED` → `DB_INIT_FAILED`（匹配 SQLite/Flyway/数据库目录错误），提示文案改为本地数据库；jar 构建提示改为 `-Pwith-frontend`。
- `desktop/updater.js`：删除回滚后清理 `postmaster.pid`。
- `desktop/real-sse-smoke.cjs`：移除 PG 运行时文件/env 前置断言与 postmaster 清理。
- README / PRIVACY / NOTICE（中英文）：更新为本地 SQLite 数据库、runtime SBOM 不再含 PG/pgvector。
- `selfknowledge/self-facts.json` 与 `KeywordFactExtractor`：数据库事实更新为 SQLite；`eval/self-knowledge-datasets/golden-questions.json` 关键点 `PostgreSQL` → `SQLite`。

### 5. 非 desktop 模式自动创建数据库父目录（复核补充）

- 问题：`application.yml` 默认 `./data/lunargold.db`、dev 默认 `./build/dev-db/lunargold.db`，父目录不存在时 sqlite-jdbc 会启动失败；原 `DbLifecycleManager.start()` 只在 desktop profile 生效。
- 修复：新增 `config/SqliteDataDirectoryInitializer`，以 `BeanFactoryPostProcessor` 在 DataSource / Flyway 实例化前解析 `spring.datasource.url` 的 SQLite 文件路径并 `Files.createDirectories` 父目录；desktop profile 跳过（仍由 `DbLifecycleManager.start()` 负责）。`:memory:` / 非 SQLite URL 不做处理。
- 验证：`SqliteDataDirectoryInitializerTest` 4 tests 通过；打包 jar 以 dev profile + 不存在的嵌套 `DB_PATH`（`build/dev-smoke-data/nested/dir/lunargold.db`）启动成功，日志显示首次自动创建目录、Flyway 应用 V1、Hibernate 启动查询执行成功、`Started AgentkeyApplication in 15.392 seconds`（`/actuator/health` 503 因本机未起 Redis 的降级状态，与 SQLite 无关）。

### 6. 测试基础设施

- 删除 `EmbeddedPgSupport`、`FlywayV18MigrationAcceptanceTest`、spike 测试目录/配置/候选基线。
- 新增 `FlywaySqliteBaselineAcceptanceTest`：临时 SQLite 文件上跑空库迁移到 V1，断言 14 张表、关键列类型/可空性/默认约束、唯一/命名索引、部分唯一索引、`foreign_keys=ON` 拒绝孤儿事件、重复 migrate 为 0 且 validate 通过。
- `RestartRecoveryAndMultiInstanceAcceptanceTest`：改为临时 SQLite 文件库 + `db/migration` 全量迁移 + `SqliteDialect` + validate，不再依赖 `DESKTOP_PG_RUNTIME`，可离线运行。
- `DbLifecycleManagerTest`：改为验证 `<data-dir>/db/lunargold.db` 定位、启动创建目录、健康检查创建文件、连接带上 WAL / busy_timeout=5000 / foreign_keys=1。

## 验证

- 定向测试：`FlywaySqliteBaselineAcceptanceTest`（3）、`RestartRecoveryAndMultiInstanceAcceptanceTest`（5）、`DbLifecycleManagerTest`（3）共 **11 tests / 0 failures / 0 errors**；`SqliteDataDirectoryInitializerTest` **4 tests / 0 failures / 0 errors**。
- 全量后端：`mvn -B test` **1323 tests / 0 failures / 0 errors / 14 skipped**，BUILD SUCCESS。
- 首轮全量发现 2 个非 SQLite 迁移引起的失败并处理：
  - `V40MigrationScopeTest` 断言已删除的 `V40__add_pending_file_change_blob.sql` 存在 → 随旧 PG 迁移一并删除。
  - `RunDisconnectHttpAcceptanceTest` 的 Mockito 替身把 callback 参数下标写错（16/15，实际 `execute` 共 16 参）导致 `ArrayIndexOutOfBoundsException`，属于 SQLite 迁移前的既有测试 bug → 改为 14/15 后通过。
- 桌面 JS 语法检查：`node --check` 通过（sidecar/main/diagnostics/updater/real-sse-smoke）。
- 实机启动冒烟（desktop profile）：执行 `mvn -DskipTests package` 后以 desktop profile 启动 `target/agent-gateway-1.0.0.jar`（临时 `DESKTOP_DATA_DIR`），日志确认 `DbLifecycleManager` 就绪、Flyway 应用 `1 - init`、Hibernate validate 通过、`Started AgentkeyApplication in 15.097 seconds`，`<data-dir>/db/lunargold.db` 及 `-wal`/`-shm` 正常生成。
- 实机启动冒烟（dev profile + 父目录不存在）：`DB_PATH` 指向 `build/dev-smoke-data/nested/dir/lunargold.db`（启动前目录不存在），日志确认自动创建目录、Flyway 应用 V1、启动查询成功、`Started AgentkeyApplication in 15.392 seconds`。
- 未执行：Electron 安装包构建、真实桌面 SSE 冒烟、Playwright（前端未改）。

## 0.1.8 打包与安装包验收（2026-12-28）

- 版本 bump：`desktop/package.json` / `desktop/package-lock.json` 0.1.7 → 0.1.8，提交 `8757939 chore(release): bump 版本 0.1.7 → 0.1.8`。
- 打包：`scripts/build-desktop-installer.ps1 -JavaHome <jdk21> -SkipInstall -PackRoot build/desktop-pack` 成功（含前端构建、`mvn -Pwith-frontend verify` 全量测试、JRE 裁剪、合规生成、electron-builder）。
  - 产物：`release/installer/LunarGold-Setup-0.1.8.exe`（305.86 MiB，未签名，`latest.yml` version=0.1.8）；unpacked 636.78 MiB。
  - 内置 payload 校验：含 `resources/sidecar/agent-gateway-1.0.0.jar`、私有 JRE、Node 运行时、合规文件；jar 内含 `sqlite-jdbc-3.53.4.0` 与 `hibernate-community-dialects-7.4.13.Final`，无 postgresql/zonky。
  - 合规：`SBOM.json` 刷新为 216 个组件（0 个 PostgreSQL/zonky 组件，含 sqlite-jdbc）；`NOTICE` / `NOTICE.en` 计数与组件列表同步为 216 个（Apache-2.0 184、MIT 11、BSD-3-Clause 8 等），并重新打进安装包。
- 静默安装/卸载：`LunarGold-Setup-0.1.8.exe /S /D=<workspace>\build\installed-0.1.8` 退出码 0，落盘 249 文件 / 637 MiB；`Uninstall lunar-gold.exe /S` 退出码 0，目标目录清理干净。
- 安装后实机启动：隔离 `DESKTOP_DATA_DIR` 启动已安装的 `lunar-gold.exe`，Electron 主进程 + Java sidecar 正常拉起，自动创建 `db/lunargold.db`（含 `-wal` / `-shm`）、`local-token`、`aes.key`、默认工作区；sidecar 日志 `Started AgentkeyApplication in 12.024 seconds`（端口 52980），前端实际调用 `MetaController.meta`、`DesktopTokenController.token`、`SettingsController.listModels`、`ProjectController.list`、`ChatSessionController.listSessions` 等接口成功，`ProjectService` 写入默认项目与工作区绑定（SQLite 读写验证）。
- 未验证/待人工：安装包未签名；自动更新升级链路未跑；测试安装已卸载，`build/installed-data-0.1.8` 为隔离测试数据（build 已忽略）。

### 0.1.8 安装版真实模型与重启验收（2026-12-28）

- 清理旧桌面数据：删除 `~/.lunargold/desktop/db` 下旧 PG 文件/目录（`base`、`global`、`pg_*`、`PG_VERSION`、`postgresql*.conf` 等），仅保留 `lunargold.db`、`-wal`、`-shm`，应用正常读写 SQLite。
- 安装版（`D:\AgentKeyPack\lunar-gold`，默认数据目录）通过本地 API + 真实模型网关（`deepseek-v4.1-flash`，BaseURL `https://maas.qianwenaiapi.com/compatible-mode/v1`）4 轮全通过：
  1. 简单对话新会话 → `SQLite 测试通过`，`agent_run` SUCCEEDED。
  2. `read_file` 工具读取 `sqlite-read-test.md` → 正确返回内容，无审批。
  3. 上传附件（`sqlite-attachment.txt`，34 字节，`content_text` 落库）→ 模型正确复述 `附件读写通过 20261228`。
  4. `write_file` 写 `sqlite-write-test.txt` → 触发 `approval_required`，审批接口返回 200 → 文件内容 `sqlite-ok`，`tool_approval=1`、`pending_file_change=1`。
- 异常退出恢复 + 重启持久化：强制结束后重新启动，应用先显示“上次没有正常退出”诊断卡片（`v0.1.8`）；点击“继续启动”后 sidecar 在 10.933s 启动（新端口 62683），SQLite 数据完整保留：`chat_session=2`、`chat_message=8`、`agent_run=4`、`agent_run_event=42`、`chat_attachment=1`、`tool_approval=1`、`pending_file_change=1`；`/api/agent/sessions/1/messages` 返回 6 条历史消息；重启后日志无 `SQLITE_BUSY` / `ERROR`。
- 撤回：`POST /api/file-changes/revert-run?sessionId=2&runId=4` 返回 `{ok:true,count:1,failed:0}`，`sqlite-write-test.txt` 被删除。
- 发现与处理：
  - 自定义 BaseURL 必须显式带版本路径前缀（如 `/v1`，Spring AI 2.0.2 底层 OpenAI SDK 直接使用该 baseUrl）；测试首次填 `.../compatible-mode` 导致 404 `Unknown`，补 `/v1` 后正常。**后端不自动补 `/v1`**（不同厂商前缀不同：智谱 `/api/paas/v4`、火山 `/api/v3`、Gemini `/v1beta/openai`）；已在 `KeysView.vue` 的 BaseURL 占位符与提示中明确“需包含版本路径前缀”。
  - `/api/meta` 返回 `version: 0.1.4`（`application.yml` `app.version` 默认值长期未随桌面版本更新）；已改为 `0.1.8`，并在 `desktop/main.js` 启动侧车时注入 `APP_VERSION: app.getVersion()`，以后发版不再漂移。
- 测试会话/附件/审批记录保留在安装版默认 SQLite 中供查看；未自动清理（批量删除被安全策略拦截），测试工作区读文件已移除，测试写文件已通过撤回删除。

## 注意与遗留

- 旧桌面端 PostgreSQL 数据目录（`<data-dir>/db` 下的 PG 文件）不会被新代码读取；如需重置直接删除数据目录即可。
- 旧 PG trigram 全文消息索引无 SQLite 等价索引，搜索走 `LIKE`；若后续数据量增大导致搜索变慢再评估 FTS5。
- `application-dev.yml` 被 `.gitignore` 排除，本地已更新；其他环境以 `application.yml` 默认值或 `DB_PATH` 为准。
- 并发注意：当前 `maximum-pool-size=4` + `busy_timeout=5000` 足够单机日常；若将来并行子智能体/SSE 落事件偶发 `SQLITE_BUSY_SNAPSHOT`（读事务中途升级写事务时 busy_timeout 不一定等待），把池调为 1 或在 URL 加 `transaction_mode=IMMEDIATE` 即可根治。
- `SBOM.json` / `NOTICE` 已在 0.1.8 打包时刷新（216 个组件、0 个 PG 组件）；正式发布前如依赖再有变动，仍需重新运行 `scripts/build-compliance.ps1` 核对。
