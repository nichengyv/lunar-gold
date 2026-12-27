package com.capsule.agentkey.service;

import com.capsule.agentkey.agent.run.FileChangeService;
import com.capsule.agentkey.agent.run.PlanEvidenceService;
import com.capsule.agentkey.agent.subtask.DelegateSubtasksTool;
import com.capsule.agentkey.agent.tool.ToolExecutor;
import com.capsule.agentkey.eval.ScriptedAgentClient;
import com.capsule.agentkey.tool.AskUserQuestionTool;
import com.capsule.agentkey.tool.ToolResult;
import com.capsule.agentkey.verify.VerifyService;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BooleanSupplier;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * G4-02：计划驱动暴露的「运行中补暴露」。
 *
 * <p>起始轮判定为不暴露时，模型看不到 {@code delegate_subtasks}；每轮模型调用前按最新计划重判，
 * 一旦门控变为 true，就在下一轮补入工具与准入提示，并且只补一次（已暴露不回收）。
 */
class SubtaskExposureRevealTest {

    private static final long USER_ID = 1L;
    private static final long PROJECT_ID = 2L;
    private static final long SESSION_ID = 3L;
    private static final String ADMISSION_NOTE = "【委派准入】只有存在至少两个相互独立的读取目标时才委派。";

    @Test
    void 计划补出第二个路径后下一轮补入委派工具与准入提示() throws Exception {
        ScriptedAgentClient client = new ScriptedAgentClient(List.of(
                ScriptedAgentClient.ScriptedTurn.ofTools(List.of(
                        new ScriptedAgentClient.ToolCallSpec("read_file", "{\"path\":\"a.txt\"}"))),
                ScriptedAgentClient.ScriptedTurn.ofText("完成")));

        AtomicInteger gateCalls = new AtomicInteger();
        // 第一次判定（起始轮）为 false，第二轮起为 true，模拟计划补出第二个文件路径
        BooleanSupplier gate = () -> gateCalls.getAndIncrement() >= 1;

        run(client, gate);

        assertEquals(2, client.modelCalls());
        assertEquals(List.of(), client.toolSnapshots().get(0),
                "起始轮判定不满足时不能暴露委派工具");
        assertEquals(List.of("delegate_subtasks"), client.toolSnapshots().get(1),
                "计划补出第二个路径后必须在下一轮补入委派工具");
        assertTrue(client.messageSnapshots().get(1).stream()
                        .anyMatch(m -> "user".equals(m.path("role").asText())
                                && m.path("content").asText().contains(ADMISSION_NOTE)),
                "工具与准入提示必须同进同退，补工具的同时要注入准入提示");
    }

    @Test
    void 门控始终不满足时不暴露且不注入提示() throws Exception {
        ScriptedAgentClient client = new ScriptedAgentClient(List.of(
                ScriptedAgentClient.ScriptedTurn.ofTools(List.of(
                        new ScriptedAgentClient.ToolCallSpec("read_file", "{\"path\":\"a.txt\"}"))),
                ScriptedAgentClient.ScriptedTurn.ofText("完成")));

        run(client, () -> false);

        assertEquals(2, client.modelCalls());
        assertTrue(client.toolSnapshots().stream().allMatch(List::isEmpty),
                "plan-driven 不满足时任何一轮都不应看到委派工具");
        assertFalse(client.messageSnapshots().stream()
                        .flatMap(List::stream)
                        .anyMatch(m -> m.path("content").asText().contains(ADMISSION_NOTE)),
                "没暴露工具时也不能单独注入准入提示");
    }

    private void run(ScriptedAgentClient client, BooleanSupplier gate) throws Exception {
        ToolExecutor executor = mock(ToolExecutor.class);
        when(executor.executeReadOnlyBatch(anyList(), anyInt(), any(), any(), any()))
                .thenReturn(Map.of());
        when(executor.execute(anyString(), anyString(), any(), any(), any(), any(), any()))
                .thenReturn(new ToolExecutor.Outcome(ToolResult.ok("ok"), null, false));

        AgentOrchestrator orchestrator = new AgentOrchestrator(client, executor,
                mock(FileChangeService.class), mock(VerifyService.class),
                mock(AskUserQuestionTool.class), mock(AgentRunService.class),
                (content, toolName, limit) -> content,
                new AgentOrchestrator.Limits(3, 4, 0, 0, 0),
                PlanEvidenceService.withLocator((userId, projectId) -> null));

        ObjectMapper mapper = new ObjectMapper();
        List<ObjectNode> messages = new ArrayList<>();
        messages.add(mapper.createObjectNode().put("role", "user").put("content", "调查两个模块"));
        AgentOrchestrator.Invocation invocation = new AgentOrchestrator.Invocation(
                "test-key",
                new AgentPolicy("scripted", AgentPolicy.Reasoning.FAST, AgentPolicy.Permission.AUTO),
                messages, List.of(), "", null, USER_ID, PROJECT_ID, SESSION_ID,
                new AtomicBoolean(false), new Capture(), null, null, null, null, null,
                null, null, null, 0, null, null, null,
                new AgentOrchestrator.SubtaskExposure(
                        new DelegateSubtasksTool().toToolCallback(), ADMISSION_NOTE, gate));

        orchestrator.run(invocation);
    }

    /** 最小 SSE 回调：本测试只关心工具暴露与消息快照。 */
    private static final class Capture implements ReActAgentService.StreamCallback {
        @Override
        public void onThinking(String thought) {
        }

        @Override
        public void onToolCall(String toolName, String arguments) {
        }

        @Override
        public void onToolResult(String toolName, ToolResult result) {
        }

        @Override
        public void onChunk(String chunk) {
        }

        @Override
        public void onComplete() {
        }

        @Override
        public void onError(Throwable t) {
            throw new AssertionError("主循环不应报错", t);
        }
    }
}
