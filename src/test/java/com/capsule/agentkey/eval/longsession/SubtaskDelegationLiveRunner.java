package com.capsule.agentkey.eval.longsession;

import com.capsule.agentkey.agent.run.PlanEvidenceService;
import com.capsule.agentkey.agent.subtask.SubtaskUpdate;
import com.capsule.agentkey.client.AgentClient;
import com.capsule.agentkey.client.AgentStreamCallback;
import com.capsule.agentkey.client.ModelCallOptions;
import com.capsule.agentkey.client.ProviderCircuitBreaker;
import com.capsule.agentkey.client.SpringAiAgentClient;
import com.capsule.agentkey.entity.AgentRun;
import com.capsule.agentkey.entity.Project;
import com.capsule.agentkey.repository.AgentRuleRepository;
import com.capsule.agentkey.repository.PendingFileChangeRepository;
import com.capsule.agentkey.service.AgentPolicy;
import com.capsule.agentkey.service.AgentRunService;
import com.capsule.agentkey.service.CapabilityService;
import com.capsule.agentkey.service.CommandService;
import com.capsule.agentkey.service.ProjectService;
import com.capsule.agentkey.service.ReActAgentService;
import com.capsule.agentkey.service.ToolApprovalRegistry;
import com.capsule.agentkey.service.WorkspaceFileService;
import com.capsule.agentkey.tool.EditFileTool;
import com.capsule.agentkey.tool.ListDirTool;
import com.capsule.agentkey.tool.ReadFileTool;
import com.capsule.agentkey.tool.SearchFilesTool;
import com.capsule.agentkey.tool.ToolRegistry;
import com.capsule.agentkey.tool.ToolResult;
import com.capsule.agentkey.tool.UpdatePlanTool;
import com.capsule.agentkey.tool.WriteFileTool;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.Test;
import org.springframework.ai.tool.ToolCallback;
import org.springframework.context.ApplicationContext;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.regex.Pattern;

import static org.junit.jupiter.api.Assumptions.assumeTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;
import org.springframework.test.util.ReflectionTestUtils;

/**
 * G1 真实模型小样本对照：单 Agent、串行只读委派、2 路只读委派。
 * 缺 Key 默认跳过；默认只选一个用例，完整对照必须显式设置 G1_MAX_CASES=10。
 */
public class SubtaskDelegationLiveRunner {

    static final String KEY_ENV = LongSessionLiveRunner.KEY_ENV;
    static final String BASE_URL_ENV = LongSessionLiveRunner.BASE_URL_ENV;
    static final String MODEL_ENV = LongSessionLiveRunner.MODEL_ENV;
    static final String MAX_CASES_ENV = "G1_MAX_CASES";
    static final String CASE_IDS_ENV = "G1_CASE_IDS";
    /** G3-07：是否把 4 个单文件负样本加入本轮（测「该不该委派」） */
    static final String INCLUDE_NEGATIVES_ENV = "G1_INCLUDE_NEGATIVES";
    /** G4-03：委派工具暴露模式，always（默认）/ plan-driven；用于对比固定成本与委派率 */
    static final String EXPOSURE_ENV = "G1_SUBTASK_EXPOSURE";
    static final String EXPOSURE_ALWAYS = "always";
    static final String EXPOSURE_PLAN_DRIVEN = "plan-driven";
    /** G4-03：可选执行臂（single,serial,parallel），默认全部；用于把付费次数压到授权范围内 */
    static final String ARMS_ENV = "G1_ARMS";
    static final String PAUSE_AFTER_CASES_ENV = "G1_PAUSE_AFTER_CASES";
    static final String MAX_SECONDS_ENV = "G1_MAX_SECONDS_PER_RUN";
    static final Path REPORT_DIR = LongSessionLiveRunner.REPORT_DIR;
    static final Path WORKSPACE_ROOT = Paths.get(".tmp", "g1", "workspaces");
    private static final DateTimeFormatter STAMP = DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss-SSS");
    private static final ObjectMapper MAPPER = new ObjectMapper().enable(SerializationFeature.INDENT_OUTPUT);
    /**
     * G2-04：行号证据规则。旧规则只认 {@code path:12}、{@code L12}、{@code 第 12 行}、{@code 12 行}，
     * 把 {@code 行 2}、{@code 行 5–7}、{@code 行号: 9} 判成无证据（假阴性）。
     * 现在统一覆盖“行 + 数字 / 数字区间 / 行号冒号”等常见写法，仍要求同时出现两个相对路径。
     */
    static final Pattern LINE_EVIDENCE = Pattern.compile(
            "(?i)(:\\s*\\d+"                                  // path:2 / path:2-4
                    + "|\\bL\\d+\\b"                            // L2
                    + "|\\bline\\s*[:：]?\\s*\\d+"                // G3：FACTS 契约的 @ line 2
                    + "|第\\s*\\d+\\s*行"                        // 第 2 行
                    + "|行号\\s*[:：]?\\s*\\d+"                   // 行号 9 / 行号: 9
                    + "|行\\s*\\d+(?:\\s*[-–—~]\\s*\\d+)?"        // 行 2 / 行 5–7
                    + "|\\d+\\s*行)");                          // 100 行
    /** 表格形态的行号：与路径同一行的独立数字（`| 2 | src/a/X.java |`），不误吃路径里的命名 */
    private static final Pattern TABLE_LINE_NUMBER = Pattern.compile("(?<![\\w.-])\\d{1,4}(?![\\w.-])");
    private static final long USER_ID = 1L;
    private static final long PROJECT_ID = 2L;
    private static final long SESSION_ID = 3L;

    /**
     * 证据判定：两个相对路径都要出现，且至少一处行号证据。
     * 抽成包级方法供离线重算与单测复用，避免评测口径出现第二份实现。
     */
    static boolean evidencePassed(String answer, String primaryPath, String secondaryPath) {
        if (answer == null || primaryPath == null) {
            return false;
        }
        if (!answer.contains(primaryPath)) {
            return false;
        }
        // G3-07：负样本只有一个文件，不要求第二个路径
        if (secondaryPath != null && !answer.contains(secondaryPath)) {
            return false;
        }
        if (LINE_EVIDENCE.matcher(answer).find()) {
            return true;
        }
        // G3-06：表格形态（常量 | 字面值 | 行号 | 路径）同样是合格证据——
        // 行号与路径出现在同一行即可，不强制写成“第 N 行 / @ line N”。
        for (String line : answer.split("\\R")) {
            if ((line.contains(primaryPath)
                    || (secondaryPath != null && line.contains(secondaryPath)))
                    && TABLE_LINE_NUMBER.matcher(line).find()) {
                return true;
            }
        }
        return false;
    }

    enum Arm {
        SINGLE("single", false, 1, 0),
        SERIAL("serial", true, 1, 2),
        PARALLEL("parallel", true, 2, 2);

        private final String id;
        private final boolean delegate;
        private final int parallelism;
        private final int expectedChildren;

        Arm(String id, boolean delegate, int parallelism, int expectedChildren) {
            this.id = id;
            this.delegate = delegate;
            this.parallelism = parallelism;
            this.expectedChildren = expectedChildren;
        }
    }

    @Test
    void runLiveG1() throws Exception {
        assumeTrue(System.getenv(KEY_ENV) != null && !System.getenv(KEY_ENV).isBlank(),
                "未设置 LUNARGOLD_LIVE_API_KEY，跳过 G1 真实模型对照（避免默认产生费用）");
        execute();
    }

    public static ObjectNode execute() throws Exception {
        String apiKey = System.getenv(KEY_ENV);
        if (apiKey == null || apiKey.isBlank()) throw new IllegalStateException("缺少 " + KEY_ENV);
        String baseUrl = envOr(BASE_URL_ENV, "https://api.deepseek.com");
        String model = envOr(MODEL_ENV, "deepseek-flash");
        int maxSeconds = Math.max(60, intEnv(MAX_SECONDS_ENV, 240));
        List<SubtaskDelegationDataset.Spec> specs = selectSpecsFromEnv();
        int pauseAfterCases = intEnv(PAUSE_AFTER_CASES_ENV, 0);
        if (pauseAfterCases < 0 || pauseAfterCases > specs.size()
                || (pauseAfterCases > 0 && pauseAfterCases == specs.size())) {
            throw new IllegalArgumentException("G1_PAUSE_AFTER_CASES 必须小于本批用例数；跑完整批次请设为 0，实际="
                    + pauseAfterCases + "，本批用例数=" + specs.size());
        }
        String signature = signature(model, baseUrl, maxSeconds,
                specs.stream().map(SubtaskDelegationDataset.Spec::id).toList());
        Path partialPath = partialPath(signature);
        Map<String, ObjectNode> previous = loadPartial(partialPath, signature);
        List<Arm> arms = selectedArms();
        if (pauseAfterCases > 0 && previous.size() > pauseAfterCases * arms.size()) {
            throw new IllegalStateException("断点已有超出预检范围的结果，继续正式批次时请移除 G1_PAUSE_AFTER_CASES");
        }
        List<SubtaskDelegationDataset.Spec> executionSpecs = pauseAfterCases > 0
                ? specs.subList(0, pauseAfterCases) : specs;
        List<ObjectNode> outcomes = new ArrayList<>();
        int plannedRuns = specs.size() * arms.size();

        for (SubtaskDelegationDataset.Spec spec : executionSpecs) {
            for (Arm arm : arms) {
                String key = outcomeKey(spec.id(), arm);
                ObjectNode done = previous.get(key);
                if (done != null) {
                    outcomes.add(done);
                    System.out.printf("[G1] skip case=%s arm=%s（断点已有结果）%n", spec.id(), arm.id);
                    continue;
                }
                System.out.printf("[G1] start case=%s level=%s arm=%s model=%s%n",
                        spec.id(), spec.level(), arm.id, model);
                ObjectNode outcome = runOneWithClient(
                        new SpringAiAgentClient(new LongSessionLiveRunner.EvalChatModelConfig(baseUrl),
                                new ProviderCircuitBreaker(5, 30_000)),
                        apiKey, model, spec, arm, maxSeconds);
                outcomes.add(outcome);
                System.out.printf("[G1] done case=%s arm=%s success=%s quality=%s children=%d "
                                + "maxActive=%d calls=%d tokens=%d wall=%dms%n",
                        spec.id(), arm.id, outcome.path("success").asBoolean(),
                        outcome.path("qualityPassed").asBoolean(), outcome.path("childCount").asInt(),
                        outcome.path("maxActiveModelCalls").asInt(), outcome.path("modelCalls").asInt(),
                        outcome.path("totalTokens").asLong(), outcome.path("wallMs").asLong());
                ObjectNode partial = composeReport(model, baseUrl, maxSeconds, specs, outcomes, signature);
                writePartial(partialPath, signature, partial);
                System.out.printf("[G1] progress %d/%d（断点报告已更新）%n", outcomes.size(), plannedRuns);
            }
        }

        if (outcomes.size() < plannedRuns) {
            ObjectNode paused = composeReport(model, baseUrl, maxSeconds, specs, outcomes, signature);
            paused.put("paused", true);
            paused.put("pauseAfterCases", pauseAfterCases);
            writePartial(partialPath, signature, paused);
            System.out.printf("[G1] 预检暂停：已完成 %d/%d 次运行；断点报告: %s%n",
                    outcomes.size(), plannedRuns, partialPath.toAbsolutePath());
            System.out.println("预检只核验链路，不作灰度结论；确认后续跑时移除 G1_PAUSE_AFTER_CASES");
            return paused;
        }

        ObjectNode report = composeReport(model, baseUrl, maxSeconds, specs, outcomes, signature);
        report.put("partial", false);
        Path finalPath = writeFinalReport(report);
        Files.deleteIfExists(partialPath);
        System.out.println("G1 报告已写入: " + finalPath.toAbsolutePath());
        System.out.println("结论: " + report.path("decision").path("summary").asText());
        return report;
    }

    /** 不构造模型客户端的付费前预检；缺 Key 只标记真实执行阻塞，不影响离线通过。 */
    static ObjectNode preflight() throws Exception {
        List<SubtaskDelegationDataset.Spec> all = SubtaskDelegationDataset.loadAll();
        List<String> errors = SubtaskDelegationDataset.validate(all);
        if (!errors.isEmpty()) throw new IllegalStateException("G1 数据集校验失败: " + errors);
        List<SubtaskDelegationDataset.Spec> selected = selectSpecsFromEnv();
        Path workspaceRoot = WORKSPACE_ROOT.toAbsolutePath().normalize();
        Path projectRoot = Path.of("").toAbsolutePath().normalize();
        if (!workspaceRoot.startsWith(projectRoot)) {
            throw new IllegalStateException("G1 工作区必须位于项目内，避免使用系统默认临时目录");
        }
        Path probeRoot = workspaceRoot.resolve("preflight");
        try {
            Files.createDirectories(probeRoot);
            for (SubtaskDelegationDataset.Spec spec : all) {
                Path workspace = Files.createTempDirectory(probeRoot, spec.id() + "-");
                SubtaskDelegationDataset.materialize(spec, workspace);
                for (Map.Entry<String, String> file : spec.files().entrySet()) {
                    String actual = Files.readString(workspace.resolve(file.getKey()), StandardCharsets.UTF_8);
                    if (!file.getValue().equals(actual)) {
                        throw new IllegalStateException(spec.id() + " 工作区物化内容不一致: " + file.getKey());
                    }
                }
            }
        } finally {
            if (Files.exists(workspaceRoot)) LongSessionDataset.deleteRecursively(workspaceRoot);
        }
        ObjectNode result = MAPPER.createObjectNode();
        result.put("stage", "G1_OFFLINE_PREFLIGHT");
        result.put("passed", true);
        result.put("datasetCases", all.size());
        result.put("levelCounts", "L1=4,L2=4,L3=2");
        result.put("reasoning", AgentPolicy.Reasoning.FAST.name());
        result.put("reasoningEffort", AgentPolicy.ReasoningEffort.AUTO.name());
        result.put("permission", AgentPolicy.Permission.READ_ONLY.name());
        result.put("subtaskExposure", exposureMode());
        result.put("selectedCases", selected.size());
        result.put("plannedRuns", selected.size() * selectedArms().size());
        result.set("selectedCaseIds", MAPPER.valueToTree(
                selected.stream().map(SubtaskDelegationDataset.Spec::id).toList()));
        ObjectNode arms = result.putObject("arms");
        for (Arm arm : selectedArms()) {
            ObjectNode node = arms.putObject(arm.id);
            node.put("subtasksEnabled", arm.delegate);
            node.put("readOnlyParallelism", arm.parallelism);
            node.put("expectedChildren", arm.expectedChildren);
        }
        result.put("workspaceRoot", workspaceRoot.toString());
        result.put("reportDir", REPORT_DIR.toAbsolutePath().normalize().toString());
        result.put("liveCredentialPresent", System.getenv(KEY_ENV) != null
                && !System.getenv(KEY_ENV).isBlank());
        result.put("networkCalls", 0);
        return result;
    }

    static ObjectNode runOneWithClient(AgentClient rawClient, String apiKey, String model,
                                       SubtaskDelegationDataset.Spec spec, Arm arm, int maxSeconds) {
        long wallStarted = System.nanoTime();
        MetricsClient client = new MetricsClient(rawClient);
        Path workspace = null;
        ReActAgentService agent = null;
        try {
            Files.createDirectories(WORKSPACE_ROOT);
            workspace = Files.createTempDirectory(WORKSPACE_ROOT,
                    spec.id() + "-" + arm.id + "-");
            SubtaskDelegationDataset.materialize(spec, workspace);
            WorkspaceFileService fileService = LongSessionLiveRunner.workspaceFileService();
            Project project = new Project();
            project.setId(PROJECT_ID);
            project.setUserId(USER_ID);
            project.setWorkspacePath(workspace.toAbsolutePath().toString());
            ProjectService projectService = mock(ProjectService.class);
            when(projectService.resolveProjectId(USER_ID, PROJECT_ID)).thenReturn(PROJECT_ID);
            when(projectService.getOwned(USER_ID, PROJECT_ID)).thenReturn(project);
            AgentRuleRepository ruleRepo = mock(AgentRuleRepository.class);
            when(ruleRepo.findEffectiveRules(USER_ID, PROJECT_ID, SESSION_ID)).thenReturn(List.of());
            CapabilityService capabilities = mock(CapabilityService.class);
            when(capabilities.has(any())).thenReturn(true);
            ToolRegistry tools = new ToolRegistry(mock(ApplicationContext.class),
                    new SimpleMeterRegistry(), capabilities);
            tools.register(new ReadFileTool(projectService, fileService));
            tools.register(new ListDirTool(projectService, fileService));
            tools.register(new SearchFilesTool(projectService, fileService));
            PendingFileChangeRepository pendingRepo = mock(PendingFileChangeRepository.class);
            when(pendingRepo.save(any())).thenAnswer(inv -> inv.getArgument(0));
            tools.register(new WriteFileTool(projectService, fileService, pendingRepo));
            tools.register(new EditFileTool(projectService, fileService, pendingRepo));
            PlanEvidenceService planEvidenceService = new PlanEvidenceService(projectService);
            tools.register(new UpdatePlanTool(planEvidenceService));
            CommandService commandService = LongSessionLiveRunner.newEvalCommandService(fileService);
            LongSessionLiveRunner.RunHarness runs = new LongSessionLiveRunner.RunHarness();
            ToolApprovalRegistry approvals = new ToolApprovalRegistry();
            agent = LongSessionLiveRunner.newEvalAgent(client, projectService, fileService,
                    ruleRepo, tools, approvals, commandService);
            ReflectionTestUtils.setField(agent, "maxRepeatedToolCalls", 3);
            ReflectionTestUtils.setField(agent, "maxStagnantRounds", 4);
            ReflectionTestUtils.setField(agent, "maxSecondsPerRun", (long) maxSeconds);
            ReflectionTestUtils.setField(agent, "subtasksEnabled", arm.delegate);
            ReflectionTestUtils.setField(agent, "subtaskExposure", exposureMode());
            ReflectionTestUtils.setField(agent, "readOnlySubtaskParallelism", arm.parallelism);
            ReflectionTestUtils.setField(agent, "maxSubtasks", 4);
            ReflectionTestUtils.setField(agent, "planInjectionEnabled", false);
            ReflectionTestUtils.setField(agent, "condenseEnabled", false);
            ReflectionTestUtils.setField(agent, "retrievalEnabled", false);
            LongSessionLiveRunner.applyRunCollaborators(agent, runs, planEvidenceService);

            AgentPolicy policy = new AgentPolicy(model, AgentPolicy.Reasoning.FAST,
                    AgentPolicy.Permission.READ_ONLY, AgentPolicy.ReasoningEffort.AUTO);
            ObjectNode request = MAPPER.createObjectNode();
            request.put("prompt", spec.prompt());
            request.put("evaluation", "G1");
            request.put("caseId", spec.id());
            request.put("arm", arm.id);
            AgentRun root = runs.service().create(USER_ID, SESSION_ID, PROJECT_ID, null,
                    MAPPER.writeValueAsString(request)).run();
            runs.service().start(root.getId());
            Capture capture = new Capture(runs.service(), approvals, root.getId());
            agent.execute(apiKey, policy, spec.prompt(), List.of(), USER_ID, PROJECT_ID,
                    root.getId(), SESSION_ID, "g1-" + spec.id() + "-" + arm.id,
                    false, "", "", "", "", new java.util.concurrent.atomic.AtomicBoolean(false), capture);
            return evaluate(spec, arm, root, capture, runs.service(), client, wallStarted);
        } catch (Exception e) {
            ObjectNode failed = MAPPER.createObjectNode();
            failed.put("caseId", spec.id());
            failed.put("level", spec.level());
            failed.put("arm", arm.id);
            failed.put("success", false);
            failed.put("qualityPassed", false);
            failed.put("evidencePassed", false);
            failed.put("runSucceeded", false);
            failed.put("delegationPassed", false);
            failed.put("overlapPassed", false);
            failed.putArray("errors").add(String.valueOf(e.getMessage()));
            failed.put("wallMs", (System.nanoTime() - wallStarted) / 1_000_000);
            failed.setAll(client.toJson());
            return failed;
        } finally {
            if (agent != null) {
                ReflectionTestUtils.invokeMethod(agent, "shutdownReadOnlyToolPool");
            }
            if (workspace != null) {
                try {
                    LongSessionDataset.deleteRecursively(workspace);
                } catch (IOException e) {
                    System.out.println("[G1] 工作区清理失败: " + e.getMessage());
                }
            }
        }
    }

    private static ObjectNode evaluate(SubtaskDelegationDataset.Spec spec, Arm arm, AgentRun root,
                                       Capture capture, AgentRunService runs, MetricsClient client,
                                       long wallStarted) throws Exception {
        String answer = capture.answer.toString();
        List<String> missingFacts = spec.expectedContains().stream()
                .filter(fact -> !answer.contains(fact)).toList();
        boolean evidencePassed = evidencePassed(answer, spec.primaryPath(), spec.secondaryPath());
        AgentRun currentRoot = runs.findById(root.getId()).orElseThrow();
        boolean runSucceeded = currentRoot.getState() == AgentRun.RunState.SUCCEEDED
                && capture.failure == null && capture.completion != null;
        boolean qualityPassed = runSucceeded && missingFacts.isEmpty();
        List<AgentRun> children = runs.findSubtasks(root.getId());
        List<String> childIds = new ArrayList<>();
        ArrayNode childJson = MAPPER.createArrayNode();
        int factsParsed = 0;
        for (AgentRun child : children) {
            String subtaskId = readSubtaskId(child);
            childIds.add(subtaskId);
            ObjectNode node = childJson.addObject();
            node.put("runId", child.getId());
            node.put("subtaskId", subtaskId);
            node.put("delegationId", child.getDelegationId());
            node.put("state", child.getState().name());
            node.put("promptTokens", child.getPromptTokens());
            node.put("completionTokens", child.getCompletionTokens());
            node.put("totalTokens", child.getTotalTokens());
            node.put("startedAt", epochMillis(child.getStartTime()));
            node.put("finishedAt", epochMillis(child.getEndTime()));
            node.put("errorCode", child.getErrorCode());
            node.put("errorMessage", child.getErrorMessage());
            JsonNode result = child.getResultJson() == null ? null : MAPPER.readTree(child.getResultJson());
            node.put("summary", result == null ? "" : truncate(result.path("summary").asText(""), 2000));
            // G3-01：结构化事实条数，用于判断 FACTS 契约是否真的被 child 遵守
            int factsCount = result == null ? 0 : result.path("facts").size();
            node.put("factsCount", factsCount);
            // G3-06：facts 明细入报告，用于区分「child 没产出」与「父 agent 漏抄」
            ArrayNode factNodes = node.putArray("facts");
            JsonNode facts = result == null ? null : result.path("facts");
            if (facts != null && facts.isArray()) {
                for (JsonNode f : facts) {
                    ObjectNode fn = factNodes.addObject();
                    fn.put("name", f.path("name").asText(""));
                    fn.put("value", f.path("value").asText(""));
                    fn.put("line", f.path("line").asInt(0));
                }
            }
            factsParsed += factsCount;
        }
        List<String> expectedIds = List.of(SubtaskDelegationDataset.PRIMARY_ID,
                SubtaskDelegationDataset.REVIEW_ID);
        boolean expectedDelegateCalls = spec.negative()
                ? capture.delegateCalls == 0
                : (arm.delegate ? capture.delegateCalls == 1 : capture.delegateCalls == 0);
        boolean expectedChildSet = spec.negative()
                ? children.isEmpty()
                : (!arm.delegate ? children.isEmpty()
                : children.size() == 2 && childIds.containsAll(expectedIds)
                && children.stream().allMatch(c -> c.getState() == AgentRun.RunState.SUCCEEDED));
        boolean delegationPassed = expectedDelegateCalls && expectedChildSet;
        // G3-07：负样本被委派即为过委派，按失败计并单独统计
        boolean overDelegated = spec.negative() && capture.delegateCalls > 0;
        // G3-07：负样本本来就不会起 child，不适用并行重叠校验（否则必然假阴性）
        boolean overlapPassed = arm != Arm.PARALLEL || spec.negative()
                || client.maxActiveModelCalls.get() >= 2;
        ObjectNode metrics = client.toJson();
        long childPrompt = children.stream().mapToLong(AgentRun::getPromptTokens).sum();
        long childCompletion = children.stream().mapToLong(AgentRun::getCompletionTokens).sum();
        long totalTokens = metrics.path("totalTokens").asLong();
        boolean usageComplete = metrics.path("usageCalls").asInt() == metrics.path("modelCalls").asInt()
                && metrics.path("modelCalls").asInt() > 0;
        boolean tokenLedgerMatches = totalTokens == currentRoot.getTotalTokens();
        boolean costExplainable = usageComplete && tokenLedgerMatches;
        // G3-03：serial/parallel 未委派但答案质量通过，属于合理拒委派，不按失败统计
        // G3-07：负样本不适用该口径——它本来就该不委派，被委派必须判失败
        boolean skipDelegation = !spec.negative() && arm != Arm.SINGLE
                && !delegationPassed && qualityPassed;
        boolean success = qualityPassed && evidencePassed
                && (delegationPassed || skipDelegation) && overlapPassed;
        boolean justifiedSkip = success && arm != Arm.SINGLE && !delegationPassed;

        ObjectNode result = MAPPER.createObjectNode();
        result.put("caseId", spec.id());
        result.put("level", spec.level());
        result.put("arm", arm.id);
        result.put("subtaskExposure", exposureMode());
        result.put("runId", root.getId());
        result.put("runState", currentRoot.getState().name());
        result.put("completionStatus", capture.completion == null ? "MISSING"
                : capture.completion.status().name());
        result.put("completionReason", capture.completion == null ? "MISSING"
                : capture.completion.reason());
        result.put("success", success);
        result.put("passMode", success
                ? (justifiedSkip ? "PASS_WITH_JUSTIFICATION" : "PASS") : "FAIL");
        result.put("justifiedSkip", justifiedSkip);
        result.put("runSucceeded", runSucceeded);
        result.put("qualityPassed", qualityPassed);
        result.put("answerFactsPassed", missingFacts.isEmpty());
        result.put("evidencePassed", evidencePassed);
        result.put("delegationPassed", delegationPassed);
        // G3-07：负样本是否被过委派（决定成本是否放大 4 倍以上）
        result.put("overDelegated", overDelegated);
        result.put("delegateToolCalls", capture.delegateCalls);
        result.put("childCount", children.size());
        // G3-02 自检度量：结构化事实条数，以及父 Agent 收到委派结果后是否又自行重读
        result.put("factsParsed", factsParsed);
        result.put("parentRereadAfterDelegate", capture.rereadAfterDelegate);
        result.put("overlapPassed", overlapPassed);
        result.put("usageComplete", usageComplete);
        result.put("tokenLedgerMatches", tokenLedgerMatches);
        result.put("costExplainable", costExplainable);
        result.put("wallMs", (System.nanoTime() - wallStarted) / 1_000_000);
        result.put("parentOwnPromptTokens", Math.max(0, currentRoot.getPromptTokens() - childPrompt));
        result.put("parentOwnCompletionTokens", Math.max(0, currentRoot.getCompletionTokens() - childCompletion));
        result.put("parentAggregatedTokens", currentRoot.getTotalTokens());
        result.put("childPromptTokens", childPrompt);
        result.put("childCompletionTokens", childCompletion);
        result.set("missingFacts", MAPPER.valueToTree(missingFacts));
        result.set("errors", MAPPER.valueToTree(capture.errors));
        result.put("toolFailures", capture.toolFailures);
        result.put("finalAnswer", truncate(answer, 12000));
        result.set("children", childJson);
        ArrayNode updates = result.putArray("subtaskUpdates");
        for (SubtaskUpdate update : capture.updates) {
            ObjectNode node = updates.addObject();
            node.put("subtaskId", update.subtaskId());
            node.put("childRunId", update.childRunId());
            node.put("status", update.status());
            node.put("startedAt", update.startedAt());
            node.put("finishedAt", update.finishedAt());
            node.put("message", truncate(update.message(), 500));
        }
        result.setAll(metrics);
        return result;
    }

    static ObjectNode composeReport(String model, String baseUrl, int maxSeconds,
                                    List<SubtaskDelegationDataset.Spec> specs,
                                    List<ObjectNode> outcomes, String signature) {
        ObjectNode report = MAPPER.createObjectNode();
        report.put("stage", "G1_SUBTASK_DELEGATION_AB");
        report.put("datasetVersion", "g1-readonly-v1");
        report.put("model", model);
        report.put("baseUrl", baseUrl);
        report.put("reasoning", AgentPolicy.Reasoning.FAST.name());
        report.put("reasoningEffort", AgentPolicy.ReasoningEffort.AUTO.name());
        report.put("permission", AgentPolicy.Permission.READ_ONLY.name());
        report.put("subtaskExposure", exposureMode());
        report.put("reasoningTokensStatus", "NOT_EXPOSED_BY_CURRENT_AGENT_CLIENT");
        report.put("overlapSemantics", "AGENT_CLIENT_STREAM_LIFECYCLE_INCLUDES_RETRY_BACKOFF");
        report.put("maxSecondsPerRun", maxSeconds);
        report.put("selectedCases", specs.size());
        report.put("plannedRuns", specs.size() * selectedArms().size());
        report.put("completedRuns", outcomes.size());
        report.put("signature", signature);
        report.set("caseIds", MAPPER.valueToTree(
                specs.stream().map(SubtaskDelegationDataset.Spec::id).toList()));
        ArrayNode runs = report.putArray("runs");
        outcomes.forEach(runs::add);
        applyAggregates(report);
        return report;
    }

    /**
     * 用 runs 里的逐条结果重建 byArm / comparison / decision。
     * 首跑与 G2-04 离线重算共用同一份聚合口径，避免报告出现两套统计。
     */
    private static void applyAggregates(ObjectNode report) {
        List<ObjectNode> outcomes = new ArrayList<>();
        for (JsonNode node : report.path("runs")) {
            if (node.isObject()) {
                outcomes.add((ObjectNode) node);
            }
        }
        ObjectNode byArm = report.putObject("byArm");
        for (Arm arm : Arm.values()) {
            List<ObjectNode> selected = outcomes.stream()
                    .filter(o -> arm.id.equals(o.path("arm").asText())).toList();
            ObjectNode stats = byArm.putObject(arm.id);
            stats.put("runs", selected.size());
            stats.put("successes", count(selected, "success"));
            stats.put("qualityPasses", count(selected, "qualityPassed"));
            stats.put("evidencePasses", count(selected, "evidencePassed"));
            stats.put("delegationPasses", count(selected, "delegationPassed"));
            // G3-07：负样本中被过委派的次数（唯一能证明「该不该委派」判断有效的指标）
            stats.put("overDelegations", count(selected, "overDelegated"));
            // G3-03：单独统计合理拒委派，不与普通通过混算
            stats.put("justifiedSkips", count(selected, "justifiedSkip"));
            stats.put("overlapPasses", count(selected, "overlapPassed"));
            stats.put("costExplainableRuns", count(selected, "costExplainable"));
            stats.put("successRate", rate(count(selected, "success"), selected.size()));
            stats.put("totalTokens", sum(selected, "totalTokens"));
            stats.put("averageTokens", average(sum(selected, "totalTokens"), selected.size()));
            stats.put("modelCalls", sum(selected, "modelCalls"));
            stats.put("totalModelMs", sum(selected, "totalModelMs"));
            stats.put("totalWallMs", sum(selected, "wallMs"));
            stats.put("averageWallMs", average(sum(selected, "wallMs"), selected.size()));
            stats.put("medianWallMs", median(selected.stream()
                    .map(o -> o.path("wallMs").asLong()).toList()));
            stats.put("maxActiveModelCalls", selected.stream()
                    .mapToInt(o -> o.path("maxActiveModelCalls").asInt()).max().orElse(0));
        }
        ObjectNode comparison = report.putObject("comparison");
        compareRatio(comparison, "parallelToSingleTokenRatio", byArm, "parallel", "single", "averageTokens");
        compareRatio(comparison, "parallelToSerialTokenRatio", byArm, "parallel", "serial", "averageTokens");
        compareRatio(comparison, "parallelToSerialWallRatio", byArm, "parallel", "serial", "averageWallMs");
        compareRatio(comparison, "serialToSingleWallRatio", byArm, "serial", "single", "averageWallMs");
        for (Arm arm : Arm.values()) {
            JsonNode stats = byArm.path(arm.id);
            if (stats.path("runs").asInt() == 0
                    || stats.path("costExplainableRuns").asInt() != stats.path("runs").asInt()) {
                for (String field : List.of("parallelToSingleTokenRatio", "parallelToSerialTokenRatio",
                        "parallelToSerialWallRatio", "serialToSingleWallRatio")) {
                    comparison.putNull(field);
                }
                break;
            }
        }

        boolean eligible = report.path("selectedCases").asInt() == 10
                && report.path("completedRuns").asInt() == 30;
        String justifiedNote = "；justifiedSkips 表示 serial/parallel 未委派但答案质量与证据均通过的运行"
                + "（PASS_WITH_JUSTIFICATION），单独统计，不与普通通过或质量失败混算";
        ObjectNode decision = report.putObject("decision");
        decision.put("eligible", eligible);
        decision.put("defaultOpeningRecommended", false);
        decision.put("uiEvidence", "MANUAL_REVIEW_REQUIRED");
        if (!eligible) {
            decision.put("recommendedAction", "KEEP_DEFAULT_OFF_COMPLETE_SAMPLE");
            decision.put("summary", "当前是预检或不完整样本，只能核验链路，不能作默认开放决策"
                    + justifiedNote);
            return;
        }
        double singleQuality = byArm.path("single").path("qualityPasses").asDouble();
        double parallelQuality = byArm.path("parallel").path("qualityPasses").asDouble();
        boolean qualityRegression = parallelQuality < singleQuality;
        boolean parallelEvidenceIncomplete = byArm.path("parallel").path("evidencePasses").asInt() < 10
                || byArm.path("parallel").path("delegationPasses").asInt() < 10;
        boolean overlapMissing = byArm.path("parallel").path("overlapPasses").asInt() < 10;
        boolean parallelCostUnknown = byArm.path("parallel").path("costExplainableRuns").asInt() < 10;
        boolean costUnknown = false;
        for (Arm arm : Arm.values()) {
            costUnknown |= byArm.path(arm.id).path("costExplainableRuns").asInt() < 10;
        }
        decision.put("parallelQualityRegression", qualityRegression);
        decision.put("parallelEvidenceIncomplete", parallelEvidenceIncomplete);
        decision.put("parallelOverlapMissing", overlapMissing);
        decision.put("parallelCostUnknown", parallelCostUnknown);
        decision.put("anyArmCostUnknown", costUnknown);
        boolean manualReviewEligible = !qualityRegression && !parallelEvidenceIncomplete
                && !overlapMissing && !costUnknown;
        decision.put("parallelEligibleForManualUiReview", manualReviewEligible);
        decision.put("recommendedAction", manualReviewEligible
                ? "KEEP_DEFAULT_OFF_PENDING_MANUAL_UI_REVIEW"
                : "KEEP_DEFAULT_OFF_TUNE_OR_DISABLE_PARALLEL");
        decision.put("summary", (manualReviewEligible
                ? "质量、证据、用量与真实重叠门槛通过；仍需人工 UI 验收，保持默认关闭"
                : "并行臂存在质量、证据、重叠或用量缺口；保持默认关闭并调参，必要时关闭并行")
                + justifiedNote);
    }

    /**
     * G2-04：用扩展后的行号证据规则对已保存报告做离线重算。
     *
     * <p>只重算 {@code evidencePassed} / {@code success} 与聚合口径；模型调用、用量、
     * 子任务结果一律沿用原报告，不调用模型。返回深拷贝，原报告对象不被修改。
     */
    static ObjectNode rescoreReport(ObjectNode original) {
        ObjectNode rescored = original.deepCopy();
        Map<String, SubtaskDelegationDataset.Spec> specs = new LinkedHashMap<>();
        for (SubtaskDelegationDataset.Spec spec : SubtaskDelegationDataset.loadAll()) {
            specs.put(spec.id(), spec);
        }
        ArrayNode diff = MAPPER.createArrayNode();
        for (JsonNode node : rescored.path("runs")) {
            if (!node.isObject()) {
                continue;
            }
            ObjectNode run = (ObjectNode) node;
            String caseId = run.path("caseId").asText("");
            SubtaskDelegationDataset.Spec spec = specs.get(caseId);
            if (spec == null) {
                ObjectNode entry = diff.addObject();
                entry.put("caseId", caseId);
                entry.put("arm", run.path("arm").asText(""));
                entry.put("field", "unresolved");
                entry.put("reason", "caseId 不在 G1 数据集中，保留原始判定");
                continue;
            }
            boolean evidence = evidencePassed(run.path("finalAnswer").asText(""),
                    spec.primaryPath(), spec.secondaryPath());
            boolean quality = run.path("qualityPassed").asBoolean();
            boolean delegated = run.path("delegationPassed").asBoolean();
            // 与 evaluate 同口径：合理拒委派计入通过，但单独标记为 PASS_WITH_JUSTIFICATION
            boolean skipDelegation = !"single".equals(run.path("arm").asText(""))
                    && !delegated && quality;
            boolean success = quality && evidence
                    && (delegated || skipDelegation)
                    && run.path("overlapPassed").asBoolean();
            boolean justifiedSkip = success && !"single".equals(run.path("arm").asText(""))
                    && !delegated;
            recordRescoreDiff(diff, run, "evidencePassed",
                    run.path("evidencePassed").asBoolean(), evidence);
            recordRescoreDiff(diff, run, "success", run.path("success").asBoolean(), success);
            run.put("evidencePassed", evidence);
            run.put("success", success);
            run.put("passMode", success
                    ? (justifiedSkip ? "PASS_WITH_JUSTIFICATION" : "PASS") : "FAIL");
            run.put("justifiedSkip", justifiedSkip);
        }
        rescored.put("rescored", true);
        rescored.put("rescoreRule", "G2-04_LINE_EVIDENCE_V2");
        rescored.set("rescoreDiff", diff);
        applyAggregates(rescored);
        return rescored;
    }

    /**
     * 重算已保存报告，输出到同目录 {@code <原名>-rescored.json}，绝不覆盖原报告。
     *
     * @param write false 时只返回内存结果（默认测试路径），true 时落盘并打印路径
     */
    static ObjectNode rescoreSavedReport(Path source, boolean write) throws IOException {
        ObjectNode original = (ObjectNode) MAPPER.readTree(source.toFile());
        ObjectNode rescored = rescoreReport(original);
        String name = source.getFileName().toString();
        String targetName = name.toLowerCase(java.util.Locale.ROOT).endsWith(".json")
                ? name.substring(0, name.length() - ".json".length()) + "-rescored.json"
                : name + "-rescored.json";
        Path target = source.resolveSibling(targetName);
        rescored.put("sourceReport", source.toAbsolutePath().normalize().toString());
        if (write) {
            Files.writeString(target, MAPPER.writeValueAsString(rescored) + System.lineSeparator(),
                    StandardCharsets.UTF_8);
            rescored.put("rescoredReportPath", target.toAbsolutePath().normalize().toString());
            System.out.println("[G1] 重算报告已写入: " + target.toAbsolutePath().normalize());
        }
        return rescored;
    }

    private static void recordRescoreDiff(ArrayNode diff, ObjectNode run, String field,
                                          boolean before, boolean after) {
        if (before == after) {
            return;
        }
        ObjectNode entry = diff.addObject();
        entry.put("caseId", run.path("caseId").asText(""));
        entry.put("arm", run.path("arm").asText(""));
        entry.put("field", field);
        entry.put("from", before);
        entry.put("to", after);
    }

    static String signature(String model, String baseUrl, int maxSeconds, List<String> caseIds) {
        return "g1-v1|model=" + model + "|base=" + baseUrl + "|cases=" + caseIds
                + "|arms=single:false:1,serial:true:1,parallel:true:2"
                + "|reasoning=FAST|effort=AUTO|permission=READ_ONLY|maxSeconds=" + maxSeconds;
    }

    static Path partialPath(String signature) {
        return REPORT_DIR.resolve("g1-subtask-partial-"
                + Integer.toHexString(signature.hashCode()) + ".json");
    }

    /** 先写临时文件再替换，避免进程中断留下半份 JSON 后误重跑已付费用例。 */
    static void writePartial(Path path, String signature, ObjectNode report) throws IOException {
        Files.createDirectories(path.getParent());
        report.put("partial", true);
        report.put("signature", signature);
        Path temporary = path.resolveSibling(path.getFileName().toString() + ".tmp");
        Files.writeString(temporary, MAPPER.writeValueAsString(report) + System.lineSeparator(),
                StandardCharsets.UTF_8);
        try {
            Files.move(temporary, path, java.nio.file.StandardCopyOption.ATOMIC_MOVE,
                    java.nio.file.StandardCopyOption.REPLACE_EXISTING);
        } catch (java.nio.file.AtomicMoveNotSupportedException e) {
            Files.move(temporary, path, java.nio.file.StandardCopyOption.REPLACE_EXISTING);
        }
    }

    static Map<String, ObjectNode> loadPartial(Path path, String signature) {
        Map<String, ObjectNode> done = new LinkedHashMap<>();
        if (path == null || !Files.exists(path)) return done;
        try {
            ObjectNode root = (ObjectNode) MAPPER.readTree(path.toFile());
            if (!signature.equals(root.path("signature").asText(""))) {
                throw new IllegalStateException("断点报告口径不一致");
            }
            for (JsonNode run : root.path("runs")) {
                if (run.isObject()) {
                    ObjectNode outcome = (ObjectNode) run;
                    done.put(outcomeKey(outcome.path("caseId").asText(),
                            outcome.path("arm").asText()), outcome);
                }
            }
        } catch (Exception e) {
            throw new IllegalStateException("G1 断点报告无法安全读取，已拒绝重跑已付费用例: "
                    + path.toAbsolutePath(), e);
        }
        return done;
    }

    private static List<SubtaskDelegationDataset.Spec> selectSpecsFromEnv() {
        List<SubtaskDelegationDataset.Spec> all = new ArrayList<>(SubtaskDelegationDataset.loadAll());
        List<String> errors = SubtaskDelegationDataset.validate(all);
        if (!errors.isEmpty()) throw new IllegalStateException("G1 数据集校验失败: " + errors);
        // G3-07：负样本（单文件、不该委派）单独开关，避免污染既有 10 例基线口径
        if ("1".equals(envOr(INCLUDE_NEGATIVES_ENV, ""))) {
            List<SubtaskDelegationDataset.Spec> negatives = SubtaskDelegationDataset.loadNegatives();
            List<String> negativeErrors = SubtaskDelegationDataset.validateNegatives(negatives);
            if (!negativeErrors.isEmpty()) {
                throw new IllegalStateException("G1 负样本校验失败: " + negativeErrors);
            }
            all.addAll(negatives);
        }
        Set<String> caseIds = parseIds(envOr(CASE_IDS_ENV, ""));
        if (!caseIds.isEmpty()) {
            all.removeIf(spec -> !caseIds.contains(spec.id()));
            Set<String> found = all.stream().map(SubtaskDelegationDataset.Spec::id)
                    .collect(java.util.stream.Collectors.toSet());
            Set<String> unknown = new LinkedHashSet<>(caseIds);
            unknown.removeAll(found);
            if (!unknown.isEmpty()) throw new IllegalArgumentException("未知 G1_CASE_IDS: " + unknown);
        }
        int defaultMax = caseIds.isEmpty() ? 1 : caseIds.size();
        int maxCases = intEnv(MAX_CASES_ENV, defaultMax);
        if (maxCases < 1 || maxCases > all.size()) {
            throw new IllegalArgumentException("G1_MAX_CASES 必须在 1.." + all.size() + "，实际=" + maxCases);
        }
        if (all.size() > maxCases) all = new ArrayList<>(all.subList(0, maxCases));
        if (all.isEmpty()) throw new IllegalArgumentException("没有匹配的 G1 用例");
        return List.copyOf(all);
    }

    private static Path writeFinalReport(ObjectNode report) throws IOException {
        Files.createDirectories(REPORT_DIR);
        Path path = REPORT_DIR.resolve("g1-subtask-delegation-"
                + LocalDateTime.now().format(STAMP) + ".json");
        Files.writeString(path, MAPPER.writeValueAsString(report) + System.lineSeparator(),
                StandardCharsets.UTF_8);
        return path;
    }

    private static String outcomeKey(String caseId, Arm arm) {
        return outcomeKey(caseId, arm.id);
    }

    private static String outcomeKey(String caseId, String arm) {
        return caseId + "|" + arm;
    }

    private static String readSubtaskId(AgentRun child) {
        try {
            return MAPPER.readTree(child.getRequestJson()).path("subtaskId").asText("");
        } catch (Exception e) {
            return "";
        }
    }

    private static long epochMillis(LocalDateTime value) {
        return value == null ? 0L : value.atZone(ZoneId.systemDefault()).toInstant().toEpochMilli();
    }

    private static int count(List<ObjectNode> runs, String field) {
        return (int) runs.stream().filter(run -> run.path(field).asBoolean()).count();
    }

    private static long sum(List<ObjectNode> runs, String field) {
        return runs.stream().mapToLong(run -> run.path(field).asLong()).sum();
    }

    private static double rate(int value, int total) {
        return total == 0 ? 0 : Math.round(value * 10000.0 / total) / 10000.0;
    }

    private static double average(long value, int total) {
        return total == 0 ? 0 : Math.round(value * 100.0 / total) / 100.0;
    }

    private static long median(List<Long> values) {
        if (values.isEmpty()) return 0;
        List<Long> sorted = new ArrayList<>(values);
        sorted.sort(Comparator.naturalOrder());
        int size = sorted.size();
        return size % 2 == 1 ? sorted.get(size / 2)
                : (sorted.get(size / 2 - 1) + sorted.get(size / 2)) / 2;
    }

    private static void compareRatio(ObjectNode target, String field, ObjectNode byArm,
                                     String numerator, String denominator, String metricField) {
        double top = byArm.path(numerator).path(metricField).asDouble();
        double bottom = byArm.path(denominator).path(metricField).asDouble();
        if (bottom == 0) target.putNull(field);
        else target.put(field, Math.round(top * 10000.0 / bottom) / 10000.0);
    }

    private static String truncate(String value, int max) {
        if (value == null || value.length() <= max) return value;
        return value.substring(0, max) + "…";
    }

    private static Set<String> parseIds(String raw) {
        Set<String> result = new LinkedHashSet<>();
        for (String value : raw.split(",")) {
            if (!value.trim().isEmpty()) result.add(value.trim());
        }
        return result;
    }

    private static String envOr(String name, String fallback) {
        String value = System.getenv(name);
        return value == null || value.isBlank() ? fallback : value.trim();
    }

    private static int intEnv(String name, int fallback) {
        try {
            return Integer.parseInt(envOr(name, String.valueOf(fallback)));
        } catch (NumberFormatException e) {
            return fallback;
        }
    }

    /** G4-03：暴露模式只接受 plan-driven，其余一律按 always，避免拼写错误悄悄改变灰度口径。 */
    static String exposureMode() {
        return EXPOSURE_PLAN_DRIVEN.equalsIgnoreCase(envOr(EXPOSURE_ENV, EXPOSURE_ALWAYS))
                ? EXPOSURE_PLAN_DRIVEN : EXPOSURE_ALWAYS;
    }

    /** G4-03：按 G1_ARMS 过滤执行臂；留空表示全部。未知臂直接报错，避免静默少跑偏指标。 */
    static List<Arm> selectedArms() {
        String raw = envOr(ARMS_ENV, "");
        if (raw.isBlank()) {
            return List.of(Arm.values());
        }
        Set<String> ids = parseIds(raw);
        List<Arm> arms = new ArrayList<>();
        for (Arm arm : Arm.values()) {
            if (ids.contains(arm.id)) {
                arms.add(arm);
            }
        }
        if (arms.isEmpty()) {
            throw new IllegalArgumentException("G1_ARMS 没有匹配的执行臂: " + raw);
        }
        Set<String> unknown = new LinkedHashSet<>(ids);
        unknown.removeAll(arms.stream().map(arm -> arm.id)
                .collect(java.util.stream.Collectors.toSet()));
        if (!unknown.isEmpty()) {
            throw new IllegalArgumentException("未知 G1_ARMS: " + unknown);
        }
        return List.copyOf(arms);
    }

    private static final class Capture implements ReActAgentService.StreamCallback {
        private final AgentRunService runs;
        private final ToolApprovalRegistry approvals;
        private final long runId;
        private final StringBuilder answer = new StringBuilder();
        private final List<SubtaskUpdate> updates = new CopyOnWriteArrayList<>();
        private final List<String> errors = new CopyOnWriteArrayList<>();
        private final java.util.concurrent.atomic.AtomicBoolean usageFlushed =
                new java.util.concurrent.atomic.AtomicBoolean();
        private long promptTokens;
        private long completionTokens;
        private int delegateCalls;
        private int toolFailures;
        /** G3-02：父 Agent 收到委派结果后是否又自己重读文件（转录依赖的客观信号） */
        private volatile boolean delegateResultSeen;
        private volatile boolean rereadAfterDelegate;
        private volatile ReActAgentService.Completion completion;
        private volatile Throwable failure;

        private Capture(AgentRunService runs, ToolApprovalRegistry approvals, long runId) {
            this.runs = runs;
            this.approvals = approvals;
            this.runId = runId;
        }

        @Override public void onThinking(String thought) { }
        @Override public void onChunk(String chunk) { answer.append(chunk); }
        @Override public void onToolCall(String toolName, String arguments) {
            if ("delegate_subtasks".equals(toolName)) {
                delegateCalls++;
            } else if (delegateResultSeen
                    && ("read_file".equals(toolName) || "search_files".equals(toolName))) {
                rereadAfterDelegate = true;
            }
        }
        @Override public void onToolResult(String toolName, ToolResult result) {
            if (!result.isSuccess()) toolFailures++;
            if ("delegate_subtasks".equals(toolName)) delegateResultSeen = true;
        }
        @Override public synchronized void onUsage(long prompt, long completion) {
            promptTokens += prompt;
            completionTokens += completion;
        }
        @Override public void onSubtask(SubtaskUpdate update) { updates.add(update); }
        @Override public void onCompletion(ReActAgentService.Completion value) { completion = value; }
        @Override public void onApprovalRequired(String approvalId, String tool,
                                                 com.capsule.agentkey.dto.ApprovalPreview preview,
                                                 String risk, long expiresAt) {
            runs.pauseForApproval(runId, approvalId, tool);
            approvals.resolve(approvalId, USER_ID, "APPROVE", false, null);
        }
        @Override public void onApprovalResolved(String approvalId, String decision,
                                                 String source, String batchId) {
            runs.resumeAfterApproval(runId, decision, source, batchId);
        }
        @Override public void onComplete() {
            try {
                flushUsageOnce();
                AgentRun current = runs.findById(runId).orElseThrow();
                if (completion == null) {
                    errors.add("missing completion");
                    runs.failIfActive(runId, "G1_MISSING_COMPLETION", "missing completion");
                } else if (!AgentRun.isTerminal(current.getState())) {
                    runs.succeedIfActive(runId, MAPPER.writeValueAsString(completion));
                }
            } catch (Exception e) {
                failure = e;
                errors.add(String.valueOf(e.getMessage()));
            }
        }
        @Override public void onError(Throwable error) {
            failure = error;
            errors.add(String.valueOf(error.getMessage()));
            try {
                flushUsageOnce();
            } catch (Exception usageError) {
                errors.add("记录异常前父 Run 用量失败: " + usageError.getMessage());
            }
            runs.failIfActive(runId, "G1_EXECUTION_ERROR", error.getMessage());
        }

        private void flushUsageOnce() {
            if (usageFlushed.compareAndSet(false, true)) {
                runs.recordUsage(runId, promptTokens, completionTokens);
            }
        }
    }

    /** 在 AgentClient 边界统计所有父子模型调用；active 含客户端内部重试退避，报告保留该语义。 */
    static final class MetricsClient implements AgentClient {
        private final AgentClient delegate;
        private final AtomicInteger active = new AtomicInteger();
        private final AtomicInteger maxActiveModelCalls = new AtomicInteger();
        private final List<CallMetric> calls = new CopyOnWriteArrayList<>();

        private MetricsClient(AgentClient delegate) {
            this.delegate = delegate;
        }

        @Override
        public StreamResult streamChat(String apiKey, String model, List<ObjectNode> messages,
                                       List<ToolCallback> toolCallbacks, String memorySummary,
                                       ModelCallOptions options, AgentStreamCallback callback) {
            CallMetric call = begin("STREAM");
            try {
                return delegate.streamChat(apiKey, model, messages, toolCallbacks, memorySummary,
                        options, wrap(callback, call));
            } catch (RuntimeException e) {
                call.error = String.valueOf(e.getMessage());
                throw e;
            } finally {
                end(call);
            }
        }

        @Override
        public String callSync(String apiKey, String model, List<ObjectNode> messages,
                               ModelCallOptions options) {
            CallMetric call = begin("SYNC");
            try {
                return delegate.callSync(apiKey, model, messages, options);
            } catch (RuntimeException e) {
                call.error = String.valueOf(e.getMessage());
                throw e;
            } finally {
                end(call);
            }
        }

        @Override
        public String callVision(String apiKey, String model, String instruction,
                                 List<String> imageDataUrls, ModelCallOptions options) {
            CallMetric call = begin("VISION");
            try {
                return delegate.callVision(apiKey, model, instruction, imageDataUrls, options);
            } catch (RuntimeException e) {
                call.error = String.valueOf(e.getMessage());
                throw e;
            } finally {
                end(call);
            }
        }

        private CallMetric begin(String kind) {
            CallMetric call = new CallMetric(kind, Thread.currentThread().getName());
            calls.add(call);
            int current = active.incrementAndGet();
            maxActiveModelCalls.accumulateAndGet(current, Math::max);
            return call;
        }

        private void end(CallMetric call) {
            call.finish();
            active.decrementAndGet();
        }

        private AgentStreamCallback wrap(AgentStreamCallback callback, CallMetric call) {
            return new AgentStreamCallback() {
                @Override public void onChunk(String chunk) {
                    call.appendOutput(chunk);
                    callback.onChunk(chunk);
                }
                @Override public void onToolCalls(List<ObjectNode> toolCalls) { callback.onToolCalls(toolCalls); }
                @Override public void onComplete() { callback.onComplete(); }
                @Override public void onError(Throwable error) {
                    call.error = String.valueOf(error.getMessage());
                    callback.onError(error);
                }
                @Override public void onUsage(long promptTokens, long completionTokens) {
                    call.usage(promptTokens, completionTokens, "REPORTED");
                    callback.onUsage(promptTokens, completionTokens);
                }
            };
        }

        ObjectNode toJson() {
            ObjectNode result = MAPPER.createObjectNode();
            long prompt = calls.stream().mapToLong(c -> c.promptTokens).sum();
            long completion = calls.stream().mapToLong(c -> c.completionTokens).sum();
            long modelMs = calls.stream().mapToLong(CallMetric::modelMs).sum();
            int usageCalls = (int) calls.stream().filter(c -> c.usageCalls > 0).count();
            result.put("modelCalls", calls.size());
            result.put("usageCalls", usageCalls);
            result.put("promptTokens", prompt);
            result.put("completionTokens", completion);
            result.put("totalTokens", prompt + completion);
            result.put("totalModelMs", modelMs);
            result.put("maxActiveModelCalls", maxActiveModelCalls.get());
            ArrayNode callJson = result.putArray("modelCallDetails");
            for (CallMetric call : calls) {
                ObjectNode node = callJson.addObject();
                node.put("kind", call.kind);
                node.put("thread", call.threadName);
                node.put("modelMs", call.modelMs());
                node.put("promptTokens", call.promptTokens);
                node.put("completionTokens", call.completionTokens);
                node.put("usageStatus", call.usageStatus());
                node.put("error", call.error);
            }
            return result;
        }
    }

    private static final class CallMetric {
        private final String kind;
        private final String threadName;
        private final long startedAt = System.nanoTime();
        private long endedAt;
        private long promptTokens;
        private long completionTokens;
        private int usageCalls;
        private final StringBuilder output = new StringBuilder();
        private volatile String error;
        private volatile String usageStatusOverride;

        private CallMetric(String kind, String threadName) {
            this.kind = kind;
            this.threadName = threadName;
        }

        private synchronized void appendOutput(String chunk) {
            output.append(chunk);
        }

        private synchronized void usage(long prompt, long completion, String status) {
            promptTokens += prompt;
            completionTokens += completion;
            usageCalls++;
            usageStatusOverride = status;
        }

        /**
         * G2-03：推断本次调用的用量来源。
         * <ul>
         *   <li>provider 上报过 usage → REPORTED；</li>
         *   <li>未上报但有部分输出 → ESTIMATED（StreamPublisher 会估算）；</li>
         *   <li>未上报且无输出 → UNKNOWN。</li>
         * </ul>
         */
        private String usageStatus() {
            if (usageStatusOverride != null) return usageStatusOverride;
            if (output.length() > 0) return "ESTIMATED";
            return "UNKNOWN";
        }

        private synchronized void finish() {
            endedAt = System.nanoTime();
        }

        private long modelMs() {
            long end = endedAt == 0 ? System.nanoTime() : endedAt;
            return (end - startedAt) / 1_000_000;
        }
    }
}
