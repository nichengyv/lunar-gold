package com.capsule.agentkey.controller.support;

import com.capsule.agentkey.dto.ApprovalPreview;
import com.capsule.agentkey.entity.AgentRunEvent;
import com.capsule.agentkey.entity.ChatMessage;
import com.capsule.agentkey.service.AgentPolicy;
import com.capsule.agentkey.service.AgentRunService;
import com.capsule.agentkey.service.ChatService;
import com.capsule.agentkey.service.ReActAgentService;
import com.capsule.agentkey.service.SessionMemoryExtractionService;
import com.capsule.agentkey.tool.ToolResult;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyMap;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.ArgumentMatchers.contains;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * P6-06：断流只停止推送，不得丢弃回答、改变终态或跳过事件落库。
 */
class ChatStreamBridgeTest {

    private final ChatService chatService = mock(ChatService.class);
    private final SessionMemoryExtractionService memoryService = mock(SessionMemoryExtractionService.class);
    private final AgentRunService agentRunService = mock(AgentRunService.class);

    private ChatStreamBridge newBridge(ChatSseChannel channel) {
        AgentPolicy policy = mock(AgentPolicy.class);
        when(policy.reasoning()).thenReturn(AgentPolicy.Reasoning.STANDARD);
        return new ChatStreamBridge(channel, 99L, "turn-1", 10L, 1L, policy,
                "test-key", null, chatService, memoryService, agentRunService, new ObjectMapper(), 100_000L, 600L);
    }

    @Test
    void 断流后完成仍保存回答并标记成功() throws Exception {
        ChatSseChannel channel = ChatSseChannel.open(1L);
        channel.detached().set(true);
        try {
            ChatStreamBridge bridge = newBridge(channel);
            bridge.beginTurn();
            bridge.onChunk("断流后仍在生成的回答");
            bridge.onCompletion(new ReActAgentService.Completion(
                    ReActAgentService.CompletionStatus.COMPLETED, "NO_VERIFICATION_REQUIRED", "完成", false));
            bridge.onComplete();

            verify(chatService).saveMessage(eq(1L), eq(10L), eq(ChatMessage.MessageRole.ASSISTANT),
                    eq("断流后仍在生成的回答"), isNull(), anyString());
            verify(agentRunService).succeedIfActive(eq(99L), contains("\"clientDetached\":true"));
            verify(agentRunService, never()).cancelIfActive(anyLong(), anyString());
            verify(agentRunService).appendEvent(eq(99L), eq(AgentRunEvent.EventType.COMPLETION), anyMap());
        } finally {
            channel.emitter().complete();
        }
    }

    @Test
    void 显式停止仍标记取消且保留已生成内容() throws Exception {
        ChatSseChannel channel = ChatSseChannel.open(1L);
        try {
            ChatStreamBridge bridge = newBridge(channel);
            bridge.beginTurn();
            bridge.onChunk("停止前的回答");
            bridge.onCompletion(new ReActAgentService.Completion(
                    ReActAgentService.CompletionStatus.INCOMPLETE, "CANCELLED", "本轮执行已取消", false));
            bridge.onComplete();

            verify(chatService).saveMessage(eq(1L), eq(10L), eq(ChatMessage.MessageRole.ASSISTANT),
                    eq("停止前的回答"), isNull(), anyString());
            verify(agentRunService).cancelIfActive(99L, "agent cancelled");
            verify(agentRunService, never()).succeedIfActive(anyLong(), any());
        } finally {
            channel.emitter().complete();
        }
    }

    @Test
    void 断流后工具事件仍落库() {
        ChatSseChannel channel = ChatSseChannel.open(1L);
        channel.detached().set(true);
        try {
            ChatStreamBridge bridge = newBridge(channel);
            bridge.onToolCall("write_file", "{\"path\":\"a.txt\"}");
            bridge.onToolResult("write_file", ToolResult.ok("ok", 12L));

            verify(agentRunService).appendEvent(eq(99L), eq(AgentRunEvent.EventType.TOOL_CALL), anyMap());
            verify(agentRunService).appendEvent(eq(99L), eq(AgentRunEvent.EventType.TOOL_RESULT), anyMap());
        } finally {
            channel.emitter().complete();
        }
    }

    @Test
    void 命令副作用提示随工具事件落库() {
        ChatSseChannel channel = ChatSseChannel.open(1L);
        channel.detached().set(true);
        try {
            ChatStreamBridge bridge = newBridge(channel);
            bridge.onToolCall("run_command", "{\"command\":\"npm test\"}");
            ToolResult result = ToolResult.ok("ok");
            result.setSideEffectNotice("网络与数据库副作用不可撤回");
            bridge.onToolResult("run_command", result);

            verify(agentRunService).appendEvent(eq(99L), eq(AgentRunEvent.EventType.TOOL_RESULT),
                    argThat(map -> "网络与数据库副作用不可撤回".equals(map.get("sideEffectNotice"))));
        } finally {
            channel.emitter().complete();
        }
    }

    @Test
    void 断流后审批结果仍推动Run恢复() {
        ChatSseChannel channel = ChatSseChannel.open(1L);
        channel.detached().set(true);
        try {
            ChatStreamBridge bridge = newBridge(channel);

            assertDoesNotThrow(() -> bridge.onApprovalResolved("ap-1", "REJECT", "USER", null));

            verify(agentRunService).resumeAfterApproval(99L, "REJECT", "USER", null);
        } finally {
            channel.emitter().complete();
        }
    }

    @Test
    void 子任务状态只写父Run的轻量SUBTASK事件() {
        ChatSseChannel channel = ChatSseChannel.open(1L);
        try {
            ChatStreamBridge bridge = newBridge(channel);

            bridge.onSubtask(com.capsule.agentkey.agent.subtask.SubtaskUpdate.status(
                    99L, 700L, "sub-a", "RUNNING", "子任务开始执行"));

            verify(agentRunService).appendEvent(eq(99L),
                    eq(AgentRunEvent.EventType.SUBTASK), anyMap());
            verify(agentRunService, never()).succeedIfActive(anyLong(), any());
            verify(agentRunService, never()).cancelIfActive(anyLong(), anyString());
        } finally {
            channel.emitter().complete();
        }
    }

    @Test
    void 子任务审批只落SUBTASK事件且不暂停父Run() {
        ChatSseChannel channel = ChatSseChannel.open(1L);
        try {
            ChatStreamBridge bridge = newBridge(channel);

            bridge.onSubtask(com.capsule.agentkey.agent.subtask.SubtaskUpdate.approval(
                    99L, 700L, "sub-a", "ap-9", "run_command",
                    Map.of("command", "dir"), "EXECUTE", 123L));

            verify(agentRunService).appendEvent(eq(99L), eq(AgentRunEvent.EventType.SUBTASK),
                    argThat(map -> "approval".equals(map.get("type"))
                            && Long.valueOf(700L).equals(map.get("childRunId"))
                            && "sub-a".equals(map.get("subtaskId"))));
            verify(agentRunService, never()).pauseForApproval(anyLong(), anyString(), anyString());
        } finally {
            channel.emitter().complete();
        }
    }

    @Test
    void 子任务审批结果不恢复父Run() {
        ChatSseChannel channel = ChatSseChannel.open(1L);
        try {
            ChatStreamBridge bridge = newBridge(channel);

            bridge.onSubtask(com.capsule.agentkey.agent.subtask.SubtaskUpdate.approvalResolved(
                    99L, 700L, "sub-a", "ap-9", "APPROVE", "USER", null));

            verify(agentRunService).appendEvent(eq(99L), eq(AgentRunEvent.EventType.SUBTASK),
                    argThat(map -> "approval_resolved".equals(map.get("type"))
                            && Long.valueOf(700L).equals(map.get("childRunId"))));
            verify(agentRunService, never()).resumeAfterApproval(anyLong(), anyString(),
                    anyString(), any());
        } finally {
            channel.emitter().complete();
        }
    }

    @Test
    void 子任务询问只落SUBTASK事件且不暂停父Run() {
        ChatSseChannel channel = ChatSseChannel.open(1L);
        try {
            ChatStreamBridge bridge = newBridge(channel);

            bridge.onSubtask(com.capsule.agentkey.agent.subtask.SubtaskUpdate.question(
                    99L, 700L, "sub-a", "q-1", "选哪个？", "子任务询问",
                    List.of(Map.of("label", "A")), false));

            verify(agentRunService).appendEvent(eq(99L), eq(AgentRunEvent.EventType.SUBTASK),
                    argThat(map -> "question".equals(map.get("type"))
                            && Long.valueOf(700L).equals(map.get("childRunId"))));
            verify(agentRunService, never()).pauseForUserInput(anyLong(), anyString(), anyString(),
                    anyString(), any(), anyBoolean());
        } finally {
            channel.emitter().complete();
        }
    }

    @Test
    void 子任务状态落库带角色目标与起止时间() {
        ChatSseChannel channel = ChatSseChannel.open(1L);
        try {
            ChatStreamBridge bridge = newBridge(channel);
            com.capsule.agentkey.agent.subtask.SubtaskSpec spec =
                    new com.capsule.agentkey.agent.subtask.SubtaskSpec("sub-a", "调查登录流程",
                            com.capsule.agentkey.agent.subtask.SubtaskSpec.Role.EXPLORE, null,
                            com.capsule.agentkey.agent.subtask.SubtaskSpec.FailurePolicy.REQUIRED,
                            new com.capsule.agentkey.agent.run.PlanStep.Acceptance(
                                    List.of(), false, true));

            bridge.onSubtask(com.capsule.agentkey.agent.subtask.SubtaskUpdate.status(
                    99L, 700L, spec, "SUCCEEDED", "子任务验收通过", 111L, 222L));

            verify(agentRunService).appendEvent(eq(99L), eq(AgentRunEvent.EventType.SUBTASK),
                    argThat(map -> "EXPLORE".equals(map.get("role"))
                            && "调查登录流程".equals(map.get("objective"))
                            && Long.valueOf(111L).equals(map.get("startedAt"))
                            && Long.valueOf(222L).equals(map.get("finishedAt"))));
        } finally {
            channel.emitter().complete();
        }
    }

    @Test
    void 子任务摘要随助手消息trace落库() throws Exception {
        ChatSseChannel channel = ChatSseChannel.open(1L);
        channel.detached().set(true);
        try {
            ChatStreamBridge bridge = newBridge(channel);
            bridge.beginTurn();
            com.capsule.agentkey.agent.subtask.SubtaskSpec spec =
                    new com.capsule.agentkey.agent.subtask.SubtaskSpec("sub-a", "调查登录流程",
                            com.capsule.agentkey.agent.subtask.SubtaskSpec.Role.EXPLORE, null,
                            com.capsule.agentkey.agent.subtask.SubtaskSpec.FailurePolicy.REQUIRED,
                            new com.capsule.agentkey.agent.run.PlanStep.Acceptance(
                                    List.of(), false, true));

            bridge.onSubtask(com.capsule.agentkey.agent.subtask.SubtaskUpdate.status(
                    99L, 700L, spec, "SUCCEEDED", "子任务验收通过", 111L, 222L));
            bridge.onChunk("完成");
            bridge.onCompletion(new ReActAgentService.Completion(
                    ReActAgentService.CompletionStatus.COMPLETED, "NO_VERIFICATION_REQUIRED", "完成", false));
            bridge.onComplete();

            ArgumentCaptor<String> trace = ArgumentCaptor.forClass(String.class);
            verify(chatService).saveMessage(eq(1L), eq(10L), eq(ChatMessage.MessageRole.ASSISTANT),
                    eq("完成"), isNull(), trace.capture());
            JsonNode subtasks = new ObjectMapper().readTree(trace.getValue()).get("subtasks");
            assertNotNull(subtasks);
            assertEquals("sub-a", subtasks.get(0).get("subtaskId").asText());
            assertEquals("EXPLORE", subtasks.get(0).get("role").asText());
            assertEquals(222L, subtasks.get(0).get("finishedAt").asLong());
        } finally {
            channel.emitter().complete();
        }
    }

    @Test
    void 子Run事件只发引用到SSE且不落父事件表() {
        ChatSseChannel channel = ChatSseChannel.open(1L);
        try {
            ChatStreamBridge bridge = newBridge(channel);

            bridge.onSubtaskEvent(new com.capsule.agentkey.agent.subtask.SubtaskEventRef(
                    99L, 700L, "sub-a", 42, "TOOL_CALL", 123L));

            // SA-02：引用事件不进父事件表，避免复制 child 载荷
            verify(agentRunService, never()).appendEvent(anyLong(), any(), anyMap());
            verify(agentRunService, never()).succeedIfActive(anyLong(), any());
        } finally {
            channel.emitter().complete();
        }
    }

    @Test
    void 计划下发步骤id且工具与子任务带stepId() throws Exception {
        ChatSseChannel channel = mock(ChatSseChannel.class);
        when(channel.detached()).thenReturn(new java.util.concurrent.atomic.AtomicBoolean(false));
        ChatStreamBridge bridge = newBridge(channel);

        bridge.onPlan(List.of(new com.capsule.agentkey.agent.run.PlanStep(
                "查找问题", "in_progress", "p1", null)));

        verify(channel).send(eq("plan"), argThat(json -> json.contains("\"id\":\"p1\"")));

        bridge.onToolCall("read_file", "{}");
        verify(channel).send(eq("tool_call"), argThat(json -> json.contains("\"stepId\":\"p1\"")));
        verify(agentRunService).appendEvent(eq(99L), eq(AgentRunEvent.EventType.TOOL_CALL),
                argThat(map -> "p1".equals(map.get("stepId"))));

        // 子任务首次出现时绑定当前进行中的步骤，后续沿用
        bridge.onSubtask(com.capsule.agentkey.agent.subtask.SubtaskUpdate.status(
                99L, 700L, "sub-a", "RUNNING", "子任务开始执行"));
        verify(channel).send(eq("subtask"), argThat(json -> json.contains("\"stepId\":\"p1\"")));
        verify(agentRunService).appendEvent(eq(99L), eq(AgentRunEvent.EventType.SUBTASK),
                argThat(map -> "p1".equals(map.get("stepId"))));
    }

    @Test
    void 工具参数结果与审批预览在SSE与事件摘要中脱敏() throws Exception {
        ChatSseChannel channel = mock(ChatSseChannel.class);
        when(channel.detached()).thenReturn(new java.util.concurrent.atomic.AtomicBoolean(false));
        ChatStreamBridge bridge = newBridge(channel);

        bridge.onToolCall("run_command",
                "{\"command\":\"curl -H 'Authorization: Bearer abcdef123456' https://example.com\"}");
        verify(channel).send(eq("tool_call"),
                argThat(json -> !json.contains("abcdef123456") && json.contains("Bearer ***")));
        verify(agentRunService).appendEvent(eq(99L), eq(AgentRunEvent.EventType.TOOL_CALL),
                argThat(map -> String.valueOf(map.get("args")).contains("Bearer ***")
                        && !String.valueOf(map.get("args")).contains("abcdef123456")));

        bridge.onToolResult("run_command", ToolResult.ok("DB_PASSWORD=mySecret123\n/home/alice/app"));
        verify(channel).send(eq("tool_result"),
                argThat(json -> !json.contains("mySecret123") && !json.contains("alice")
                        && json.contains("DB_PASSWORD=***")));
        verify(agentRunService).appendEvent(eq(99L), eq(AgentRunEvent.EventType.TOOL_RESULT),
                argThat(map -> String.valueOf(map.get("content")).contains("DB_PASSWORD=***")
                        && !String.valueOf(map.get("content")).contains("mySecret123")));

        bridge.onApprovalRequired("ap-1", "run_command",
                new ApprovalPreview("command", null,
                        "curl -H 'Authorization: Bearer abcdef123456' https://example.com",
                        null, 0, 0, false, "password=mySecret123"),
                "EXECUTE", 0L);
        verify(channel).send(eq("approval_required"),
                argThat(json -> !json.contains("abcdef123456")
                        && !json.contains("mySecret123")
                        && json.contains("Bearer ***")));
        verify(agentRunService).pauseForApproval(99L, "ap-1", "run_command");
    }

    @Test
    void 真实推理内容按增量下发() throws Exception {
        ChatSseChannel channel = mock(ChatSseChannel.class);
        when(channel.detached()).thenReturn(new java.util.concurrent.atomic.AtomicBoolean(false));
        ChatStreamBridge bridge = newBridge(channel);

        bridge.onReasoning("先看目录");
        bridge.onReasoning("，再读文件");

        verify(channel).send(eq("reasoning"), eq("{\"text\":\"先看目录\"}"));
        verify(channel).send(eq("reasoning"), eq("{\"text\":\"，再读文件\"}"));
    }

    @Test
    void 真实推理内容随助手消息trace落库() throws Exception {
        ChatSseChannel channel = ChatSseChannel.open(1L);
        channel.detached().set(true);
        try {
            ChatStreamBridge bridge = newBridge(channel);
            bridge.beginTurn();
            bridge.onReasoning("先看目录");
            bridge.onReasoning("，再读文件");
            bridge.onUsageDetail(120L, 80L, 90L, null);
            bridge.onChunk("完成");
            bridge.onCompletion(new ReActAgentService.Completion(
                    ReActAgentService.CompletionStatus.COMPLETED, "NO_VERIFICATION_REQUIRED", "完成", false));
            bridge.onComplete();

            ArgumentCaptor<String> trace = ArgumentCaptor.forClass(String.class);
            verify(chatService).saveMessage(eq(1L), eq(10L), eq(ChatMessage.MessageRole.ASSISTANT),
                    eq("完成"), isNull(), trace.capture());
            JsonNode saved = new ObjectMapper().readTree(trace.getValue());
            assertEquals("先看目录，再读文件", saved.get("reasoning").asText());
            // token 用量随轨迹落库，刷新后仍能展示
            assertEquals(120L, saved.get("usage").get("promptTokens").asLong());
            assertEquals(80L, saved.get("usage").get("completionTokens").asLong());
            assertEquals(200L, saved.get("usage").get("totalTokens").asLong());
            // A1-09：缓存命中随轨迹落库，运行详情刷新后仍能看到
            assertEquals(90L, saved.get("usage").get("cacheReadTokens").asLong());
            assertEquals(120L, saved.get("usage").get("lastPromptTokens").asLong());
            verify(agentRunService).recordUsage(99L, 120L, 80L, 90L);
        } finally {
            channel.emitter().complete();
        }
    }

    @Test
    void 多轮ReAct中promptTokens累加而lastPromptTokens只取最后一次请求() throws Exception {
        ChatSseChannel channel = mock(ChatSseChannel.class);
        when(channel.detached()).thenReturn(new java.util.concurrent.atomic.AtomicBoolean(false));
        ChatStreamBridge bridge = newBridge(channel);

        bridge.beginTurn();
        bridge.onUsage(1200L, 300L);
        bridge.onUsage(4100L, 500L);

        ArgumentCaptor<String> usageEvents = ArgumentCaptor.forClass(String.class);
        verify(channel, org.mockito.Mockito.times(2)).send(eq("usage"), usageEvents.capture());
        List<String> events = usageEvents.getAllValues();
        JsonNode first = new ObjectMapper().readTree(events.get(0));
        JsonNode last = new ObjectMapper().readTree(events.get(1));

        assertEquals(1200L, first.get("promptTokens").asLong());
        assertEquals(1200L, first.get("lastPromptTokens").asLong());
        assertEquals(5300L, last.get("promptTokens").asLong());
        assertEquals(800L, last.get("completionTokens").asLong());
        assertEquals(4100L, last.get("lastPromptTokens").asLong());
    }
}
