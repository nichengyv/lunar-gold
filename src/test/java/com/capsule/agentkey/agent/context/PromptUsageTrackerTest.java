package com.capsule.agentkey.agent.context;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * A2 P0：真实用量锚点的行为契约。
 *
 * <p>核心是「provider 上报的数字优先于本地估算」，以及「压缩后必须失效，否则会反复触发压缩」。
 */
class PromptUsageTrackerTest {

    private final ObjectMapper mapper = new ObjectMapper();

    @Test
    void 锚定后按锚点加新增消息的增量估算() {
        PromptUsageTracker tracker = new PromptUsageTracker();
        List<ObjectNode> messages = new ArrayList<>(List.of(system(), user(100), user(100)));
        tracker.noteRequest(messages.size());
        tracker.noteUsage(500);

        assertEquals(500, tracker.estimate(messages), "锚点之后没有新增消息时等于真实用量");

        messages.add(user(100));
        assertEquals(600, tracker.estimate(messages), "只对锚点之后新增的消息做本地估算");
    }

    @Test
    void 没有锚点时返回无锚点() {
        PromptUsageTracker tracker = new PromptUsageTracker();

        assertEquals(PromptUsageTracker.NO_ANCHOR, tracker.estimate(List.of(system())));
        assertFalse(tracker.anchored());
    }

    @Test
    void 只登记请求不登记用量时不会误锚定() {
        PromptUsageTracker tracker = new PromptUsageTracker();
        tracker.noteRequest(2);

        assertEquals(PromptUsageTracker.NO_ANCHOR, tracker.estimate(List.of(system(), user(10))));
    }

    @Test
    void 压缩后锚点失效回退本地估算() {
        PromptUsageTracker tracker = new PromptUsageTracker();
        List<ObjectNode> messages = List.of(system(), user(100));
        tracker.noteRequest(messages.size());
        tracker.noteUsage(900);
        assertTrue(tracker.anchored());

        tracker.invalidate();

        assertFalse(tracker.anchored());
        assertEquals(PromptUsageTracker.NO_ANCHOR, tracker.estimate(messages));
    }

    @Test
    void 消息条数少于锚点时自动失效() {
        PromptUsageTracker tracker = new PromptUsageTracker();
        tracker.noteRequest(4);
        tracker.noteUsage(900);

        assertEquals(PromptUsageTracker.NO_ANCHOR, tracker.estimate(List.of(system())));
        assertFalse(tracker.anchored(), "前缀已经不存在，必须重新等 provider 校准");
    }

    @Test
    void 记录观测到的最大真实用量() {
        PromptUsageTracker tracker = new PromptUsageTracker();
        tracker.noteRequest(2);
        tracker.noteUsage(900);
        tracker.noteUsage(400);

        assertEquals(900, tracker.maxPromptTokens(), "max 取历史峰值而不是最近一次");
        assertEquals(400, tracker.estimate(List.of(system(), user(10))), "锚点仍跟随最近一次上报");
    }

    private ObjectNode system() {
        return message("system", "你是助手");
    }

    private ObjectNode user(int cjkChars) {
        return message("user", "中".repeat(cjkChars));
    }

    private ObjectNode message(String role, String content) {
        ObjectNode node = mapper.createObjectNode();
        node.put("role", role);
        node.put("content", content);
        return node;
    }
}
