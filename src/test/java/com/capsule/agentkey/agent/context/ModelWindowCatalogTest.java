package com.capsule.agentkey.agent.context;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * A2-P3：模型窗口目录的匹配规则与解析优先级。
 */
class ModelWindowCatalogTest {

    @AfterEach
    void clearProviderWindows() {
        ModelWindowCatalog.clearProviderWindows();
    }

    @Test
    void 精确模型名优先命中() {
        assertEquals(128_000, ModelWindowCatalog.lookup("deepseek-chat").orElseThrow());
        assertEquals(128_000, ModelWindowCatalog.lookup("deepseek-reasoner").orElseThrow());
    }

    @Test
    void 前缀匹配取最长命中并忽略大小写与空白() {
        // deepseek 族（中转 MaaS 常见派生名）
        assertEquals(128_000, ModelWindowCatalog.lookup("deepseek-v4.1-flash").orElseThrow());
        // Claude 带日期后缀
        assertEquals(200_000, ModelWindowCatalog.lookup("claude-sonnet-4-20250514").orElseThrow());
        // GPT-4o 带日期后缀
        assertEquals(128_000, ModelWindowCatalog.lookup("GPT-4o-2024-11-20 ").orElseThrow());
        // GPT-4.1 百万窗口优先于更短的 gpt-4o 前缀（前缀不命中但验证 1M 数值）
        assertEquals(1_000_000, ModelWindowCatalog.lookup("gpt-4.1-mini").orElseThrow());
        // Gemini 2.5 百万窗口
        assertEquals(1_000_000, ModelWindowCatalog.lookup("gemini-2.5-pro").orElseThrow());
        // o3-mini 命中 o3 族
        assertEquals(200_000, ModelWindowCatalog.lookup("o3-mini").orElseThrow());
    }

    @Test
    void 未知或空模型返回空() {
        assertTrue(ModelWindowCatalog.lookup("qianwen-mystery-model").isEmpty());
        assertTrue(ModelWindowCatalog.lookup("").isEmpty());
        assertTrue(ModelWindowCatalog.lookup(null).isEmpty());
    }

    @Test
    void 解析优先级_显式配置胜过目录() {
        assertEquals(40_000, ModelWindowCatalog.resolve(
                "claude-sonnet-4", 40_000, ModelWindowCatalog.DEFAULT_MODEL_WINDOW_TOKENS));
    }

    @Test
    void 解析优先级_自动模式未知模型回落默认窗口() {
        assertEquals(ModelWindowCatalog.DEFAULT_MODEL_WINDOW_TOKENS, ModelWindowCatalog.resolve(
                "qianwen-mystery-model", 0, ModelWindowCatalog.DEFAULT_MODEL_WINDOW_TOKENS));
    }

    @Test
    void 解析优先级_自动模式目录模型用目录窗口() {
        assertEquals(200_000, ModelWindowCatalog.resolve(
                "claude-sonnet-4", 0, ModelWindowCatalog.DEFAULT_MODEL_WINDOW_TOKENS));
    }

    @Test
    void 自动模式优先使用provider模型元数据窗口() {
        ModelWindowCatalog.registerProviderWindow("qianwen-mystery-model", 32_000);
        ModelWindowCatalog.registerProviderWindow("deepseek-chat", 64_000);
        ModelWindowCatalog.registerProviderWindow("bad", 0);

        // provider 元数据优先于本地目录（deepseek-chat 目录是 128k）
        assertEquals(64_000, ModelWindowCatalog.resolve(
                "deepseek-chat", 0, ModelWindowCatalog.DEFAULT_MODEL_WINDOW_TOKENS));
        // 目录未收录的模型也能按模型自身配置拿到窗口
        assertEquals(32_000, ModelWindowCatalog.resolve(
                "qianwen-mystery-model", 0, ModelWindowCatalog.DEFAULT_MODEL_WINDOW_TOKENS));
        // 关键大小写/空白不敏感
        assertEquals(32_000, ModelWindowCatalog.resolve(
                " QIANWEN-Mystery-Model ", 0, ModelWindowCatalog.DEFAULT_MODEL_WINDOW_TOKENS));
        // 显式配置仍然最高优先级
        assertEquals(40_000, ModelWindowCatalog.resolve(
                "deepseek-chat", 40_000, ModelWindowCatalog.DEFAULT_MODEL_WINDOW_TOKENS));
        assertTrue(ModelWindowCatalog.lookupProviderWindow("bad").isEmpty());
    }

    @Test
    void 窗口来源标注与解析优先级一致() {
        assertEquals("显式配置", ModelWindowCatalog.resolveSource("any", 40_000));
        assertEquals("模型目录", ModelWindowCatalog.resolveSource("deepseek-chat", 0));
        assertEquals("默认窗口", ModelWindowCatalog.resolveSource("qianwen-mystery-model", 0));
        ModelWindowCatalog.registerProviderWindow("qianwen-mystery-model", 32_000);
        assertEquals("模型元数据", ModelWindowCatalog.resolveSource("qianwen-mystery-model", 0));
    }

    @Test
    void 输出上限_长前缀优先命中大输出模型族() {
        assertEquals(64_000, ModelWindowCatalog.maxOutputTokens("claude-sonnet-4-20250514"));
        assertEquals(32_000, ModelWindowCatalog.maxOutputTokens("claude-opus-4"));
        assertEquals(65_536, ModelWindowCatalog.maxOutputTokens("gemini-2.5-pro"));
        assertEquals(32_768, ModelWindowCatalog.maxOutputTokens("gpt-4.1-mini"));
        assertEquals(100_000, ModelWindowCatalog.maxOutputTokens("o3-mini"));
    }

    @Test
    void 输出上限_小输出与未知模型走保守默认() {
        assertEquals(8_192, ModelWindowCatalog.maxOutputTokens("claude-3-5-sonnet"));
        assertEquals(8_192, ModelWindowCatalog.maxOutputTokens("gemini-2.0-flash"));
        assertEquals(8_192, ModelWindowCatalog.maxOutputTokens("deepseek-v4.1-flash"));
        assertEquals(ModelWindowCatalog.DEFAULT_MAX_OUTPUT_TOKENS,
                ModelWindowCatalog.maxOutputTokens("qianwen-mystery-model"));
        assertEquals(ModelWindowCatalog.DEFAULT_MAX_OUTPUT_TOKENS,
                ModelWindowCatalog.maxOutputTokens(""));
    }

    @Test
    void 输出预留_自动模式取输出上限与下限的较大值() {
        // 8k 输出的模型不浪费预算：按下限 16k 预留（与旧固定值一致）
        assertEquals(16_000, ModelWindowCatalog.resolveOutputReserve("deepseek-v4.1-flash", 0));
        assertEquals(16_000, ModelWindowCatalog.resolveOutputReserve("qianwen-mystery-model", 0));
        // 大输出模型加大预留，避免输入压线后仍被输出顶爆窗口
        assertEquals(64_000, ModelWindowCatalog.resolveOutputReserve("claude-sonnet-4", 0));
        assertEquals(65_536, ModelWindowCatalog.resolveOutputReserve("gemini-2.5-pro", 0));
    }

    @Test
    void 输出预留_显式配置胜过自动() {
        assertEquals(20_000, ModelWindowCatalog.resolveOutputReserve("claude-sonnet-4", 20_000));
    }
}
