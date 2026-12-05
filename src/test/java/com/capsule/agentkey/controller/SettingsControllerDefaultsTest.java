package com.capsule.agentkey.controller;

import com.capsule.agentkey.client.ModelCapabilityRegistry;
import com.capsule.agentkey.entity.UserSetting;
import com.capsule.agentkey.exception.BusinessException;
import com.capsule.agentkey.exception.ErrorCode;
import com.capsule.agentkey.repository.UserSettingRepository;
import com.capsule.agentkey.service.ApiKeyService;
import com.capsule.agentkey.service.WebSearchSettingsService;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.context.SecurityContextHolder;

import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * RE-03：设置页默认对话参数改用「推理强度」。
 *
 * <p>锁两条：读写字段是 reasoningEffort（旧 reasoning 不再出现）；
 * 非法档位直接报参数错误，不静默改成自动。
 */
class SettingsControllerDefaultsTest {

    private static final long USER_ID = 1L;

    private UserSettingRepository settingRepo;
    private SettingsController controller;

    @BeforeEach
    void setUp() {
        settingRepo = mock(UserSettingRepository.class);
        controller = new SettingsController(settingRepo, mock(ApiKeyService.class),
                mock(WebSearchSettingsService.class),
                mock(com.capsule.agentkey.service.CommandSettingsService.class),
                new ModelCapabilityRegistry(null),
                new com.capsule.agentkey.client.ProviderCatalog());
        SecurityContextHolder.getContext().setAuthentication(
                new UsernamePasswordAuthenticationToken(USER_ID, null, List.of()));
    }

    @AfterEach
    void tearDown() {
        SecurityContextHolder.clearContext();
    }

    private UserSetting existing(String effort) {
        UserSetting s = new UserSetting();
        s.setUserId(USER_ID);
        s.setDefaultModel("deepseek-chat");
        s.setDefaultReasoningEffort(effort);
        s.setDefaultPermission("MANUAL");
        when(settingRepo.findByUserId(USER_ID)).thenReturn(Optional.of(s));
        return s;
    }

    @Test
    void 默认值读写使用推理强度字段() {
        UserSetting s = existing("MEDIUM");

        Map<String, String> read = controller.getDefaults().getData();
        assertEquals("MEDIUM", read.get("reasoningEffort"));
        assertFalse(read.containsKey("reasoning"), "旧 reasoning 字段必须彻底消失");

        Map<String, String> updated = controller.updateDefaults(Map.of("reasoningEffort", "high")).getData();
        assertEquals("HIGH", updated.get("reasoningEffort"));
        assertEquals("HIGH", s.getDefaultReasoningEffort(), "小写输入应归一化后落库");
        verify(settingRepo).save(s);
    }

    @Test
    void 非法推理强度直接拒绝且不改库() {
        existing("AUTO");

        BusinessException e = assertThrows(BusinessException.class,
                () -> controller.updateDefaults(Map.of("reasoningEffort", "ULTRA")));

        assertEquals(ErrorCode.PARAM_INVALID, e.getErrorCode());
        verify(settingRepo, never()).save(any());
    }
}
