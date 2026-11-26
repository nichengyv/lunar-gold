package com.capsule.agentkey.agent.context;

import com.capsule.agentkey.entity.ChatMessage;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * R8b：历史按 turn 整组裁剪。
 */
class HistoryTurnSelectorTest {

    @Test
    void 预算不足时整组丢弃且最新turn必留() {
        List<ChatMessage> history = List.of(
                user("旧问题"),
                assistant("旧回答"),
                user("本轮问题"),
                assistant("本轮回答"));

        List<ChatMessage> selected = HistoryTurnSelector.select(history, 1, 1);

        assertEquals(2, selected.size(), "最新 turn 即使超出条数预算也要完整保留");
        assertEquals("本轮问题", selected.get(0).getContent());
        assertEquals("本轮回答", selected.get(1).getContent());
    }

    @Test
    void 结果为连续区间且从USER开始() {
        List<ChatMessage> history = List.of(
                user("第一轮"),
                assistant("第一答"),
                user("第二轮"),
                assistant("第二答"),
                user("第三轮"),
                assistant("第三答"));

        List<ChatMessage> selected = HistoryTurnSelector.select(history, 4, 10_000);

        assertEquals(4, selected.size());
        assertEquals("第二轮", selected.get(0).getContent());
        assertEquals("第三答", selected.get(3).getContent());
    }

    @Test
    void 字符预算按整组计算() {
        List<ChatMessage> history = List.of(
                user("x".repeat(300)),
                assistant("y".repeat(300)),
                user("短问题"),
                assistant("短回答"));

        List<ChatMessage> selected = HistoryTurnSelector.select(history, 10, 100);

        assertEquals(2, selected.size(), "加入旧 turn 会超出字符预算，必须整组丢弃");
        assertEquals("短问题", selected.get(0).getContent());
    }

    @Test
    void 首个USER之前的SYSTEM自成一组() {
        List<ChatMessage> history = List.of(
                system("上一轮已停止"),
                user("新问题"),
                assistant("回答"));

        List<List<ChatMessage>> groups = HistoryTurnSelector.group(history);
        List<ChatMessage> selected = HistoryTurnSelector.select(history, 10, 10_000);

        assertEquals(2, groups.size());
        assertEquals(ChatMessage.MessageRole.SYSTEM, groups.get(0).get(0).getRole());
        assertEquals(3, selected.size());
        assertEquals(ChatMessage.MessageRole.SYSTEM, selected.get(0).getRole());
    }

    @Test
    void token预算按整组计算且英文比字符预算更宽松() {
        List<ChatMessage> history = List.of(
                user("a".repeat(3500)),
                assistant("ok"),
                user("最新问题"),
                assistant("最新回答"));

        List<ChatMessage> byChars = HistoryTurnSelector.select(history, 10, 1000);
        List<ChatMessage> byTokens = HistoryTurnSelector.selectByTokens(history, 10, 1100);

        assertEquals(2, byChars.size(), "3500 字符的旧 turn 超过字符预算，必须整组丢弃");
        assertEquals(4, byTokens.size(), "3500 个 ASCII 字符约 1000 token，未超过 token 预算");
        assertEquals("a".repeat(3500), byTokens.get(0).getContent());
    }

    @Test
    void token预算不足时最新turn仍无条件保留() {
        List<ChatMessage> history = List.of(
                user("旧问题"),
                assistant("旧回答"),
                user("很长的本轮问题".repeat(500)),
                assistant("本轮回答"));

        List<ChatMessage> selected = HistoryTurnSelector.selectByTokens(history, 1, 1);

        assertEquals(2, selected.size());
        assertEquals("很长的本轮问题".repeat(500), selected.get(0).getContent());
    }

    @Test
    void 空历史原样返回() {
        assertTrue(HistoryTurnSelector.select(null, 10, 10_000).isEmpty());
        assertTrue(HistoryTurnSelector.select(List.of(), 10, 10_000).isEmpty());
        assertTrue(HistoryTurnSelector.selectByTokens(null, 10, 10_000).isEmpty());
        assertTrue(HistoryTurnSelector.selectByTokens(List.of(), 10, 10_000).isEmpty());
    }

    @Test
    void 窗口内只按条数裁剪不触发token压缩() {
        List<ChatMessage> history = List.of(
                user("a".repeat(3500)),
                assistant("ok"),
                user("最新问题"),
                assistant("最新回答"));

        List<ChatMessage> selected = HistoryTurnSelector.selectByWindow(history, 10, 10_000);

        assertEquals(4, selected.size(), "总 token 未超过窗口 80% 时不做 token 裁剪");
    }

    @Test
    void 超过窗口80时按16整组裁剪且最新turn必留() {
        List<ChatMessage> history = List.of(
                user("a".repeat(3000)),
                assistant("旧回答"),
                user("最新问题"),
                assistant("最新回答"));

        List<ChatMessage> selected = HistoryTurnSelector.selectByWindow(history, 10, 1_000);

        assertEquals(2, selected.size(), "超阈值后旧 turn 整组丢弃，最新 turn 无条件保留");
        assertEquals("最新问题", selected.get(0).getContent());
    }

    @Test
    void 单turn超保留预算时最新turn仍保留() {
        List<ChatMessage> history = List.of(user("x".repeat(1000)));

        List<ChatMessage> selected = HistoryTurnSelector.selectByWindow(history, 10, 100);

        assertEquals(1, selected.size());
    }

    @Test
    void 窗口非法时退化为只按条数裁剪() {
        List<ChatMessage> history = List.of(
                user("第一轮"),
                assistant("第一答"),
                user("第二轮"),
                assistant("第二答"));

        List<ChatMessage> selected = HistoryTurnSelector.selectByWindow(history, 2, 0);

        assertEquals(2, selected.size());
        assertEquals("第二轮", selected.get(0).getContent());
    }

    private ChatMessage user(String content) {
        return message(ChatMessage.MessageRole.USER, content);
    }

    private ChatMessage assistant(String content) {
        return message(ChatMessage.MessageRole.ASSISTANT, content);
    }

    private ChatMessage system(String content) {
        return message(ChatMessage.MessageRole.SYSTEM, content);
    }

    private ChatMessage message(ChatMessage.MessageRole role, String content) {
        ChatMessage message = new ChatMessage();
        message.setRole(role);
        message.setContent(content);
        return message;
    }
}
