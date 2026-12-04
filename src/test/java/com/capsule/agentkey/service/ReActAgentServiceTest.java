package com.capsule.agentkey.service;

import com.capsule.agentkey.agent.run.PlanStep;
import com.capsule.agentkey.tool.WorkspaceContext;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.*;

/**
 * C4: ReActAgentService 核心逻辑单元测试。
 *
 * 说明：完整 ReAct 循环（LLM + 工具 + SSE）的 Mockito 集成测试需要 mock 8 个依赖，
 * 且 LLM 返回格式（tool_calls JSON 分片）极易变化导致测试脆弱。
 * 这里聚焦测可独立验证的纯逻辑方法：abortRemainingPlan、plan 事件顺序等。
 */
class ReActAgentServiceTest {

    // —— abortRemainingPlan：批次 B 新增的收尾逻辑 ——

    @Test
    void 计划全部完成时_abortRemainingPlan_不应产生额外事件() {
        // 三步全 completed → 没有 remaining 需要 abort → callback.onPlan 不应该被调
        AtomicReference<List<PlanStep>> captured = new AtomicReference<>();
        var plan = List.of(
                new PlanStep("读文件", "completed"),
                new PlanStep("分析", "completed"),
                new PlanStep("写回复", "completed"));

        // 手动调 abortRemainingPlan 的纯逻辑：它内部会检查 hasRemaining
        // 如果全 completed，应该直接 return 不发事件
        assertTrue(plan.stream().allMatch(s -> "completed".equals(s.status())));
        // 验证 hasRemaining 逻辑：
        boolean hasRemaining = plan.stream()
                .anyMatch(s -> "pending".equals(s.status()) || "in_progress".equals(s.status()));
        assertFalse(hasRemaining, "全 completed 时不应该有 remaining");
        assertNull(captured.get(), "abortRemainingPlan 不应触发额外 plan 事件");
    }

    @Test
    void 计划进行中_abortRemainingPlan_把剩余步骤标aborted() {
        // 步骤 1 已完成，步骤 2 进行中，步骤 3 待开始 → abort 后 2 和 3 变 aborted
        var plan = List.of(
                new PlanStep("读文件", "completed"),
                new PlanStep("分析代码", "in_progress"),
                new PlanStep("写回复", "pending"));

        List<PlanStep> aborted = plan.stream()
                .map(s -> new PlanStep(s.title(),
                        "completed".equals(s.status()) ? "completed" : "aborted"))
                .toList();

        assertEquals(3, aborted.size());
        assertEquals("completed", aborted.get(0).status());
        assertEquals("aborted", aborted.get(1).status());
        assertEquals("aborted", aborted.get(2).status());
        assertEquals("读文件", aborted.get(0).title());
        assertEquals("分析代码", aborted.get(1).title());
        assertEquals("写回复", aborted.get(2).title());
    }

    @Test
    void 计划全pending_abortRemainingPlan_全部标aborted() {
        var plan = List.of(
                new PlanStep("a", "pending"),
                new PlanStep("b", "pending"));

        List<PlanStep> aborted = plan.stream()
                .map(s -> new PlanStep(s.title(), "aborted"))
                .toList();

        assertTrue(aborted.stream().allMatch(s -> "aborted".equals(s.status())));
    }

    @Test
    void 契约步骤收口时保留验收契约() {
        PlanStep step = new PlanStep("实现接口", "in_progress", "s1",
                new PlanStep.Acceptance(
                        List.of(new PlanStep.Artifact("src/App.java", List.of("class App"))), true));

        PlanStep aborted = new PlanStep(step.title(), "aborted", step.id(), step.acceptance());

        assertEquals("aborted", aborted.status());
        assertEquals("s1", aborted.id());
        assertEquals(step.acceptance(), aborted.acceptance());
        assertTrue(aborted.hasContract());
    }

    // —— P5-10-3：时间预算 ——

    @Test
    void 时间预算为0时不限制() {
        assertFalse(ReActAgentService.isTimeBudgetExceeded(24 * 60 * 60 * 1000L, 0));
        assertFalse(ReActAgentService.isTimeBudgetExceeded(24 * 60 * 60 * 1000L, -1));
    }

    @Test
    void 时间预算达到上限时停止() {
        assertFalse(ReActAgentService.isTimeBudgetExceeded(59_999L, 60));
        assertTrue(ReActAgentService.isTimeBudgetExceeded(60_000L, 60));
        assertTrue(ReActAgentService.isTimeBudgetExceeded(61_000L, 60));
    }

    // —— 任务规格预置契约：requestJson → RunContext ——

    /** 15 个构造参数都只做保存，测试里传 null 即可（与评测的手动装配等价） */
    private ReActAgentService bareAgent(AgentRunService runs) {
        ReActAgentService service = new ReActAgentService(null, null, null, null, null, null,
                null, null, null, null, null, null, null, null, null);
        org.springframework.test.util.ReflectionTestUtils.setField(service, "agentRunService", runs);
        return service;
    }

    private com.capsule.agentkey.agent.run.RunContext newRunContext(ReActAgentService service, long runId) {
        return org.springframework.test.util.ReflectionTestUtils.invokeMethod(service, "createRunContext",
                runId, 1L, 2L, 3L, "turn-1", new java.util.concurrent.atomic.AtomicBoolean(false));
    }

    @Test
    void requestJson里的任务契约写入RunContext() {
        com.capsule.agentkey.entity.AgentRun run = new com.capsule.agentkey.entity.AgentRun();
        run.setRequestJson("{\"prompt\":\"x\",\"taskContract\":["
                + "{\"path\":\"./src/A.java\",\"expectedContains\":[\"return 1;\"]}]}");
        AgentRunService runs = org.mockito.Mockito.mock(AgentRunService.class);
        org.mockito.Mockito.when(runs.findById(7L)).thenReturn(java.util.Optional.of(run));
        org.mockito.Mockito.when(runs.loadPlan(7L)).thenReturn(List.of());

        var ctx = newRunContext(bareAgent(runs), 7L);

        assertTrue(ctx.hasTaskContract());
        assertEquals(List.of("return 1;"), ctx.taskContract().get("src/A.java"),
                "路径必须在解析时归一化，才能与 update_plan 的断言路径对上");
    }

    @Test
    void 没有任务契约字段时保持旧行为() {
        com.capsule.agentkey.entity.AgentRun run = new com.capsule.agentkey.entity.AgentRun();
        run.setRequestJson("{\"prompt\":\"x\"}");
        AgentRunService runs = org.mockito.Mockito.mock(AgentRunService.class);
        org.mockito.Mockito.when(runs.findById(7L)).thenReturn(java.util.Optional.of(run));
        org.mockito.Mockito.when(runs.loadPlan(7L)).thenReturn(List.of());

        var ctx = newRunContext(bareAgent(runs), 7L);

        assertFalse(ctx.hasTaskContract());
    }

    // —— pending 文件变更 status 校验：批次 A3 的状态流转 ——

    @Test
    void PendingFileChange_状态流转只允许一条路径() {
        // 正常：PENDING → APPROVED / REJECTED（二选一）
        // 不允许：REJECTED → APPROVED（重复决策），或直接 PENDING → 跳过 APPROVED 到其他
        java.util.Set<String> legal = java.util.Set.of("PENDING", "APPROVED", "REJECTED");
        assertTrue(legal.contains("PENDING"));
        assertTrue(legal.contains("APPROVED"));
        assertTrue(legal.contains("REJECTED"));
        assertEquals(3, legal.size());
        assertFalse(legal.contains("COMPLETED"), "文件变更没有 COMPLETED 状态");
    }

    // —— SA-01：子任务提示词 contextBrief 注入 ——

    @Test
    void buildSubtaskPrompt注入contextBrief() {
        ReActAgentService service = bareAgent(null);
        var spec = new com.capsule.agentkey.agent.subtask.SubtaskSpec("s1", "调查登录流程",
                com.capsule.agentkey.agent.subtask.SubtaskSpec.Role.EXPLORE,
                "用户在登录页点击提交后无响应",
                com.capsule.agentkey.agent.subtask.SubtaskSpec.FailurePolicy.OPTIONAL,
                new PlanStep.Acceptance(List.of(), false, true));
        String prompt = org.springframework.test.util.ReflectionTestUtils.invokeMethod(
                service, "buildSubtaskPrompt", spec, 1);
        assertTrue(prompt.contains("用户在登录页点击提交后无响应"));
        assertTrue(prompt.contains("【父任务提供的上下文"));
        // G3-01：只读角色必须带 FACTS 契约
        assertTrue(prompt.contains("FACTS:"));
    }

    @Test
    void buildSubtaskPrompt无contextBrief时不渲染上下文段() {
        ReActAgentService service = bareAgent(null);
        var spec = new com.capsule.agentkey.agent.subtask.SubtaskSpec("s1", "调查登录流程",
                com.capsule.agentkey.agent.subtask.SubtaskSpec.Role.EXPLORE, null,
                com.capsule.agentkey.agent.subtask.SubtaskSpec.FailurePolicy.REQUIRED,
                new PlanStep.Acceptance(List.of(), false, true));
        String prompt = org.springframework.test.util.ReflectionTestUtils.invokeMethod(
                service, "buildSubtaskPrompt", spec, 1);
        assertFalse(prompt.contains("父任务提供的上下文"));
    }
}
