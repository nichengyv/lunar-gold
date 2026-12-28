package com.capsule.agentkey.config;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class SqliteDataDirectoryInitializerTest {

    @TempDir
    Path tempDir;

    @Test
    void 父目录不存在时自动创建嵌套目录() {
        Path dbFile = tempDir.resolve("data").resolve("nested").resolve("lunargold.db");
        String url = "jdbc:sqlite:" + dbFile + "?journal_mode=WAL&busy_timeout=5000&foreign_keys=on";
        assertFalse(Files.exists(dbFile.getParent()));

        SqliteDataDirectoryInitializer.ensureParentDirectory(url);

        assertTrue(Files.isDirectory(dbFile.getParent()));
    }

    @Test
    void 已存在的目录不报错() {
        Path dbFile = tempDir.resolve("lunargold.db");
        SqliteDataDirectoryInitializer.ensureParentDirectory("jdbc:sqlite:" + dbFile);
        SqliteDataDirectoryInitializer.ensureParentDirectory("jdbc:sqlite:" + dbFile);
        assertTrue(Files.isDirectory(tempDir));
    }

    @Test
    void 内存库与非SQLite连接不做任何处理() {
        assertNull(SqliteDataDirectoryInitializer.resolveDatabaseFile("jdbc:sqlite::memory:"));
        assertNull(SqliteDataDirectoryInitializer.resolveDatabaseFile("jdbc:sqlite:file::memory:?cache=shared"));
        assertNull(SqliteDataDirectoryInitializer.resolveDatabaseFile(null));
        assertNull(SqliteDataDirectoryInitializer.resolveDatabaseFile("jdbc:postgresql://localhost/db"));
        SqliteDataDirectoryInitializer.ensureParentDirectory("jdbc:sqlite::memory:");
    }

    @Test
    void 解析相对路径并去掉查询参数() {
        Path resolved = SqliteDataDirectoryInitializer.resolveDatabaseFile(
                "jdbc:sqlite:./data/lunargold.db?journal_mode=WAL&busy_timeout=5000&foreign_keys=on");
        assertEqualsPath(Path.of("./data/lunargold.db").toAbsolutePath().normalize(), resolved);
    }

    private static void assertEqualsPath(Path expected, Path actual) {
        assertTrue(expected.equals(actual), "期望 " + expected + "，实际 " + actual);
    }
}
