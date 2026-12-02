package com.capsule.agentkey.client;

import com.capsule.agentkey.exception.BusinessException;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

/** 多厂商地址目录：内置地址、自定义 base-url 归一化与不可路由场景 */
class ProviderCatalogTest {

    private final ProviderCatalog catalog = new ProviderCatalog();

    @Test
    void 内置厂商解析出聊天与模型地址() {
        ProviderCatalog.Endpoint endpoint = catalog.chatEndpoint("deepseek", null);

        assertEquals("DEEPSEEK", endpoint.provider());
        assertEquals("https://api.deepseek.com/v1", endpoint.chatBaseUrl());
        assertEquals("https://api.deepseek.com/models", endpoint.modelsUrl());
        assertTrue(endpoint.chatCompatible());
    }

    @Test
    void 自定义baseUrl优先并去掉尾部斜杠() {
        ProviderCatalog.Endpoint endpoint =
                catalog.chatEndpoint(" MyGateway ", " https://proxy.example.com/compatible-mode/v1/ ");

        assertEquals("MYGATEWAY", endpoint.provider());
        assertEquals("https://proxy.example.com/compatible-mode/v1", endpoint.chatBaseUrl());
        assertEquals("https://proxy.example.com/compatible-mode/v1/models", endpoint.modelsUrl());
    }

    @Test
    void 用户直接粘贴完整completions地址也能识别() {
        ProviderCatalog.Endpoint endpoint =
                catalog.chatEndpoint("DEEPSEEK", "https://proxy.example.com/v1/chat/completions");

        assertEquals("https://proxy.example.com/v1", endpoint.chatBaseUrl());
        assertEquals("https://proxy.example.com/v1/models", endpoint.modelsUrl());
    }

    @Test
    void 未知provider且无baseUrl时报参数错误() {
        BusinessException error = assertThrows(BusinessException.class,
                () -> catalog.resolve("UNKNOWN_PROVIDER", null));
        assertTrue(error.getMessage().contains("base-url"));
    }

    @Test
    void Anthropic可读模型列表但不能直接聊天() {
        ProviderCatalog.Endpoint endpoint = catalog.resolve("ANTHROPIC", null);
        assertFalse(endpoint.chatCompatible());
        assertEquals("https://api.anthropic.com/v1/models", endpoint.modelsUrl());

        BusinessException error = assertThrows(BusinessException.class,
                () -> catalog.chatEndpoint("ANTHROPIC", null));
        assertTrue(error.getMessage().contains("Anthropic"));
    }

    @Test
    void Tavily没有模型列表接口() {
        assertThrows(BusinessException.class, () -> catalog.resolve("TAVILY", null));
    }

    @Test
    void baseUrl归一化空串返回null() {
        assertNull(ProviderCatalog.normalizeBaseUrl("   "));
        assertNull(ProviderCatalog.normalizeBaseUrl(null));
        assertEquals("https://x/v1", ProviderCatalog.normalizeBaseUrl("https://x/v1///"));
    }
}
