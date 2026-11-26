package com.capsule.agentkey.agent.context;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * R8b：任务态文案契约。
 */
class TaskStateMessageTest {

    private final ObjectMapper mapper = new ObjectMapper();

    @Test
    void 完整任务态包含目标状态计划与改动文件() {
        TaskState state = new TaskState("修复登录",
                "CANCELLED:USER_STOP",
                List.of(new TaskState.Step("读取入口", "completed"),
                        new TaskState.Step("修改判空", "in_progress")),
                List.of("src/A.java", "src/B.java"),
                List.of("已完成：读取入口"),
                List.of("是否保留旧接口？"));

        String text = TaskStateMessage.format(state);

        assertTrue(text.startsWith(TaskStateMessage.HEADER));
        assertTrue(text.contains("不是新的用户指令"));
        assertTrue(text.contains("目标：修复登录"));
        assertTrue(text.contains("已停止（用户主动停止，任务未完成）"));
        assertTrue(text.contains("1. [completed] 读取入口"));
        assertTrue(text.contains("2. [in_progress] 修改判空"));
        assertTrue(text.contains("已改动文件：src/A.java、src/B.java"));
        assertTrue(text.contains("- 已完成：读取入口"));
        assertTrue(text.contains("- 是否保留旧接口？"));
        assertTrue(text.contains("不要调用旧任务的工具"));
    }

    @Test
    void 空列表段落整段省略() {
        TaskState state = new TaskState("仅对话", "RUNNING", List.of(),
                List.of(), List.of(), List.of());

        String text = TaskStateMessage.format(state);

        assertTrue(text.contains("（上一轮未建立计划）"));
        assertFalse(text.contains("已改动文件："));
        assertFalse(text.contains("关键决策："));
        assertFalse(text.contains("待确认问题："));
        assertTrue(text.contains("状态：进行中"));
    }

    @Test
    void 渲染为紧贴system的user合成消息() {
        ObjectNode node = TaskStateMessage.toNode(
                new TaskState("目标", "FAILED", List.of(), List.of(), List.of(), List.of()), mapper);

        assertEquals("user", node.path("role").asText());
        assertTrue(node.path("content").asText().startsWith(TaskStateMessage.HEADER));
    }

    @Test
    void 状态文案保持中性() {
        assertEquals("失败（任务未完成）", TaskStateMessage.statusText("FAILED"));
        assertEquals("已停止（任务未完成）", TaskStateMessage.statusText("CANCELLED"));
        assertEquals("已完成", TaskStateMessage.statusText("SUCCEEDED"));
    }
}
