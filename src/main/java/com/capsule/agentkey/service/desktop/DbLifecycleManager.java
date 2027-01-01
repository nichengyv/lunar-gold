package com.capsule.agentkey.service.desktop;

import jakarta.annotation.PostConstruct;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Profile;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;

/**
 * 桌面端本地数据库生命周期：数据目录与 SQLite 文件定位、目录初始化、健康检查。
 *
 * <p>仅在 desktop profile 下装配。全环境统一 SQLite 后桌面端不再启动内嵌 PostgreSQL 进程，
 * 数据库固定落在 {@code <data-dir>/db/lunargold.db}（默认 ~/.lunargold/desktop/db），
 * 退出后数据保留，删除该目录等于重置桌面端数据。旧版 PostgreSQL 数据目录按约定不再迁移。</p>
 */
@Slf4j
@Component
@Profile("desktop")
public class DbLifecycleManager {

    static final String DB_FILE_NAME = "lunargold.db";
    /**
     * WAL 并发读 + 写锁等待 10s + 外键约束 + 事务立即加写锁（IMMEDIATE）。
     *
     * <p>SQLite WAL 下默认 DEFERRED 事务先读后升级写锁时会无视 busy_timeout 立刻报 SQLITE_BUSY；
     * transaction_mode=IMMEDIATE 让事务开始即排队拿写锁，配合 busy_timeout 根治快速审批并发写冲突。
     * 走 JDBC URL 确保连接池每条连接生效。</p>
     */
    static final String JDBC_OPTIONS = "?journal_mode=WAL&busy_timeout=10000&foreign_keys=on&transaction_mode=IMMEDIATE";

    private final Path dataDir;
    private final Path databaseFile;
    private final String jdbcUrl;

    public DbLifecycleManager(
            @Value("${app.desktop.data-dir:${user.home}/.lunargold/desktop}") String dataDir) {
        this.dataDir = Path.of(dataDir).toAbsolutePath().normalize().resolve("db");
        this.databaseFile = this.dataDir.resolve(DB_FILE_NAME);
        this.jdbcUrl = "jdbc:sqlite:" + this.databaseFile + JDBC_OPTIONS;
    }

    @PostConstruct
    public synchronized void start() {
        try {
            Files.createDirectories(dataDir);
            log.info("本地 SQLite 数据库已就绪 [file={}]", databaseFile);
        } catch (IOException e) {
            throw new IllegalStateException("本地数据库目录创建失败: " + dataDir + "（" + e.getMessage() + "）", e);
        }
    }

    /** 健康检查：实连一次执行 SELECT 1；启动后供日志与后续 /health 复用 */
    public boolean healthCheck() {
        try (Connection connection = DriverManager.getConnection(jdbcUrl);
             Statement statement = connection.createStatement();
             ResultSet rs = statement.executeQuery("SELECT 1")) {
            return rs.next();
        } catch (SQLException e) {
            log.warn("本地数据库健康检查失败: {}", e.getMessage());
            return false;
        }
    }

    public String jdbcUrl() {
        return jdbcUrl;
    }

    public Path dataDirectory() {
        return dataDir;
    }

    public Path databaseFile() {
        return databaseFile;
    }
}
