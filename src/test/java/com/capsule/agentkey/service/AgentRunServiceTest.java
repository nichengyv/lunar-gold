package com.capsule.agentkey.service;

import com.capsule.agentkey.agent.run.RunEventStore;
import com.capsule.agentkey.entity.AgentRun;
import com.capsule.agentkey.entity.AgentRun.RunState;
import com.capsule.agentkey.entity.AgentRunEvent;
import com.capsule.agentkey.entity.AgentRunEvent.EventType;
import com.capsule.agentkey.entity.ChatSession;
import com.capsule.agentkey.repository.AgentRunEventRepository;
import com.capsule.agentkey.repository.AgentRunRepository;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.time.LocalDateTime;
import java.util.*;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/**
 * Phase 4 第一批：AgentRunService 状态机单元测试。
 * 所有 Repository 调用都走 Mockito，不连数据库。
 */
@ExtendWith(MockitoExtension.class)
class AgentRunServiceTest {

    @Mock AgentRunRepository runRepo;
    @Mock AgentRunEventRepository eventRepo;
    @Mock com.capsule.agentkey.repository.ChatSessionRepository sessionRepo;

    private AgentRunService service;
    private final ObjectMapper om = new ObjectMapper();

    /** 准备一个可被 Repository 返回的 run 实例 */
    private AgentRun run(Long id, RunState state) {
        AgentRun r = new AgentRun();
        r.setId(id);
        r.setUserId(1L);
        r.setState(state);
        r.setCreateTime(LocalDateTime.now());
        return r;
    }

    @BeforeEach
    void setup() {
        service = new AgentRunService(runRepo, eventRepo, om,
                new RunEventStore(runRepo, eventRepo, om));
        org.springframework.test.util.ReflectionTestUtils.setField(service, "sessionRepo", sessionRepo);
        // 默认：事件 repo 查最大 seq 返回 null（空表）
        lenient().when(eventRepo.findMaxSeqByRunId(anyLong())).thenReturn(null);
        // R1：追加事件前会先锁 Run 行；mock 默认返回空 Optional，会让 append 抛错
        lenient().when(runRepo.lockForEventAppend(anyLong()))
                .thenReturn(Optional.of(run(0L, RunState.RUNNING)));
    }

    // ------------------------------------------------------------------
    // 状态转移表静态校验
    // ------------------------------------------------------------------

    @Test
    void 静态转移表覆盖所有合法迁移() {
        // QUEUED → RUNNING
        assertTrue(AgentRunService.transitionAllowed(RunState.QUEUED, RunState.RUNNING));
        // RUNNING → WAITING_APPROVAL
        assertTrue(AgentRunService.transitionAllowed(RunState.RUNNING, RunState.WAITING_APPROVAL));
        // WAITING_APPROVAL → RUNNING（批准）
        assertTrue(AgentRunService.transitionAllowed(RunState.WAITING_APPROVAL, RunState.RUNNING));
        // RUNNING → SUCCEEDED / FAILED / CANCELLED
        assertTrue(AgentRunService.transitionAllowed(RunState.RUNNING, RunState.SUCCEEDED));
        assertTrue(AgentRunService.transitionAllowed(RunState.RUNNING, RunState.FAILED));
        assertTrue(AgentRunService.transitionAllowed(RunState.RUNNING, RunState.CANCELLED));
        // WAITING_APPROVAL → CANCELLED（拒绝 / 超时）
        assertTrue(AgentRunService.transitionAllowed(RunState.WAITING_APPROVAL, RunState.CANCELLED));
        // QUEUED 取消启动
        assertTrue(AgentRunService.transitionAllowed(RunState.QUEUED, RunState.CANCELLED));
    }

    @Test
    void 终态禁止再迁移() {
        for (RunState terminal : List.of(RunState.SUCCEEDED, RunState.FAILED, RunState.CANCELLED)) {
            assertFalse(AgentRunService.transitionAllowed(terminal, RunState.RUNNING));
            assertFalse(AgentRunService.transitionAllowed(terminal, RunState.QUEUED));
            assertFalse(AgentRunService.transitionAllowed(terminal, RunState.WAITING_APPROVAL));
            assertFalse(AgentRunService.transitionAllowed(terminal, RunState.SUCCEEDED));
        }
    }

    @Test
    void 非法迁移被拒绝() {
        // WAITING_APPROVAL 不能直接 SUCCEEDED（必须先 RUNNING）
        assertFalse(AgentRunService.transitionAllowed(RunState.WAITING_APPROVAL, RunState.SUCCEEDED));
        // QUEUED 不能直接 FAILED（除非启动前异常，当前未开放）
        assertFalse(AgentRunService.transitionAllowed(RunState.QUEUED, RunState.WAITING_APPROVAL));
    }

    @Test
    void 重启把等待审批的Run一并终止为FAILED并写终态事件() {
        AgentRun waiting = run(7L, RunState.WAITING_APPROVAL);
        when(runRepo.findByStateIn(argThat((List<RunState> states) -> states != null
                && states.contains(RunState.WAITING_APPROVAL)))).thenReturn(List.of(waiting));

        service.recoverAfterRestart();

        assertEquals(RunState.FAILED, waiting.getState(), "等待审批的 Run 重启后不能伪装成仍可继续");
        assertEquals("PROCESS_RESTARTED", waiting.getErrorCode());
        assertNotNull(waiting.getEndTime());
        verify(runRepo).save(waiting);

        ArgumentCaptor<AgentRunEvent> captor = ArgumentCaptor.forClass(AgentRunEvent.class);
        verify(eventRepo).save(captor.capture());
        AgentRunEvent event = captor.getValue();
        assertEquals(7L, event.getRunId());
        assertEquals(EventType.STATE_CHANGED, event.getEventType());
        assertTrue(event.getPayload().contains("PROCESS_RESTARTED"),
                "终态事件必须可被 sinceSeq 重放，客户端才能看到中断原因");
    }

    // ------------------------------------------------------------------
    // 全链路 happy path + 事件验证
    // ------------------------------------------------------------------

    @Test
    void create_start_run_succeed_全链路写对状态和事件() {
        // Arrange：findById 返回当前可变 run，save 同步更新 holder
        AgentRun[] holder = new AgentRun[]{ run(42L, RunState.QUEUED) };
        when(runRepo.findById(42L)).thenAnswer(inv -> Optional.of(holder[0]));
        when(runRepo.save(any(AgentRun.class))).thenAnswer(inv -> {
            holder[0] = inv.getArgument(0);
            holder[0].setId(42L);
            return holder[0];
        });
        when(eventRepo.findMaxSeqByRunId(42L)).thenReturn(null, 1, 2);

        // Act
        AgentRunService.CreateResult createResult = service.create(1L, 10L, 20L, null, "{\"prompt\":\"hello\"}");
        AgentRun created = createResult.run();
        assertTrue(createResult.created());
        AgentRun started = service.start(42L);
        AgentRun succeeded = service.succeed(42L, "{\"ok\":true}");

        // Assert 状态：mock 返回同一可变实体，历史变量不能当作状态快照
        assertEquals(42L, created.getId());
        assertEquals(42L, started.getId());
        assertEquals(RunState.SUCCEEDED, succeeded.getState());
        assertNotNull(succeeded.getStartTime(), "进入 RUNNING 后应写入 startTime");
        assertNotNull(succeeded.getEndTime(), "SUCCEEDED 应写入 endTime");

        // Assert 事件：QUEUED + RUNNING + SUCCEEDED 各一条 STATE_CHANGED
        ArgumentCaptor<AgentRunEvent> captor = ArgumentCaptor.forClass(AgentRunEvent.class);
        verify(eventRepo, times(3)).save(captor.capture());
        List<AgentRunEvent> saved = captor.getAllValues();
        assertEquals(1, saved.get(0).getSeq());
        assertEquals(2, saved.get(1).getSeq());
        assertEquals(3, saved.get(2).getSeq());
        assertEquals(EventType.STATE_CHANGED, saved.get(0).getEventType());
        assertEquals(EventType.STATE_CHANGED, saved.get(1).getEventType());
        assertEquals(EventType.STATE_CHANGED, saved.get(2).getEventType());
    }

    @Test
    void 审批路径_WAITING_APPROVAL_批准后回到RUNNING() {
        AgentRun[] holder = new AgentRun[]{ run(7L, RunState.RUNNING) };
        when(runRepo.findById(7L)).thenAnswer(inv -> Optional.of(holder[0]));
        when(runRepo.save(any(AgentRun.class))).thenAnswer(inv -> {
            holder[0] = inv.getArgument(0);
            holder[0].setId(7L);
            return holder[0];
        });
        // 模拟已有 1 条事件（seq=1）
        when(eventRepo.findMaxSeqByRunId(7L)).thenReturn(1);

        AgentRun paused = service.pauseForApproval(7L, "ap-xyz", "write_file");
        assertEquals(RunState.WAITING_APPROVAL, paused.getState());

        AgentRun resumed = service.resumeAfterApproval(7L, "APPROVE", "USER", null);
        assertEquals(RunState.RUNNING, resumed.getState());

        // 事件计数：pauseForApproval 内部写 APPROVAL_REQUESTED(seq=2) + STATE_CHANGED(seq=3)；
        // resumeAfterApproval 写 APPROVAL_RESOLVED(seq=4) + STATE_CHANGED(seq=5) → 4 条
        ArgumentCaptor<AgentRunEvent> cap = ArgumentCaptor.forClass(AgentRunEvent.class);
        verify(eventRepo, times(4)).save(cap.capture());
        List<AgentRunEvent> saved = cap.getAllValues();
        assertEquals(2, saved.get(0).getSeq());
        assertEquals(EventType.APPROVAL_REQUESTED, saved.get(0).getEventType());
        assertEquals(EventType.STATE_CHANGED, saved.get(1).getEventType());
        assertEquals(EventType.APPROVAL_RESOLVED, saved.get(2).getEventType());
        assertEquals(EventType.STATE_CHANGED, saved.get(3).getEventType());
    }

    @Test
    void 决策询问路径_WAITING_USER_INPUT_回答后回到RUNNING() {
        AgentRun[] holder = new AgentRun[]{ run(8L, RunState.RUNNING) };
        when(runRepo.findById(8L)).thenAnswer(inv -> Optional.of(holder[0]));
        when(runRepo.save(any(AgentRun.class))).thenAnswer(inv -> {
            holder[0] = inv.getArgument(0);
            holder[0].setId(8L);
            return holder[0];
        });
        when(eventRepo.findMaxSeqByRunId(8L)).thenReturn(1);

        AgentRun paused = service.pauseForUserInput(8L, "scope", "选 A 还是 B？", "改动范围",
                List.of(Map.of("label", "A")), false);
        assertEquals(RunState.WAITING_USER_INPUT, paused.getState());

        AgentRun resumed = service.resumeAfterUserInput(8L, "scope", List.of("A"), null);
        assertEquals(RunState.RUNNING, resumed.getState());

        // pause 写 USER_QUESTION + STATE_CHANGED；resume 写 USER_ANSWERED + STATE_CHANGED → 4 条
        ArgumentCaptor<AgentRunEvent> cap = ArgumentCaptor.forClass(AgentRunEvent.class);
        verify(eventRepo, times(4)).save(cap.capture());
        List<AgentRunEvent> saved = cap.getAllValues();
        assertEquals(EventType.USER_QUESTION, saved.get(0).getEventType());
        assertTrue(saved.get(0).getPayload().contains("\"questionId\":\"scope\""), saved.get(0).getPayload());
        assertEquals(EventType.STATE_CHANGED, saved.get(1).getEventType());
        assertEquals(EventType.USER_ANSWERED, saved.get(2).getEventType());
        assertEquals(EventType.STATE_CHANGED, saved.get(3).getEventType());
    }

    @Test
    void 询问超时把Run拉回RUNNING并记录abandoned() {
        AgentRun[] holder = new AgentRun[]{ run(18L, RunState.WAITING_USER_INPUT) };
        when(runRepo.findById(18L)).thenAnswer(inv -> Optional.of(holder[0]));
        when(runRepo.save(any(AgentRun.class))).thenAnswer(inv -> {
            holder[0] = inv.getArgument(0);
            holder[0].setId(18L);
            return holder[0];
        });
        when(eventRepo.findMaxSeqByRunId(18L)).thenReturn(0);

        service.abandonUserQuestion(18L, "scope", "USER_INPUT_TIMEOUT");

        assertEquals(RunState.RUNNING, holder[0].getState(), "超时后不能永久停在 WAITING_USER_INPUT");
        ArgumentCaptor<AgentRunEvent> cap = ArgumentCaptor.forClass(AgentRunEvent.class);
        verify(eventRepo, times(2)).save(cap.capture());
        assertEquals(EventType.USER_ANSWERED, cap.getAllValues().get(0).getEventType());
        String payload = cap.getAllValues().get(0).getPayload();
        assertTrue(payload.contains("\"abandoned\":true"), payload);
        assertTrue(payload.contains("USER_INPUT_TIMEOUT"), payload);
        assertEquals(EventType.STATE_CHANGED, cap.getAllValues().get(1).getEventType());
    }

    @Test
    void 已不在等待状态时abandon不覆盖状态() {
        AgentRun resumed = run(19L, RunState.RUNNING);
        when(runRepo.findById(19L)).thenReturn(Optional.of(resumed));

        service.abandonUserQuestion(19L, "scope", "USER_INPUT_TIMEOUT");

        assertEquals(RunState.RUNNING, resumed.getState());
        verify(eventRepo, never()).save(any());
        verify(runRepo, never()).save(any());
    }

    @Test
    void 决策询问的合法迁移边界() {
        // 进入：只能从 RUNNING
        assertTrue(AgentRunService.transitionAllowed(RunState.RUNNING, RunState.WAITING_USER_INPUT));
        assertFalse(AgentRunService.transitionAllowed(RunState.QUEUED, RunState.WAITING_USER_INPUT));
        assertFalse(AgentRunService.transitionAllowed(RunState.WAITING_APPROVAL, RunState.WAITING_USER_INPUT));
        // 退出：RUNNING / CANCELLED / FAILED，不能直接成功
        assertTrue(AgentRunService.transitionAllowed(RunState.WAITING_USER_INPUT, RunState.RUNNING));
        assertTrue(AgentRunService.transitionAllowed(RunState.WAITING_USER_INPUT, RunState.CANCELLED));
        assertTrue(AgentRunService.transitionAllowed(RunState.WAITING_USER_INPUT, RunState.FAILED));
        assertFalse(AgentRunService.transitionAllowed(RunState.WAITING_USER_INPUT, RunState.SUCCEEDED));
    }

    @Test
    void 重启把等待用户输入的Run一并终止为FAILED() {
        AgentRun waiting = run(17L, RunState.WAITING_USER_INPUT);
        when(runRepo.findByStateIn(argThat((List<RunState> states) -> states != null
                && states.contains(RunState.WAITING_USER_INPUT)))).thenReturn(List.of(waiting));

        service.recoverAfterRestart();

        assertEquals(RunState.FAILED, waiting.getState(), "等待用户输入的 Run 重启后无法恢复执行");
        assertEquals("PROCESS_RESTARTED", waiting.getErrorCode());
    }

    @Test
    void 非法迁移抛IllegalStateException() {        AgentRun[] holder = new AgentRun[]{ run(9L, RunState.SUCCEEDED) };
        when(runRepo.findById(9L)).thenAnswer(inv -> Optional.of(holder[0]));

        IllegalStateException ex = assertThrows(IllegalStateException.class,
                () -> service.start(9L));
        assertTrue(ex.getMessage().contains("非法状态迁移"));
    }

    // ------------------------------------------------------------------
    // R7b：显式续跑
    // ------------------------------------------------------------------

    @Test
    void 只有重启中断且带断点的Run允许续跑() {
        AgentRun resumable = run(21L, RunState.FAILED);
        resumable.setErrorCode("PROCESS_RESTARTED");
        resumable.setCheckpointJson("{\"round\":2}");
        assertTrue(AgentRunService.isResumable(resumable));

        AgentRun normalFailure = run(22L, RunState.FAILED);
        normalFailure.setErrorCode("AGENT_EXECUTION_FAILED");
        normalFailure.setCheckpointJson("{\"round\":2}");
        assertFalse(AgentRunService.isResumable(normalFailure), "普通失败保持终态，不能借断点复活");

        AgentRun noCheckpoint = run(23L, RunState.FAILED);
        noCheckpoint.setErrorCode("PROCESS_RESTARTED");
        assertFalse(AgentRunService.isResumable(noCheckpoint));

        AgentRun waiting = run(24L, RunState.WAITING_APPROVAL);
        waiting.setCheckpointJson("{\"round\":1}");
        assertFalse(AgentRunService.isResumable(waiting));
    }

    @Test
    void 续跑把重启中断的Run拉回RUNNING并清掉错误码() {
        AgentRun[] holder = new AgentRun[]{ run(31L, RunState.FAILED) };
        holder[0].setErrorCode("PROCESS_RESTARTED");
        holder[0].setErrorMessage("应用重启，原执行线程已终止");
        holder[0].setEndTime(LocalDateTime.now());
        holder[0].setCheckpointJson("{\"round\":2}");
        when(runRepo.findById(31L)).thenAnswer(inv -> Optional.of(holder[0]));
        when(runRepo.save(any(AgentRun.class))).thenAnswer(inv -> {
            holder[0] = inv.getArgument(0);
            return holder[0];
        });

        AgentRun resumed = service.resumeInterrupted(31L);

        assertEquals(RunState.RUNNING, resumed.getState());
        assertNull(resumed.getErrorCode());
        assertNull(resumed.getErrorMessage());
        assertNull(resumed.getEndTime());
        assertNotNull(holder[0].getStartTime());

        ArgumentCaptor<AgentRunEvent> captor = ArgumentCaptor.forClass(AgentRunEvent.class);
        verify(eventRepo).save(captor.capture());
        assertEquals(EventType.STATE_CHANGED, captor.getValue().getEventType());
        assertTrue(captor.getValue().getPayload().contains("\"resumed\":true"));
        assertTrue(captor.getValue().getPayload().contains("FAILED"));
    }

    @Test
    void 普通失败或没有断点时拒绝续跑() {
        AgentRun normalFailure = run(32L, RunState.FAILED);
        normalFailure.setErrorCode("AGENT_EXECUTION_FAILED");
        normalFailure.setCheckpointJson("{\"round\":2}");
        when(runRepo.findById(32L)).thenReturn(Optional.of(normalFailure));

        assertThrows(IllegalStateException.class, () -> service.resumeInterrupted(32L));
        assertEquals(RunState.FAILED, normalFailure.getState());
        verify(runRepo, never()).save(any());

        AgentRun noCheckpoint = run(33L, RunState.FAILED);
        noCheckpoint.setErrorCode("PROCESS_RESTARTED");
        when(runRepo.findById(33L)).thenReturn(Optional.of(noCheckpoint));
        assertThrows(IllegalStateException.class, () -> service.resumeInterrupted(33L));
    }

    @Test
    void 幂等命中返回已存在的run() {
        AgentRun existing = run(100L, RunState.RUNNING);
        when(runRepo.findByUserIdAndClientRequestId(1L, "req-abc")).thenReturn(Optional.of(existing));

        AgentRunService.CreateResult result = service.create(1L, 10L, 20L, "req-abc", "{\"prompt\":\"repeat\"}");

        assertFalse(result.created());
        assertEquals(100L, result.run().getId());
        verify(runRepo, never()).save(any()); // 不应新建
        verify(eventRepo, never()).save(any()); // 不应写事件
    }

    @Test
    void cancel和fail都写终态时间戳和对应事件() {
        // fail
        AgentRun[] holder1 = new AgentRun[]{ run(11L, RunState.RUNNING) };
        when(runRepo.findById(11L)).thenAnswer(inv -> Optional.of(holder1[0]));
        when(runRepo.save(any(AgentRun.class))).thenAnswer(inv -> {
            holder1[0] = inv.getArgument(0);
            holder1[0].setId(11L);
            return holder1[0];
        });
        AgentRun failed = service.fail(11L, "ELECTRON_MAIN_START_FAILED", "sidecar jar missing");
        assertEquals(RunState.FAILED, failed.getState());
        assertEquals("ELECTRON_MAIN_START_FAILED", failed.getErrorCode());
        assertNotNull(failed.getEndTime());

        // cancel
        AgentRun[] holder2 = new AgentRun[]{ run(12L, RunState.WAITING_APPROVAL) };
        when(runRepo.findById(12L)).thenAnswer(inv -> Optional.of(holder2[0]));
        when(runRepo.save(any(AgentRun.class))).thenAnswer(inv -> {
            holder2[0] = inv.getArgument(0);
            holder2[0].setId(12L);
            return holder2[0];
        });
        AgentRun cancelled = service.cancel(12L, "user stopped");
        assertEquals(RunState.CANCELLED, cancelled.getState());
        assertNotNull(cancelled.getEndTime());

        // cancel 必须额外写一条 CANCELED 事件
        ArgumentCaptor<AgentRunEvent> cap = ArgumentCaptor.forClass(AgentRunEvent.class);
        verify(eventRepo, atLeastOnce()).save(cap.capture());
        assertTrue(cap.getAllValues().stream()
                .anyMatch(e -> e.getEventType() == EventType.CANCELED));
    }

    @Test
    void createSubtask建立父子关系并使用稳定幂等键() {
        when(runRepo.findByParentRunIdAndDelegationId(88L, "del-1:sub-a"))
                .thenReturn(Optional.empty());
        when(runRepo.save(any(AgentRun.class))).thenAnswer(inv -> {
            AgentRun toSave = inv.getArgument(0);
            toSave.setId(42L);
            return toSave;
        });

        AgentRunService.CreateResult result = service.createSubtask(88L, 1L, 2L, 3L,
                "del-1:sub-a", "{\"subtaskId\":\"sub-a\"}");

        assertTrue(result.created());
        assertEquals(42L, result.run().getId());

        ArgumentCaptor<AgentRun> cap = ArgumentCaptor.forClass(AgentRun.class);
        verify(runRepo).save(cap.capture());
        AgentRun created = cap.getValue();
        assertEquals(88L, created.getParentRunId());
        assertEquals("del-1:sub-a", created.getDelegationId());
        assertEquals("subtask:88:del-1:sub-a", created.getClientRequestId());
        assertEquals(RunState.QUEUED, created.getState());
        assertEquals(1L, created.getUserId());
        assertEquals(2L, created.getSessionId());
        assertEquals(3L, created.getProjectId());

        ArgumentCaptor<AgentRunEvent> events = ArgumentCaptor.forClass(AgentRunEvent.class);
        verify(eventRepo).save(events.capture());
        assertEquals(EventType.STATE_CHANGED, events.getValue().getEventType());
    }

    @Test
    void createSubtask幂等命中直接复用已有子Run() {
        AgentRun existing = run(41L, RunState.SUCCEEDED);
        when(runRepo.findByParentRunIdAndDelegationId(88L, "del-1:sub-a"))
                .thenReturn(Optional.of(existing));

        AgentRunService.CreateResult result = service.createSubtask(88L, 1L, 2L, 3L,
                "del-1:sub-a", "{\"subtaskId\":\"sub-a\"}");

        assertFalse(result.created());
        assertEquals(41L, result.run().getId());
        verify(runRepo, never()).save(any(AgentRun.class));
        verify(eventRepo, never()).save(any(AgentRunEvent.class));
    }

    @Test
    void 续跑用量包含尚未汇总进父Run的child用量() {
        AgentRun parent = run(88L, RunState.FAILED);
        parent.setTotalTokens(70);
        AgentRun completedChild = run(89L, RunState.SUCCEEDED);
        completedChild.setPromptTokens(15);
        completedChild.setCompletionTokens(5);
        AgentRun interruptedChild = run(90L, RunState.FAILED);
        interruptedChild.setPromptTokens(10);
        interruptedChild.setCompletionTokens(5);
        when(runRepo.findById(88L)).thenReturn(Optional.of(parent));
        when(runRepo.findByParentRunIdOrderByIdAsc(88L))
                .thenReturn(List.of(completedChild, interruptedChild));

        assertEquals(85, service.resumeTokenUsage(88L, 50),
                "恢复值 = 父自身快照 50 + 已完成 child 20 + 中断 child 15");
    }

    @Test
    void 续跑用量不会把父汇总与child重复相加() {
        AgentRun parent = run(88L, RunState.FAILED);
        parent.setTotalTokens(100);
        AgentRun child = run(89L, RunState.SUCCEEDED);
        child.setPromptTokens(20);
        child.setCompletionTokens(10);
        when(runRepo.findById(88L)).thenReturn(Optional.of(parent));
        when(runRepo.findByParentRunIdOrderByIdAsc(88L)).thenReturn(List.of(child));

        assertEquals(100, service.resumeTokenUsage(88L, 50),
                "父汇总更新时直接取父汇总，不能再加一次 child");
    }

    // ------------------------------------------------------------------
    // R8b：会话任务态来源
    // ------------------------------------------------------------------

    @Test
    void 任务态优先取最近一条非空计划及其运行状态() {
        AgentRun newest = run(10L, RunState.RUNNING);
        AgentRun planned = run(9L, RunState.CANCELLED);
        planned.setStopReason("USER_STOP");
        planned.setPlanJson("[{\"title\":\"读取项目\",\"status\":\"completed\"}]");
        AgentRun older = run(8L, RunState.SUCCEEDED);
        when(runRepo.findByUserIdAndParentRunIdIsNullAndSessionIdOrderByCreateTimeDescIdDesc(1L, 3L))
                .thenReturn(List.of(newest, planned, older));
        when(runRepo.findById(10L)).thenReturn(Optional.of(newest));
        when(runRepo.findById(9L)).thenReturn(Optional.of(planned));

        AgentRunService.SessionTaskSnapshot snapshot = service.latestSessionTask(1L, 3L).orElseThrow();

        assertEquals("CANCELLED", snapshot.state());
        assertEquals("USER_STOP", snapshot.stopReason());
        assertEquals(1, snapshot.plan().size());
        assertEquals("读取项目", snapshot.plan().get(0).title());
    }

    @Test
    void 无计划且最近终态已停止时返回未完成任务态() {
        AgentRun running = run(20L, RunState.RUNNING);
        AgentRun cancelled = run(19L, RunState.CANCELLED);
        cancelled.setStopReason("USER_STOP");
        when(runRepo.findByUserIdAndParentRunIdIsNullAndSessionIdOrderByCreateTimeDescIdDesc(1L, 3L))
                .thenReturn(List.of(running, cancelled));
        when(runRepo.findById(20L)).thenReturn(Optional.of(running));
        when(runRepo.findById(19L)).thenReturn(Optional.of(cancelled));

        AgentRunService.SessionTaskSnapshot snapshot = service.latestSessionTask(1L, 3L).orElseThrow();

        assertEquals("CANCELLED", snapshot.state());
        assertTrue(snapshot.plan().isEmpty());
    }

    @Test
    void 无计划且最近终态成功时不注入任务态() {
        AgentRun success = run(30L, RunState.SUCCEEDED);
        when(runRepo.findByUserIdAndParentRunIdIsNullAndSessionIdOrderByCreateTimeDescIdDesc(1L, 3L))
                .thenReturn(List.of(success));
        when(runRepo.findById(30L)).thenReturn(Optional.of(success));

        assertTrue(service.latestSessionTask(1L, 3L).isEmpty());
    }

    @Test
    void 清除游标后旧任务态不再返回() {
        AgentRun cancelled = run(19L, RunState.CANCELLED);
        cancelled.setStopReason("USER_STOP");
        when(runRepo.findByUserIdAndParentRunIdIsNullAndSessionIdOrderByCreateTimeDescIdDesc(1L, 3L))
                .thenReturn(List.of(cancelled));
        when(sessionRepo.findById(3L)).thenReturn(Optional.of(session(19L)));

        assertTrue(service.latestSessionTask(1L, 3L).isEmpty(),
                "id <= 清除游标的历史 Run 不能再影响新话题");
    }

    @Test
    void 清除游标之后的新Run恢复任务态() {
        AgentRun planned = run(21L, RunState.RUNNING);
        planned.setPlanJson("[{\"title\":\"新任务\",\"status\":\"in_progress\"}]");
        when(runRepo.findByUserIdAndParentRunIdIsNullAndSessionIdOrderByCreateTimeDescIdDesc(1L, 3L))
                .thenReturn(List.of(planned));
        when(runRepo.findById(21L)).thenReturn(Optional.of(planned));
        when(sessionRepo.findById(3L)).thenReturn(Optional.of(session(19L)));

        AgentRunService.SessionTaskSnapshot snapshot = service.latestSessionTask(1L, 3L).orElseThrow();

        assertEquals("RUNNING", snapshot.state());
        assertEquals(1, snapshot.plan().size());
    }

    @Test
    void 清除任务态把游标推进到最新Run() {
        AgentRun latest = run(40L, RunState.CANCELLED);
        when(runRepo.findByUserIdAndParentRunIdIsNullAndSessionIdOrderByCreateTimeDescIdDesc(1L, 3L))
                .thenReturn(List.of(latest));
        ChatSession session = session(null);
        when(sessionRepo.findById(3L)).thenReturn(Optional.of(session));

        service.clearSessionTaskState(1L, 3L);

        assertEquals(40L, session.getTaskStateClearedRunId());
        verify(sessionRepo).save(session);
    }

    @Test
    void 清除不属于自己的会话任务态会报错() {
        when(sessionRepo.findById(3L)).thenReturn(Optional.empty());

        assertThrows(IllegalArgumentException.class,
                () -> service.clearSessionTaskState(1L, 3L));
    }

    private ChatSession session(Long clearedRunId) {
        ChatSession session = new ChatSession();
        session.setId(3L);
        session.setUserId(1L);
        session.setTaskStateClearedRunId(clearedRunId);
        return session;
    }
}
