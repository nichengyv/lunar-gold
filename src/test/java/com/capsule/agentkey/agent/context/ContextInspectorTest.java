package com.capsule.agentkey.agent.context;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * R8c：上下文报告的分段归属与摘要形态。
 */
class ContextInspectorTest {

    private static final ContextPipeline.SegmentBudget BUDGET =
            ContextPipeline.SegmentBudget.of(10_000);
    private final ObjectMapper mapper = new ObjectMapper();

    @Test
    void 首轮按位置与前缀分六段并带上裁剪统计() {
        List<ObjectNode> messages = List.of(
                node("system", "SYS【会话历史摘要】\n目标：A\n已完成：B\n关键结论：C\n待办：D"),
                node("user", TaskStateMessage.HEADER + "\n目标：修复登录"),
                node("user", "旧问题"),
                node("user", "【当前计划 Current plan】\n1. [in_progress] 读取项目"),
                node("user", "本轮问题"));

        Map<String, Object> payload = ContextInspector.inspect(messages, 5, 1,
                new ContextPipeline.Stats(1, 2, 30, 100, false), 0, BUDGET);

        assertEquals(1, payload.get("round"));
        assertEquals("heuristic", payload.get("estimate"));
        assertEquals(List.of("system", "taskState", "summary", "history", "plan", "current"),
                segments(payload).stream().map(s -> s.get("name")).toList());
        assertEquals(1, segment(payload, "taskState").get("messages"));
        assertEquals(1, segment(payload, "summary").get("messages"));
        assertTrue((Integer) segment(payload, "summary").get("tokens") > 0);
        assertEquals(1, segment(payload, "history").get("messages"));
        assertEquals(1, segment(payload, "plan").get("messages"));
        assertEquals(1, segment(payload, "current").get("messages"));
        assertEquals("structured", payload.get("summaryShape"));
        assertEquals(1, payload.get("historySelectedMessages"));
        assertEquals(2, payload.get("historyTrimmedTurns"));
        assertTrue((Boolean) payload.get("planInjected"));
        assertTrue((Boolean) payload.get("taskStateInjected"));
        assertEquals(0, payload.get("condensedRemovedMessages"));
    }

    @Test
    void 摘要由Advisor注入时仍计入摘要段() {
        List<ObjectNode> messages = List.of(
                node("system", "SYS"),
                node("user", "问题"));

        Map<String, Object> payload = ContextInspector.inspect(messages, 2, 2, null, 4, BUDGET,
                "目标：A\n已完成：B\n关键结论：C\n待办：D");

        assertEquals(1, segment(payload, "summary").get("messages"));
        assertTrue((Integer) segment(payload, "summary").get("tokens") > 0);
        assertEquals("structured", payload.get("summaryShape"));
        assertEquals(4, payload.get("condensedRemovedMessages"));
        assertEquals(0, segment(payload, "history").get("messages"));
        assertEquals(1, segment(payload, "current").get("messages"));
        assertFalse((Boolean) payload.get("taskStateInjected"));
    }

    @Test
    void 摘要缺少四标签时标记为unstructured() {
        Map<String, Object> payload = ContextInspector.inspect(
                List.of(node("system", "SYS"), node("user", "问题")), 2, 1, null, 0, BUDGET,
                "用户想修复登录，已经改了两个文件。");

        assertEquals("unstructured", payload.get("summaryShape"));
    }

    @Test
    void 没有摘要时标记为absent() {
        Map<String, Object> payload = ContextInspector.inspect(
                List.of(node("system", "SYS"), node("user", "问题")), 2, 1, null, 0, BUDGET);

        assertEquals("absent", payload.get("summaryShape"));
        assertEquals(0, segment(payload, "summary").get("messages"));
    }

    @Test
    void 初始计划快照也归入plan段() {
        Map<String, Object> payload = ContextInspector.inspect(List.of(
                        node("system", "SYS"),
                        node("user", "【本轮任务计划（来自 Run 的持久化快照）】\n1. [in_progress] 读取项目"),
                        node("user", "问题")),
                3, 1, null, 0, BUDGET);

        assertEquals(1, segment(payload, "plan").get("messages"));
        assertTrue((Boolean) payload.get("planInjected"));
    }

    @SuppressWarnings("unchecked")
    private static List<Map<String, Object>> segments(Map<String, Object> payload) {
        return (List<Map<String, Object>>) payload.get("segments");
    }

    private static Map<String, Object> segment(Map<String, Object> payload, String name) {
        return segments(payload).stream()
                .filter(segment -> name.equals(segment.get("name")))
                .findFirst()
                .orElseThrow(() -> new AssertionError("缺少分段：" + name));
    }

    private ObjectNode node(String role, String content) {
        return mapper.createObjectNode().put("role", role).put("content", content);
    }
}
