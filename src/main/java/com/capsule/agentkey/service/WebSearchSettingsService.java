package com.capsule.agentkey.service;

import com.capsule.agentkey.entity.UserSetting;
import com.capsule.agentkey.exception.BusinessException;
import com.capsule.agentkey.exception.ErrorCode;
import com.capsule.agentkey.repository.UserSettingRepository;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * 联网搜索的产品开关与 Key 解析。
 *
 * <p>口径：用户级全局开关，默认关闭。只有「开关开启 + 有可用 Tavily Key」才算 ready；
 * 只有 ready 时才会把 {@code web_search} / {@code fetch_webpage} 暴露给模型。</p>
 *
 * <p>Key 优先级：用户设置页保存的 TAVILY Key &gt; {@code tavily.api.key} / 环境变量兜底。</p>
 */
@Service
@Slf4j
public class WebSearchSettingsService {

    private static final String PROVIDER = "TAVILY";

    private final UserSettingRepository settingRepo;
    private final ApiKeyService apiKeyService;
    private final String configuredKey;

    public WebSearchSettingsService(UserSettingRepository settingRepo,
                                    ApiKeyService apiKeyService,
                                    @Value("${tavily.api.key:}") String configuredKey) {
        this.settingRepo = settingRepo;
        this.apiKeyService = apiKeyService;
        this.configuredKey = configuredKey;
    }

    public record State(boolean enabled, boolean keyConfigured, boolean ready) {
    }

    public State state(Long userId) {
        boolean enabled = userId != null && settingRepo.findByUserId(userId)
                .map(s -> Boolean.TRUE.equals(s.getWebSearchEnabled()))
                .orElse(false);
        boolean keyConfigured = hasConfiguredKey() || apiKeyService.hasKey(userId, PROVIDER);
        return new State(enabled, keyConfigured, enabled && keyConfigured);
    }

    public boolean isReady(Long userId) {
        return state(userId).ready();
    }

    @Transactional
    public void setEnabled(Long userId, boolean enabled) {
        State current = state(userId);
        if (enabled && !current.keyConfigured()) {
            throw new BusinessException(ErrorCode.PARAM_INVALID,
                    "请先在 设置 → 模型服务 添加 TAVILY API Key");
        }
        UserSetting setting = settingRepo.findByUserId(userId).orElseGet(() -> {
            UserSetting created = new UserSetting();
            created.setUserId(userId);
            return created;
        });
        setting.setWebSearchEnabled(enabled);
        settingRepo.save(setting);
        log.info("联网搜索开关已更新 [userId={}, enabled={}]", userId, enabled);
    }

    /**
     * 解析本次搜索使用的 Key。用户 Key 解密失败时按未配置处理并回落配置 Key，
     * 不把异常抛进工具主循环。
     */
    public String resolveKey(Long userId) {
        if (userId != null && apiKeyService.hasKey(userId, PROVIDER)) {
            try {
                String key = apiKeyService.getDecryptedKey(userId, PROVIDER);
                if (key != null && !key.isBlank()) {
                    return key.trim();
                }
            } catch (Exception e) {
                log.warn("读取用户 Tavily Key 失败，回落配置 Key [userId={}]: {}", userId, e.getMessage());
            }
        }
        return hasConfiguredKey() ? configuredKey.trim() : "";
    }

    private boolean hasConfiguredKey() {
        return configuredKey != null && !configuredKey.isBlank();
    }
}
