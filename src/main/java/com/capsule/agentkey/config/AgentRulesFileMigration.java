package com.capsule.agentkey.config;

import com.capsule.agentkey.service.AgentRulesFileService;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.stereotype.Component;

/**
 * 启动时把 DB 里用户自建的 GLOBAL 规则一次性导出到全局规则文件（docs/agent-rules-files.md）。
 *
 * 用 ApplicationRunner 而非 Flyway：迁移是业务数据搬移不是表结构变更；失败只告警不阻断启动，
 * 未标记的规则下次启动重试，期间 DB 注入继续兜底。
 */
@Component
@RequiredArgsConstructor
@Slf4j
public class AgentRulesFileMigration implements ApplicationRunner {

    private final AgentRulesFileService rulesFileService;

    @Override
    public void run(ApplicationArguments args) {
        try {
            int migrated = rulesFileService.migrateGlobalIfNeeded();
            if (migrated > 0) {
                log.info("全局规则迁移：{} 条用户 GLOBAL 规则已导出到规则文件", migrated);
            }
        } catch (Exception e) {
            log.warn("全局规则迁移失败（下次启动重试，DB 注入继续兜底）: {}", e.getMessage());
        }
    }
}
