package com.capsule.agentkey.client;

import com.capsule.agentkey.config.SpringAiChatModelConfig;
import com.capsule.agentkey.exception.BusinessException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import io.micrometer.observation.ObservationRegistry;
import org.junit.jupiter.api.Test;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.model.ChatModel;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.chat.model.Generation;
import org.springframework.ai.chat.prompt.Prompt;
import org.springframework.ai.openai.OpenAiChatOptions;

import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * RE-02：推理强度原生参数透传。
 *
 * <p>用一个录制型 ChatModel 抓住实际发给模型的 Prompt，断言 options 里是否写入了原生字段，
 * 不发起任何真实网络请求。覆盖三种情形：支持时透传、AUTO 不发、不支持时报错。
 */
class SpringAiAgentClientEffortTest {

    private static SpringAiChatModelConfig config(RecordingModel model) {
        return new RecordingModelConfig(model);
    }

    @Test
    void 支持的模型_指定强度时透传原生参数() {
        RecordingModel model = new RecordingModel();
        SpringAiAgentClient client = new SpringAiAgentClient(config(model),
                new ProviderCircuitBreaker(3, 60_000L), ModelCapabilityRegistry.defaults());

        client.callSync("sk-test", "deepseek-chat", List.of(userMessage()),
                ModelCallOptions.ofEffort("HIGH"));

        OpenAiChatOptions options = (OpenAiChatOptions) model.lastPrompt.get().getOptions();
        Map<String, Object> extra = options.getExtraBody();
        assertEquals("high", extra.get("reasoning_effort"),
                "HIGH 应透传为原生 reasoning_effort=high");
    }

    @Test
    void AUTO时不发任何推理强度参数() {
        RecordingModel model = new RecordingModel();
        SpringAiAgentClient client = new SpringAiAgentClient(config(model),
                new ProviderCircuitBreaker(3, 60_000L), ModelCapabilityRegistry.defaults());

        client.callSync("sk-test", "deepseek-chat", List.of(userMessage()),
                ModelCallOptions.none());

        OpenAiChatOptions options = (OpenAiChatOptions) model.lastPrompt.get().getOptions();
        Map<String, Object> extra = options.getExtraBody();
        assertTrue(extra == null || !extra.containsKey("reasoning_effort"),
                "AUTO 不应写入 reasoning_effort，应交由模型默认行为");
        assertNull(options.getReasoningEffort());
    }

    @Test
    void 不支持的模型_指定强度时报错而非静默降级() {
        RecordingModel model = new RecordingModel();
        SpringAiAgentClient client = new SpringAiAgentClient(config(model),
                new ProviderCircuitBreaker(3, 60_000L), ModelCapabilityRegistry.defaults());

        BusinessException ex = assertThrows(BusinessException.class,
                () -> client.callSync("sk-test", "unknown-flat-model", List.of(userMessage()),
                        ModelCallOptions.ofEffort("HIGH")));
        assertTrue(ex.getMessage().contains("unknown-flat-model"));
        assertTrue(ex.getMessage().contains("自动"), "错误信息应提示用户改回自动");
    }

    private ObjectNode userMessage() {
        ObjectNode node = new ObjectMapper().createObjectNode();
        node.put("role", "user");
        node.put("content", "hi");
        return node;
    }

    /** 录制最后一次 call 收到的 Prompt，返回一个空文本响应，不访问网络 */
    private static final class RecordingModel implements ChatModel {
        final AtomicReference<Prompt> lastPrompt = new AtomicReference<>();

        @Override
        public ChatResponse call(Prompt prompt) {
            lastPrompt.set(prompt);
            return new ChatResponse(List.of(new Generation(new AssistantMessage("ok"))));
        }
    }

    /** 覆盖 create，让每次调用都返回同一个录制型 ChatModel */
    private static final class RecordingModelConfig extends SpringAiChatModelConfig {
        private final RecordingModel model;

        private RecordingModelConfig(RecordingModel model) {
            super("https://example.invalid", "/v1/chat/completions", "",
                    1, 0L, 5L, 5L, ObservationRegistry.create());
            this.model = model;
        }

        @Override
        public ChatModel create(String apiKey, String model) {
            return this.model;
        }

        @Override
        public ChatModel create(String apiKey, String model, String baseUrl) {
            return this.model;
        }
    }
}
