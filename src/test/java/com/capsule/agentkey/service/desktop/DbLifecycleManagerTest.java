package com.capsule.agentkey.service.desktop;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.Statement;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 桌面端 SQLite 数据库生命周期：数据目录与文件定位、目录初始化、PRAGMA 与健康检查。
 */
class DbLifecycleManagerTest {

    @TempDir
    Path tempDir;

    @Test
    void 数据目录与数据库文件按约定落在db子目录() {
        DbLifecycleManager manager = new DbLifecycleManager(tempDir.toString());

        assertEquals(tempDir.toAbsolutePath().normalize().resolve("db"), manager.dataDirectory());
        assertEquals(manager.dataDirectory().resolve("lunargold.db"), manager.databaseFile());
        assertEquals(
                "jdbc:sqlite:" + manager.databaseFile()
                        + "?journal_mode=WAL&busy_timeout=10000&foreign_keys=on&transaction_mode=IMMEDIATE",
                manager.jdbcUrl());
    }

    @Test
    void 启动时自动创建数据库目录() {
        Path dataRoot = tempDir.resolve("not-created-yet");
        DbLifecycleManager manager = new DbLifecycleManager(dataRoot.toString());

        manager.start();

        assertTrue(Files.isDirectory(manager.dataDirectory()));
    }

    @Test
    void 启动后健康检查可用且连接带上WAL与约束PRAGMA() throws Exception {
        DbLifecycleManager manager = new DbLifecycleManager(tempDir.toString());
        manager.start();

        assertTrue(manager.healthCheck());
        assertTrue(Files.isRegularFile(manager.databaseFile()), "健康检查应创建 SQLite 数据库文件");

        try (Connection connection = DriverManager.getConnection(manager.jdbcUrl());
             Statement statement = connection.createStatement()) {
            assertEquals("wal", queryString(statement, "PRAGMA journal_mode"));
            assertEquals(10000, queryInt(statement, "PRAGMA busy_timeout"));
            assertEquals(1, queryInt(statement, "PRAGMA foreign_keys"));
        }
    }

    private static String queryString(Statement statement, String sql) throws Exception {
        try (ResultSet rs = statement.executeQuery(sql)) {
            rs.next();
            return rs.getString(1).toLowerCase();
        }
    }

    private static int queryInt(Statement statement, String sql) throws Exception {
        try (ResultSet rs = statement.executeQuery(sql)) {
            rs.next();
            return rs.getInt(1);
        }
    }
}
