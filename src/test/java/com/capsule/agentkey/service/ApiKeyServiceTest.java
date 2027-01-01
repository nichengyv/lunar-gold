package com.capsule.agentkey.service;

import com.capsule.agentkey.client.ProviderCatalog;
import com.capsule.agentkey.entity.UserApiKey;
import com.capsule.agentkey.exception.BusinessException;
import com.capsule.agentkey.exception.ErrorCode;
import com.capsule.agentkey.repository.UserApiKeyRepository;
import com.capsule.agentkey.util.AesUtil;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import java.util.List;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.Mockito.*;

/** Key 保存与多厂商路由解析：base-url 落库、provider 回落与聊天地址优先级 */
class ApiKeyServiceTest {

    private UserApiKeyRepository repo;
    private AesUtil aesUtil;
    private ApiKeyService service;

    @BeforeEach
    void setUp() {
        repo = mock(UserApiKeyRepository.class);
        aesUtil = mock(AesUtil.class);
        service = new ApiKeyService(repo, aesUtil, new ProviderCatalog());
    }

    private UserApiKey key(String provider, String baseUrl) {
        UserApiKey key = new UserApiKey();
        key.setUserId(1L);
        key.setProvider(provider);
        key.setEncryptedKey("enc");
        key.setBaseUrl(baseUrl);
        return key;
    }

    @Test
    void 保存时归一化provider与baseUrl() throws Exception {
        when(aesUtil.encrypt("sk-test")).thenReturn("enc");

        service.saveApiKey(1L, " mygateway ", "sk-test", "代理", " https://proxy.example.com/v1/ ");

        ArgumentCaptor<UserApiKey> captor = ArgumentCaptor.forClass(UserApiKey.class);
        verify(repo).save(captor.capture());
        UserApiKey saved = captor.getValue();
        assertEquals("MYGATEWAY", saved.getProvider());
        assertEquals("https://proxy.example.com/v1", saved.getBaseUrl());
        assertEquals("enc", saved.getEncryptedKey());
        assertNull(saved.getCustomModels(), "旧 5 参重载仍可用，未传自定义模型时保持为空");
    }

    @Test
    void 自定义模型归一化支持中英文逗号换行并去重保序() {
        assertEquals("m1,m2,m3",
                service.normalizeCustomModels(" m1，m2\r\nm1\n , m3 "));
        assertEquals(List.of("m1", "m2", "m3"),
                service.parseCustomModels(" m1,m2，m3\nm1 "));
    }

    @Test
    void 全空自定义模型归一化为null() {
        assertNull(service.normalizeCustomModels(null));
        assertNull(service.normalizeCustomModels("  \n，, "));
        assertTrue(service.parseCustomModels(null).isEmpty());
    }

    @Test
    void 自定义模型超长超量或含空白控制字符时拒绝() {
        String tooLong = "m".repeat(129);
        String fiftyOne = java.util.stream.IntStream.rangeClosed(1, 51)
                .mapToObj(i -> "m" + i)
                .collect(java.util.stream.Collectors.joining(","));
        for (String bad : List.of(tooLong, fiftyOne, "bad model", "bad\tmodel", "bad\u0000id")) {
            BusinessException ex = assertThrows(BusinessException.class,
                    () -> service.normalizeCustomModels(bad));
            assertEquals(ErrorCode.PARAM_INVALID, ex.getErrorCode());
        }
        String fifty = java.util.stream.IntStream.rangeClosed(1, 50)
                .mapToObj(i -> "m" + i)
                .collect(java.util.stream.Collectors.joining(","));
        assertNotNull(service.normalizeCustomModels(fifty), "恰好 50 个应允许");
        assertEquals(128, service.normalizeCustomModels("m".repeat(128)).length(),
                "单个 ID 恰好 128 字符应允许");
    }

    @Test
    void 保存时持久化自定义模型并支持回读() throws Exception {
        when(aesUtil.encrypt("sk-test")).thenReturn("enc");
        when(repo.findByUserIdAndProvider(1L, "MYGATEWAY")).thenReturn(Optional.empty());

        service.saveApiKey(1L, "MYGATEWAY", "sk-test", "代理",
                "https://proxy.example.com/v1", " model-a, model-b，model-a ");

        ArgumentCaptor<UserApiKey> captor = ArgumentCaptor.forClass(UserApiKey.class);
        verify(repo).save(captor.capture());
        UserApiKey saved = captor.getValue();
        assertEquals("model-a,model-b", saved.getCustomModels());
        assertEquals(List.of("model-a", "model-b"),
                service.parseCustomModels(saved.getCustomModels()));
    }

    @Test
    void 重存空自定义模型可清空已有值() throws Exception {
        UserApiKey existing = key("MYGATEWAY", "https://proxy.example.com/v1");
        existing.setCustomModels("old-a,old-b");
        when(repo.findByUserIdAndProvider(1L, "MYGATEWAY")).thenReturn(Optional.of(existing));
        when(aesUtil.encrypt("sk-test")).thenReturn("enc");

        service.saveApiKey(1L, "MYGATEWAY", "sk-test", "代理",
                "https://proxy.example.com/v1", " \n，, ");

        assertNull(existing.getCustomModels());
        verify(repo).save(existing);
    }

    @Test
    void 未知provider未填baseUrl时拒绝保存() {
        assertThrows(BusinessException.class,
                () -> service.saveApiKey(1L, "MYGATEWAY", "sk-test", "代理", null));
        verify(repo, never()).save(any());
    }

    @Test
    void 测试已保存Key时越权或不存在的Key直接拒绝() {
        UserApiKey other = key("DEEPSEEK", null);
        other.setId(9L);
        when(repo.findById(9L)).thenReturn(Optional.of(other));
        assertThrows(BusinessException.class, () -> service.testSavedKey(2L, 9L));
        assertThrows(BusinessException.class, () -> service.testSavedKey(1L, 404L));
    }

    @Test
    void 请求未指定provider时有DeepSeekKey优先DeepSeek() {
        when(repo.findByUserId(1L)).thenReturn(List.of(
                key("SILICONFLOW", null), key("DEEPSEEK", null)));

        assertEquals("DEEPSEEK", service.resolveProvider(1L, null));
    }

    @Test
    void 请求未指定provider且只配了一家时用该家() {
        when(repo.findByUserId(1L)).thenReturn(List.of(key("SILICONFLOW", null)));

        assertEquals("SILICONFLOW", service.resolveProvider(1L, null));
    }

    @Test
    void 请求显式provider时归一化返回() {
        assertEquals("MYGATEWAY", service.resolveProvider(1L, " mygateway "));
    }

    @Test
    void 聊天地址优先使用Key上的自定义baseUrl() {
        when(repo.findByUserIdAndProvider(1L, "DEEPSEEK"))
                .thenReturn(Optional.of(key("DEEPSEEK", "https://proxy.example.com/v1")));

        assertEquals("https://proxy.example.com/v1", service.chatBaseUrl(1L, "DEEPSEEK"));
    }

    @Test
    void 未配置自定义地址时回落到内置地址() {
        when(repo.findByUserIdAndProvider(1L, "DEEPSEEK"))
                .thenReturn(Optional.of(key("DEEPSEEK", null)));

        assertEquals("https://api.deepseek.com/v1", service.chatBaseUrl(1L, "DEEPSEEK"));
    }

    @Test
    void 未配置Key时聊天地址回落内置地址() {
        when(repo.findByUserIdAndProvider(anyLong(), any())).thenReturn(Optional.empty());

        assertEquals("https://api.openai.com/v1", service.chatBaseUrl(1L, "OPENAI"));
    }

    @Test
    void 从模型条目解析上下文窗口的常见字段别名() throws Exception {
        com.fasterxml.jackson.databind.ObjectMapper mapper = new com.fasterxml.jackson.databind.ObjectMapper();

        assertEquals(128_000, ApiKeyService.extractContextWindow(
                mapper.readTree("{\"id\":\"m1\",\"context_length\":128000}")));
        assertEquals(200_000, ApiKeyService.extractContextWindow(
                mapper.readTree("{\"id\":\"m2\",\"context_window\":\"200000\"}")));
        assertEquals(64_000, ApiKeyService.extractContextWindow(
                mapper.readTree("{\"id\":\"m3\",\"max_model_len\":64000}")));
        assertEquals(1_000_000, ApiKeyService.extractContextWindow(
                mapper.readTree("{\"id\":\"m4\",\"top_provider\":{\"context_length\":1000000}}")));
        // 非法或缺失返回 null，交给目录/默认窗口兜底
        assertNull(ApiKeyService.extractContextWindow(
                mapper.readTree("{\"id\":\"m5\",\"context_length\":0}")));
        assertNull(ApiKeyService.extractContextWindow(mapper.readTree("{\"id\":\"m6\"}")));
    }

    @Test
    void 模型列表缓存命中时不再重复拉取远端() throws Exception {
        ApiKeyService spyService = spy(service);
        doReturn(List.of("deepseek-chat", "deepseek-reasoner"))
                .when(spyService).listRemoteModels(1L, "DEEPSEEK");

        assertEquals(List.of("deepseek-chat", "deepseek-reasoner"),
                spyService.listRemoteModelsCached(1L, "DEEPSEEK"));
        assertEquals(List.of("deepseek-chat", "deepseek-reasoner"),
                spyService.listRemoteModelsCached(1L, "DEEPSEEK"));
        // provider 大小写归一化后命中同一份缓存
        assertEquals(List.of("deepseek-chat", "deepseek-reasoner"),
                spyService.listRemoteModelsCached(1L, "deepseek"));

        verify(spyService, times(1)).listRemoteModels(1L, "DEEPSEEK");
    }

    @Test
    void 拉取失败缓存空列表避免TTL内反复超时() throws Exception {
        ApiKeyService spyService = spy(service);
        doThrow(new RuntimeException("connect timed out"))
                .when(spyService).listRemoteModels(1L, "DEEPSEEK");

        assertTrue(spyService.listRemoteModelsCached(1L, "DEEPSEEK").isEmpty());
        assertTrue(spyService.listRemoteModelsCached(1L, "DEEPSEEK").isEmpty());

        verify(spyService, times(1)).listRemoteModels(1L, "DEEPSEEK");
    }

    @Test
    void 保存Key后缓存失效重新拉取远端() throws Exception {
        ApiKeyService spyService = spy(service);
        doReturn(List.of("m1")).when(spyService).listRemoteModels(1L, "DEEPSEEK");
        when(aesUtil.encrypt("sk-new")).thenReturn("enc");
        when(repo.findByUserIdAndProvider(1L, "DEEPSEEK")).thenReturn(Optional.empty());

        spyService.listRemoteModelsCached(1L, "DEEPSEEK");
        spyService.saveApiKey(1L, "DEEPSEEK", "sk-new", "默认Key", null);

        spyService.listRemoteModelsCached(1L, "DEEPSEEK");
        verify(spyService, times(2)).listRemoteModels(1L, "DEEPSEEK");
    }
}
