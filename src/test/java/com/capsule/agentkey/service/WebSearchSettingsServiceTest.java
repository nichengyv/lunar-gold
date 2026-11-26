package com.capsule.agentkey.service;

import com.capsule.agentkey.entity.UserSetting;
import com.capsule.agentkey.exception.BusinessException;
import com.capsule.agentkey.repository.UserSettingRepository;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.Optional;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 联网开关：默认关闭，开启必须有可用 Key。
 */
class WebSearchSettingsServiceTest {

    private static final long USER_ID = 1L;

    private UserSettingRepository settingRepo;
    private ApiKeyService apiKeyService;
    private final AtomicReference<UserSetting> stored = new AtomicReference<>();

    @BeforeEach
    void setUp() {
        settingRepo = mock(UserSettingRepository.class);
        apiKeyService = mock(ApiKeyService.class);
        stored.set(null);
        when(settingRepo.findByUserId(USER_ID)).thenAnswer(invocation -> Optional.ofNullable(stored.get()));
        when(settingRepo.save(any(UserSetting.class))).thenAnswer(invocation -> {
            UserSetting setting = invocation.getArgument(0);
            stored.set(setting);
            return setting;
        });
    }

    private WebSearchSettingsService service(String configuredKey) {
        return new WebSearchSettingsService(settingRepo, apiKeyService, configuredKey);
    }

    @Test
    void 默认关闭且无Key时不可用() {
        WebSearchSettingsService.State state = service("").state(USER_ID);

        assertFalse(state.enabled());
        assertFalse(state.keyConfigured());
        assertFalse(state.ready());
    }

    @Test
    void 没有Key时拒绝开启() {
        assertThrows(BusinessException.class, () -> service("").setEnabled(USER_ID, true));
        verify(settingRepo, never()).save(any(UserSetting.class));
    }

    @Test
    void 有用户Key时可以开启并进入ready() {
        when(apiKeyService.hasKey(USER_ID, "TAVILY")).thenReturn(true);
        WebSearchSettingsService service = service("");

        service.setEnabled(USER_ID, true);

        WebSearchSettingsService.State state = service.state(USER_ID);
        assertTrue(state.enabled());
        assertTrue(state.keyConfigured());
        assertTrue(state.ready());
        assertTrue(Boolean.TRUE.equals(stored.get().getWebSearchEnabled()));
    }

    @Test
    void 配置Key可作为兜底() {
        WebSearchSettingsService service = service("env-key");

        assertTrue(service.state(USER_ID).keyConfigured());
        service.setEnabled(USER_ID, true);
        assertTrue(service.state(USER_ID).ready());
    }

    @Test
    void 关闭后ready立即变为false() {
        when(apiKeyService.hasKey(USER_ID, "TAVILY")).thenReturn(true);
        WebSearchSettingsService service = service("");
        service.setEnabled(USER_ID, true);

        service.setEnabled(USER_ID, false);

        assertFalse(service.state(USER_ID).ready());
        assertFalse(service.isReady(USER_ID));
    }

    @Test
    void resolveKey优先用户Key() throws Exception {
        when(apiKeyService.hasKey(USER_ID, "TAVILY")).thenReturn(true);
        when(apiKeyService.getDecryptedKey(USER_ID, "TAVILY")).thenReturn("user-key");

        assertEquals("user-key", service("env-key").resolveKey(USER_ID));
    }

    @Test
    void 用户Key解密失败时回落配置Key() throws Exception {
        when(apiKeyService.hasKey(USER_ID, "TAVILY")).thenReturn(true);
        when(apiKeyService.getDecryptedKey(USER_ID, "TAVILY")).thenThrow(new IllegalStateException("decrypt"));

        assertEquals("env-key", service("env-key").resolveKey(USER_ID));
    }

    @Test
    void 没有任何Key时返回空串() {
        assertEquals("", service("").resolveKey(USER_ID));
    }
}
