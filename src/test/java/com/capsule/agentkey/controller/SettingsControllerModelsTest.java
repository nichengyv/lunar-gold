package com.capsule.agentkey.controller;

import com.capsule.agentkey.client.ModelCapabilityRegistry;
import com.capsule.agentkey.entity.UserApiKey;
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
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 模型目录：只按用户已存 Key 的 provider 动态列出可用模型。
 * 有 Key → 走服务的 60s 缓存拉远端 /models，拉不到返回空（不硬编码兜底）；
 * 完全没 Key → 返回空数组，前端提示用户先添加 API Key。
 */
class SettingsControllerModelsTest {

    private static final long USER_ID = 1L;

    private ApiKeyService apiKeyService;
    private SettingsController controller;

    @BeforeEach
    void setUp() {
        apiKeyService = mock(ApiKeyService.class);
        controller = new SettingsController(mock(UserSettingRepository.class), apiKeyService,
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
        com.capsule.agentkey.agent.context.ModelWindowCatalog.clearProviderWindows();
    }

    private UserApiKey key(String provider) {
        UserApiKey key = new UserApiKey();
        key.setUserId(USER_ID);
        key.setProvider(provider);
        key.setEncryptedKey("cipher-text");
        return key;
    }

    private UserApiKey deepSeekKey() {
        return key("DEEPSEEK");
    }

    private UserApiKey keyWithCustomModels(String provider, String customModels) {
        UserApiKey key = key(provider);
        key.setCustomModels(customModels);
        return key;
    }

    /** G5：设置接口统一返回 ApiResponse，这里取解包后的模型列表。 */
    private List<Map<String, Object>> body() {
        return controller.listModels().getData();
    }

    @Test
    void 有Key时用账号实际可用模型() throws Exception {
        when(apiKeyService.listByUserId(USER_ID)).thenReturn(List.of(deepSeekKey()));
        when(apiKeyService.listRemoteModelsCached(USER_ID, "DEEPSEEK"))
                .thenReturn(List.of("deepseek-flash", "deepseek-v4-pro"));

        List<Map<String, Object>> models = body();
        List<String> deepSeekIds = models.stream()
                .filter(m -> "DEEPSEEK".equals(m.get("provider")))
                .map(m -> (String) m.get("id")).toList();

        assertEquals(List.of("deepseek-flash", "deepseek-v4-pro"), deepSeekIds,
                "账号没有 deepseek-chat 时不能再把它列为可选模型");
        assertTrue(models.stream().filter(m -> "DEEPSEEK".equals(m.get("provider")))
                .allMatch(m -> Boolean.TRUE.equals(m.get("available"))));
    }

    @Test
    void 多个provider并行拉取后全部归入列表() throws Exception {
        when(apiKeyService.listByUserId(USER_ID)).thenReturn(List.of(deepSeekKey(), key("SILICONFLOW")));
        when(apiKeyService.listRemoteModelsCached(USER_ID, "DEEPSEEK"))
                .thenReturn(List.of("deepseek-flash"));
        when(apiKeyService.listRemoteModelsCached(USER_ID, "SILICONFLOW"))
                .thenReturn(List.of("glm-5", "glm-5-air"));

        List<Map<String, Object>> models = body();
        assertEquals(java.util.Set.of("DEEPSEEK", "SILICONFLOW"),
                models.stream().map(m -> (String) m.get("provider")).collect(java.util.stream.Collectors.toSet()),
                "每个已配 Key 的 provider 的模型都要出现在列表里");
    }

    @Test
    void 模型条目带上推理强度能力() throws Exception {
        when(apiKeyService.listByUserId(USER_ID)).thenReturn(List.of(deepSeekKey()));
        when(apiKeyService.listRemoteModelsCached(USER_ID, "DEEPSEEK"))
                .thenReturn(List.of("deepseek-chat", "third-party-model"));

        List<Map<String, Object>> models = body();
        Map<String, Object> supported = models.stream()
                .filter(m -> "deepseek-chat".equals(m.get("id"))).findFirst().orElseThrow();
        Map<String, Object> unknown = models.stream()
                .filter(m -> "third-party-model".equals(m.get("id"))).findFirst().orElseThrow();

        assertEquals(Boolean.TRUE, supported.get("supportsReasoningEffort"));
        assertEquals(List.of("AUTO", "LOW", "MEDIUM", "HIGH"), supported.get("reasoningEfforts"));
        // 未知模型不猜能力：只允许自动，避免前端放出实际发不出去的档位
        assertEquals(Boolean.FALSE, unknown.get("supportsReasoningEffort"));
        assertEquals(List.of("AUTO"), unknown.get("reasoningEfforts"));
    }

    @Test
    void 模型条目暴露上下文窗口且provider元数据优先() throws Exception {
        when(apiKeyService.listByUserId(USER_ID)).thenReturn(List.of(deepSeekKey()));
        when(apiKeyService.listRemoteModelsCached(USER_ID, "DEEPSEEK"))
                .thenReturn(List.of("deepseek-chat", "custom-model"));
        com.capsule.agentkey.agent.context.ModelWindowCatalog
                .registerProviderWindow("deepseek-chat", 64_000);
        com.capsule.agentkey.agent.context.ModelWindowCatalog
                .registerProviderWindow("custom-model", 32_000);

        List<Map<String, Object>> models = body();
        Map<String, Object> ds = models.stream()
                .filter(m -> "deepseek-chat".equals(m.get("id"))).findFirst().orElseThrow();
        Map<String, Object> custom = models.stream()
                .filter(m -> "custom-model".equals(m.get("id"))).findFirst().orElseThrow();

        assertEquals(64_000, ds.get("contextWindowTokens"), "provider 元数据优先于本地目录的 128k");
        assertEquals(32_000, custom.get("contextWindowTokens"), "目录未收录也使用模型自身配置");
    }

    @Test
    void 远端为空时仍返回自定义模型且保序() throws Exception {
        when(apiKeyService.listByUserId(USER_ID))
                .thenReturn(List.of(keyWithCustomModels("DEEPSEEK", "custom-b,custom-a")));
        when(apiKeyService.listRemoteModelsCached(USER_ID, "DEEPSEEK")).thenReturn(List.of());
        when(apiKeyService.parseCustomModels("custom-b,custom-a"))
                .thenReturn(List.of("custom-b", "custom-a"));

        List<Map<String, Object>> models = body();
        List<String> ids = models.stream()
                .filter(m -> "DEEPSEEK".equals(m.get("provider")))
                .map(m -> (String) m.get("id")).toList();
        assertEquals(List.of("custom-b", "custom-a"), ids);
        assertTrue(models.stream()
                .allMatch(m -> Boolean.TRUE.equals(m.get("available"))));
    }

    @Test
    void 远端与自定义重名时只出现一次且远端在前() throws Exception {
        when(apiKeyService.listByUserId(USER_ID))
                .thenReturn(List.of(keyWithCustomModels("DEEPSEEK", "shared-model,custom-only")));
        when(apiKeyService.listRemoteModelsCached(USER_ID, "DEEPSEEK"))
                .thenReturn(List.of("deepseek-chat", "shared-model"));
        when(apiKeyService.parseCustomModels("shared-model,custom-only"))
                .thenReturn(List.of("shared-model", "custom-only"));

        List<String> ids = body().stream()
                .filter(m -> "DEEPSEEK".equals(m.get("provider")))
                .map(m -> (String) m.get("id")).toList();
        assertEquals(List.of("deepseek-chat", "shared-model", "custom-only"), ids);
    }

    @Test
    void Tavily不混入对话模型列表() throws Exception {
        UserApiKey tavily = keyWithCustomModels("TAVILY", "tavily-model");
        when(apiKeyService.listByUserId(USER_ID)).thenReturn(List.of(deepSeekKey(), tavily));
        when(apiKeyService.listRemoteModelsCached(USER_ID, "DEEPSEEK"))
                .thenReturn(List.of("deepseek-flash"));

        List<Map<String, Object>> models = body();
        assertEquals(List.of("DEEPSEEK"),
                models.stream().map(m -> (String) m.get("provider")).distinct().toList());
        assertEquals(List.of("deepseek-flash"),
                models.stream().map(m -> (String) m.get("id")).toList());
        verify(apiKeyService, never()).listRemoteModelsCached(USER_ID, "TAVILY");
        verify(apiKeyService, never()).parseCustomModels("tavily-model");
    }

    @Test
    void 拉取失败时缓存层返回空列表不硬编码兜底() throws Exception {
        when(apiKeyService.listByUserId(USER_ID)).thenReturn(List.of(deepSeekKey()));
        when(apiKeyService.listRemoteModelsCached(USER_ID, "DEEPSEEK")).thenReturn(List.of());

        List<Map<String, Object>> models = body();
        assertEquals(List.of(), models,
                "远端拉取失败不能偷偷回退到硬编码模型，应让空列表提示用户");
    }

    @Test
    void 未配置任何Key时返回空列表() throws Exception {
        when(apiKeyService.listByUserId(USER_ID)).thenReturn(List.of());

        List<Map<String, Object>> models = body();

        verify(apiKeyService, never()).listRemoteModelsCached(USER_ID, "DEEPSEEK");
        assertEquals(List.of(), models,
                "完全没配 Key 时不能预设任何模型，应由前端提示先添加 API Key");
    }
}
