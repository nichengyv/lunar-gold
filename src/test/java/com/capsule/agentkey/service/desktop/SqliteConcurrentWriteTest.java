package com.capsule.agentkey.service.desktop;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * SQLite 并发写回归：模拟快速审批（更新 tool_approval）与 SSE 事件落库（插入 agent_run_event）
 * 在两个独立连接上同时高频“先读后写”，验证 transaction_mode=IMMEDIATE + busy_timeout 下
 * 不再出现 SQLITE_BUSY。
 */
class SqliteConcurrentWriteTest {

    @TempDir
    Path tempDir;

    @Test
    void 并发审批更新与运行事件插入零SQLITE_BUSY() throws Exception {
        DbLifecycleManager manager = new DbLifecycleManager(tempDir.toString());
        manager.start();
        String url = manager.jdbcUrl();

        try (Connection connection = DriverManager.getConnection(url);
             Statement statement = connection.createStatement()) {
            statement.execute("CREATE TABLE tool_approval ("
                    + "id INTEGER PRIMARY KEY, status TEXT NOT NULL, updated_at INTEGER NOT NULL)");
            statement.execute("CREATE TABLE agent_run_event ("
                    + "id INTEGER PRIMARY KEY, run_id INTEGER NOT NULL, type TEXT NOT NULL, payload TEXT)");
            statement.execute("INSERT INTO tool_approval (id, status, updated_at) VALUES (1, 'PENDING', 0)");
        }

        int iterations = 120;
        CountDownLatch start = new CountDownLatch(1);
        List<Throwable> errors = Collections.synchronizedList(new ArrayList<>());
        AtomicInteger approvalWrites = new AtomicInteger();
        AtomicInteger eventWrites = new AtomicInteger();

        Thread approvalWriter = new Thread(() -> {
            try {
                start.await();
                try (Connection connection = DriverManager.getConnection(url)) {
                    connection.setAutoCommit(false);
                    try (PreparedStatement select = connection.prepareStatement(
                                 "SELECT status FROM tool_approval WHERE id = 1");
                         PreparedStatement update = connection.prepareStatement(
                                 "UPDATE tool_approval SET status = ?, updated_at = ? WHERE id = 1")) {
                        for (int i = 0; i < iterations; i++) {
                            try (ResultSet rs = select.executeQuery()) {
                                rs.next();
                            }
                            update.setString(1, i % 2 == 0 ? "APPROVED" : "PENDING");
                            update.setLong(2, i);
                            update.executeUpdate();
                            connection.commit();
                            approvalWrites.incrementAndGet();
                        }
                    } catch (SQLException e) {
                        try {
                            connection.rollback();
                        } catch (SQLException ignored) {
                            // 回滚清理失败不掩盖原始错误
                        }
                        throw e;
                    }
                }
            } catch (Throwable t) {
                errors.add(t);
            }
        }, "approval-writer");

        Thread eventWriter = new Thread(() -> {
            try {
                start.await();
                try (Connection connection = DriverManager.getConnection(url)) {
                    connection.setAutoCommit(false);
                    try (PreparedStatement select = connection.prepareStatement(
                                 "SELECT COUNT(*) FROM agent_run_event");
                         PreparedStatement insert = connection.prepareStatement(
                                 "INSERT INTO agent_run_event (run_id, type, payload) VALUES (?, ?, ?)")) {
                        for (int i = 0; i < iterations; i++) {
                            try (ResultSet rs = select.executeQuery()) {
                                rs.next();
                            }
                            insert.setLong(1, 99L);
                            insert.setString(2, "round");
                            insert.setString(3, "{\"i\":" + i + "}");
                            insert.executeUpdate();
                            connection.commit();
                            eventWrites.incrementAndGet();
                        }
                    } catch (SQLException e) {
                        try {
                            connection.rollback();
                        } catch (SQLException ignored) {
                            // 回滚清理失败不掩盖原始错误
                        }
                        throw e;
                    }
                }
            } catch (Throwable t) {
                errors.add(t);
            }
        }, "event-writer");

        approvalWriter.start();
        eventWriter.start();
        start.countDown();
        approvalWriter.join(30000);
        eventWriter.join(30000);

        assertFalse(approvalWriter.isAlive(), "审批写线程未在超时内结束");
        assertFalse(eventWriter.isAlive(), "事件写线程未在超时内结束");
        assertTrue(errors.isEmpty(), "并发写出现异常（SQLITE_BUSY 等）：" + errors);
        assertEquals(iterations, approvalWrites.get());
        assertEquals(iterations, eventWrites.get());

        try (Connection connection = DriverManager.getConnection(url);
             Statement statement = connection.createStatement();
             ResultSet rs = statement.executeQuery("SELECT COUNT(*) FROM agent_run_event")) {
            rs.next();
            assertEquals(iterations, rs.getInt(1));
        }
    }
}
