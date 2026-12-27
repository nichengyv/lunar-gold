package com.capsule.agentkey.config;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.config.BeanFactoryPostProcessor;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.env.Environment;
import org.springframework.core.env.Profiles;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;

/**
 * 全环境 SQLite 启动前置动作：在 DataSource / Flyway 首次连接前创建数据库文件的父目录。
 *
 * <p>默认库路径 {@code ./data/lunargold.db} 与 dev 的 {@code ./build/dev-db/lunargold.db}
 * 的父目录在全新 clone / 清理 build 后并不存在；sqlite-jdbc 不会自动建父目录。
 * 这里用 BeanFactoryPostProcessor 在任何常规 bean（含 DataSource、Flyway）实例化前执行；
 * desktop profile 由 {@code DbLifecycleManager.start()} 负责创建 {@code <data-dir>/db}，直接跳过。</p>
 */
@Configuration
public class SqliteDataDirectoryInitializer {

    private static final Logger log = LoggerFactory.getLogger(SqliteDataDirectoryInitializer.class);
    private static final String JDBC_SQLITE_PREFIX = "jdbc:sqlite:";

    @Bean
    public static BeanFactoryPostProcessor sqliteDataDirectoryPostProcessor() {
        return beanFactory -> {
            Environment environment = beanFactory.getBean(Environment.class);
            if (environment.acceptsProfiles(Profiles.of("desktop"))) {
                return;
            }
            ensureParentDirectory(environment.getProperty("spring.datasource.url"));
        };
    }

    static void ensureParentDirectory(String jdbcUrl) {
        Path databaseFile = resolveDatabaseFile(jdbcUrl);
        if (databaseFile == null) {
            return;
        }
        Path parent = databaseFile.getParent();
        if (parent == null || Files.isDirectory(parent)) {
            return;
        }
        try {
            Files.createDirectories(parent);
            log.info("已创建 SQLite 数据库目录 [dir={}]", parent);
        } catch (IOException e) {
            throw new IllegalStateException("SQLite 数据库目录创建失败: " + parent + "（" + e.getMessage() + "）", e);
        }
    }

    static Path resolveDatabaseFile(String jdbcUrl) {
        if (jdbcUrl == null || !jdbcUrl.startsWith(JDBC_SQLITE_PREFIX)) {
            return null;
        }
        String path = jdbcUrl.substring(JDBC_SQLITE_PREFIX.length());
        int query = path.indexOf('?');
        if (query >= 0) {
            path = path.substring(0, query);
        }
        if (path.isBlank() || ":memory:".equals(path) || path.startsWith("file::memory:")) {
            return null;
        }
        if (path.startsWith("file:")) {
            path = path.substring("file:".length());
        }
        if (path.isBlank()) {
            return null;
        }
        return Path.of(path).toAbsolutePath().normalize();
    }
}
