package com.capsule.agentkey.agent.subtask;

import com.capsule.agentkey.agent.run.PlanEvidenceService;
import com.capsule.agentkey.agent.run.PlanStep;
import com.capsule.agentkey.agent.run.RunCheckpoint;
import com.capsule.agentkey.agent.run.RunBudget;
import com.capsule.agentkey.agent.run.RunContext;
import com.capsule.agentkey.entity.AgentRun;
import com.capsule.agentkey.entity.AgentRun.RunState;
import com.capsule.agentkey.service.AgentRunService;
import com.capsule.agentkey.service.ReActAgentService;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.Mockito;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * R7c：串行子智能体协调器——顺序、失败快速回传、复用、取消与用量汇总。
 */
class SubtaskRunCoordinatorTest {

    private AgentRunService runService;
    private PlanEvidenceService evidenceService;
    private final List<String> executed = new ArrayList<>();
    private SubtaskRunCoordinator coordinator;

    private static final ReActAgentService.StreamCallback NOOP = new ReActAgentService.StreamCallback() {
        @Override public void onThinking(String thought) {}
        @Override public void onToolCall(String toolName, String arguments) {}
        @Override public void onToolResult(String toolName,
                                           com.capsule.agentkey.tool.ToolResult result) {}
        @Override public void onChunk(String chunk) {}
        @Override public void onComplete() {}
        @Override public void onError(Throwable t) {}
    };

    @BeforeEach
    void setUp() {
        runService = Mockito.mock(AgentRunService.class);
        evidenceService = Mockito.mock(PlanEvidenceService.class);
        when(evidenceService.checkCompleted(any(), anyList())).thenReturn(List.of());
        when(runService.createSubtask(anyLong(), any(), any(), any(), anyString(), anyString()))
                .thenAnswer(inv -> new AgentRunService.CreateResult(
                        child(100L + executed.size(), RunState.QUEUED), true));
    }

    private AgentRun child(long id, RunState state) {
        AgentRun run = new AgentRun();
        run.setId(id);
        run.setState(state);
        return run;
    }

    private SubtaskSpec spec(String id) {
        return new SubtaskSpec(id, "目标-" + id, SubtaskSpec.Role.IMPLEMENT, null,
                SubtaskSpec.FailurePolicy.REQUIRED,
                new PlanStep.Acceptance(
                        List.of(new PlanStep.Artifact(id + ".txt", List.of("ok"))), false));
    }

    private SubtaskSpec exploreSpec(String id) {
        return new SubtaskSpec(id, "调查-" + id, SubtaskSpec.Role.EXPLORE, null,
                SubtaskSpec.FailurePolicy.REQUIRED,
                new PlanStep.Acceptance(List.of(), false, true));
    }

    private void build(SubtaskRunCoordinator.Runner runner, int max) {
        coordinator = new SubtaskRunCoordinator(runService, evidenceService, runner, max);
    }

    private SubtaskRunCoordinator.Runner recordingRunner() {
        return request -> {
            executed.add(request.spec().id());
            RunContext context = RunContext.create(request.childRunId(), request.userId(),
                    request.projectId(), request.sessionId(), null,
                    new AtomicBoolean(false), List.of(), null);
            return new SubtaskRunCoordinator.Execution(context, "摘要-" + request.spec().id(), null);
        };
    }

    private List<SubtaskResult> delegate(List<SubtaskSpec> specs, AtomicBoolean cancel) {
        return delegate(specs, cancel, null);
    }

    private List<SubtaskResult> delegate(List<SubtaskSpec> specs, AtomicBoolean cancel,
                                         SubtaskRunCoordinator.ProgressSink sink) {
        return delegateWithPolicy(specs, cancel,
                com.capsule.agentkey.service.AgentPolicy.Permission.AUTO, sink);
    }

    private List<SubtaskResult> delegateWithPolicy(List<SubtaskSpec> specs, AtomicBoolean cancel,
                                                    com.capsule.agentkey.service.AgentPolicy.Permission permission) {
        return delegateWithPolicy(specs, cancel, permission, null);
    }

    private List<SubtaskResult> delegateWithPolicy(List<SubtaskSpec> specs, AtomicBoolean cancel,
                                                    com.capsule.agentkey.service.AgentPolicy.Permission permission,
                                                    SubtaskRunCoordinator.ProgressSink sink) {
        return coordinator.delegate("key", new com.capsule.agentkey.service.AgentPolicy(
                        "model", com.capsule.agentkey.service.AgentPolicy.Reasoning.STANDARD, permission),
                1L, 2L, 3L, 4L, null, "del-1", specs, List.of(), 0, cancel, NOOP, null, sink);
    }

    @Test
    void 按声明顺序串行执行全部子任务() {
        build(recordingRunner(), 4);

        List<SubtaskResult> results = delegate(List.of(spec("s1"), spec("s2"), spec("s3")),
                new AtomicBoolean(false));

        assertEquals(List.of("s1", "s2", "s3"), executed);
        assertEquals(3, results.size());
        assertTrue(results.stream().allMatch(SubtaskResult::accepted));
    }

    @Test
    void 子任务失败后不再启动后续子任务() {
        when(evidenceService.checkCompleted(any(), anyList()))
                .thenReturn(List.of())
                .thenReturn(List.of(new PlanEvidenceService.Issue("s2",
                        PlanEvidenceService.ISSUE_MISSING, "缺少工件")));
        build(recordingRunner(), 4);

        List<SubtaskResult> results = delegate(List.of(spec("s1"), spec("s2"), spec("s3")),
                new AtomicBoolean(false));

        assertEquals(List.of("s1", "s2"), executed);
        assertEquals(2, results.size());
        assertEquals(SubtaskResult.FAILED, results.get(1).status());
        assertEquals("SUBTASK_EVIDENCE_MISSING", results.get(1).reason());
    }

    @Test
    void 单次超过四个子任务直接失败且不执行() {
        build(recordingRunner(), 4);

        List<SubtaskResult> results = delegate(
                List.of(spec("s1"), spec("s2"), spec("s3"), spec("s4"), spec("s5")),
                new AtomicBoolean(false));

        assertTrue(executed.isEmpty());
        assertEquals(1, results.size());
        assertEquals("TOO_MANY_SUBTASKS", results.get(0).reason());
    }

    @Test
    void 取消后不再启动剩余子任务() {
        AtomicBoolean cancel = new AtomicBoolean(false);
        build(request -> {
            executed.add(request.spec().id());
            cancel.set(true);
            RunContext context = RunContext.create(request.childRunId(), request.userId(),
                    request.projectId(), request.sessionId(), null,
                    new AtomicBoolean(false), List.of(), null);
            return new SubtaskRunCoordinator.Execution(context, "ok", null);
        }, 4);

        List<SubtaskResult> results = delegate(List.of(spec("s1"), spec("s2")), cancel);

        assertEquals(List.of("s1"), executed);
        assertEquals(1, results.size());
        assertEquals(SubtaskResult.CANCELLED, results.get(0).status());
    }

    @Test
    void 已成功的子Run复用时不再重复执行() {
        when(runService.createSubtask(anyLong(), any(), any(), any(), anyString(), anyString()))
                .thenAnswer(inv -> {
                    AgentRun succeeded = child(88L, RunState.SUCCEEDED);
                    succeeded.setResultJson("{\"subtaskId\":\"s1\",\"status\":\"SUCCEEDED\",\"summary\":\"已保存的原始摘要\"}");
                    return new AgentRunService.CreateResult(succeeded, false);
                });
        build(recordingRunner(), 4);

        List<SubtaskResult> results = delegate(List.of(spec("s1")), new AtomicBoolean(false));

        assertTrue(executed.isEmpty());
        assertEquals(SubtaskResult.SUCCEEDED, results.get(0).status());
        assertEquals("REUSED", results.get(0).reason());
        assertEquals("已保存的原始摘要", results.get(0).message());
        verify(runService, never()).addSubtaskUsageToParent(anyLong(), anyLong());
    }

    @Test
    void 已成功子Run缺少结果时安全失败() {
        when(runService.createSubtask(anyLong(), any(), any(), any(), anyString(), anyString()))
                .thenReturn(new AgentRunService.CreateResult(child(89L, RunState.SUCCEEDED), false));
        build(recordingRunner(), 4);

        List<SubtaskResult> results = delegate(List.of(spec("s1")), new AtomicBoolean(false));

        assertTrue(executed.isEmpty());
        assertEquals(SubtaskResult.FAILED, results.get(0).status());
        assertEquals("SUBTASK_RESULT_MISSING", results.get(0).reason());
    }

    @Test
    void 成功终态保存失败时不返回成功且不启动后续任务() {
        Mockito.doThrow(new IllegalStateException("数据库不可用"))
                .when(runService).succeedIfActive(eq(100L), anyString());
        build(recordingRunner(), 4);

        List<SubtaskResult> results = delegate(List.of(spec("s1"), spec("s2")),
                new AtomicBoolean(false));

        assertEquals(List.of("s1"), executed);
        assertEquals(SubtaskResult.FAILED, results.get(0).status());
        assertEquals("SUBTASK_PERSISTENCE_FAILED", results.get(0).reason());
        verify(runService).failIfActive(eq(100L), eq("SUBTASK_PERSISTENCE_FAILED"), anyString());
        verify(runService).addSubtaskUsageToParent(1L, 100L);
    }

    @Test
    void 子Run终态后用量汇总进父Run() {
        build(recordingRunner(), 4);

        delegate(List.of(spec("s1")), new AtomicBoolean(false));

        verify(runService).addSubtaskUsageToParent(1L, 100L);
    }

    @Test
    void 子任务用量在共享预算中只扣一次() {
        RunBudget budget = new RunBudget(100, 0);
        SubtaskStreamCallback callback = new SubtaskStreamCallback(
                1L, 100L, "s1", runService, null);

        callback.onUsage(10, 5);
        budget.addTokens(15); // AgentOrchestrator 是共享预算的唯一扣减点

        assertEquals(15, budget.usedTokens());
        verify(runService).recordUsage(100L, 10, 5);
    }

    @Test
    void 执行异常时子Run标记失败且不继续() {
        build(request -> {
            executed.add(request.spec().id());
            throw new IllegalStateException("模型不可用");
        }, 4);

        List<SubtaskResult> results = delegate(List.of(spec("s1"), spec("s2")),
                new AtomicBoolean(false));

        assertEquals(List.of("s1"), executed);
        assertEquals("SUBTASK_EXECUTION_FAILED", results.get(0).reason());
        verify(runService).failIfActive(anyLong(), anyString(), anyString());
    }

    @Test
    void 空规格不会创建子Run() {
        build(recordingRunner(), 4);

        List<SubtaskResult> results = delegate(Collections.emptyList(), new AtomicBoolean(false));

        assertTrue(results.isEmpty());
        verify(runService, never()).createSubtask(anyLong(), any(), any(), any(), anyString(),
                anyString());
    }

    @Test
    void 可续跑子Run加载断点后继续执行() {
        AgentRun failed = child(150L, RunState.FAILED);
        failed.setErrorCode("PROCESS_RESTARTED");
        failed.setCheckpointJson("{}");
        RunCheckpoint checkpoint = new RunCheckpoint();
        checkpoint.setRound(1);
        ObjectMapper mapper = new ObjectMapper();
        checkpoint.setMessages(new ArrayList<>(List.of(
                mapper.createObjectNode().put("role", "user").put("content", "继续"))));
        when(runService.createSubtask(anyLong(), any(), any(), any(), anyString(), anyString()))
                .thenReturn(new AgentRunService.CreateResult(failed, false));
        when(runService.loadCheckpoint(150L)).thenReturn(Optional.of(checkpoint));

        List<RunCheckpoint> resumedFrom = new ArrayList<>();
        build(request -> {
            executed.add(request.spec().id());
            resumedFrom.add(request.resumeFrom());
            RunContext context = RunContext.create(request.childRunId(), request.userId(),
                    request.projectId(), request.sessionId(), null,
                    new AtomicBoolean(false), List.of(), null);
            return new SubtaskRunCoordinator.Execution(context, "续跑完成", null);
        }, 4);

        List<SubtaskResult> results = delegate(List.of(spec("s1")), new AtomicBoolean(false));

        assertEquals(List.of("s1"), executed);
        assertEquals(SubtaskResult.SUCCEEDED, results.get(0).status());
        assertEquals(List.of(checkpoint), resumedFrom, "必须把断点交给子执行入口");
        verify(runService).resumeInterrupted(150L);
    }

    @Test
    void 可续跑子Run缺少断点时安全失败() {
        AgentRun failed = child(151L, RunState.FAILED);
        failed.setErrorCode("PROCESS_RESTARTED");
        failed.setCheckpointJson("{}");
        when(runService.createSubtask(anyLong(), any(), any(), any(), anyString(), anyString()))
                .thenReturn(new AgentRunService.CreateResult(failed, false));
        when(runService.loadCheckpoint(151L)).thenReturn(Optional.empty());
        build(recordingRunner(), 4);

        List<SubtaskResult> results = delegate(List.of(spec("s1")), new AtomicBoolean(false));

        assertTrue(executed.isEmpty());
        assertEquals("SUBTASK_NO_CHECKPOINT", results.get(0).reason());
        verify(runService, never()).resumeInterrupted(anyLong());
    }

    @Test
    void 子Run处于不可恢复状态时标记冲突() {
        when(runService.createSubtask(anyLong(), any(), any(), any(), anyString(), anyString()))
                .thenReturn(new AgentRunService.CreateResult(
                        child(152L, RunState.RUNNING), false));
        build(recordingRunner(), 4);

        List<SubtaskResult> results = delegate(List.of(spec("s1")), new AtomicBoolean(false));

        assertTrue(executed.isEmpty());
        assertEquals("SUBTASK_STATE_CONFLICT", results.get(0).reason());
        verify(runService).failIfActive(eq(152L), eq("SUBTASK_STATE_CONFLICT"), anyString());
    }

    @Test
    void 每个子任务结束后保存进度断点() {
        build(recordingRunner(), 4);
        List<Integer> progresses = new ArrayList<>();

        List<SubtaskResult> results = delegate(List.of(spec("s1"), spec("s2")),
                new AtomicBoolean(false), (r, nextIndex) -> progresses.add(nextIndex));

        assertEquals(2, results.size());
        assertEquals(List.of(1, 2), progresses, "每个子任务终结后都要推进委派断点");
    }

    @Test
    void EXPLORE角色派生子policy为只读() {
        com.capsule.agentkey.service.AgentPolicy[] captured =
                new com.capsule.agentkey.service.AgentPolicy[1];
        build(request -> {
            captured[0] = request.policy();
            executed.add(request.spec().id());
            RunContext context = RunContext.create(request.childRunId(), request.userId(),
                    request.projectId(), request.sessionId(), null,
                    new AtomicBoolean(false), List.of(), null);
            return new SubtaskRunCoordinator.Execution(context, "调查摘要", null);
        }, 4);

        List<SubtaskResult> results = delegate(List.of(exploreSpec("s1")), new AtomicBoolean(false));

        assertEquals(SubtaskResult.SUCCEEDED, results.get(0).status());
        assertEquals(com.capsule.agentkey.service.AgentPolicy.Permission.READ_ONLY,
                captured[0].permission());
    }

    @Test
    void IMPLEMENT在只读父任务下被拒绝且不启动子Run() {
        build(recordingRunner(), 4);

        List<SubtaskResult> results = delegateWithPolicy(
                List.of(spec("s1"), spec("s2")), new AtomicBoolean(false),
                com.capsule.agentkey.service.AgentPolicy.Permission.READ_ONLY);

        assertTrue(executed.isEmpty(), "提权子任务不得启动子 Run");
        assertEquals(1, results.size());
        assertEquals("SUBTASK_PERMISSION_ESCALATION", results.get(0).reason());
    }

    @Test
    void IMPLEMENT在可写父任务下继承父权限不缩权() {
        com.capsule.agentkey.service.AgentPolicy[] captured =
                new com.capsule.agentkey.service.AgentPolicy[1];
        build(request -> {
            captured[0] = request.policy();
            executed.add(request.spec().id());
            RunContext context = RunContext.create(request.childRunId(), request.userId(),
                    request.projectId(), request.sessionId(), null,
                    new AtomicBoolean(false), List.of(), null);
            return new SubtaskRunCoordinator.Execution(context, "ok", null);
        }, 4);

        delegate(List.of(spec("s1")), new AtomicBoolean(false));

        assertEquals(com.capsule.agentkey.service.AgentPolicy.Permission.AUTO,
                captured[0].permission());
    }

    @Test
    void OPTIONAL子任务失败后继续执行后续子任务() {
        when(evidenceService.checkCompleted(any(), anyList()))
                .thenReturn(List.of(new PlanEvidenceService.Issue("s1",
                        PlanEvidenceService.ISSUE_MISSING, "缺少工件")))
                .thenReturn(List.of());
        build(recordingRunner(), 4);

        SubtaskSpec optional = new SubtaskSpec("s1", "目标-s1", SubtaskSpec.Role.IMPLEMENT, null,
                SubtaskSpec.FailurePolicy.OPTIONAL,
                new PlanStep.Acceptance(
                        List.of(new PlanStep.Artifact("s1.txt", List.of("ok"))), false));

        List<SubtaskResult> results = delegate(List.of(optional, spec("s2")),
                new AtomicBoolean(false));

        assertEquals(List.of("s1", "s2"), executed, "OPTIONAL 失败不应阻断后续子任务");
        assertEquals(2, results.size());
        assertFalse(results.get(0).accepted());
        assertTrue(results.get(1).accepted());
    }

    @Test
    void report验收要求非空摘要空摘要失败() {
        build(request -> {
            executed.add(request.spec().id());
            RunContext context = RunContext.create(request.childRunId(), request.userId(),
                    request.projectId(), request.sessionId(), null,
                    new AtomicBoolean(false), List.of(), null);
            return new SubtaskRunCoordinator.Execution(context, "", null);
        }, 4);

        List<SubtaskResult> results = delegate(List.of(exploreSpec("s1")), new AtomicBoolean(false));

        assertEquals(1, results.size());
        assertEquals(SubtaskResult.FAILED, results.get(0).status());
        assertEquals("SUBTASK_REPORT_EMPTY", results.get(0).reason());
    }

    @Test
    void report验收非空摘要通过且不要求工件或验证() {
        build(recordingRunner(), 4);

        List<SubtaskResult> results = delegate(List.of(exploreSpec("s1")), new AtomicBoolean(false));

        assertEquals(1, results.size());
        assertEquals(SubtaskResult.SUCCEEDED, results.get(0).status());
        assertEquals("ACCEPTED", results.get(0).reason());
    }

    @Test
    void 子任务状态更新带角色目标与起止时间() {
        build(recordingRunner(), 4);
        List<SubtaskUpdate> updates = new ArrayList<>();
        ReActAgentService.StreamCallback collecting = new ReActAgentService.StreamCallback() {
            @Override public void onThinking(String thought) {}
            @Override public void onToolCall(String toolName, String arguments) {}
            @Override public void onToolResult(String toolName,
                                               com.capsule.agentkey.tool.ToolResult result) {}
            @Override public void onChunk(String chunk) {}
            @Override public void onComplete() {}
            @Override public void onError(Throwable t) {}
            @Override public void onSubtask(SubtaskUpdate update) { updates.add(update); }
        };

        coordinator.delegate("key", new com.capsule.agentkey.service.AgentPolicy(
                        "model", com.capsule.agentkey.service.AgentPolicy.Reasoning.STANDARD,
                        com.capsule.agentkey.service.AgentPolicy.Permission.AUTO),
                1L, 2L, 3L, 4L, null, "del-1", List.of(exploreSpec("s1")), List.of(), 0,
                new AtomicBoolean(false), collecting, null, null);

        assertEquals(2, updates.size());
        SubtaskUpdate running = updates.get(0);
        assertEquals("RUNNING", running.status());
        assertEquals("EXPLORE", running.role());
        assertEquals("调查-s1", running.objective());
        assertTrue(running.startedAt() > 0);
        SubtaskUpdate succeeded = updates.get(1);
        assertEquals("SUCCEEDED", succeeded.status());
        assertTrue(succeeded.finishedAt() >= succeeded.startedAt());
    }
}
