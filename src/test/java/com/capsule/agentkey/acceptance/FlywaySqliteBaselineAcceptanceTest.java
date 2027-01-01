package com.capsule.agentkey.acceptance;

import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * A：空库执行 SQLite 全量迁移（V1__init.sql 基线 + V2 增量）的验收：
 * 断言 14 张业务表、关键列类型/可空性、唯一约束/索引、外键约束与幂等性。
 *
 * <p>全环境统一 SQLite 后不再依赖外部 PostgreSQL 运行时，测试使用临时 SQLite 文件离线运行。</p>
 */
class FlywaySqliteBaselineAcceptanceTest {

    @TempDir
    static Path dataDir;

    private static String jdbcUrl;
    private static Flyway flyway;

    @BeforeAll
    static void start() throws Exception {
        jdbcUrl = "jdbc:sqlite:" + dataDir.resolve("lunargold.db")
                + "?journal_mode=WAL&busy_timeout=5000&foreign_keys=on";
        flyway = Flyway.configure()
                .dataSource(jdbcUrl, "", "")
                .locations("classpath:db/migration")
                .load();
    }

    @Test
    void 空库全量迁移到基线且结构完整() throws SQLException {
        assertNotNull(flyway.migrate());
        assertEquals("2", flyway.info().current().getVersion().getVersion(), "应迁移到 V2");
        assertEquals(2, flyway.info().applied().length, "V1 基线 + V2 增量共 2 条迁移");

        try (Connection connection = DriverManager.getConnection(jdbcUrl);
             Statement statement = connection.createStatement()) {

            for (String table : List.of(
                    "user", "user_api_key", "project", "chat_session", "chat_message", "chat_attachment",
                    "agent_rule", "user_setting", "pending_file_change", "agent_run", "agent_run_event",
                    "tool_approval", "mcp_server", "api_client")) {
                assertTrue(tableExists(statement, table), "缺少表 " + table);
            }

            // api_client：INTEGER PRIMARY KEY（SQLite rowid 别名，PRAGMA 的 notnull 标记为 0），
            // client_id 唯一且 secret_hash 非空
            assertColumn(statement, "api_client", "id", "INTEGER", false);
            assertPrimaryKey(statement, "api_client", "id");
            assertColumn(statement, "api_client", "client_id", "VARCHAR(32)", true);
            assertColumn(statement, "api_client", "secret_hash", "VARCHAR(64)", true);
            assertColumn(statement, "api_client", "revoked_at", "TIMESTAMP", false);
            assertColumn(statement, "api_client", "last_used_at", "TIMESTAMP", false);
            assertUniqueIndex(statement, "api_client", "client_id");
            assertNamedIndex(statement, "idx_api_client_user", false);

            // agent_run：token 统计列非空，SQLite 整数存储与默认值正确
            assertColumn(statement, "agent_run", "prompt_tokens", "BIGINT", true);
            assertColumn(statement, "agent_run", "completion_tokens", "BIGINT", true);
            assertColumn(statement, "agent_run", "total_tokens", "BIGINT", true);
            assertColumn(statement, "agent_run", "cache_read_tokens", "BIGINT", true);
            assertNamedIndex(statement, "uk_agent_run_client_request", true);
            assertNamedIndex(statement, "uk_agent_run_subtask", true);

            // agent_run_event：(run_id, seq) 唯一 + 级联外键
            assertColumn(statement, "agent_run_event", "run_id", "BIGINT", true);
            assertColumn(statement, "agent_run_event", "seq", "INTEGER", true);
            assertUniqueColumns(statement, "agent_run_event", "run_id", "seq");
            assertNamedIndex(statement, "idx_agent_run_event_run_seq", false);

            // tool_approval：client_id 可空，state 索引存在
            assertColumn(statement, "tool_approval", "client_id", "VARCHAR(32)", false);
            assertColumn(statement, "tool_approval", "approval_id", "VARCHAR(32)", true);
            assertNamedIndex(statement, "idx_tool_approval_state", false);

            // B6a V2：第三方网关自定义模型 ID 列可空 TEXT
            assertColumn(statement, "user_api_key", "custom_models", "TEXT", false);

            // 部分唯一索引：同一用户只能有一个默认项目
            assertNamedIndex(statement, "uq_project_user_default", true);
            // 附件表文本列与用户邮箱唯一索引
            assertColumn(statement, "chat_attachment", "content_text", "TEXT", false);
            assertNamedIndex(statement, "uk_user_email_lower", true);
        }
    }

    @Test
    void 外键约束在连接上真实生效() throws SQLException {
        try (Connection connection = DriverManager.getConnection(jdbcUrl);
             Statement statement = connection.createStatement()) {
            assertThrows(SQLException.class, () -> statement.executeUpdate(
                            "INSERT INTO agent_run_event (run_id, seq, event_type) VALUES (999999, 1, 'MODEL_CHUNK')"),
                    "foreign_keys=ON 时应拒绝不存在的 run_id");
        }
    }

    @Test
    void 重复migrate为零条且validate通过() {
        flyway.migrate();
        assertEquals(0, flyway.migrate().migrationsExecuted, "重复迁移不应再执行任何脚本");
        assertDoesNotThrow(() -> flyway.validate(), "迁移后 validate 应通过");
    }

    private static boolean tableExists(Statement statement, String table) throws SQLException {
        try (ResultSet rs = statement.executeQuery(
                "SELECT 1 FROM sqlite_master WHERE type = 'table' AND name = '" + table + "'")) {
            return rs.next();
        }
    }

    private static void assertColumn(Statement statement, String table, String column,
                                     String declaredType, boolean notNull) throws SQLException {
        try (ResultSet rs = statement.executeQuery("PRAGMA table_info(\"" + table + "\")")) {
            while (rs.next()) {
                if (!column.equals(rs.getString("name"))) {
                    continue;
                }
                assertEquals(declaredType, rs.getString("type"), "列类型不符: " + table + "." + column);
                assertEquals(notNull ? 1 : 0, rs.getInt("notnull"),
                        "列可空性不符: " + table + "." + column);
                return;
            }
        }
        throw new AssertionError("缺少列 " + table + "." + column);
    }

    private static void assertPrimaryKey(Statement statement, String table, String column)
            throws SQLException {
        try (ResultSet rs = statement.executeQuery("PRAGMA table_info(\"" + table + "\")")) {
            while (rs.next()) {
                if (column.equals(rs.getString("name"))) {
                    assertEquals(1, rs.getInt("pk"), "主键不符: " + table + "." + column);
                    return;
                }
            }
        }
        throw new AssertionError("缺少列 " + table + "." + column);
    }

    private static void assertNamedIndex(Statement statement, String indexName, boolean unique)
            throws SQLException {
        try (ResultSet rs = statement.executeQuery(
                "SELECT sql FROM sqlite_master WHERE type = 'index' AND name = '" + indexName + "'")) {
            assertTrue(rs.next(), "缺少索引 " + indexName);
            String sql = rs.getString(1);
            assertNotNull(sql, "索引定义不应为空: " + indexName);
            assertEquals(unique, sql.toUpperCase().startsWith("CREATE UNIQUE"),
                    "索引唯一性不符: " + indexName + " -> " + sql);
        }
    }

    private static void assertUniqueIndex(Statement statement, String table, String... columns)
            throws SQLException {
        try (ResultSet rs = statement.executeQuery("PRAGMA index_list(\"" + table + "\")")) {
            while (rs.next()) {
                if (rs.getInt("unique") != 1) {
                    continue;
                }
                String indexName = rs.getString("name");
                if (indexCovers(statement, indexName, columns)) {
                    return;
                }
            }
        }
        throw new AssertionError("表 " + table + " 缺少唯一约束 " + String.join(",", columns));
    }

    private static void assertUniqueColumns(Statement statement, String table, String... columns)
            throws SQLException {
        assertUniqueIndex(statement, table, columns);
    }

    private static boolean indexCovers(Statement statement, String indexName, String... columns)
            throws SQLException {
        List<String> actual = new java.util.ArrayList<>();
        try (ResultSet rs = statement.executeQuery("PRAGMA index_info(\"" + indexName + "\")")) {
            while (rs.next()) {
                actual.add(rs.getString("name"));
            }
        }
        return actual.equals(List.of(columns));
    }
}
