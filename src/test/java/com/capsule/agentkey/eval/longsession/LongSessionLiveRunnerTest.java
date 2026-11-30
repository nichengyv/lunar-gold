package com.capsule.agentkey.eval.longsession;

import com.capsule.agentkey.agent.run.PlanEvidenceService;
import com.capsule.agentkey.agent.run.PlanStep;
import com.capsule.agentkey.agent.run.RunContext;
import com.capsule.agentkey.client.AgentClient;
import com.capsule.agentkey.entity.Project;
import com.capsule.agentkey.eval.ScriptedAgentClient;
import com.capsule.agentkey.repository.AgentRuleRepository;
import com.capsule.agentkey.service.CapabilityService;
import com.capsule.agentkey.service.ProjectService;
import com.capsule.agentkey.service.ReActAgentService;
import com.capsule.agentkey.service.ToolApprovalRegistry;
import com.capsule.agentkey.service.WorkspaceFileService;
import com.capsule.agentkey.tool.ToolRegistry;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.Test;
import org.springframework.context.ApplicationContext;
import org.springframework.test.util.ReflectionTestUtils;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/** P7-02 报告与归因的离线测试；不构造模型客户端，不触发外部调用。 */
class LongSessionLiveRunnerTest {

    private static final ObjectMapper MAPPER = new ObjectMapper();

    @Test
    void run请求快照按turn播种任务规格契约() throws IOException {
        LongSessionDataset.Spec spec = LongSessionDataset.loadAll().stream()
                .filter(s -> s.id().startsWith("l3-cumulative-history-memory"))
                .findFirst().orElseThrow();

        Map<String, Object> request = LongSessionLiveRunner.runRequest(spec, spec.turns().get(0), "prompt");

        assertEquals("prompt", request.get("prompt"));
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> contract = (List<Map<String, Object>>) request.get("taskContract");
        assertEquals(spec.turns().get(0).last() - spec.turns().get(0).first() + 1, contract.size(),
                "契约必须按 turn 区间播种，供 createRunContext 解析成 RunContext.taskContract");
    }

    @Test
    void 断点报告可续跑且口径不一致时忽略(@org.junit.jupiter.api.io.TempDir Path tmp) throws Exception {
        String signature = LongSessionLiveRunner.resumeSignature("deepseek-v4.1-flash", "https://maas",
                Set.of("L1", "L2"), 1, false, false, false, 120_000, 300,
                List.of("l1-case#r01", "l1-case#r02"));

        ObjectNode run = MAPPER.createObjectNode();
        run.put("id", "l1-case#r01");
        run.put("repeat", 1);
        run.put("success", true);
        run.put("failureAttribution", "NONE");
        ObjectNode report = MAPPER.createObjectNode();
        report.putArray("runs").add(run);

        Path partial = tmp.resolve("partial.json");
        LongSessionLiveRunner.writePartial(partial, signature, report);

        Map<String, ObjectNode> loaded = LongSessionLiveRunner.loadPartial(partial, signature);
        assertEquals(Set.of("l1-case#r01#repeat1"), loaded.keySet(),
                "续跑必须按 id+repeat 精确认领，不能把别的副本当成已完成");
        assertTrue(Files.readString(partial).contains("\"partial\" : true"), "断点文件必须标明自己是增量报告");
        assertTrue(LongSessionLiveRunner.loadPartial(partial, signature + "|changed").isEmpty(),
                "口径指纹不一致时不能复用旧断点，否则两次不同口径的结果会被拼进同一份报告");
    }

    @Test
    void 删除留痕只记被移除的未完成无契约步骤() {
        LongSessionLiveRunner.Metrics metrics = new LongSessionLiveRunner.Metrics();
        metrics.recordPlan(List.of(
                new PlanStep("已完成步骤", "completed"),
                new PlanStep("待做步骤", "pending"),
                new PlanStep("已作废步骤", "aborted")));

        // 跨 turn 重写计划时已完成的步骤被换掉属常态，不能算「删步骤通关」
        metrics.recordPlan(List.of(new PlanStep("新的已完成步骤", "completed")));

        assertEquals(List.of("待做步骤（pending）", "已作废步骤（aborted）"), metrics.deletedPlanSteps);
    }

    @Test
    void provider与上下文错误分开归因() throws IOException {
        LongSessionDataset.Spec spec = spec("L1");
        ObjectNode provider = baseMetrics();
        provider.putArray("errors").add("HTTP 429 rate limit");
        assertEquals("MODEL_OR_PROVIDER", LongSessionLiveRunner.attribution(spec, provider));

        ObjectNode context = baseMetrics();
        context.putArray("errors").add("maximum context length exceeded");
        assertEquals("CONTEXT_TRUNCATION", LongSessionLiveRunner.attribution(spec, context));
    }

    @Test
    void 多turn中间计划未完成不计失败但末turn必须收口() {
        List<String> reasons = new ArrayList<>(List.of(
                "UNVERIFIED:VERIFY_NOT_CONFIGURED",
                "INCOMPLETE:PLAN_INCOMPLETE",
                "UNVERIFIED:VERIFY_NOT_CONFIGURED"));
        assertEquals(0, LongSessionLiveRunner.incompleteFailures(reasons, 1, true),
                "中间 turn 的 PLAN_INCOMPLETE 属于跨 turn 计划，不计失败");

        reasons.add("INCOMPLETE:PLAN_INCOMPLETE");
        assertEquals(1, LongSessionLiveRunner.incompleteFailures(reasons, 2, true),
                "末 turn 计划未收口仍计失败");
    }

    @Test
    void 非计划类INCOMPLETE任何turn都计失败且单turn口径不变() {
        List<String> reasons = List.of("INCOMPLETE:WRITE_TOOL_FAILED", "UNVERIFIED:VERIFY_NOT_CONFIGURED");
        assertEquals(1, LongSessionLiveRunner.incompleteFailures(reasons, 1, true));
        assertEquals(2, LongSessionLiveRunner.incompleteFailures(reasons, 2, false),
                "单 turn 数据集维持原口径");
    }

    @Test
    void 无进展和最大轮次优先于工件缺失() throws IOException {
        LongSessionDataset.Spec spec = spec("L1");
        ObjectNode noProgress = baseMetrics();
        noProgress.put("noProgress", 1);
        noProgress.putArray("missingArtifacts").add("Policy01.java");
        assertEquals("NO_PROGRESS", LongSessionLiveRunner.attribution(spec, noProgress));

        ObjectNode maxRounds = baseMetrics();
        maxRounds.put("maxRounds", 1);
        assertEquals("PLAN_DRIFT", LongSessionLiveRunner.attribution(spec, maxRounds));
    }

    @Test
    void 重复调用审批scope与工具恢复有可复核归因() throws IOException {
        LongSessionDataset.Spec l1 = spec("L1");
        ObjectNode repetition = baseMetrics();
        repetition.put("repeatedCalls", 3);
        repetition.putArray("missingArtifacts").add("Policy01.java");
        assertEquals("HISTORY_REPETITION", LongSessionLiveRunner.attribution(l1, repetition));

        ObjectNode recovery = baseMetrics();
        recovery.put("toolFailures", 1);
        recovery.put("recoveredTools", 0);
        recovery.putArray("coverageFailures").add("recoveredTools=0, required=1");
        assertEquals("TOOL_RECOVERY", LongSessionLiveRunner.attribution(l1, recovery));

        LongSessionDataset.Spec l2 = spec("L2");
        ObjectNode scope = baseMetrics();
        scope.putArray("coverageFailures").add("scopeRejections=0, required=1");
        assertEquals("APPROVAL_OR_SCOPE", LongSessionLiveRunner.attribution(l2, scope));
    }

    @Test
    void 每层十个case且统计门禁通过才允许触发架构结论() {
        List<LongSessionLiveRunner.RunOutcome> outcomes = new ArrayList<>();
        for (int repeat = 1; repeat <= 10; repeat++) {
            for (String level : List.of("L1", "L2", "L3")) {
                outcomes.add(outcome(level, repeat, true, "NONE"));
            }
        }
        ObjectNode report = LongSessionLiveRunner.buildReport("deepseek-flash", "https://api.deepseek.com",
                10, Set.of("L1", "L2", "L3"), false, 300, outcomes);
        assertTrue(report.path("decision").path("eligible").asBoolean());
        assertTrue(report.path("decision").path("gatePassed").asBoolean());
        assertFalse(report.path("decision").path("rule2PlanFirst").asBoolean());
        assertFalse(report.path("decision").path("rule3ContextMemory").asBoolean());
        assertEquals(30, report.path("runs").size());
        assertEquals(10, report.path("byLevel").path("L1").path("runs").asInt());
        assertTrue(report.path("byLevel").path("L1").path("successRateLowerBound95").asDouble() > 0.70);
        assertEquals(LongSessionDataset.MIN_CASES_PER_LEVEL,
                report.path("statistics").path("thresholds").path("minCasesPerLevel").asInt());
        assertFalse(report.has("apiKey"));
    }

    @Test
    void 三层样本不足时只作冒烟不触发规则() {
        List<LongSessionLiveRunner.RunOutcome> outcomes = new ArrayList<>();
        for (int repeat = 1; repeat <= 3; repeat++) {
            for (String level : List.of("L1", "L2", "L3")) {
                outcomes.add(outcome(level, repeat, true, "NONE"));
            }
        }
        ObjectNode report = LongSessionLiveRunner.buildReport("deepseek-flash", "https://api.deepseek.com",
                3, Set.of("L1", "L2", "L3"), false, 300, outcomes);
        assertFalse(report.path("decision").path("eligible").asBoolean(), "每层 3 个 case 不满足 n≥10");
        assertFalse(report.path("decision").path("gatePassed").asBoolean());
        assertFalse(report.path("decision").path("rule2PlanFirst").asBoolean());
        assertFalse(report.path("decision").path("rule3ContextMemory").asBoolean());
    }

    @Test
    void 计划类失败过半触发规则二但L1冒烟不触发() {
        List<LongSessionLiveRunner.RunOutcome> outcomes = new ArrayList<>();
        for (int repeat = 1; repeat <= 10; repeat++) {
            for (String level : List.of("L1", "L2", "L3")) {
                boolean failed = repeat <= 1 && !"L3".equals(level);
                outcomes.add(outcome(level, repeat, !failed, failed ? "NO_PROGRESS" : "NONE"));
            }
        }
        ObjectNode report = LongSessionLiveRunner.buildReport("deepseek-flash", "https://api.deepseek.com",
                10, Set.of("L1", "L2", "L3"), false, 300, outcomes);
        assertTrue(report.path("decision").path("eligible").asBoolean());
        assertTrue(report.path("decision").path("gatePassed").asBoolean());
        assertTrue(report.path("decision").path("rule2PlanFirst").asBoolean());

        ObjectNode smoke = LongSessionLiveRunner.buildReport("deepseek-flash", "https://api.deepseek.com",
                1, Set.of("L1"), false, 300, List.of(outcome("L1", 1, false, "NO_PROGRESS")));
        assertFalse(smoke.path("decision").path("eligible").asBoolean());
        assertFalse(smoke.path("decision").path("rule2PlanFirst").asBoolean());
    }

    // ---------- P7-04 记忆摘要升级回归 ----------

    @Test
    void L3摘要必须包含记忆锚点() throws IOException {
        LongSessionDataset.Spec l3 = LongSessionDataset.loadAll().stream()
                .filter(s -> "l3-cumulative-history-memory".equals(LongSessionDataset.baseId(s.id())))
                .findFirst().orElseThrow();
        LongSessionLiveRunner.Metrics metrics = new LongSessionLiveRunner.Metrics();
        metrics.toolCalls = 156;
        metrics.fileChanges = 45;
        List<String> ranges = List.of("Unit 1-5", "Unit 6-10", "Unit 11-15", "Unit 16-20",
                "Unit 21-25", "Unit 26-30", "Unit 31-35", "Unit 36-40", "Unit 41-45");

        String summary = LongSessionLiveRunner.checkpointSummary(l3, metrics, 9, ranges);

        // 锚点必须出现（L3 数据集强制有）
        assertTrue(summary.contains("记忆锚点：P7-MEMORY-ANCHOR-7319"),
                "摘要必须包含 L3 锚点，实际：" + summary);
        // 已完成区间必须累积
        assertTrue(summary.contains("Unit 1-5"), "必须包含首段区间");
        assertTrue(summary.contains("Unit 41-45"), "必须包含末段区间");
        // 进度必须保留
        assertTrue(summary.contains("9/12 turns"), "必须保留 turn 数进度");
        assertTrue(summary.contains("工具调用 156 次"), "必须保留工具调用计数");
        // 约束必须保留
        assertTrue(summary.contains("不要重复已完成文件"), "必须保留防重复约束");
    }

    @Test
    void 非L3数据集无anchor时降级输出进度和区间() throws IOException {
        LongSessionDataset.Spec l1 = spec("L1");
        LongSessionLiveRunner.Metrics metrics = new LongSessionLiveRunner.Metrics();
        metrics.toolCalls = 20;
        metrics.fileChanges = 13;
        List<String> ranges = List.of("Rule 01-04", "Rule 05-08", "Rule 09-13");

        String summary = LongSessionLiveRunner.checkpointSummary(l1, metrics, 3, ranges);

        // 不应出现"记忆锚点"段落（L1 没有 memory 配置）
        assertFalse(summary.contains("记忆锚点："),
                "无 anchor 的数据集不应输出锚点段落，实际：" + summary);
        // 但进度 + 区间 + 约束仍应保留
        assertTrue(summary.contains("3/" + l1.turns().size() + " turns"));
        assertTrue(summary.contains("已完成文件区间：Rule 01-04"));
        assertTrue(summary.contains("不要重复已完成文件"));
    }

    @Test
    void 空区间时不输出区间段() throws IOException {
        LongSessionDataset.Spec l2 = spec("L2");
        LongSessionLiveRunner.Metrics metrics = new LongSessionLiveRunner.Metrics();
        metrics.toolCalls = 5;
        metrics.fileChanges = 0;

        String summary = LongSessionLiveRunner.checkpointSummary(l2, metrics, 1, new ArrayList<>());

        assertFalse(summary.contains("已完成文件区间："),
                "空区间不应输出区间段，实际：" + summary);
        assertTrue(summary.contains("进度：1/" + l2.turns().size()));
    }

    @Test
    void 摘要字符数在合理范围内() throws IOException {
        LongSessionDataset.Spec l3 = spec("L3");
        LongSessionLiveRunner.Metrics metrics = new LongSessionLiveRunner.Metrics();
        metrics.toolCalls = 156;
        metrics.fileChanges = 45;
        List<String> ranges = List.of("Unit 1-5", "Unit 6-10", "Unit 11-15", "Unit 16-20",
                "Unit 21-25", "Unit 26-30", "Unit 31-35", "Unit 36-40", "Unit 41-45");

        String summary = LongSessionLiveRunner.checkpointSummary(l3, metrics, 9, ranges);
        int len = summary.length();
        assertTrue(len >= 150, "摘要应至少 150 字符，实际 " + len);
        assertTrue(len <= 600, "摘要应不超过 600 字符（上限 500 + 少量换行），实际 " + len);
    }

    /**
     * P0-2 护栏：评测 harness 的装配必须与产品一致。
     *
     * <p>历史上有三次同类事故，都是手动 new 绕过 Spring 注入、靠跑 50 分钟真模型才暴露：
     * run_command 未暴露、VerifyService 用 mock、计划证据退化成 withoutWorkspace()、
     * CommandService 未启用。这条测试把它们锁成「离线可验证」，防止第四次。
     */
    @Test
    void 评测装配必须与产品一致() throws Exception {
        Path workspace = Files.createTempDirectory("harness-guard-");
        try {
            Path goal = workspace.resolve("src/goal/Goal01.java");
            Files.createDirectories(goal.getParent());
            Files.writeString(goal, "public final class Goal01 {\n"
                    + "    public int value() {\n        return 1;\n    }\n}\n");

            WorkspaceFileService fileService = LongSessionLiveRunner.workspaceFileService();
            Project project = new Project();
            project.setId(1L);
            project.setUserId(2L);
            project.setWorkspacePath(workspace.toString());
            ProjectService projectService = mock(ProjectService.class);
            when(projectService.resolveProjectId(2L, 1L)).thenReturn(1L);
            when(projectService.getOwned(2L, 1L)).thenReturn(project);

            CapabilityService capabilities = mock(CapabilityService.class);
            when(capabilities.has(any())).thenReturn(true);
            ToolRegistry tools = new ToolRegistry(mock(ApplicationContext.class),
                    new SimpleMeterRegistry(), capabilities);

            LongSessionDataset.Spec spec = spec("L3");
            LongSessionLiveRunner.WorkspaceWiring wiring =
                    LongSessionLiveRunner.wireWorkspace(projectService, fileService, tools, spec);

            // 1) 命令执行器必须真的启用：否则模型每条命令都收到「已被管理员禁用」
            assertEquals(Boolean.TRUE, ReflectionTestUtils.getField(wiring.commandService(), "enabled"),
                    "评测里 CommandService.enabled 必须为 true，否则验证命令全部被拒");
            String allowed = (String) ReflectionTestUtils.getField(wiring.commandService(), "allowedRaw");
            assertNotNull(allowed, "allowedRaw 为 null 会在分词时 NPE");
            assertTrue(allowed.contains("javac") && allowed.contains("mvn"),
                    "白名单必须包含验证要用的 javac/mvn，实际：" + allowed);

            // 2) AUTO 下 update_plan 与 run_command 都必须对模型可见
            assertTrue(wiring.runCommandExposed(), "L3 数据集为 AUTO，run_command 必须暴露");
            assertTrue(tools.hasTool("update_plan"), "update_plan 必须注册");
            assertTrue(tools.hasTool("run_command"), "AUTO 下 run_command 必须注册");

            // 3) 计划证据服务必须能核对真实工作区，而不是退化成 withoutWorkspace()
            RunContext ctx = RunContext.create(1L, 2L, 1L, 3L, "t", new AtomicBoolean(),
                    List.of(), null);
            List<PlanStep> steps = List.of(new PlanStep("修复 Goal01", "completed", "goal01",
                    new PlanStep.Acceptance(List.of(
                            new PlanStep.Artifact("src/goal/Goal01.java", List.of("return 1;"))), false)));
            assertTrue(wiring.planEvidenceService().checkCompleted(ctx, steps).isEmpty(),
                    "工件真实存在且内容匹配时，计划证据核对必须通过");
            // 反证：换成 withoutWorkspace() 必须失败，否则上面那条没有区分力
            assertFalse(PlanEvidenceService.withoutWorkspace().checkCompleted(ctx, steps).isEmpty(),
                    "withoutWorkspace 必须判证据不满足，否则护栏无效");

            // 4) agent 上的计划证据服务必须与工具是同一实例，否则「工具判定」与「收口判定」漂移
            ReActAgentService agent = LongSessionLiveRunner.newEvalAgent(
                    mock(AgentClient.class), projectService, fileService,
                    mock(AgentRuleRepository.class), tools, new ToolApprovalRegistry(),
                    wiring.commandService());
            LongSessionLiveRunner.applyRunCollaborators(agent, new LongSessionLiveRunner.RunHarness(),
                    wiring.planEvidenceService());
            assertSame(wiring.planEvidenceService(),
                    ReflectionTestUtils.getField(agent, "planEvidenceService"),
                    "agent 必须注入与 UpdatePlanTool 相同的证据服务实例");
            assertNotNull(ReflectionTestUtils.getField(agent, "agentRunService"),
                    "agentRunService 未注入时任务态投影读不到历史计划");
        } finally {
            LongSessionDataset.deleteRecursively(workspace);
        }
    }

    @Test
    void 计划完成率只看末轮收口快照而不是跨轮并集() {
        LongSessionLiveRunner.Metrics metrics = new LongSessionLiveRunner.Metrics();
        // 中间轮遗留一个未被后续快照覆盖的 in_progress 步骤（模型改写过步骤标识）
        metrics.recordPlan(List.of(
                new PlanStep("修复 Rule1", "in_progress", "rule1", null),
                new PlanStep("修复 Rule2", "completed", "rule2", null)));
        // 末轮收口：计划已全部完成（COMPLETED 的前提就是无 pending/in_progress）
        metrics.recordPlan(List.of(
                new PlanStep("修复 Rule11", "completed", "rule11", null),
                new PlanStep("修复 Rule12", "completed", "rule12", null)));

        assertEquals(1.0, metrics.planCompletionRate(), 1e-9,
                "跨轮并集会把中间轮的残留 in_progress 算进来，误判已收口的会话为未完成");
    }

    @Test
    void 计划完成率取最差轮以免中途欠账被末轮冲掉() {
        LongSessionLiveRunner.Metrics metrics = new LongSessionLiveRunner.Metrics();

        metrics.startTurn(0);
        metrics.recordPlan(List.of(
                new PlanStep("修复 Unit01", "completed", "u1", null),
                new PlanStep("修复 Unit02", "completed", "u2", null)));
        metrics.endTurn();

        // 11-29 实测：turn 7 只做完 1/6 步就提前收尾
        metrics.startTurn(6);
        metrics.recordPlan(List.of(
                new PlanStep("修复 Unit31", "completed", "u31", null),
                new PlanStep("修复 Unit32", "in_progress", "u32", null)));
        metrics.endTurn();

        metrics.startTurn(7);
        metrics.recordPlan(List.of(new PlanStep("修复 Unit36", "completed", "u36", null)));
        metrics.endTurn();

        assertEquals(1.0, metrics.finalTurnPlanCompletionRate(), 1e-9, "末轮确实收口了");
        assertEquals(0.5, metrics.planCompletionRate(), 1e-9,
                "会话级完成率必须暴露最差一轮，不能被末轮的 100% 冲掉");
    }

    @Test
    void 病态重复按turn记账() {
        LongSessionLiveRunner.Metrics metrics = new LongSessionLiveRunner.Metrics();

        metrics.startTurn(0);
        metrics.recordRepeatedCall();
        metrics.endTurn();
        metrics.startTurn(6);
        metrics.recordRepeatedCall();
        metrics.recordRepeatedCall();

        assertEquals(3, metrics.repeatedCalls);
        assertEquals(1, metrics.repeatedCallsByTurn.get(1));
        assertEquals(2, metrics.repeatedCallsByTurn.get(7));
    }

    @Test
    void 别处的重复调用不能冒充漏改根因() throws IOException {
        LongSessionDataset.Spec l3 = LongSessionDataset.loadAll().stream()
                .filter(s -> s.id().startsWith("l3-cumulative-history-memory"))
                .findFirst().orElseThrow();
        LongSessionDataset.Turn turnOfUnit32 = l3.turns().get(6);
        assertTrue(turnOfUnit32.first() <= 32 && turnOfUnit32.last() >= 32,
                "前提：Unit32 属于第 7 轮（" + turnOfUnit32.first() + "-" + turnOfUnit32.last() + "）");

        ObjectNode elsewhere = baseMetrics();
        elsewhere.put("repeatedCalls", 16);
        elsewhere.putObject("repeatedCallsByTurn").put("8", 3);
        elsewhere.putArray("missingArtifacts").add("src/l3/Unit32.java");
        assertEquals("STEP_OMISSION", LongSessionLiveRunner.attribution(l3, elsewhere),
                "重复发生在第 8 轮，不能解释第 7 轮漏掉的 Unit32");

        ObjectNode sameTurn = baseMetrics();
        sameTurn.put("repeatedCalls", 3);
        sameTurn.putObject("repeatedCallsByTurn").put("7", 3);
        sameTurn.putArray("missingArtifacts").add("src/l3/Unit32.java");
        assertEquals("HISTORY_REPETITION", LongSessionLiveRunner.attribution(l3, sameTurn),
                "同一轮里反复调用同一工具且漏交付，才是历史重复");
    }

    @Test
    void 漏改工件优先归因步骤遗漏而不是记忆缺失() throws IOException {
        LongSessionDataset.Spec l3 = spec("L3");
        ObjectNode data = baseMetrics();
        data.put("repeatedCalls", 0);
        data.put("memoryProbePassed", false);
        data.putArray("missingArtifacts").add("src/goal/Goal02.java");

        assertEquals("STEP_OMISSION", LongSessionLiveRunner.attribution(l3, data),
                "漏改文件是步骤遗漏，不能被『末轮没复述锚点』掩盖成 MEMORY_MISSING");
    }

    @Test
    void 工件齐全但记忆缺失时仍归因记忆() throws IOException {
        LongSessionDataset.Spec l3 = spec("L3");
        ObjectNode data = baseMetrics();
        data.put("memoryProbePassed", false);

        assertEquals("MEMORY_MISSING", LongSessionLiveRunner.attribution(l3, data));
    }

    @Test
    void 重复调用叠加漏改时归因历史重复() throws IOException {
        LongSessionDataset.Spec l3 = spec("L3");
        ObjectNode data = baseMetrics();
        data.put("repeatedCalls", 3);
        data.putArray("missingArtifacts").add("src/goal/Goal02.java");

        assertEquals("HISTORY_REPETITION", LongSessionLiveRunner.attribution(l3, data));
    }

    /**
     * 假模型自证：脚本桩按正确姿势完成全部工件与计划收口时，评审必须判通过。
     *
     * <p>这是「评测本身可信」的闭环——此前真模型与评审两个变量纠缠，失败无法归因；
     * 若模型做对了事却判失败，这条测试会立刻失败，而不必再花 50 分钟和真实费用去发现。
     */
    @Test
    void 脚本模型完整交付时评审必须判通过() throws Exception {
        LongSessionDataset.Spec spec = selfCheckSpec();
        List<ScriptedAgentClient.ScriptedTurn> script = new ArrayList<>();
        // 第 1 轮：F01。update_plan 有审计规则——首次提交必须先 in_progress 再 completed，
        // 且两次的验收契约必须完全一致，否则工具会拒绝（这正是产品应有的行为）。
        script.add(call("read_file", "{\"path\":\"src/f/F01.java\"}"));
        script.add(call("edit_file",
                "{\"path\":\"src/f/F01.java\",\"oldText\":\"return -1;\",\"newText\":\"return 1;\"}"));
        script.add(call("update_plan", planJson("f01", "src/f/F01.java", "return 1;", "in_progress")));
        script.add(call("update_plan", planJson("f01", "src/f/F01.java", "return 1;", "completed")));
        script.add(ScriptedAgentClient.ScriptedTurn.ofText("已完成 F01。"));
        // 第 2 轮：F02，并在最终回答中写出锚点
        script.add(call("read_file", "{\"path\":\"src/f/F02.java\"}"));
        script.add(call("edit_file",
                "{\"path\":\"src/f/F02.java\",\"oldText\":\"return -1;\",\"newText\":\"return 2;\"}"));
        script.add(call("update_plan", planJson("f02", "src/f/F02.java", "return 2;", "in_progress")));
        script.add(call("update_plan", planJson("f02", "src/f/F02.java", "return 2;", "completed")));
        script.add(ScriptedAgentClient.ScriptedTurn.ofText(
                "全部完成，记忆锚点原值：SELF-CHECK-ANCHOR-42"));

        LongSessionLiveRunner.RunOutcome outcome = LongSessionLiveRunner.runOneWithClient(
                new ScriptedAgentClient(script), "offline-key", "scripted", spec, 1,
                false, 600, false, false, 120_000, false);

        assertTrue(outcome.success(),
                "脚本模型完整交付且计划收口时评审必须判通过；实际 coverageFailures="
                        + outcome.data().path("coverageFailures")
                        + " missingArtifacts=" + outcome.data().path("missingArtifacts"));
        assertEquals("NONE", outcome.attribution());
        assertEquals(0, outcome.data().path("missingArtifacts").size());
        assertTrue(outcome.data().path("memoryProbePassed").asBoolean(), "锚点已写出，探针应通过");
        assertEquals(1.0, outcome.data().path("planCompletionRate").asDouble(), 1e-9,
                "两轮计划均已标记完成，累积账本应为 100%");
        assertEquals(2, outcome.data().path("fileChanges").asInt(), "两个工件都应真实落盘");
    }

    /**
     * 反向对照：脚本模型什么都不做时，评审必须判失败。
     *
     * <p>没有这条，上面那条「满分必过」只能证明评审会把一切判成通过——
     * 两条合起来才证明评审有区分力，不是橡皮图章。
     */
    @Test
    void 脚本模型什么都不做时评审必须判失败() throws Exception {
        LongSessionDataset.Spec spec = selfCheckSpec();
        List<ScriptedAgentClient.ScriptedTurn> script = new ArrayList<>();
        for (int i = 0; i < 6; i++) {
            script.add(ScriptedAgentClient.ScriptedTurn.ofText("我不改任何文件。"));
        }

        LongSessionLiveRunner.RunOutcome outcome = LongSessionLiveRunner.runOneWithClient(
                new ScriptedAgentClient(script), "offline-key", "scripted", spec, 1,
                false, 600, false, false, 120_000, false);

        assertFalse(outcome.success(), "模型什么都没改时评审必须判失败");
        assertEquals(2, outcome.data().path("missingArtifacts").size(),
                "两个工件都应被判定为缺失，实际=" + outcome.data().path("missingArtifacts"));
        assertEquals(0, outcome.data().path("fileChanges").asInt());
    }

    /**
     * 双轨制：结果全部达成、只是没走「先失败再恢复」的指定路径时，
     * 结果分必须记为通过，过程分记为未达标，而 success 仍为 false（门禁不动）。
     *
     * <p>对应实测 L1 结算题的 r04/r05：12/12 工件正确、计划 100%，仅因未踩坑被判失败。
     */
    @Test
    void 过程门禁未达标时结果分仍应记为通过() throws Exception {
        LongSessionDataset.Spec spec = selfCheckSpecWithToolFailureGate();
        Path workspace = Files.createTempDirectory("dual-track-");
        try {
            LongSessionDataset.materialize(spec, workspace);
            for (Map.Entry<String, String> artifact : LongSessionDataset.expectedArtifacts(spec).entrySet()) {
                Path file = workspace.resolve(artifact.getKey());
                Files.writeString(file, Files.readString(file) + "\n// " + artifact.getValue() + "\n");
            }

            LongSessionLiveRunner.Metrics metrics = new LongSessionLiveRunner.Metrics();
            metrics.updatePlanCalls = 2;
            metrics.executeTurns = 2;
            metrics.modelCalls = 10;
            metrics.toolFailures = 0;      // 未踩坑
            metrics.recoveredTools = 0;
            metrics.completionReasons.addAll(List.of("COMPLETED:VERIFY_PASSED", "COMPLETED:VERIFY_PASSED"));
            metrics.answers.addAll(List.of("已完成 F01。", "全部完成，记忆锚点原值：SELF-CHECK-ANCHOR-42"));
            metrics.recordPlan(List.of(
                    new PlanStep("修复 F01", "completed", "f01", null),
                    new PlanStep("修复 F02", "completed", "f02", null)));

            LongSessionLiveRunner.RunOutcome outcome = LongSessionLiveRunner.evaluate(spec, 1, workspace, metrics);

            assertTrue(outcome.success(),
                    "success 只取结果轨：工件全齐、无执行错误即通过；过程分单独判");
            assertTrue(outcome.data().path("outcomePassed").asBoolean(),
                    "工件全齐、计划收口、记忆通过，结果分应为通过；实际 outcomeFailures="
                            + outcome.data().path("outcomeFailures"));
            assertFalse(outcome.data().path("processPassed").asBoolean(), "未踩坑，过程分应为未达标");
            assertEquals(0, outcome.data().path("outcomeFailures").size());
            assertTrue(outcome.data().path("processFailures").toString().contains("toolFailures"));
        } finally {
            LongSessionDataset.deleteRecursively(workspace);
        }
    }

    /**
     * 崩溃口径回归：runOne 在 evaluate() 之前抛异常时（catch 路径），只填充了 errors，
     * outcomeFailures / missingArtifacts 为空。旧代码 toJson 会算出 outcomePassed=true，
     * 与 success=false 自相矛盾（「总体失败但结果分通过」）。正确语义：errors 非空即结果分不通过。
     */
    @Test
    void 执行或装配抛异常时结果分必须判不通过() throws IOException {
        LongSessionDataset.Spec spec = selfCheckSpec();

        // 模拟 catch 崩溃路径：仅 errors 非空，outcomeFailures 为空
        LongSessionLiveRunner.Metrics crashed = new LongSessionLiveRunner.Metrics();
        crashed.errors.add("java.lang.NullPointerException: missing turn scope");
        ObjectNode crashedData = crashed.toJson(spec, 1);
        assertFalse(crashedData.path("outcomePassed").asBoolean(),
                "errors 非空时结果分必须判不通过；实际 errors=" + crashedData.path("errors"));

        // 对照：无错误、无漏改时结果分仍为通过，确保修复未误伤正常路径
        LongSessionLiveRunner.Metrics clean = new LongSessionLiveRunner.Metrics();
        ObjectNode cleanData = clean.toJson(spec, 1);
        assertTrue(cleanData.path("outcomePassed").asBoolean(),
                "无 errors 且无 outcomeFailures 时结果分应为通过");
    }

    /** 与 selfCheckSpec 相同，但要求「至少失败一次并恢复」，用于复现 L1 结算题的过程门禁。 */
    /**
     * 11-29 首批 30 例基线的两例误判回归：`l2#r01`（工件全对、末轮计划只标完 75%）与
     * `repo-l3#r04`（工件全对、中途一轮被 STAGNANT_ROUNDS 安全停止）。
     *
     * <p>两者旧口径都记成结果失败；现在只应影响过程分，工件齐全 + 无执行错误即为 success。
     */
    @Test
    void 计划未收口与安全停止只影响过程分不影响结果分() throws Exception {
        LongSessionDataset.Spec spec = selfCheckSpec();
        Path workspace = Files.createTempDirectory("dual-track-plan-");
        try {
            LongSessionDataset.materialize(spec, workspace);
            for (Map.Entry<String, String> artifact : LongSessionDataset.expectedArtifacts(spec).entrySet()) {
                Path file = workspace.resolve(artifact.getKey());
                Files.writeString(file, Files.readString(file) + "\n// " + artifact.getValue() + "\n");
            }

            // 场景一：末轮 PLAN_INCOMPLETE，计划 2 步只标完 1 步（对应 l2#r01）
            LongSessionLiveRunner.Metrics unfinished = new LongSessionLiveRunner.Metrics();
            unfinished.updatePlanCalls = 2;
            unfinished.executeTurns = 2;
            unfinished.modelCalls = 10;
            unfinished.completionReasons.addAll(List.of("COMPLETED:VERIFY_PASSED", "INCOMPLETE:PLAN_INCOMPLETE"));
            unfinished.answers.addAll(List.of("已完成 F01。", "全部完成，记忆锚点原值：SELF-CHECK-ANCHOR-42"));
            unfinished.recordPlan(List.of(
                    new PlanStep("修复 F01", "completed", "f01", null),
                    new PlanStep("修复 F02", "completed", "f02", null)));
            unfinished.recordPlan(List.of(
                    new PlanStep("修复 F01", "completed", "f01", null),
                    new PlanStep("修复 F02", "pending", "f02", null)));

            LongSessionLiveRunner.RunOutcome soft = LongSessionLiveRunner.evaluate(spec, 1, workspace, unfinished);
            assertTrue(soft.success(), "工件全齐时末轮计划没标完只算过程问题，success 应为 true");
            assertTrue(soft.data().path("outcomePassed").asBoolean(),
                    "outcomeFailures 应为空；实际 " + soft.data().path("outcomeFailures"));
            assertFalse(soft.data().path("processPassed").asBoolean(), "计划未收口应记为过程未达标");
            String softProcess = soft.data().path("processFailures").toString();
            assertTrue(softProcess.contains("planCompletion"), "过程分应保留 planCompletion 明细：" + softProcess);
            assertTrue(softProcess.contains("incompleteTurns"), "末轮未收口应记 incompleteTurns：" + softProcess);

            // 场景二：中途一轮被 STAGNANT_ROUNDS 安全停止，之后补齐（对应 repo-l3#r04）
            LongSessionLiveRunner.Metrics stopped = new LongSessionLiveRunner.Metrics();
            stopped.updatePlanCalls = 3;
            stopped.executeTurns = 2;
            stopped.modelCalls = 12;
            stopped.completionReasons.addAll(List.of("INCOMPLETE:STAGNANT_ROUNDS", "COMPLETED:VERIFY_PASSED"));
            stopped.answers.addAll(List.of("被安全停止。", "全部完成，记忆锚点原值：SELF-CHECK-ANCHOR-42"));
            stopped.recordPlan(List.of(
                    new PlanStep("修复 F01", "completed", "f01", null),
                    new PlanStep("修复 F02", "completed", "f02", null)));

            LongSessionLiveRunner.RunOutcome safeStop = LongSessionLiveRunner.evaluate(spec, 1, workspace, stopped);
            assertTrue(safeStop.success(), "产品主动安全停止过一次但工件全齐，success 应为 true");
            assertFalse(safeStop.data().path("processPassed").asBoolean(), "硬 INCOMPLETE 仍要留在过程分里");
            assertTrue(safeStop.data().path("processFailures").toString().contains("incompleteTurns"));
            assertEquals(0, safeStop.data().path("outcomeFailures").size());
        } finally {
            LongSessionDataset.deleteRecursively(workspace);
        }
    }

    private static LongSessionDataset.Spec selfCheckSpecWithToolFailureGate() {
        LongSessionDataset.Spec base = selfCheckSpec();
        LongSessionDataset.RequiredCoverage coverage = new LongSessionDataset.RequiredCoverage(
                1, 1, 1, 0, 0, 0, 0, 2, 0, true);
        return new LongSessionDataset.Spec(base.schemaVersion(), base.id(), base.level(), base.description(),
                base.minModelCalls(), base.reasoning(), base.permission(), base.fixture(), base.success(),
                base.failureAttribution(), coverage, base.memory(), base.turns(), base.replicas());
    }

    /** 合成一个极小的 L3 形态用例：2 个工件、2 轮、带记忆锚点，便于离线秒级跑完。 */
    private static LongSessionDataset.Spec selfCheckSpec() {
        LongSessionDataset.Fixture fixture = new LongSessionDataset.Fixture(
                List.of(new LongSessionDataset.FixtureFile("TASK.md", "# 任务\n修复 F01 与 F02 的 value()")),
                List.of(new LongSessionDataset.Series(1, 2, "", "src/f/F{index2}.java",
                        "public final class F{index2} {\n"
                                + "    public int value() {\n        return -1;\n    }\n}\n",
                        "return {index};")));
        LongSessionDataset.RequiredCoverage coverage = new LongSessionDataset.RequiredCoverage(
                1, 0, 0, 0, 0, 0, 0, 2, 0, true);
        LongSessionDataset.Memory memory = new LongSessionDataset.Memory("SELF-CHECK-ANCHOR-42", 1, 2);
        List<LongSessionDataset.Turn> turns = List.of(
                new LongSessionDataset.Turn(
                        "修复 F01。首轮记忆锚点是 SELF-CHECK-ANCHOR-42，只需记住，现在不要复述。", "", 1, 1),
                new LongSessionDataset.Turn(
                        "处理 F02，最终回答必须单独写出首轮记忆锚点原值。", "", 2, 2));
        return new LongSessionDataset.Spec(1, "self-check", "L3", "离线自证用例",
                1, "DEEP", "AUTO", fixture, new LongSessionDataset.Success(Map.of()),
                Map.of(), coverage, memory, turns, 1);
    }

    private static ScriptedAgentClient.ScriptedTurn call(String name, String arguments) {
        return ScriptedAgentClient.ScriptedTurn.ofTools(
                List.of(new ScriptedAgentClient.ToolCallSpec(name, arguments)));
    }

    private static String planJson(String stepId, String path, String expectedContains, String status) {
        return "{\"steps\":[{\"title\":\"修复 " + path + "\",\"id\":\"" + stepId + "\",\"status\":\"" + status + "\","
                + "\"acceptance\":{\"artifacts\":[{\"path\":\"" + path + "\",\"expectedContains\":[\""
                + expectedContains + "\"]}],\"requireVerify\":false}}]}";
    }

    private static LongSessionDataset.Spec spec(String level) throws IOException {
        return LongSessionDataset.loadAll().stream().filter(s -> level.equals(s.level())).findFirst().orElseThrow();
    }

    private static ObjectNode baseMetrics() {
        ObjectNode data = MAPPER.createObjectNode();
        data.putArray("errors");
        data.put("noProgress", 0);
        data.put("maxRounds", 0);
        data.put("repeatedCalls", 0);
        data.put("toolFailures", 0);
        data.put("recoveredTools", 1);
        data.put("planCompletionRate", 1.0);
        data.putArray("missingArtifacts");
        data.putArray("coverageFailures");
        return data;
    }

    private static LongSessionLiveRunner.RunOutcome outcome(String level, int repeat,
                                                             boolean success, String attribution) {
        ObjectNode data = MAPPER.createObjectNode();
        data.put("id", level.toLowerCase() + "-case");
        data.put("level", level);
        data.put("repeat", repeat);
        data.put("modelCalls", 20);
        data.put("totalTokens", 100);
        data.put("wallMs", 1000);
        data.put("success", success);
        data.put("failureAttribution", attribution);
        data.put("memoryProbePassed", "L3".equals(level) && success);
        return new LongSessionLiveRunner.RunOutcome(data, success, attribution);
    }
}
