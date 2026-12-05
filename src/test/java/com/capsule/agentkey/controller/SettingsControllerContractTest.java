package com.capsule.agentkey.controller;

import com.capsule.agentkey.client.ModelCapabilityRegistry;
import com.capsule.agentkey.client.ProviderCatalog;
import com.capsule.agentkey.entity.UserSetting;
import com.capsule.agentkey.exception.GlobalExceptionHandler;
import com.capsule.agentkey.repository.UserSettingRepository;
import com.capsule.agentkey.service.ApiKeyService;
import com.capsule.agentkey.service.WebSearchSettingsService;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import java.util.List;
import java.util.Optional;

import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * G5-UI 验收发现的 P0：设置接口必须与前端 {@code unwrap()} 的 {@code {code,data}} 契约一致。
 *
 * <p>旧实现直接返回裸 Map/List，前端解包时拿不到 code 会抛错，表现为「尚未配置模型」、
 * 聊天回落默认模型后 404。这里锁定四个接口的外层包装，避免再次退化。
 */
class SettingsControllerContractTest {

    private final UserSettingRepository settingRepo = mock(UserSettingRepository.class);
    private final ApiKeyService apiKeyService = mock(ApiKeyService.class);
    private final WebSearchSettingsService webSearchSettingsService = mock(WebSearchSettingsService.class);
    private final ModelCapabilityRegistry capabilityRegistry = mock(ModelCapabilityRegistry.class);
    private final ProviderCatalog providerCatalog = mock(ProviderCatalog.class);

    private final MockMvc mockMvc = MockMvcBuilders
            .standaloneSetup(new SettingsController(settingRepo, apiKeyService,
                    webSearchSettingsService,
                    mock(com.capsule.agentkey.service.CommandSettingsService.class),
                    capabilityRegistry, providerCatalog))
            .setControllerAdvice(new GlobalExceptionHandler())
            .build();

    @AfterEach
    void clearContext() {
        SecurityContextHolder.clearContext();
    }

    @Test
    void 默认对话参数返回统一包装() throws Exception {
        login(7L);
        UserSetting setting = new UserSetting();
        setting.setDefaultModel("deepseek-v4.1-flash");
        setting.setDefaultProvider("DEEPSEEK");
        setting.setDefaultReasoningEffort("MEDIUM");
        setting.setDefaultPermission("READ_ONLY");
        when(settingRepo.findByUserId(7L)).thenReturn(Optional.of(setting));

        mockMvc.perform(get("/api/settings/defaults"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(200))
                .andExpect(jsonPath("$.data.model").value("deepseek-v4.1-flash"))
                .andExpect(jsonPath("$.data.provider").value("DEEPSEEK"))
                .andExpect(jsonPath("$.data.permission").value("READ_ONLY"));
    }

    @Test
    void 模型列表返回统一包装() throws Exception {
        login(7L);
        when(apiKeyService.listByUserId(7L)).thenReturn(List.of());

        mockMvc.perform(get("/api/settings/models"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(200))
                .andExpect(jsonPath("$.data").isArray())
                .andExpect(jsonPath("$.data.length()").value(0));
    }

    @Test
    void provider清单返回统一包装() throws Exception {
        login(7L);
        when(providerCatalog.builtins()).thenReturn(List.of(new ProviderCatalog.Endpoint(
                "DEEPSEEK", "https://api.deepseek.com/v1",
                "https://api.deepseek.com/models",
                ProviderCatalog.AuthStyle.BEARER, true)));

        mockMvc.perform(get("/api/settings/providers"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(200))
                .andExpect(jsonPath("$.data[0].provider").value("DEEPSEEK"))
                .andExpect(jsonPath("$.data[0].chatCompatible").value(true));
    }

    private void login(Long userId) {
        var auth = new UsernamePasswordAuthenticationToken(userId, null);
        auth.setDetails("local-token");
        SecurityContextHolder.getContext().setAuthentication(auth);
    }
}
