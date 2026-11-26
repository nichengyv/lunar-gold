package com.capsule.agentkey.agent.context;

import com.capsule.agentkey.agent.run.PlanStep;
import com.capsule.agentkey.entity.ChatMessage;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * R8b：任务态投影只读、可降级。
 */
class TaskStateProjectorTest {

    @Test
    void 投影计划步骤已完成决策与改动文件() {
        List<ChatMessage> history = List.of(
                message(ChatMessage.MessageRole.USER, "修复登录接口的空指针", null),
                message(ChatMessage.MessageRole.ASSISTANT, "已定位并修改", """
                        {"turnId":"turn-1","tools":[
                          {"name":"read_file","args":"{\\"path\\":\\"src/A.java\\"}","status":"success"},
                          {"name":"edit_file","args":"{\\"path\\":\\"src/A.java\\"}","status":"success"},
                          {"name":"ask_user_question","args":"{\\"question\\":\\"是否保留旧接口？\\"}","status":"running"}
                        ],"changes":[{"path":"src/A.java","action":"edit"}]}
                        """));

        TaskState state = TaskStateProjector.project(history,
                List.of(new PlanStep("定位入口", "completed"), new PlanStep("修改判空", "in_progress")),
                "RUNNING", null, "1+1 等于几");

        assertEquals("1+1 等于几", state.objective(), "目标取本轮提问，避免换话题后继续强调旧任务");
        assertEquals("RUNNING", state.status());
        assertEquals(2, state.steps().size());
        assertEquals("定位入口", state.steps().get(0).title());
        assertEquals(List.of("已完成：定位入口"), state.decisions());
        assertEquals(List.of("src/A.java"), state.filesTouched());
        assertEquals(List.of("是否保留旧接口？"), state.openQuestions());
        assertTrue(state.isWorthInjecting());
    }

    @Test
    void 已停止且没有计划时仍然注入任务态() {
        TaskState state = TaskStateProjector.project(
                List.of(message(ChatMessage.MessageRole.USER, "改一下配置", null)),
                List.of(), "CANCELLED", "USER_STOP", "随便聊聊");

        assertEquals("CANCELLED:USER_STOP", state.status());
        assertTrue(state.steps().isEmpty());
        assertTrue(state.isWorthInjecting(), "停止在计划之前也必须告诉模型旧任务未完成");
    }

    @Test
    void 正常结束且没有计划时不注入() {
        TaskState state = TaskStateProjector.project(
                List.of(message(ChatMessage.MessageRole.USER, "你好", null)),
                List.of(), "SUCCEEDED", null, "你好");

        assertEquals("SUCCEEDED", state.status());
        assertFalse(state.isWorthInjecting());
    }

    @Test
    void 计划全部结束且成功时不注入() {
        TaskState state = TaskStateProjector.project(
                List.of(message(ChatMessage.MessageRole.USER, "改完了", null)),
                List.of(new PlanStep("定位", "completed"), new PlanStep("修复", "completed")),
                "SUCCEEDED", null, "新话题");

        assertFalse(state.isWorthInjecting(), "旧计划全部结束就不该继续影响新话题");
    }

    @Test
    void 存在进行中步骤时仍然注入() {
        TaskState state = TaskStateProjector.project(
                List.of(message(ChatMessage.MessageRole.USER, "改到一半", null)),
                List.of(new PlanStep("定位", "completed"), new PlanStep("修复", "in_progress")),
                "SUCCEEDED", null, "新话题");

        assertTrue(state.isWorthInjecting());
    }

    @Test
    void 本轮提问为空时目标回退到历史最后一条用户消息() {
        TaskState state = TaskStateProjector.project(
                List.of(message(ChatMessage.MessageRole.USER, "历史里的问题", null)),
                List.of(), "RUNNING", null, "  ");

        assertEquals("历史里的问题", state.objective());
    }

    @Test
    void 非法trace与空历史都能降级() {
        List<ChatMessage> history = List.of(
                message(ChatMessage.MessageRole.ASSISTANT, "回答", "{不是 JSON"),
                message(ChatMessage.MessageRole.ASSISTANT, "回答2", "{\"tools\":[{\"name\":\"read_file\",\"args\":\"oops\",\"status\":\"success\"}],\"changes\":\"bad\"}"));

        TaskState state = TaskStateProjector.project(history, null, null, null, "当前问题");

        assertEquals("当前问题", state.objective());
        assertEquals("UNKNOWN", state.status());
        assertTrue(state.filesTouched().isEmpty());
        assertTrue(state.openQuestions().isEmpty());
        assertFalse(state.isWorthInjecting());
    }

    @Test
    void 目标与文件名都受长度上限约束() {
        String longPrompt = "需求" + "很长的描述".repeat(80);
        TaskState state = TaskStateProjector.project(List.of(), List.of(),
                "RUNNING", null, longPrompt);

        assertTrue(state.objective().length() <= 201, "目标最多 200 字符加省略号");
        assertTrue(state.objective().endsWith("…"));
    }

    @Test
    void 计划只剩aborted步骤时仍值得注入() {
        TaskState state = TaskStateProjector.project(List.of(),
                List.of(new PlanStep("Goal61", "completed"), new PlanStep("Goal62", "aborted")),
                "SUCCEEDED", null, "继续下一个区间");

        assertTrue(state.isWorthInjecting(), "aborted 表示上一轮没做完，必须提示下一轮收尾");
    }

    @Test
    void 计划全部completed且运行成功时不注入() {
        TaskState state = TaskStateProjector.project(List.of(),
                List.of(new PlanStep("Goal61", "completed"), new PlanStep("Goal62", "completed")),
                "SUCCEEDED", null, "1+1 等于几");

        assertFalse(state.isWorthInjecting(), "任务已收尾，不应污染新话题");
    }

    private ChatMessage message(ChatMessage.MessageRole role, String content, String trace) {
        ChatMessage message = new ChatMessage();
        message.setRole(role);
        message.setContent(content);
        message.setTrace(trace);
        return message;
    }
}
