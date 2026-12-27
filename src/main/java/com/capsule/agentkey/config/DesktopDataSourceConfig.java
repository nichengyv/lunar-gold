package com.capsule.agentkey.config;

import com.capsule.agentkey.service.desktop.DbLifecycleManager;
import com.zaxxer.hikari.HikariDataSource;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Profile;

import javax.sql.DataSource;

/**
 * 桌面端数据源：连接本地 SQLite 文件（路径由 DbLifecycleManager 按数据目录推导）。
 *
 * <p>声明 DataSource bean 后，Boot 的 DataSourceAutoConfiguration 会自动让位，
 * JPA / Flyway 直接复用这里的连接池；PRAGMA（WAL / busy_timeout / foreign_keys）
 * 通过 DbLifecycleManager 提供的 JDBC URL 参数保证池内每条连接生效。</p>
 */
@Configuration
@Profile("desktop")
public class DesktopDataSourceConfig {

    @Bean
    public DataSource dataSource(DbLifecycleManager dbLifecycleManager) {
        HikariDataSource dataSource = new HikariDataSource();
        dataSource.setPoolName("desktop-db");
        dataSource.setDriverClassName("org.sqlite.JDBC");
        dataSource.setJdbcUrl(dbLifecycleManager.jdbcUrl());
        // 单机单用户：SQLite 单写多读，WAL 下小连接池足够
        dataSource.setMaximumPoolSize(4);
        dataSource.setMinimumIdle(1);
        return dataSource;
    }
}
