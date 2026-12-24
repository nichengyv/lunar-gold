package com.capsule.agentkey.agent.context;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * R5 / P7-09：三层压缩的行为契约。
 *
 * <p>重点验证三件事：旧读取只留最近一次、滑窗不产生孤儿 tool 响应、
 * 摘要只生成一次且可复用。压缩只作用于副本，原始消息列表必须保持原样。
 */
class ContextCondenserTest {

    private final ObjectMapper mapper = new ObjectMapper();

    // ------------------------------------------------------------------
    // 第一层：语义裁剪
    // ------------------------------------------------------------------

    @Test
    void 同一文件的多次读取只保留最近一次() {
        List<ObjectNode> messages = new ArrayList<>(List.of(
                system(),
                assistantCall("c1", "read_file", "{\"path\":\"a.txt\"}"),
                toolMessage("c1", "A".repeat(300)),
                assistantCall("c2", "read_file", "{\"path\":\"a.txt\"}"),
                toolMessage("c2", "B".repeat(300)),
                assistantCall("c3", "write_file", "{\"path\":\"a.txt\"}"),
                toolMessage("c3", "W".repeat(300)),
                user("继续")));
        ContextCondenser condenser = new ContextCondenser(
                new ContextCondenser.Settings(100_000, 100_000, 6), null);

        List<ObjectNode> result = condenser.condense(messages);

        assertTrue(result.get(2).path("content").asText().contains("历史读取窗口已折叠"));
        assertTrue(result.get(4).path("content").asText().startsWith("BBB"), "最近一次读取必须保留原文");
        assertTrue(result.get(6).path("content").asText().startsWith("WWW"), "写操作结果不参与折叠");
        assertEquals("A".repeat(300), messages.get(2).path("content").asText(),
                "压缩不能修改主循环持有的权威消息");
    }

    @Test
    void 只出现一次或过短的读取结果不折叠() {
        List<ObjectNode> messages = new ArrayList<>(List.of(
                system(),
                assistantCall("c1", "read_file", "{\"path\":\"a.txt\"}"),
                toolMessage("c1", "小的结果"),
                assistantCall("c2", "search_files", "{\"pattern\":\"foo\"}"),
                toolMessage("c2", "S".repeat(500)),
                user("继续")));
        ContextCondenser condenser = new ContextCondenser(
                new ContextCondenser.Settings(100_000, 100_000, 6), null);

        List<ObjectNode> result = condenser.condense(messages);

        assertEquals("小的结果", result.get(2).path("content").asText());
        assertEquals("S".repeat(500), result.get(4).path("content").asText());
    }

    @Test
    void 同一文件不同区间的读取不互相折叠() {
        List<ObjectNode> messages = new ArrayList<>(List.of(
                system(),
                assistantCall("c1", "read_file", "{\"path\":\"a.txt\"}"),
                toolMessage("c1", "A".repeat(300)),
                assistantCall("c2", "read_file", "{\"path\":\"a.txt\",\"offset\":201,\"limit\":200}"),
                toolMessage("c2", "B".repeat(300)),
                user("继续")));
        ContextCondenser condenser = new ContextCondenser(
                new ContextCondenser.Settings(100_000, 100_000, 6), null);

        List<ObjectNode> result = condenser.condense(messages);

        assertTrue(result.get(2).path("content").asText().startsWith("AAA"),
                "分段读取不能把整文件读取折叠掉");
        assertTrue(result.get(4).path("content").asText().startsWith("BBB"),
                "不同区间的读取都应保留原文");
    }

    @Test
    void 同一区间的重复读取仍只保留最近一次() {
        List<ObjectNode> messages = new ArrayList<>(List.of(
                system(),
                assistantCall("c1", "read_file", "{\"path\":\"a.txt\",\"offset\":1,\"limit\":10}"),
                toolMessage("c1", "A".repeat(300)),
                assistantCall("c2", "read_file", "{\"path\":\"a.txt\",\"offset\":1,\"limit\":10}"),
                toolMessage("c2", "C".repeat(300)),
                user("继续")));
        ContextCondenser condenser = new ContextCondenser(
                new ContextCondenser.Settings(100_000, 100_000, 6), null);

        List<ObjectNode> result = condenser.condense(messages);

        assertTrue(result.get(2).path("content").asText().contains("历史读取窗口已折叠"),
                "同一区间的两次读取应折叠较早的一份");
        assertTrue(result.get(4).path("content").asText().startsWith("CCC"),
                "最近一次区间内容必须保留");
    }

    // ------------------------------------------------------------------
    // 第二层：LLM 摘要
    // ------------------------------------------------------------------

    @Test
    void 达到阈值时生成摘要并保留最后的消息() {
        AtomicInteger calls = new AtomicInteger();
        ContextCondenser condenser = new ContextCondenser(
                new ContextCondenser.Settings(2_000, 500, 2),
                transcript -> {
                    calls.incrementAndGet();
                    return "SUMMARY-X";
                });
        List<ObjectNode> messages = summaryFixture();

        List<ObjectNode> result = condenser.condense(messages);

        assertEquals(1, calls.get());
        assertEquals(4, result.size());
        String summary = result.get(1).path("content").asText();
        assertTrue(summary.contains("较早上下文摘要"));
        assertTrue(summary.contains("SUMMARY-X"));
        assertEquals("最后问题", result.get(result.size() - 1).path("content").asText());
        assertTrue(condenser.hasCachedSummary());
    }

    @Test
    void token模式未到窗口比例时不压缩() {
        ContextCondenser condenser = new ContextCondenser(
                new ContextCondenser.Settings(120_000, 84_000, 2, 1_000, 800),
                transcript -> "SUMMARY-X");
        List<ObjectNode> messages = new ArrayList<>();
        messages.add(system());
        for (int i = 0; i < 6; i++) {
            messages.add(user("中".repeat(100)));
        }

        List<ObjectNode> result = condenser.condense(messages);

        assertEquals(7, result.size(), "约 600 tokens 未达 800 的触发线，必须原样发送");
        assertFalse(condenser.hasCachedSummary());
    }

    @Test
    void token模式达到窗口比例才摘要且保留最近消息() {
        AtomicInteger calls = new AtomicInteger();
        ContextCondenser condenser = new ContextCondenser(
                new ContextCondenser.Settings(120_000, 84_000, 2, 1_000, 800),
                transcript -> {
                    calls.incrementAndGet();
                    return "SUMMARY-TOKEN";
                });
        List<ObjectNode> messages = new ArrayList<>();
        messages.add(system());
        for (int i = 0; i < 10; i++) {
            messages.add(user("中".repeat(100)));
        }

        List<ObjectNode> result = condenser.condense(messages);

        assertEquals(1, calls.get());
        assertEquals(4, result.size(), "1 条 system + 1 条摘要 + 最近 2 条");
        assertTrue(result.get(1).path("content").asText().contains("SUMMARY-TOKEN"));
        assertEquals("中".repeat(100), result.get(2).path("content").asText());
        assertEquals("中".repeat(100), result.get(3).path("content").asText());
        assertTrue(condenser.hasCachedSummary());
    }

    @Test
    void 同一段历史不会重复摘要() {
        AtomicInteger calls = new AtomicInteger();
        ContextCondenser condenser = new ContextCondenser(
                new ContextCondenser.Settings(2_000, 500, 2),
                transcript -> {
                    calls.incrementAndGet();
                    return "SUMMARY-X";
                });
        List<ObjectNode> base = summaryFixture();
        condenser.condense(base);
        condenser.drainNewCompactions();

        List<ObjectNode> grown = new ArrayList<>(base);
        grown.add(user("新增一轮"));
        List<ObjectNode> result = condenser.condense(grown);

        assertEquals(1, calls.get(), "新增内容很少时必须复用缓存摘要");
        assertTrue(result.get(1).path("content").asText().contains("SUMMARY-X"));
        assertTrue(result.get(result.size() - 1).path("content").asText().contains("新增一轮"));
        assertTrue(condenser.drainNewCompactions().isEmpty(),
                "复用缓存摘要不得每轮重复上报压缩事件（避免压缩事件刷屏）");
    }

    @Test
    void 多轮新增历史超出目标水位时应重新摘要而不是淘汰新消息() {
        AtomicInteger calls = new AtomicInteger();
        ContextCondenser condenser = new ContextCondenser(
                new ContextCondenser.Settings(120_000, 84_000, 2, 1_000, 800, 550, 200),
                transcript -> {
                    calls.incrementAndGet();
                    return "SUMMARY-" + calls.get();
                });
        List<ObjectNode> messages = new ArrayList<>();
        messages.add(system());
        for (int i = 0; i < 8; i++) {
            messages.add(user("旧消息" + i + ":" + "A".repeat(350)));
        }
        messages.add(user("最后问题"));

        List<ObjectNode> first = condenser.condense(messages);
        assertEquals(1, calls.get(), "第一次应生成摘要");
        assertEquals(4, first.size(), "1 条 system + 1 条摘要 + 最近 2 条");
        condenser.drainNewCompactions();

        // 下一轮：权威列表继续增长，新增一组 tool_calls 与两个大工具结果
        List<ObjectNode> grown = new ArrayList<>(messages);
        grown.add(assistantCall("n1", "read_file", "{\"path\":\"/a.java\"}"));
        grown.add(toolMessage("n1", "X".repeat(1_750)));
        grown.add(assistantCall("n2", "read_file", "{\"path\":\"/b.java\"}"));
        grown.add(toolMessage("n2", "Y".repeat(1_750)));

        List<ObjectNode> second = condenser.condense(grown);

        assertEquals(2, calls.get(), "复用旧摘要后仍超出目标水位，必须把新增历史重新摘要");
        assertTrue(second.get(1).path("content").asText().contains("SUMMARY-2"));
        List<ContextCondenser.CompactionEvent> events = condenser.drainNewCompactions();
        assertEquals(1, events.size());
        assertEquals(0, events.get(0).evictedCount(), "应通过重新摘要压缩，而不是 L3 淘汰新增消息");
        assertTrue(second.stream().anyMatch(m -> m.path("content").asText().contains("Y".repeat(100))),
                "最近一次大读取结果必须保留");
    }

    @Test
    void 摘要异常时降级为滑窗且不抛错() {
        ContextCondenser condenser = new ContextCondenser(
                new ContextCondenser.Settings(300, 200, 2),
                transcript -> {
                    throw new IllegalStateException("model down");
                });
        List<ObjectNode> messages = new ArrayList<>();
        messages.add(system());
        for (int i = 0; i < 5; i++) {
            messages.add(user("历史" + i + ":" + "x".repeat(200)));
        }

        List<ObjectNode> result = condenser.condense(messages);

        assertTrue(result.size() < messages.size(), "摘要失败后仍必须通过滑窗把上下文压下去");
        assertEquals("system", result.get(0).path("role").asText());
    }

    // ------------------------------------------------------------------
    // 第三层：滑窗与孤儿 tool 清理
    // ------------------------------------------------------------------

    @Test
    void 滑窗保留首条system并淘汰最早消息() {
        List<ObjectNode> messages = new ArrayList<>(List.of(
                system(),
                user("旧问题:" + "o".repeat(500)),
                assistantCall("c1", "read_file", "{\"path\":\"a.txt\"}"),
                toolMessage("c1", "R".repeat(500)),
                user("新问题")));
        ContextCondenser condenser = new ContextCondenser(
                new ContextCondenser.Settings(200, 200, 2), null);

        List<ObjectNode> result = condenser.condense(messages);

        assertEquals("system", result.get(0).path("role").asText());
        assertEquals("新问题", result.get(result.size() - 1).path("content").asText());
        assertTrue(result.size() < messages.size());
        assertNoOrphanToolMessages(result);
    }

    @Test
    void 淘汰assistant时连带清理孤儿tool响应() {
        List<ObjectNode> messages = new ArrayList<>(List.of(
                system(),
                toolMessage("ghost", "G".repeat(500)),
                user("新问题")));
        ContextCondenser condenser = new ContextCondenser(
                new ContextCondenser.Settings(100, 100, 2), null);

        List<ObjectNode> result = condenser.condense(messages);

        assertEquals(2, result.size());
        assertNoOrphanToolMessages(result);
        assertEquals("user", result.get(1).path("role").asText());
    }

    @Test
    void 任务状态消息不被摘要或滑窗吞掉() {
        List<ObjectNode> messages = new ArrayList<>();
        messages.add(system());
        messages.add(user(TaskStateMessage.HEADER + "\n目标：修复登录"));
        for (int i = 0; i < 4; i++) {
            messages.add(user("旧消息" + i + ":" + "x".repeat(300)));
        }
        messages.add(user("最后问题"));

        ContextCondenser summary = new ContextCondenser(
                new ContextCondenser.Settings(2_000, 500, 2),
                transcript -> "SUMMARY-X");
        List<ObjectNode> summarized = summary.condense(messages);
        assertTrue(summarized.get(1).path("content").asText().startsWith(TaskStateMessage.HEADER),
                "任务态必须紧跟 system，不能被摘要覆盖");
        assertTrue(summarized.get(2).path("content").asText().contains("SUMMARY-X"));

        ContextCondenser window = new ContextCondenser(
                new ContextCondenser.Settings(200, 200, 2), null);
        List<ObjectNode> windowed = window.condense(new ArrayList<>(messages));
        assertTrue(windowed.get(1).path("content").asText().startsWith(TaskStateMessage.HEADER),
                "任务态不能被滑窗淘汰");
        assertTrue(windowed.size() < messages.size());
    }

    @Test
    void 压缩参数非法时阈值被钳到滑窗上限() {
        ContextCondenser.Settings settings = new ContextCondenser.Settings(1_000, 5_000, 0);

        assertEquals(1_000, settings.summarizeAtChars());
        assertEquals(6, settings.keepRecentMessages());
    }

    // ------------------------------------------------------------------
    // A2 P0：真实用量触发、目标水位与 clear_at_least
    // ------------------------------------------------------------------

    @Test
    void 真实用量达到触发线时本地估算偏低也要压缩() {
        AtomicInteger calls = new AtomicInteger();
        ContextCondenser condenser = new ContextCondenser(
                new ContextCondenser.Settings(120_000, 84_000, 2, 1_000, 800, 550, 200),
                transcript -> {
                    calls.incrementAndGet();
                    return "SUMMARY-REAL";
                });
        List<ObjectNode> messages = new ArrayList<>();
        messages.add(system());
        for (int i = 0; i < 6; i++) {
            messages.add(user("中".repeat(100)));
        }
        messages.add(user("最后问题"));

        int anchored = 900;
        List<ObjectNode> result = condenser.condense(messages, anchored);

        assertEquals(1, calls.get(), "本地估算约 608 tokens 未到 800，但真实用量 900 必须触发压缩");
        assertEquals(4, result.size(), "1 条 system + 1 条摘要 + 最近 2 条");
        assertTrue(result.get(1).path("content").asText().contains("SUMMARY-REAL"));
        assertEquals("最后问题", result.get(result.size() - 1).path("content").asText());
        assertEquals(8, messages.size(), "压缩不能修改权威消息");
    }

    @Test
    void 真实用量未到触发线时不压缩() {
        AtomicInteger calls = new AtomicInteger();
        ContextCondenser condenser = new ContextCondenser(
                new ContextCondenser.Settings(120_000, 84_000, 2, 1_000, 800, 550, 200),
                transcript -> {
                    calls.incrementAndGet();
                    return "SUMMARY-REAL";
                });
        List<ObjectNode> messages = new ArrayList<>();
        messages.add(system());
        for (int i = 0; i < 6; i++) {
            messages.add(user("中".repeat(100)));
        }
        messages.add(user("最后问题"));

        List<ObjectNode> result = condenser.condense(messages, 700);

        assertEquals(0, calls.get());
        assertEquals(messages.size(), result.size());
        assertFalse(condenser.hasCachedSummary());
    }

    @Test
    void 一次压缩要压到目标水位而不是刚刚低于触发线() {
        ContextCondenser condenser = new ContextCondenser(
                new ContextCondenser.Settings(120_000, 84_000, 2, 1_000, 800, 300, 200),
                transcript -> "摘要正文");

        List<ObjectNode> messages = new ArrayList<>();
        messages.add(system());
        for (int i = 0; i < 10; i++) {
            messages.add(user("中".repeat(100)));
        }
        messages.add(user("最后问题"));

        List<ObjectNode> result = condenser.condense(messages);

        assertTrue(condenser.hasCachedSummary());
        assertEquals(4, result.size());
        int tokens = ContextCondenser.estimateMessages(result);
        assertTrue(tokens <= 300, "压缩后必须落到目标水位 300 以内，实际 " + tokens);
    }

    @Test
    void 强制压缩跳过触发线与clearAtLeast() {
        AtomicInteger calls = new AtomicInteger();
        ContextCondenser condenser = new ContextCondenser(
                new ContextCondenser.Settings(120_000, 84_000, 2, 100_000, 90_000, 55_000, 20_000),
                transcript -> {
                    calls.incrementAndGet();
                    return "SUMMARY-FORCED";
                });
        List<ObjectNode> messages = new ArrayList<>();
        messages.add(system());
        for (int i = 0; i < 6; i++) {
            messages.add(user("中".repeat(100)));
        }
        messages.add(user("最后问题"));

        List<ObjectNode> result = condenser.compactForced(messages);

        assertEquals(1, calls.get(), "真实请求已经失败，不能再按触发线或 clear_at_least 跳过");
        assertEquals(4, result.size());
        assertTrue(result.get(1).path("content").asText().contains("SUMMARY-FORCED"));
        assertEquals(8, messages.size(), "强制压缩同样不能修改权威消息");
    }

    @Test
    void 可回收量低于clearAtLeast时放弃主动压缩() {        AtomicInteger calls = new AtomicInteger();
        ContextCondenser condenser = new ContextCondenser(
                new ContextCondenser.Settings(120_000, 84_000, 2, 1_000, 800, 550, 300),
                transcript -> {
                    calls.incrementAndGet();
                    return "SUMMARY-REAL";
                });
        List<ObjectNode> messages = new ArrayList<>();
        messages.add(system());
        messages.add(user("中".repeat(10)));
        messages.add(user("近".repeat(400)));
        messages.add(user("最".repeat(400)));

        List<ObjectNode> result = condenser.condense(messages);

        assertEquals(0, calls.get(), "可回收只有约 10 tokens，低于 clear_at_least 300，不能白付一次摘要");
        assertEquals(4, result.size());
    }

    // ------------------------------------------------------------------
    // A2-P2：L1 按龄清理旧工具输出 + 压缩事件
    // ------------------------------------------------------------------

    @Test
    void 摘要不可用时降级L1按龄清理旧工具输出且保留tool_calls配对() {
        ContextCondenser condenser = new ContextCondenser(
                new ContextCondenser.Settings(120_000, 84_000, 2, 1_000, 800, 550, 200),
                null);
        List<ObjectNode> messages = new ArrayList<>();
        messages.add(system());
        messages.add(assistantCall("call-1", "read_file", "{\"path\":\"/a.java\"}"));
        messages.add(toolMessage("call-1", "中".repeat(500)));
        messages.add(assistantCall("call-2", "edit_files", "{\"edits\":[{\"path\":\"/b.java\"}]}"));
        messages.add(toolMessage("call-2", "中".repeat(300)));
        messages.add(user("最后问题"));

        List<ObjectNode> result = condenser.condense(messages);

        assertEquals(6, result.size(), "L1 只替换内容，不删除消息");
        ObjectNode cleared = result.get(2);
        assertEquals("tool", cleared.path("role").asText());
        assertEquals("call-1", cleared.path("tool_call_id").asText(), "tool_call_id 必须原样保留");
        assertTrue(cleared.path("content").asText().startsWith("【旧工具输出已清理】"),
                "旧工具输出应替换为占位符");
        assertTrue(cleared.path("content").asText().contains("read_file"), "占位符要说明原工具名");
        assertFalse(cleared.path("content").asText().contains("请重新调用"),
                "占位符不得诱导模型重新调用工具");
        assertTrue(result.get(4).path("content").asText().equals("中".repeat(300)),
                "保护区内的工具输出不清理");
        assertEquals("call-1", result.get(1).path("tool_calls").get(0).path("id").asText(),
                "assistant 调用记录必须保留");
        assertEquals(6, messages.size(), "压缩不能修改权威消息");
        // 可观测：一次压缩事件，层级只含 L1，水位下降
        List<ContextCondenser.CompactionEvent> events = condenser.drainNewCompactions();
        assertEquals(1, events.size());
        assertEquals(1, events.get(0).clearedCount());
        assertEquals("L1", events.get(0).levels());
        assertTrue(events.get(0).afterTokens() < events.get(0).beforeTokens());
        assertEquals(1, condenser.compactionCount());
        assertTrue(condenser.drainNewCompactions().isEmpty(), "事件只上报一次");
    }

    @Test
    void 压缩先用原文生成摘要而不是先清理成占位符() {
        List<String> transcripts = new ArrayList<>();
        ContextCondenser condenser = new ContextCondenser(
                new ContextCondenser.Settings(120_000, 84_000, 2, 1_000, 800, 550, 200),
                transcript -> {
                    transcripts.add(transcript);
                    return "SUMMARY-ORIGINAL";
                });
        List<ObjectNode> messages = new ArrayList<>();
        messages.add(system());
        messages.add(assistantCall("call-1", "read_file", "{\"path\":\"/a.java\"}"));
        messages.add(toolMessage("call-1", "中".repeat(500)));
        messages.add(assistantCall("call-2", "edit_files", "{\"edits\":[{\"path\":\"/b.java\"}]}"));
        messages.add(toolMessage("call-2", "中".repeat(300)));
        messages.add(user("最后问题"));

        List<ObjectNode> result = condenser.condense(messages);

        assertEquals(1, transcripts.size(), "压缩必须生成一次摘要");
        assertTrue(transcripts.get(0).contains("中中中"), "摘要输入必须是清理前的原文");
        assertFalse(transcripts.get(0).contains("【旧工具输出已清理】"),
                "L2 摘要不能基于 L1 清理后的占位符生成");
        assertTrue(result.get(1).path("content").asText().contains("SUMMARY-ORIGINAL"),
                "中间历史应被摘要替换");
        List<ContextCondenser.CompactionEvent> events = condenser.drainNewCompactions();
        assertEquals(1, events.size());
        assertEquals(0, events.get(0).clearedCount(), "摘要成功时不再走 L1 占位符清理");
        assertTrue(events.get(0).levels().startsWith("L2"),
                "层级记录应以 L2 为主，实际 " + events.get(0).levels());
    }

    @Test
    void 摘要输入保留工具调用参数和读取路径() {
        List<String> transcripts = new ArrayList<>();
        ContextCondenser condenser = new ContextCondenser(
                new ContextCondenser.Settings(120_000, 84_000, 2, 1_000, 800, 550, 200),
                transcript -> {
                    transcripts.add(transcript);
                    return "SUMMARY-PATHS";
                });
        List<ObjectNode> messages = new ArrayList<>();
        messages.add(system());
        messages.add(assistantCall("call-1", "read_file", "{\"path\":\"/a.java\"}"));
        messages.add(toolMessage("call-1", "文件内容片段".repeat(80)));
        messages.add(assistantCall("call-2", "search_files", "{\"pattern\":\"fooBar\"}"));
        messages.add(toolMessage("call-2", "命中列表".repeat(80)));
        messages.add(assistantCall("call-3", "read_file", "{\"path\":\"/b.java\"}"));
        messages.add(toolMessage("call-3", "文件内容片段".repeat(80)));
        messages.add(user("最后问题"));

        condenser.condense(messages);

        assertEquals(1, transcripts.size(), "压缩必须生成一次摘要");
        String input = transcripts.get(0);
        assertTrue(input.contains("/a.java"), "摘要输入必须保留 read_file 的文件路径");
        assertTrue(input.contains("fooBar"), "摘要输入必须保留 search_files 的搜索关键词");
        assertTrue(input.contains("read_file"), "摘要输入必须保留工具名");
    }

    @Test
    void 压缩后丢失原文的read文件路径会被上报() {
        ContextCondenser condenser = new ContextCondenser(
                new ContextCondenser.Settings(120_000, 84_000, 2, 1_000, 800, 550, 200),
                transcript -> "SUMMARY-READ");
        List<ObjectNode> messages = new ArrayList<>();
        messages.add(system());
        messages.add(assistantCall("call-1", "read_file", "{\"path\":\"/a.java\"}"));
        messages.add(toolMessage("call-1", "中".repeat(500)));
        messages.add(assistantCall("call-2", "read_file", "{\"path\":\"/b.java\"}"));
        messages.add(toolMessage("call-2", "中".repeat(300)));
        messages.add(user("最后问题"));

        condenser.condense(messages);
        Set<String> dropped = condenser.drainCompactedReadPaths();

        assertTrue(dropped.contains("/a.java"), "被摘要覆盖的 read_file 原文丢失，应上报");
        assertFalse(dropped.contains("/b.java"), "仍保留在最近窗口里的读取不应上报");
        assertTrue(condenser.drainCompactedReadPaths().isEmpty(), "取走后应清空");
    }

    @Test
    void 预算紧张时截断最近的大文件读取而不是整条淘汰() {
        ContextCondenser condenser = new ContextCondenser(
                new ContextCondenser.Settings(120_000, 84_000, 4, 3_000, 3_000, 3_000, 50),
                null);
        List<ObjectNode> messages = new ArrayList<>();
        messages.add(system());
        messages.add(user("旧问题".repeat(100)));
        messages.add(assistantCall("call-1", "read_file", "{\"path\":\"/a.java\"}"));
        messages.add(toolMessage("call-1", "A".repeat(20_000)));
        messages.add(assistantCall("call-2", "read_file", "{\"path\":\"/b.java\"}"));
        messages.add(toolMessage("call-2", "B".repeat(20_000)));
        messages.add(user("最后问题"));

        List<ObjectNode> result = condenser.condense(messages);

        assertEquals(7, result.size(), "截断后读取消息仍保留，不应整条被滑窗淘汰");
        String a = result.get(3).path("content").asText();
        String b = result.get(5).path("content").asText();
        assertTrue(a.startsWith("【大文件读取已按窗口预算截断】"), a.substring(0, Math.min(60, a.length())));
        assertTrue(a.contains("/a.java") && a.contains("offset/limit"), "截断要保留路径与补读提示");
        assertTrue(a.contains("A".repeat(100)), "截断要保留开头片段");
        assertTrue(b.startsWith("【大文件读取已按窗口预算截断】"));
        assertTrue(b.contains("/b.java"));
        Set<String> dropped = condenser.drainCompactedReadPaths();
        assertTrue(dropped.contains("/a.java"), "被截断的读取原文已不完整，应通知 LoopGuard 宽恕重读");
        assertTrue(dropped.contains("/b.java"));
        List<ContextCondenser.CompactionEvent> events = condenser.drainNewCompactions();
        assertEquals(1, events.size());
        assertEquals(0, events.get(0).evictedCount(), "截断已满足预算，不应再整条淘汰消息");
        assertTrue(events.get(0).levels().contains("L3"));
    }

    @Test
    void 已清理的占位符不会被重复处理() {
        ContextCondenser condenser = new ContextCondenser(
                new ContextCondenser.Settings(120_000, 84_000, 2, 1_000, 800, 550, 200),
                transcript -> "S");
        List<ObjectNode> messages = new ArrayList<>();
        messages.add(system());
        messages.add(assistantCall("call-1", "read_file", "{\"path\":\"/a.java\"}"));
        messages.add(toolMessage("call-1", "【旧工具输出已清理】此处原为 read_file 的输出"));
        messages.add(user("最后问题"));

        List<ObjectNode> before = condenser.condense(messages);
        List<ObjectNode> after = condenser.condense(messages);

        assertEquals(before.get(2).path("content").asText(), after.get(2).path("content").asText(),
                "占位符内容必须稳定，避免每轮重写破坏前缀缓存");
        assertTrue(condenser.drainNewCompactions().isEmpty(), "只有占位符时没有可回收量，不产生事件");
    }

    @Test
    void 强制压缩同样基于原文摘要并覆盖中间历史() {
        AtomicInteger calls = new AtomicInteger();
        ContextCondenser condenser = new ContextCondenser(
                new ContextCondenser.Settings(120_000, 84_000, 2, 1_000, 800, 550, 200),
                transcript -> {
                    calls.incrementAndGet();
                    return "SUMMARY-FORCED-L1";
                });
        List<ObjectNode> messages = new ArrayList<>();
        messages.add(system());
        messages.add(assistantCall("call-1", "read_file", "{\"path\":\"/a.java\"}"));
        messages.add(toolMessage("call-1", "中".repeat(500)));
        messages.add(assistantCall("call-2", "edit_files", "{\"edits\":[{\"path\":\"/b.java\"}]}"));
        messages.add(toolMessage("call-2", "中".repeat(10)));
        messages.add(user("最后问题"));

        List<ObjectNode> result = condenser.compactForced(messages);

        assertEquals(1, calls.get(), "强制压缩必须产出摘要");
        assertTrue(result.get(1).path("content").asText().contains("SUMMARY-FORCED-L1"),
                "中间历史被摘要替换");
        List<ContextCondenser.CompactionEvent> events = condenser.drainNewCompactions();
        assertEquals(1, events.size());
        assertTrue(events.get(0).forced(), "强制压缩事件要标 forced，供评测统计 contextLengthErrors");
        assertEquals(0, events.get(0).clearedCount(), "摘要成功时不再单独走 L1 占位符清理");
        assertTrue(events.get(0).levels().startsWith("L2"), "层级记录必须包含 L2");
    }

    // ------------------------------------------------------------------
    // M3 Phase 3：规则优先提取、关键信息保全与摘要 token 开销
    // ------------------------------------------------------------------

    @Test
    void 规则提取足够时跳过模型并保留文件决策步骤与验证状态() {
        AtomicInteger calls = new AtomicInteger();
        ContextCondenser condenser = new ContextCondenser(
                new ContextCondenser.Settings(120_000, 84_000, 1, 1_000, 100, 100, 10),
                transcript -> {
                    calls.incrementAndGet();
                    return "MODEL-SUMMARY";
                });
        List<ObjectNode> messages = new ArrayList<>(List.of(
                system(),
                user("决定采用方案A，不要使用方案B"),
                assistantCall("p1", "update_plan",
                        "{\"steps\":[{\"title\":\"实现规则提取\",\"status\":\"in_progress\"},"
                                + "{\"title\":\"补充回归测试\",\"status\":\"pending\"}]}"),
                toolMessage("p1", "计划已更新" + "x".repeat(200)),
                assistantCall("r1", "read_file", "{\"path\":\"src/A.java\"}"),
                toolMessage("r1", "文件内容" + "y".repeat(200)),
                assistantCall("v1", "verify", "{}"),
                toolMessage("v1", "{\"status\":\"PASSED\",\"message\":\"mvn test 通过\"}"),
                user("继续")));

        List<ObjectNode> result = condenser.condense(messages);

        assertEquals(0, calls.get(), "规则提取足够完整时不应再调用模型摘要");
        String summary = result.get(1).path("content").asText();
        assertTrue(summary.contains("src/A.java"), "必须保留文件路径");
        assertTrue(summary.contains("决定采用方案A"), "必须保留技术决策关键词");
        assertTrue(summary.contains("实现规则提取"), "必须保留未完成步骤");
        assertTrue(summary.contains("PASSED"), "必须保留验证状态");
        List<ContextCondenser.CompactionEvent> events = condenser.drainNewCompactions();
        assertEquals(1, events.size());
        ContextCondenser.CompactionEvent event = events.get(0);
        assertEquals("rules", event.summarySource());
        assertEquals(0, event.summaryTokens());
        assertTrue(event.keyInfoTotal() > 0);
        assertTrue(event.keyInfoRetained() >= Math.ceil(event.keyInfoTotal() * 0.95),
                "关键信息保留率必须 >=95%：" + event.keyInfoRetained() + "/" + event.keyInfoTotal());
        assertTrue(event.netSavedTokens() > 0);
    }

    @Test
    void 模型摘要缺失关键信息时用规则提取补齐并统计token() {
        List<String> transcripts = new ArrayList<>();
        ContextCondenser condenser = new ContextCondenser(
                new ContextCondenser.Settings(120_000, 84_000, 1, 1_000, 100, 100, 10),
                transcript -> {
                    transcripts.add(transcript);
                    return "简短模型摘要";
                });
        List<ObjectNode> messages = new ArrayList<>(List.of(
                system(),
                assistantCall("r1", "read_file", "{\"path\":\"src/A.java\"}"),
                toolMessage("r1", "文件内容" + "y".repeat(300)),
                assistantCall("e1", "edit_file", "{\"path\":\"src/B.java\"}"),
                toolMessage("e1", "已修改" + "z".repeat(200)),
                user("继续")));

        List<ObjectNode> result = condenser.condense(messages);

        assertEquals(1, transcripts.size(), "规则不足时必须回退到模型摘要");
        String summary = result.get(1).path("content").asText();
        assertTrue(summary.contains("简短模型摘要"));
        assertTrue(summary.contains("src/A.java") && summary.contains("src/B.java"),
                "模型摘要缺失的文件路径必须由规则提取补齐");
        assertTrue(summary.contains("规则提取补充"));
        ContextCondenser.CompactionEvent event = condenser.drainNewCompactions().get(0);
        assertEquals("model", event.summarySource());
        assertTrue(event.summaryInputTokens() > 0, "必须记录摘要输入 token 估算");
        assertTrue(event.summaryOutputTokens() > 0, "必须记录摘要输出 token 估算");
        assertEquals(event.beforeTokens() - event.afterTokens() - event.summaryTokens(),
                event.netSavedTokens());
        assertTrue(event.keyInfoRetained() >= Math.ceil(event.keyInfoTotal() * 0.95));
        assertEquals(event.summaryInputTokens(), condenser.totalSummaryInputTokens());
        assertEquals(event.netSavedTokens(), condenser.totalNetSavedTokens());
    }

    @Test
    void 二十轮多文件对话压缩后关键信息保留率达标且连续净节省为正() {
        AtomicInteger modelCalls = new AtomicInteger();
        ContextCondenser condenser = new ContextCondenser(
                new ContextCondenser.Settings(120_000, 84_000, 1, 1_200, 300, 250, 20),
                transcript -> {
                    modelCalls.incrementAndGet();
                    return "模型摘要-" + modelCalls.get();
                });
        List<ObjectNode> messages = new ArrayList<>();
        messages.add(system());
        int eventCount = 0;
        int previousNet = Integer.MAX_VALUE;
        for (int round = 1; round <= 20; round++) {
            messages.add(user("决定采用方案" + round + "处理模块" + round));
            messages.add(assistantCall("e" + round, "edit_file",
                    "{\"path\":\"src/File" + round + ".java\"}"));
            messages.add(toolMessage("e" + round, "修改成功" + "x".repeat(300)));
            List<ObjectNode> result = condenser.condense(messages);
            assertEquals("system", result.get(0).path("role").asText());
            for (ContextCondenser.CompactionEvent event : condenser.drainNewCompactions()) {
                eventCount++;
                assertTrue(event.keyInfoTotal() > 0, "第 " + round + " 轮压缩应识别到关键信息");
                assertTrue(event.keyInfoRetained() >= Math.ceil(event.keyInfoTotal() * 0.95),
                        "第 " + round + " 轮关键信息保留率不足："
                                + event.keyInfoRetained() + "/" + event.keyInfoTotal());
                assertTrue(event.netSavedTokens() > 0,
                        "单次压缩净节省必须为正，第 " + round + " 轮=" + event.netSavedTokens());
                assertFalse(previousNet <= 0 && event.netSavedTokens() <= 0,
                        "不应出现连续压缩净 token 反升");
                previousNet = event.netSavedTokens();
            }
        }
        assertTrue(eventCount > 0, "20 轮对话必须触发压缩");
        assertTrue(condenser.totalNetSavedTokens() > 0, "累计净节省必须为正");
        assertTrue(condenser.totalSummaryInputTokens() >= 0);
        List<ObjectNode> finalResult = condenser.condense(messages);
        String summary = finalResult.stream()
                .filter(m -> m.path("content").asText().contains("较早上下文摘要"))
                .findFirst().orElseThrow().path("content").asText();
        assertTrue(finalResult.stream().anyMatch(m -> m.toString().contains("src/File20.java")),
                "最近文件路径必须保留（摘要或最近窗口内）");
        assertTrue(summary.contains("src/File"), "摘要必须保留已涉及文件路径");
        assertTrue(summary.contains("决定采用方案"), "技术决策关键词必须保留");
    }

    // ------------------------------------------------------------------
    // 脚手架
    // ------------------------------------------------------------------

    /** system + 4 条 300 字符旧消息 + 最后问题；keepRecent=2 时中间 3 条会被摘要 */
    private List<ObjectNode> summaryFixture() {
        List<ObjectNode> messages = new ArrayList<>();
        messages.add(system());
        for (int i = 0; i < 4; i++) {
            messages.add(user("旧消息" + i + ":" + "x".repeat(300)));
        }
        messages.add(user("最后问题"));
        return messages;
    }

    private void assertNoOrphanToolMessages(List<ObjectNode> messages) {
        List<String> knownIds = new ArrayList<>();
        for (ObjectNode message : messages) {
            if (!"assistant".equals(message.path("role").asText())) {
                continue;
            }
            var calls = message.get("tool_calls");
            if (calls instanceof ArrayNode array) {
                array.forEach(call -> knownIds.add(call.path("id").asText("")));
            }
        }
        for (ObjectNode message : messages) {
            if ("tool".equals(message.path("role").asText())) {
                assertTrue(knownIds.contains(message.path("tool_call_id").asText("")),
                        "tool 响应必须能找到对应的 assistant(tool_calls)");
            }
        }
        assertFalse(messages.isEmpty());
    }

    private ObjectNode system() {
        return message("system", "你是助手");
    }

    private ObjectNode user(String content) {
        return message("user", content);
    }

    private ObjectNode toolMessage(String id, String content) {
        ObjectNode message = message("tool", content);
        message.put("tool_call_id", id);
        return message;
    }

    private ObjectNode assistantCall(String id, String name, String arguments) {
        ObjectNode message = message("assistant", "");
        ObjectNode call = mapper.createObjectNode();
        call.put("id", id);
        call.put("type", "function");
        ObjectNode function = mapper.createObjectNode();
        function.put("name", name);
        function.put("arguments", arguments);
        call.set("function", function);
        ArrayNode calls = mapper.createArrayNode();
        calls.add(call);
        message.set("tool_calls", calls);
        return message;
    }

    private ObjectNode message(String role, String content) {
        ObjectNode message = mapper.createObjectNode();
        message.put("role", role);
        message.put("content", content);
        return message;
    }
}
