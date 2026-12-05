package com.capsule.agentkey.controller;

import com.capsule.agentkey.client.ModelCapabilityRegistry;
import com.capsule.agentkey.exception.BusinessException;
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

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 联网设置接口：GET 返回状态，PUT 校验入参并落库。
 */
class SettingsControllerWebSearchTest {

    private static final long USER_ID = 1L;

    private WebSearchSettingsService service;
    private SettingsController controller;

    @BeforeEach
    void setUp() {
        service = mock(WebSearchSettingsService.class);
        controller = new SettingsController(mock(UserSettingRepository.class),
                mock(ApiKeyService.class), service,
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

    @Test
    void 查询联网状态() {
        WebSearchSettingsService.State state =
                new WebSearchSettingsService.State(true, true, true);
        when(service.state(USER_ID)).thenReturn(state);

        assertEquals(200, controller.getWebSearch().getBody().getCode());
        assertEquals(state, controller.getWebSearch().getBody().getData());
    }

    @Test
    void 开启联网时写入并返回最新状态() {
        WebSearchSettingsService.State state =
                new WebSearchSettingsService.State(true, true, true);
        when(service.state(USER_ID)).thenReturn(state);

        assertEquals(state, controller.updateWebSearch(Map.of("enabled", true)).getBody().getData());
        verify(service).setEnabled(USER_ID, true);
    }

    @Test
    void enabled不是布尔值时报参数错误() {
        assertThrows(BusinessException.class,
                () -> controller.updateWebSearch(Map.of("enabled", "yes")));
    }
}
