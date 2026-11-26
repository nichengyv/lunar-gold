package com.capsule.agentkey.agent.context;

import com.capsule.agentkey.entity.ChatMessage;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * R8c：统一上下文管线的顺序、条件注入与预算口径。
 */
class ContextPipelineTest {

    private final ContextPipeline pipeline = new ContextPipeline();
    private final ObjectMapper mapper = new ObjectMapper();

    @Test
    void 固定顺序为system任务态历史计划本轮() {
        TaskState taskState = new TaskState("修复登录", "RUNNING",
                List.of(new TaskState.Step("读取项目", "in_progress")),
                List.of(), List.of(), List.of());
        ObjectNode plan = node("【当前计划 Current plan】\n1. [in_progress] 读取项目");
        ObjectNode current = node("本轮问题");

        ContextPipeline.Assembly assembly = pipeline.assemble("SYS", taskState,
                List.of(message(ChatMessage.MessageRole.USER, "上一轮问题"),
                        message(ChatMessage.MessageRole.ASSISTANT, "上一轮回答")),
                10, 10_000, List.of(plan), List.of(current), false);

        List<ObjectNode> messages = assembly.messages();
        assertEquals(6, messages.size());
        assertEquals("system", messages.get(0).path("role").asText());
        assertEquals("SYS", messages.get(0).path("content").asText());
        assertTrue(messages.get(1).path("content").asText()
                .startsWith(TaskStateMessage.HEADER));
        assertEquals("上一轮问题", messages.get(2).path("content").asText());
        assertEquals("上一轮回答", messages.get(3).path("content").asText());
        assertEquals(plan, messages.get(4));
        assertEquals(current, messages.get(5));
    }

    @Test
    void 任务态不值得注入时跳过且不影响历史() {
        TaskState idle = new TaskState("闲聊", "SUCCEEDED", List.of(), List.of(), List.of(), List.of());

        ContextPipeline.Assembly assembly = pipeline.assemble("SYS", idle,
                List.of(message(ChatMessage.MessageRole.USER, "你好")),
                10, 10_000, List.of(), List.of(node("你好")), false);

        assertEquals(3, assembly.messages().size());
        assertFalse(assembly.messages().get(1).path("content").asText()
                .startsWith(TaskStateMessage.HEADER));
        assertEquals(1, assembly.stats().historySelectedMessages());
    }

    @Test
    void 历史裁剪统计按turn整组计算() {
        List<ChatMessage> history = List.of(
                message(ChatMessage.MessageRole.USER, "第一轮"),
                message(ChatMessage.MessageRole.ASSISTANT, "第一答"),
                message(ChatMessage.MessageRole.USER, "第二轮"),
                message(ChatMessage.MessageRole.ASSISTANT, "第二答"),
                message(ChatMessage.MessageRole.USER, "第三轮"),
                message(ChatMessage.MessageRole.ASSISTANT, "第三答"));

        ContextPipeline.Assembly assembly = pipeline.assemble("SYS", null, history,
                4, 10_000, List.of(), List.of(node("本轮")), false);

        assertEquals(4, assembly.stats().historySelectedMessages());
        assertEquals(1, assembly.stats().historyTrimmedTurns(),
                "3 个 turn 只保留最新 2 个，必须整组丢弃 1 个");
        assertEquals(6, assembly.messages().size());
        assertEquals("第二轮", assembly.messages().get(1).path("content").asText());
    }

    @Test
    void 关闭token强制时沿用字符预算() {
        List<ChatMessage> history = longEnglishTurnThenShortTurn();

        ContextPipeline.Assembly assembly = pipeline.assemble("SYS", null, history,
                10, 1_000, List.of(), List.of(node("本轮")), false);

        assertEquals(2, assembly.stats().historySelectedMessages(),
                "3500 字符的旧 turn 超过字符预算，必须整组丢弃");
    }

    @Test
    void 开启token强制后按估算token放宽英文历史() {
        List<ChatMessage> history = longEnglishTurnThenShortTurn();

        ContextPipeline.Assembly assembly = pipeline.assemble("SYS", null, history,
                10, 1_000, List.of(), List.of(node("本轮")), true);

        assertEquals(4, assembly.stats().historySelectedMessages(),
                "3500 个 ASCII 字符约 1000 token，未超过 55% 历史预算，应整组保留");
        assertFalse(assembly.stats().historyOverBudget());
    }

    @Test
    void 开启窗口裁剪后按80触发16保留() {
        List<ChatMessage> history = List.of(
                message(ChatMessage.MessageRole.USER, "a".repeat(3000)),
                message(ChatMessage.MessageRole.ASSISTANT, "旧回答"),
                message(ChatMessage.MessageRole.USER, "最新问题"),
                message(ChatMessage.MessageRole.ASSISTANT, "最新回答"));

        ContextPipeline.Assembly assembly = pipeline.assemble("SYS", null, history,
                10, 10_000, List.of(), List.of(node("本轮")), true, 1_000);

        assertEquals(2, assembly.stats().historySelectedMessages(),
                "超过窗口 80% 后整组裁剪到 16%，最新 turn 必留");
    }

    /** 旧 turn 用 3500 个 ASCII 字符：字符口径超预算，token 口径约 1000 未超 */
    private List<ChatMessage> longEnglishTurnThenShortTurn() {
        return List.of(
                message(ChatMessage.MessageRole.USER, "a".repeat(3500)),
                message(ChatMessage.MessageRole.ASSISTANT, "ok"),
                message(ChatMessage.MessageRole.USER, "最新问题"),
                message(ChatMessage.MessageRole.ASSISTANT, "最新回答"));
    }

    private ObjectNode node(String content) {
        return mapper.createObjectNode().put("role", "user").put("content", content);
    }

    private ChatMessage message(ChatMessage.MessageRole role, String content) {
        ChatMessage message = new ChatMessage();
        message.setRole(role);
        message.setContent(content);
        return message;
    }
}
