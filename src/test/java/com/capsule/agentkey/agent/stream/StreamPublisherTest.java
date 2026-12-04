package com.capsule.agentkey.agent.stream;

import com.capsule.agentkey.client.AgentClient;
import com.capsule.agentkey.client.AgentStreamCallback;
import com.capsule.agentkey.client.ModelCallOptions;
import com.capsule.agentkey.exception.TokenBudgetExceededException;
import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicLong;

import static org.junit.jupiter.api.Assertions.*;

/**
 * R4：流式调用聚合契约。
 *
 * <p>锁定「chunk/usage 原样转发、tool_calls 聚合、错误与超预算在流结束后抛出」，
 * 保证把两处重复的 streamChat 收进 StreamPublisher 后行为不变。
 */
class StreamPublisherTest {

    private final StreamPublisher publisher = new StreamPublisher();

    @Test
    void 转发分片与用量并聚合工具调用() {
        List<String> chunks = new ArrayList<>();
        List<long[]> usages = new ArrayList<>();
        ObjectNode call = toolCall("read_file", "{\"path\":\"a.txt\"}");

        AgentClient client = client(cb -> {
            cb.onChunk("he");
            cb.onChunk("llo");
            cb.onUsage(10, 5);
            cb.onToolCalls(List.of(call));
            cb.onUsage(3, 2);
        });

        StreamPublisher.Turn turn = publisher.stream(client, "key", "model", List.of(), List.of(), null,
                chunks::add, (p, c, s) -> usages.add(new long[]{p, c}),
                new AtomicLong(), new AtomicLong(), 0);

        assertEquals("hello", turn.text());
        assertEquals(1, turn.toolCalls().size());
        assertEquals("read_file", turn.toolCalls().get(0).path("function").path("name").asText());
        assertEquals(List.of("he", "llo"), chunks);
        assertEquals(2, usages.size());
        assertEquals(13, turn.promptTokens());
        assertEquals(7, turn.completionTokens());
        // G2-03：provider 上报了 usage → REPORTED
        assertEquals(StreamPublisher.UsageStatus.REPORTED, turn.usageStatus());
    }

    @Test
    void 超过token预算时抛出专用异常() {
        AgentClient client = client(cb -> cb.onUsage(100, 50));

        TokenBudgetExceededException error = assertThrows(TokenBudgetExceededException.class,
                () -> publisher.stream(client, "key", "model", List.of(), List.of(), null,
                        chunk -> { }, (p, c, s) -> { },
                        new AtomicLong(), new AtomicLong(), 10));

        assertEquals(150, error.getUsedTokens());
        assertEquals(10, error.getLimitTokens());
    }

    @Test
    void 流式错误在结束后以运行时异常抛出() {
        AgentClient client = client(cb -> cb.onError(new IllegalStateException("boom")));

        RuntimeException error = assertThrows(RuntimeException.class,
                () -> publisher.stream(client, "key", "model", List.of(), List.of(), null,
                        chunk -> { }, (p, c, s) -> { },
                        new AtomicLong(), new AtomicLong(), 0));

        assertEquals("boom", error.getCause().getMessage());
    }

    @Test
    void G203_流中断有部分输出时估算用量并计入预算() {
        // 模拟 G1 的场景：已输出部分内容后流中断，provider 不返回 usage
        List<long[]> usages = new ArrayList<>();
        ObjectNode userMsg = JsonNodeFactory.instance.objectNode();
        userMsg.put("role", "user");
        userMsg.put("content", "请读取文件并总结");
        List<ObjectNode> messages = List.of(userMsg);

        AgentClient client = client(cb -> {
            cb.onChunk("已读到文件前半部分内容");
            cb.onError(new IllegalStateException("模型空闲超时",
                    new java.util.concurrent.TimeoutException("idle 60s")));
        });

        RuntimeException error = assertThrows(RuntimeException.class,
                () -> publisher.stream(client, "key", "model", messages, List.of(), null,
                        chunk -> { }, (p, c, s) -> usages.add(new long[]{p, c}),
                        new AtomicLong(), new AtomicLong(), 0));

        // 估算被调用且计入预算：prompt（消息）+ completion（已输出文本）均 > 0
        assertEquals(1, usages.size(), "中断后必须用估算值补一次 usage");
        assertTrue(usages.get(0)[0] > 0, "prompt 估算值应 > 0");
        assertTrue(usages.get(0)[1] > 0, "completion 估算值应 > 0（有部分输出）");
    }

    @Test
    void G203_无消息无输出时标记UNKNOWN且不静默归零() {
        List<long[]> usages = new ArrayList<>();
        AgentClient client = client(cb -> cb.onError(new IllegalStateException("boom")));

        assertThrows(RuntimeException.class,
                () -> publisher.stream(client, "key", "model", List.of(), List.of(), null,
                        chunk -> { }, (p, c, s) -> usages.add(new long[]{p, c}),
                        new AtomicLong(), new AtomicLong(), 0));

        // messages 为空且无输出 → 无法估算 → UNKNOWN，不调用 usage（不伪造 0）
        assertEquals(0, usages.size(), "UNKNOWN 状态不得伪造 0 值调用 usage");
    }

    private AgentClient client(java.util.function.Consumer<AgentStreamCallback> script) {
        return new AgentClient() {
            @Override
            public StreamResult streamChat(String apiKey, String model, List<ObjectNode> messages,
                                           List<org.springframework.ai.tool.ToolCallback> toolCallbacks,
                                           String memorySummary, ModelCallOptions options,
                                           AgentStreamCallback callback) {
                script.accept(callback);
                return new StreamResult(null, true);
            }

            @Override
            public String callSync(String apiKey, String model, List<ObjectNode> messages,
                                   ModelCallOptions options) {
                throw new UnsupportedOperationException();
            }

            @Override
            public String callVision(String apiKey, String model, String instruction,
                                     List<String> imageDataUrls, ModelCallOptions options) {
                throw new UnsupportedOperationException();
            }
        };
    }

    private ObjectNode toolCall(String name, String arguments) {
        ObjectNode node = JsonNodeFactory.instance.objectNode();
        ObjectNode function = node.putObject("function");
        function.put("name", name);
        function.put("arguments", arguments);
        return node;
    }
}
