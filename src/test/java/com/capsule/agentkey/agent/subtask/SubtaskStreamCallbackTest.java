package com.capsule.agentkey.agent.subtask;

import com.capsule.agentkey.agent.run.PlanStep;
import com.capsule.agentkey.entity.AgentRunEvent;
import com.capsule.agentkey.service.AgentRunService;
import com.capsule.agentkey.service.ReActAgentService;
import com.capsule.agentkey.tool.ToolResult;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyMap;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/** SA-02：子 Run 事件只以引用形式转发给父流，载荷仍留在 child 事件表。 */
class SubtaskStreamCallbackTest {

    /** 收集父回调收到的轻量状态与引用事件 */
    private static final class RecordingCallback implements ReActAgentService.StreamCallback {
        final List<SubtaskUpdate> updates = new ArrayList<>();
        final List<SubtaskEventRef> refs = new ArrayList<>();

        @Override public void onSubtask(SubtaskUpdate update) { updates.add(update); }
        @Override public void onSubtaskEvent(SubtaskEventRef ref) { refs.add(ref); }
        @Override public void onThinking(String thought) {}
        @Override public void onToolCall(String toolName, String arguments) {}
        @Override public void onToolResult(String toolName, ToolResult result) {}
        @Override public void onChunk(String chunk) {}
        @Override public void onComplete() {}
        @Override public void onError(Throwable t) {}
    }

    private final AgentRunService runService = mock(AgentRunService.class);

    private SubtaskSpec exploreSpec() {
        return new SubtaskSpec("sub-a", "调查登录流程", SubtaskSpec.Role.EXPLORE, null,
                SubtaskSpec.FailurePolicy.REQUIRED, new PlanStep.Acceptance(List.of(), false, true), null);
    }

    @Test
    void 子Run工具事件带childRunId与原始seq转发给父流() {
        when(runService.appendEvent(eq(700L), eq(AgentRunEvent.EventType.TOOL_CALL), anyMap()))
                .thenReturn(42);
        RecordingCallback parent = new RecordingCallback();
        SubtaskStreamCallback callback = new SubtaskStreamCallback(
                99L, 700L, "sub-a", exploreSpec(), 111L, runService, parent);

        callback.onToolCall("read_file", "{\"path\":\"A.java\"}");

        assertEquals(1, parent.refs.size());
        SubtaskEventRef ref = parent.refs.get(0);
        assertEquals(700L, ref.childRunId());
        assertEquals("sub-a", ref.subtaskId());
        assertEquals(42, ref.seq());
        assertEquals("TOOL_CALL", ref.eventType());
    }

    @Test
    void 子Run事件写库失败时不向父流转发引用() {
        when(runService.appendEvent(anyLong(), eq(AgentRunEvent.EventType.TOOL_RESULT), anyMap()))
                .thenThrow(new IllegalStateException("db down"));
        RecordingCallback parent = new RecordingCallback();
        SubtaskStreamCallback callback = new SubtaskStreamCallback(
                99L, 700L, "sub-a", exploreSpec(), 111L, runService, parent);

        callback.onToolResult("read_file", ToolResult.ok("content"));

        assertTrue(parent.refs.isEmpty());
    }

    @Test
    void 子任务审批状态携带角色目标与开始时间() {
        RecordingCallback parent = new RecordingCallback();
        SubtaskStreamCallback callback = new SubtaskStreamCallback(
                99L, 700L, "sub-a", exploreSpec(), 111L, runService, parent);

        callback.onApprovalRequired("ap-1", "run_command", null, "EXECUTE", 999L);

        assertEquals(1, parent.updates.size());
        SubtaskUpdate update = parent.updates.get(0);
        assertEquals("EXPLORE", update.role());
        assertEquals("调查登录流程", update.objective());
        assertEquals(111L, update.startedAt());
        assertEquals("WAITING_APPROVAL", update.status());
    }
}
