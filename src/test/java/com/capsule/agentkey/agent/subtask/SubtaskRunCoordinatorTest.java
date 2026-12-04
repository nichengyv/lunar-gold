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
import com.capsule.agentkey.tool.WorkspaceContext;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.mockito.Mockito;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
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
    private final List<String> executed = Collections.synchronizedList(new ArrayList<>());
    private final AtomicLong childRunIds = new AtomicLong(100);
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
        childRunIds.set(100);
        when(evidenceService.checkCompleted(any(), anyList())).thenReturn(List.of());
        when(runService.createSubtask(anyLong(), any(), any(), any(), anyString(), anyString()))
                .thenAnswer(inv -> new AgentRunService.CreateResult(
                        child(childRunIds.getAndIncrement(), RunState.QUEUED), true));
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
                        List.of(new PlanStep.Artifact(id + ".txt", List.of("ok"))), false), null);
    }

    private SubtaskSpec exploreSpec(String id) {
        return readOnlySpec(id, SubtaskSpec.Role.EXPLORE, SubtaskSpec.FailurePolicy.REQUIRED);
    }

    private SubtaskSpec readOnlySpec(String id, SubtaskSpec.Role role,
                                     SubtaskSpec.FailurePolicy failurePolicy) {
        return new SubtaskSpec(id, "调查-" + id, role, null, failurePolicy,
                new PlanStep.Acceptance(List.of(), false, true), null);
    }

    private void build(SubtaskRunCoordinator.Runner runner, int max) {
        build(runner, max, 2);
    }

    private void build(SubtaskRunCoordinator.Runner runner, int max, int readOnlyParallelism) {
        coordinator = new SubtaskRunCoordinator(runService, evidenceService, runner, max,
                readOnlyParallelism);
    }

    private SubtaskRunCoordinator.Execution successfulExecution(SubtaskRunCoordinator.Request request) {
        RunContext context = RunContext.create(request.childRunId(), request.userId(),
                request.projectId(), request.sessionId(), null,
                request.cancelRequested(), List.of(), null);
        return new SubtaskRunCoordinator.Execution(context, "摘要-" + request.spec().id(), null);
    }

    private static void await(CountDownLatch latch) {
        try {
            if (!latch.await(5, TimeUnit.SECONDS)) {
                throw new IllegalStateException("等待并行测试条件超时");
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException(e);
        }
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

    private List<SubtaskResult> delegateWithBudget(List<SubtaskSpec> specs, AtomicBoolean cancel,
                                                    RunBudget budget) {
        return coordinator.delegate("key", new com.capsule.agentkey.service.AgentPolicy(
                        "model", com.capsule.agentkey.service.AgentPolicy.Reasoning.STANDARD,
                        com.capsule.agentkey.service.AgentPolicy.Permission.AUTO),
                1L, 2L, 3L, 4L, null, "del-1", specs, List.of(), 0, cancel, NOOP, budget, null);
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
                        List.of(new PlanStep.Artifact("s1.txt", List.of("ok"))), false), null);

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
    void 只读子任务最多两路重叠且结果按声明顺序汇总() {
        CountDownLatch firstTwoStarted = new CountDownLatch(2);
        CountDownLatch s2Finished = new CountDownLatch(1);
        AtomicInteger active = new AtomicInteger();
        AtomicInteger maxActive = new AtomicInteger();
        build(request -> {
            executed.add(request.spec().id());
            int current = active.incrementAndGet();
            maxActive.accumulateAndGet(current, Math::max);
            try {
                if (List.of("s1", "s2").contains(request.spec().id())) {
                    firstTwoStarted.countDown();
                    await(firstTwoStarted);
                }
                if ("s1".equals(request.spec().id())) {
                    await(s2Finished); // 强制 s2 先完成，结果仍必须先列 s1
                }
                if ("s3".equals(request.spec().id())) {
                    assertEquals(0, s2Finished.getCount(), "第三个任务必须等一个槽位释放");
                }
                return successfulExecution(request);
            } finally {
                if ("s2".equals(request.spec().id())) {
                    s2Finished.countDown();
                }
                active.decrementAndGet();
            }
        }, 4, 2);

        List<List<SubtaskResult>> progress = new ArrayList<>();
        List<SubtaskResult> results = delegate(List.of(
                exploreSpec("s1"),
                readOnlySpec("s2", SubtaskSpec.Role.REVIEW, SubtaskSpec.FailurePolicy.REQUIRED),
                exploreSpec("s3")), new AtomicBoolean(false), (r, next) -> progress.add(r));

        assertEquals(2, maxActive.get(), "两个只读任务必须真实重叠，且不能超过并发上限 2");
        assertEquals(List.of("s1", "s2", "s3"),
                results.stream().map(SubtaskResult::subtaskId).toList());
        assertTrue(results.stream().allMatch(SubtaskResult::accepted));
        assertEquals(List.of(List.of("s1"), List.of("s1", "s2"), List.of("s1", "s2", "s3")),
                progress.stream().map(snapshot -> snapshot.stream()
                        .map(SubtaskResult::subtaskId).toList()).toList());
    }

    @Test
    void IMPLEMENT不与只读批次重叠() {
        CountDownLatch firstBatchDone = new CountDownLatch(2);
        CountDownLatch implementDone = new CountDownLatch(1);
        AtomicInteger active = new AtomicInteger();
        build(request -> {
            String id = request.spec().id();
            executed.add(id);
            int current = active.incrementAndGet();
            try {
                if ("w1".equals(id)) {
                    assertEquals(0, firstBatchDone.getCount(), "写入任务必须等前面的只读批全部收口");
                    assertEquals(1, current, "Implement 不能与任何子任务并行");
                }
                if (List.of("s3", "s4").contains(id)) {
                    assertEquals(0, implementDone.getCount(), "后续只读批必须等 Implement 完成");
                }
                return successfulExecution(request);
            } finally {
                if (List.of("s1", "s2").contains(id)) {
                    firstBatchDone.countDown();
                }
                if ("w1".equals(id)) {
                    implementDone.countDown();
                }
                active.decrementAndGet();
            }
        }, 4, 2);

        List<SubtaskResult> results = delegate(List.of(
                exploreSpec("s1"), exploreSpec("s2"), spec("w1"),
                readOnlySpec("s3", SubtaskSpec.Role.REVIEW, SubtaskSpec.FailurePolicy.REQUIRED)),
                new AtomicBoolean(false));

        assertEquals("w1", executed.get(2));
        assertEquals(List.of("s1", "s2", "w1", "s3"),
                results.stream().map(SubtaskResult::subtaskId).toList());
    }

    @Test
    void 并行OPTIONAL失败不取消其他只读任务() {
        CountDownLatch failureSignalled = new CountDownLatch(1);
        AtomicBoolean cancel = new AtomicBoolean(false);
        build(request -> {
            executed.add(request.spec().id());
            if ("s1".equals(request.spec().id())) {
                failureSignalled.countDown();
                throw new IllegalStateException("可选调查失败");
            }
            if ("s2".equals(request.spec().id())) {
                await(failureSignalled);
                assertFalse(request.cancelRequested().get(), "OPTIONAL 失败不能传播父取消");
            }
            return successfulExecution(request);
        }, 4, 2);

        List<SubtaskResult> results = delegate(List.of(
                readOnlySpec("s1", SubtaskSpec.Role.EXPLORE, SubtaskSpec.FailurePolicy.OPTIONAL),
                exploreSpec("s2"),
                readOnlySpec("s3", SubtaskSpec.Role.REVIEW, SubtaskSpec.FailurePolicy.OPTIONAL)), cancel);

        assertEquals(3, results.size());
        assertEquals(SubtaskResult.FAILED, results.get(0).status());
        assertEquals(SubtaskResult.SUCCEEDED, results.get(1).status());
        assertEquals(SubtaskResult.SUCCEEDED, results.get(2).status());
        assertFalse(cancel.get());
    }

    @Test
    void 并行REQUIRED失败等待同批收口并停止后续写入批次() {
        AtomicBoolean cancel = new AtomicBoolean(false);
        build(request -> {
            executed.add(request.spec().id());
            if ("s1".equals(request.spec().id())) {
                throw new IllegalStateException("必需调查失败");
            }
            return successfulExecution(request);
        }, 4, 2);

        List<SubtaskResult> results = delegate(List.of(
                exploreSpec("s1"), exploreSpec("s2"), spec("w1")), cancel);

        assertEquals(2, results.size(), "同批已接受任务保留真实结果，后续 Implement 不启动");
        assertEquals(SubtaskResult.FAILED, results.get(0).status());
        assertEquals(SubtaskResult.SUCCEEDED, results.get(1).status());
        assertFalse(results.stream().anyMatch(r -> "w1".equals(r.subtaskId())));
        assertTrue(executed.contains("s2"), "REQUIRED 失败不取消已并入本批的其他只读任务");
        assertFalse(executed.contains("w1"));
        assertFalse(cancel.get());
    }

    @Test
    void 父取消收口运行中任务且排队任务不创建childRun() {
        CountDownLatch firstTwoStarted = new CountDownLatch(2);
        AtomicBoolean cancel = new AtomicBoolean(false);
        build(request -> {
            executed.add(request.spec().id());
            firstTwoStarted.countDown();
            await(firstTwoStarted);
            cancel.set(true);
            return successfulExecution(request);
        }, 4, 2);

        List<SubtaskResult> results = delegate(List.of(
                exploreSpec("s1"), exploreSpec("s2"), exploreSpec("s3"), exploreSpec("s4")), cancel);

        assertEquals(2, executed.size(), "取消后排队任务不能再进入 runner");
        assertEquals(4, results.size());
        assertTrue(results.stream().allMatch(r -> SubtaskResult.CANCELLED.equals(r.status())));
        assertTrue(results.stream().allMatch(r -> "PARENT_CANCELLED".equals(r.reason())));
        assertNull(results.get(2).childRunId());
        assertNull(results.get(3).childRunId());
        verify(runService, Mockito.times(2)).createSubtask(anyLong(), any(), any(), any(),
                anyString(), anyString());
        verify(runService, Mockito.times(2)).cancelIfActive(anyLong(), eq("parent cancelled"));
    }

    @Test
    void 共享时间预算耗尽时排队只读任务不启动() {
        CountDownLatch firstTwoStarted = new CountDownLatch(2);
        AtomicBoolean expired = new AtomicBoolean(false);
        RunBudget budget = Mockito.mock(RunBudget.class);
        when(budget.timeExceeded()).thenAnswer(inv -> expired.get());
        when(budget.delegationAllowed()).thenReturn(true);
        build(request -> {
            executed.add(request.spec().id());
            firstTwoStarted.countDown();
            await(firstTwoStarted);
            expired.set(true);
            return successfulExecution(request);
        }, 4, 2);

        List<SubtaskResult> results = delegateWithBudget(List.of(
                exploreSpec("s1"), exploreSpec("s2"), exploreSpec("s3"), exploreSpec("s4")),
                new AtomicBoolean(false), budget);

        assertEquals(2, executed.size());
        assertEquals(SubtaskResult.SUCCEEDED, results.get(0).status());
        assertEquals(SubtaskResult.SUCCEEDED, results.get(1).status());
        assertEquals("TIME_BUDGET_EXCEEDED", results.get(2).reason());
        assertEquals("TIME_BUDGET_EXCEEDED", results.get(3).reason());
        assertNull(results.get(2).childRunId());
        assertNull(results.get(3).childRunId());
    }

    @Test
    void 并发配置下调为1时只读任务保持串行失败即停() {
        build(request -> {
            executed.add(request.spec().id());
            throw new IllegalStateException("失败");
        }, 4, 1);

        List<SubtaskResult> results = delegate(
                List.of(exploreSpec("s1"), exploreSpec("s2")), new AtomicBoolean(false));

        assertEquals(List.of("s1"), executed);
        assertEquals(1, results.size());
        assertEquals(SubtaskResult.FAILED, results.get(0).status());
    }

    @Test
    void 结果落盘前父取消不得写入成功终态() {
        AtomicBoolean cancel = new AtomicBoolean(false);
        when(evidenceService.checkCompleted(any(), anyList())).thenAnswer(inv -> {
            cancel.set(true); // 模型与验收已返回，在成功结果落盘前收到停止
            return List.of();
        });
        build(this::successfulExecution, 4, 2);

        List<SubtaskResult> results = delegate(List.of(exploreSpec("s1")), cancel);

        assertEquals(1, results.size());
        assertEquals(SubtaskResult.CANCELLED, results.get(0).status());
        assertEquals("PARENT_CANCELLED", results.get(0).reason());
        verify(runService, never()).succeedIfActive(anyLong(), anyString());
        verify(runService).cancelIfActive(100L, "parent cancelled");
    }

    @Test
    void 并行请求显式传播模型地址共享预算与取消标记() {
        AtomicBoolean cancel = new AtomicBoolean(false);
        RunBudget budget = new RunBudget(1000, 60);
        List<SubtaskRunCoordinator.Request> requests = Collections.synchronizedList(new ArrayList<>());
        build(request -> {
            assertNull(WorkspaceContext.get(), "工作线程不能依赖继承父 ThreadLocal");
            requests.add(request);
            return successfulExecution(request);
        }, 4, 2);
        RunContext parent = RunContext.create(1L, 2L, 3L, 4L, null, cancel, List.of(), null);
        parent.setModelBaseUrl("https://proxy.example/v1");
        WorkspaceContext.set(parent);

        try {
            List<SubtaskResult> results = delegateWithBudget(
                    List.of(exploreSpec("s1"), exploreSpec("s2")), cancel, budget);

            assertEquals(2, results.size());
            assertTrue(results.stream().allMatch(SubtaskResult::accepted));
            assertEquals(2, requests.size());
            for (SubtaskRunCoordinator.Request request : requests) {
                assertEquals("https://proxy.example/v1", request.modelBaseUrl());
                assertSame(cancel, request.cancelRequested());
                assertSame(budget, request.budget());
            }
            assertSame(parent, WorkspaceContext.get().runContext(), "父线程上下文必须保持不变");
        } finally {
            WorkspaceContext.clear();
        }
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

    @Test
    void 委派专项预算耗尽时拒绝启动childRun并回退单Agent() {
        RunBudget budget = new RunBudget(1000, 60);
        budget.configureDelegation(10, 0);
        budget.seedDelegationTokens(10);
        build(recordingRunner(), 4);

        List<SubtaskResult> results = delegateWithBudget(
                List.of(spec("s1"), spec("s2")), new AtomicBoolean(false), budget);

        assertTrue(executed.isEmpty(), "预算耗尽不得创建任何 child Run");
        assertEquals(2, results.size());
        assertTrue(results.stream().allMatch(r -> "DELEGATION_BUDGET_EXCEEDED".equals(r.reason())));
        assertEquals("REJECTED_BUDGET", budget.delegationAdmission());
    }

    @Test
    void 提权拒绝被标记为策略拒绝() {
        RunBudget budget = new RunBudget(1000, 60);
        build(recordingRunner(), 4);

        List<SubtaskResult> rejected = coordinator.delegate("key",
                new com.capsule.agentkey.service.AgentPolicy("model",
                        com.capsule.agentkey.service.AgentPolicy.Reasoning.STANDARD,
                        com.capsule.agentkey.service.AgentPolicy.Permission.READ_ONLY),
                1L, 2L, 3L, 4L, null, "del-2", List.of(spec("s2")), List.of(), 0,
                new AtomicBoolean(false), NOOP, budget, null);

        assertTrue(executed.isEmpty(), "提权子任务不得启动 child Run");
        assertEquals("REJECTED_POLICY", budget.delegationAdmission());
        assertEquals("SUBTASK_PERMISSION_ESCALATION", rejected.get(0).reason());
    }

    @Test
    void 委派成功的childToken计入委派切片() {
        RunBudget budget = new RunBudget(1000, 60);
        when(runService.addSubtaskUsageToParent(anyLong(), anyLong())).thenReturn(50L);
        build(recordingRunner(), 4);

        List<SubtaskResult> results = delegateWithBudget(
                List.of(spec("s1")), new AtomicBoolean(false), budget);

        assertTrue(results.get(0).accepted());
        assertEquals(50L, budget.delegationUsedTokens());
        assertEquals("DELEGATED", budget.delegationAdmission());
    }

    @Test
    void child轮次上限原因优先透传而不是验收缺失() {
        build(request -> {
            request.childCallback().onChunk("已经查到一半");
            request.childCallback().onCompletion(new ReActAgentService.Completion(
                    ReActAgentService.CompletionStatus.INCOMPLETE, "CHILD_MAX_TOOL_ROUNDS",
                    "子任务达到工具轮次上限（agent.subtasks.child-max-rounds=8）", false));
            RunContext context = RunContext.create(request.childRunId(), request.userId(),
                    request.projectId(), request.sessionId(), null,
                    new AtomicBoolean(false), List.of(), null);
            return new SubtaskRunCoordinator.Execution(context, "半份报告", null);
        }, 4);

        List<SubtaskResult> results = delegate(List.of(exploreSpec("s1")),
                new AtomicBoolean(false));

        assertEquals(SubtaskResult.FAILED, results.get(0).status());
        assertEquals("CHILD_MAX_TOOL_ROUNDS", results.get(0).reason());
    }

    @Test
    void 只读子任务部分输出后中断会重试一次并成功() {
        AtomicInteger attempts = new AtomicInteger();
        RunBudget budget = new RunBudget(1000, 60);
        when(runService.prepareStallRetry(100L)).thenReturn(true);
        coordinator = new SubtaskRunCoordinator(runService, evidenceService, request -> {
            int attempt = attempts.incrementAndGet();
            if (attempt == 1) {
                request.childCallback().onChunk("已输出部分调查结果");
                throw new IllegalStateException("模型空闲超时",
                        new java.util.concurrent.TimeoutException("idle 60s"));
            }
            assertEquals(2, request.attempt(), "重试必须带 attempt=2");
            RunContext context = RunContext.create(request.childRunId(), request.userId(),
                    request.projectId(), request.sessionId(), null,
                    new AtomicBoolean(false), List.of(), null);
            return new SubtaskRunCoordinator.Execution(context, "重试后完成", null);
        }, 4, 1, 0, 0L, 1);

        List<SubtaskResult> results = delegateWithBudget(
                List.of(exploreSpec("s1")), new AtomicBoolean(false), budget);

        assertEquals(2, attempts.get());
        assertEquals(SubtaskResult.SUCCEEDED, results.get(0).status());
        verify(runService, Mockito.times(1)).prepareStallRetry(100L);
    }

    @Test
    void 中断重试时状态更新为RETRYING() {
        RunBudget budget = new RunBudget(1000, 60);
        when(runService.prepareStallRetry(100L)).thenReturn(true);
        AtomicInteger attempts = new AtomicInteger();
        coordinator = new SubtaskRunCoordinator(runService, evidenceService, request -> {
            if (attempts.incrementAndGet() == 1) {
                request.childCallback().onChunk("已输出部分调查结果");
                throw new IllegalStateException("模型空闲超时",
                        new java.util.concurrent.TimeoutException("idle 60s"));
            }
            RunContext context = RunContext.create(request.childRunId(), request.userId(),
                    request.projectId(), request.sessionId(), null,
                    new AtomicBoolean(false), List.of(), null);
            return new SubtaskRunCoordinator.Execution(context, "重试后完成", null);
        }, 4, 1, 0, 0L, 1);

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
                new AtomicBoolean(false), collecting, budget, null);

        assertEquals(3, updates.size());
        assertEquals("RUNNING", updates.get(0).status());
        assertEquals("RETRYING", updates.get(1).status(), "重试必须对用户可见");
        assertTrue(updates.get(1).message().contains("第 2 次"), updates.get(1).message());
        assertEquals("SUCCEEDED", updates.get(2).status());
    }

    @Test
    void 连续两次中断只重试一次并保留中断原因() {
        AtomicInteger attempts = new AtomicInteger();
        when(runService.prepareStallRetry(100L)).thenReturn(true);
        coordinator = new SubtaskRunCoordinator(runService, evidenceService, request -> {
            attempts.incrementAndGet();
            request.childCallback().onChunk("部分输出");
            throw new IllegalStateException("模型空闲超时",
                    new java.util.concurrent.TimeoutException("idle 60s"));
        }, 4, 1, 0, 0L, 1);

        List<SubtaskResult> results = delegate(List.of(exploreSpec("s1")),
                new AtomicBoolean(false));

        assertEquals(2, attempts.get(), "配置 1 次重试时总尝试次数必须为 2");
        assertEquals(SubtaskResult.FAILED, results.get(0).status());
        assertEquals(SubtaskFailureClassifier.CODE_PROVIDER_STALL_AFTER_PARTIAL,
                results.get(0).reason());
        verify(runService, Mockito.times(1)).prepareStallRetry(100L);
    }

    @Test
    void 写子任务部分输出后中断不重试() {
        AtomicInteger attempts = new AtomicInteger();
        coordinator = new SubtaskRunCoordinator(runService, evidenceService, request -> {
            attempts.incrementAndGet();
            request.childCallback().onChunk("部分输出");
            throw new IllegalStateException("模型空闲超时",
                    new java.util.concurrent.TimeoutException("idle 60s"));
        }, 4, 1, 0, 0L, 1);

        List<SubtaskResult> results = delegate(List.of(spec("w1")), new AtomicBoolean(false));

        assertEquals(1, attempts.get());
        assertEquals(SubtaskResult.FAILED, results.get(0).status());
        verify(runService, never()).prepareStallRetry(anyLong());
    }

    @Test
    void 时间预算耗尽后中断不重试() {
        AtomicInteger attempts = new AtomicInteger();
        RunBudget budget = Mockito.mock(RunBudget.class);
        when(budget.delegationAllowed()).thenReturn(true);
        // 委派准入时预算还没耗尽，child 跑完第一次后已耗尽 → 不允许再重试
        when(budget.timeExceeded()).thenAnswer(inv -> attempts.get() > 0);
        when(runService.prepareStallRetry(100L)).thenReturn(true);
        coordinator = new SubtaskRunCoordinator(runService, evidenceService, request -> {
            attempts.incrementAndGet();
            request.childCallback().onChunk("部分输出");
            throw new IllegalStateException("模型空闲超时",
                    new java.util.concurrent.TimeoutException("idle 60s"));
        }, 4, 1, 0, 0L, 1);

        List<SubtaskResult> results = delegateWithBudget(
                List.of(exploreSpec("s1")), new AtomicBoolean(false), budget);

        assertEquals(1, attempts.get());
        assertEquals(SubtaskResult.FAILED, results.get(0).status());
        verify(runService, never()).prepareStallRetry(anyLong());
    }

    @Test
    void 取消后不重试() {
        AtomicInteger attempts = new AtomicInteger();
        AtomicBoolean cancel = new AtomicBoolean(false);
        coordinator = new SubtaskRunCoordinator(runService, evidenceService, request -> {
            attempts.incrementAndGet();
            request.childCallback().onChunk("部分输出");
            request.cancelRequested().set(true);
            throw new IllegalStateException("模型空闲超时",
                    new java.util.concurrent.TimeoutException("idle 60s"));
        }, 4, 1, 0, 0L, 1);

        List<SubtaskResult> results = delegate(List.of(exploreSpec("s1")), cancel);

        assertEquals(1, attempts.get());
        assertEquals(SubtaskResult.CANCELLED, results.get(0).status());
        verify(runService, never()).prepareStallRetry(anyLong());
    }

    @Test
    void 解析FACTS块保留原始字面值并跳过坏行() {
        String summary = "InvoicePolicy 关键常量如下。\nFACTS:\n"
                + "- OVERDUE_CODE = \"INV-OVERDUE-7\" @ line 3 @ src/billing/InvoicePolicy.java\n"
                + "- RULE_CODE = ROUND-HALF-UP-2 @ line 6 @ src/billing/RoundingPolicy.java\n"
                + "- BAD_LINE 缺少分隔符\n"
                + "- BROKEN = x @ line abc @ src/x.java\n"
                + "- 中文标点：值（第 3 行）\n";

        List<Fact> facts = SubtaskRunCoordinator.parseFacts(summary);

        assertEquals(2, facts.size());
        assertEquals("OVERDUE_CODE", facts.get(0).name());
        assertEquals("\"INV-OVERDUE-7\"", facts.get(0).value());
        assertEquals(3, facts.get(0).line());
        assertEquals("src/billing/InvoicePolicy.java", facts.get(0).path());
        assertEquals("ROUND-HALF-UP-2", facts.get(1).value());
        assertEquals(6, facts.get(1).line());
    }

    @Test
    void 末尾重复FACTS块以最后一段为准且NONE视为无事实() {
        String summary = "第一段\nFACTS:\n- A = 1 @ line 1 @ a.java\n"
                + "补充说明\nFACTS:\n- B = 2 @ line 2 @ b.java\n";

        List<Fact> facts = SubtaskRunCoordinator.parseFacts(summary);

        assertEquals(1, facts.size());
        assertEquals("B", facts.get(0).name());
        assertEquals("2", facts.get(0).value());
        assertEquals(List.of(), SubtaskRunCoordinator.parseFacts("无事实\nFACTS:\n- NONE\n"));
        assertEquals(List.of(), SubtaskRunCoordinator.parseFacts("没有任何结构化块的摘要"));
        assertEquals(List.of(), SubtaskRunCoordinator.parseFacts(null));
    }

    @Test
    void 成功子任务的回灌结果带结构化事实且摘要不含FACTS块() throws Exception {
        String summary = "InvoicePolicy 关键常量：\nFACTS:\n"
                + "- GRACE_DAYS = 7 @ line 2 @ src/billing/InvoicePolicy.java\n"
                + "- OVERDUE_CODE = \"INV-OVERDUE-7\" @ line 3 @ src/billing/InvoicePolicy.java\n";
        build(request -> new SubtaskRunCoordinator.Execution(
                RunContext.create(request.childRunId(), request.userId(), request.projectId(),
                        request.sessionId(), null, request.cancelRequested(), List.of(), null),
                summary, null), 4);

        List<SubtaskResult> results = delegate(List.of(exploreSpec("s1")),
                new AtomicBoolean(false));

        assertEquals(2, results.get(0).facts().size());
        assertTrue(results.get(0).factsComplete());
        ArgumentCaptor<String> captor = ArgumentCaptor.forClass(String.class);
        verify(runService).succeedIfActive(eq(100L), captor.capture());
        JsonNode payload = new ObjectMapper().readTree(captor.getValue());
        assertEquals(2, payload.path("facts").size());
        assertTrue(payload.path("factsComplete").asBoolean());
        assertEquals("GRACE_DAYS", payload.path("facts").get(0).path("name").asText());
        assertEquals("7", payload.path("facts").get(0).path("value").asText());
        assertEquals(2, payload.path("facts").get(0).path("line").asInt());
        assertEquals("src/billing/InvoicePolicy.java",
                payload.path("facts").get(0).path("path").asText());
        assertTrue(payload.path("summary").asText().contains("InvoicePolicy 关键常量"));
        assertFalse(payload.path("summary").asText().contains("FACTS:"));
        assertFalse(payload.path("summary").asText().contains("整合提醒"));
    }

    @Test
    void 未输出FACTS块时回灌退化为摘要且标记事实不完整() throws Exception {
        build(request -> new SubtaskRunCoordinator.Execution(
                RunContext.create(request.childRunId(), request.userId(), request.projectId(),
                        request.sessionId(), null, request.cancelRequested(), List.of(), null),
                "只有自然语言结论，没有结构化事实", null), 4);

        List<SubtaskResult> results = delegate(List.of(exploreSpec("s1")),
                new AtomicBoolean(false));

        assertTrue(results.get(0).accepted());
        assertFalse(results.get(0).factsComplete());
        ArgumentCaptor<String> captor = ArgumentCaptor.forClass(String.class);
        verify(runService).succeedIfActive(eq(100L), captor.capture());
        JsonNode payload = new ObjectMapper().readTree(captor.getValue());
        assertTrue(payload.path("facts").isArray());
        assertEquals(0, payload.path("facts").size());
        assertFalse(payload.path("factsComplete").asBoolean());
        assertEquals("只有自然语言结论，没有结构化事实", payload.path("summary").asText());
    }

    @Test
    void 缺少可复用断点时不重试() {
        AtomicInteger attempts = new AtomicInteger();
        when(runService.prepareStallRetry(100L)).thenReturn(false);
        coordinator = new SubtaskRunCoordinator(runService, evidenceService, request -> {
            attempts.incrementAndGet();
            request.childCallback().onChunk("部分输出");
            throw new IllegalStateException("模型空闲超时",
                    new java.util.concurrent.TimeoutException("idle 60s"));
        }, 4, 1, 0, 0L, 1);

        List<SubtaskResult> results = delegate(List.of(exploreSpec("s1")),
                new AtomicBoolean(false));

        assertEquals(1, attempts.get());
        assertEquals(SubtaskFailureClassifier.CODE_PROVIDER_STALL_AFTER_PARTIAL,
                results.get(0).reason());
    }
}
