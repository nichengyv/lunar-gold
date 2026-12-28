# 2026-12-27 SQLite 迁移兼容性 spike

分支：`feat/sqlite-migration`（基于 `master` 的 `4c2cd15`），spike + 全量切换已在 `94d24cc` 提交。

## 结论

4 项验证全部通过；但有 3 个必须带进正式迁移的兼容性发现，不是无坑直改。

测试：`SqliteCompatibilitySpikeTest` **4 tests / 0 failures / 0 errors**。

## 验证结果

1. **Boot 4.1.2 / Hibernate 7.4.13 + SQLiteDialect 启动**
   - 依赖：`hibernate-community-dialects:7.4.13.Final`（与 Boot 管理版本一致）+ `org.xerial:sqlite-jdbc`（Boot 管理 3.53.4.0）。
   - Flyway 12.4.0 的 `flyway-core` 已内置 SQLite 支持，无需额外模块。
   - 最小 Spring Boot 上下文（仅 DataSource/JPA/Flyway + 14 个实体仓库）可启动。
2. **SQLite V1 基线**
   - 候选基线在 `src/test/resources/db/sqlite-spike/V1__init.sql`：14 张表 + 关键唯一约束/索引/3 个级联外键，不含已下线的 document/vector 表。
   - Flyway 迁移成功后 `ddl-auto=validate` 通过。
3. **PRAGMA 与并发**
   - JDBC URL 参数 `?journal_mode=WAL&busy_timeout=5000&foreign_keys=on` 在池中全部连接生效（同时占用 4 条连接逐条查 PRAGMA 验证）。
   - Hikari `maximum-pool-size=4` 下 2 写线程 × 15 条 + 2 读线程并发，无 `SQLITE_BUSY`。
   - `foreign_keys=ON` 生效：不存在的 `run_id` 插入被 FK 拒绝；同 run 重复 seq 被唯一约束拒绝。
4. **附件/事件读写**
   - `ChatAttachment` 中文与长文本往返一致、按 messageId 查询正常。
   - `AgentRunEvent` 写入、seq 重放查询、`findMaxSeqByRunId`、`findFirstModelChunkTimes` 均正常。

## 必须处理的兼容性发现

1. **SQLite 自增主键必须是 `INTEGER PRIMARY KEY`**，不能写 `BIGINT PRIMARY KEY`；否则 SQLite 不把它当 rowid 别名，Hibernate 拿不到自增 id（实测 id 为 null，随后外键失败）。
2. **Hibernate 7.4 `Dialect.equivalentTypes(BIGINT, INTEGER)` 有方向性缺陷**：expected 为 Long 的 BIGINT、实际列类型为 INTEGER 时返回 false，导致 desktop/prod 的 `ddl-auto=validate` 报 `found [integer], expecting [bigint]`。
   - 解决：新增 `com.capsule.agentkey.config.SqliteDialect extends SQLiteDialect`，仅把整数类型族（TINYINT/SMALLINT/INTEGER/BIGINT）视为等价；SQLite 内部本就是 64 位 INTEGER。
3. **两个 `columnDefinition` 会卡 validate**：`AgentRule.migrated` 的 `boolean default false` 与 `AgentRun.cacheReadTokens` 的 `BIGINT DEFAULT 0` 被 Hibernate 当成期望列类型名比较；已移除 `columnDefinition`（默认值由 Flyway 基线负责，其他 `columnDefinition="TEXT"` 正常）。

## 全量切换前待办

- 把候选基线移到 `src/main/resources/db/migration/V1__init.sql`，删除旧 V2~V40 与 `document`/`vector` 残留（用户已确认旧数据可删）。
- 统一 `application*.yml`：SQLite URL/驱动/方言/池参数/PRAGMA，desktop 文件路径接入 `DbLifecycleManager`，删除 embedded PG 启动链路。
- 移除 `postgresql` 驱动、embedded PG 依赖与相关脚本；清理 `ILIKE`、PG 专属原生 SQL/索引。
- 把测试基础设施从 `EmbeddedPgSupport` 切到临时 SQLite 文件并跑全量后端测试。
- 旧 PG trigram 全文搜索索引无 SQLite 等价索引，改用 LIKE；如搜索性能明显下降再评估 FTS5。

> 以上全量切换已于 2026-12-27 完成并验证通过，执行记录见 [2026-12-27-sqlite-full-switch.md](2026-12-27-sqlite-full-switch.md)。
