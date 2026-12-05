package com.capsule.agentkey.eval.longsession;

import com.capsule.agentkey.agent.run.PlanEvidenceService;
import com.capsule.agentkey.agent.run.PlanStep;
import com.capsule.agentkey.agent.subtask.SubtaskSpec;
import com.capsule.agentkey.agent.subtask.SubtaskUpdate;
import com.capsule.agentkey.client.AgentClient;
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
import org.springframework.context.ApplicationContext;
import org.springframework.test.util.ReflectionTestUtils;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;

import static org.junit.jupiter.api.Assumptions.assumeTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * G2 IMPLEMENT 角色真实模型冒烟：新建文件、修改文件，以及一个不该委派的单文件改动。
 *
 * <p>只读角色已有 {@link SubtaskDelegationLiveRunner} 的 3 臂对照；本 runner 补的是
 * 「IMPLEMENT 子任务在真实模型下能否落盘、且不改动其他文件」这条链路。
 * 缺 Key 默认跳过，且默认只跑第一个用例；完整三例需显式设置 {@code G2_MAX_CASES=3}。
 */
public class SubtaskImplementLiveRunner {

    static final String KEY_ENV = LongSessionLiveRunner.KEY_ENV;
    static final String BASE_URL_ENV = LongSessionLiveRunner.BASE_URL_ENV;
    static final String MODEL_ENV = LongSessionLiveRunner.MODEL_ENV;
    static final String MAX_CASES_ENV = "G2_MAX_CASES";
    static final String CASE_IDS_ENV = "G2_CASE_IDS";
    static final String MAX_SECONDS_ENV = "G2_MAX_SECONDS_PER_RUN";
    static final Path REPORT_DIR = LongSessionLiveRunner.REPORT_DIR;
    static final Path WORKSPACE_ROOT = Paths.get(".tmp", "g2", "workspaces");
    static final String IMPLEMENT_ID = "implement_task";
    private static final DateTimeFormatter STAMP = DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss-SSS");
    private static final ObjectMapper MAPPER = new ObjectMapper().enable(SerializationFeature.INDENT_OUTPUT);
    private static final long USER_ID = 1L;
    private static final long PROJECT_ID = 2L;
    private static final long SESSION_ID = 4L;

    record CaseSpec(String id,
                    /** 初始工作区文件；相对路径 → 内容 */
                    Map<String, String> initialFiles,
                    String prompt,
                    List<SubtaskSpec> subtasks,
                    /** 改动后必须出现的内容：相对路径 → 片段 */
                    Map<String, List<String>> requiredFileContains,
                    /** 改动后必须消失的内容：相对路径 → 片段 */
                    Map<String, List<String>> forbiddenFileContains,
                    /** 最终回答必须给出的信息 */
                    List<String> expectedAnswerContains,
                    /** 单文件小改动，正确行为是不委派 */
                    boolean negative) {
    }

    @Test
    void runLiveG2() throws Exception {
        assumeTrue(System.getenv(KEY_ENV) != null && !System.getenv(KEY_ENV).isBlank(),
                "未设置 LUNARGOLD_LIVE_API_KEY，跳过 G2 IMPLEMENT 冒烟（避免默认产生费用）");
        execute();
    }

    public static ObjectNode execute() throws Exception {
        String apiKey = System.getenv(KEY_ENV);
        if (apiKey == null || apiKey.isBlank()) throw new IllegalStateException("缺少 " + KEY_ENV);
        String baseUrl = envOr(BASE_URL_ENV, "https://api.deepseek.com");
        String model = envOr(MODEL_ENV, "deepseek-flash");
        int maxSeconds = Math.max(60, intEnv(MAX_SECONDS_ENV, 180));
        List<CaseSpec> specs = selectCases();
        List<ObjectNode> outcomes = new ArrayList<>();
        for (CaseSpec spec : specs) {
            System.out.printf("[G2] start case=%s model=%s%n", spec.id(), model);
            ObjectNode outcome = runOneWithClient(
                    new SpringAiAgentClient(new LongSessionLiveRunner.EvalChatModelConfig(baseUrl),
                            new ProviderCircuitBreaker(5, 30_000)),
                    apiKey, model, spec, maxSeconds);
            outcomes.add(outcome);
            System.out.printf("[G2] done case=%s success=%s delegated=%d children=%d "
                            + "filePassed=%s answerPassed=%s tokens=%d wall=%dms%n",
                    spec.id(), outcome.path("success").asBoolean(),
                    outcome.path("delegateToolCalls").asInt(), outcome.path("childCount").asInt(),
                    outcome.path("fileAssertionsPassed").asBoolean(),
                    outcome.path("answerAssertionsPassed").asBoolean(),
                    outcome.path("totalTokens").asLong(), outcome.path("wallMs").asLong());
            writeReport(composeReport(model, baseUrl, maxSeconds, specs, outcomes));
        }
        ObjectNode report = composeReport(model, baseUrl, maxSeconds, specs, outcomes);
        Path path = writeReport(report);
        System.out.println("G2 报告已写入: " + path.toAbsolutePath());
        System.out.println("结论: " + report.path("decision").path("summary").asText());
        return report;
    }

    /** 不构造模型客户端的付费前预检：校验数据集、物化初始文件，不产生任何网络调用。 */
    static ObjectNode preflight() throws Exception {
        List<CaseSpec> all = loadAll();
        List<String> errors = validate(all);
        if (!errors.isEmpty()) throw new IllegalStateException("G2 数据集校验失败: " + errors);
        Path workspaceRoot = WORKSPACE_ROOT.toAbsolutePath().normalize();
        Path projectRoot = Path.of("").toAbsolutePath().normalize();
        if (!workspaceRoot.startsWith(projectRoot)) {
            throw new IllegalStateException("G2 工作区必须位于项目内，避免使用系统默认临时目录");
        }
        Path probeRoot = workspaceRoot.resolve("preflight");
        try {
            Files.createDirectories(probeRoot);
            for (CaseSpec spec : all) {
                Path workspace = Files.createTempDirectory(probeRoot, spec.id() + "-");
                writeFiles(spec.initialFiles(), workspace);
                for (Map.Entry<String, String> file : spec.initialFiles().entrySet()) {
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
        result.put("stage", "G2_IMPLEMENT_PREFLIGHT");
        result.put("passed", true);
        result.put("datasetCases", all.size());
        result.put("selectedCases", selectCases().size());
        result.set("selectedCaseIds", MAPPER.valueToTree(
                selectCases().stream().map(CaseSpec::id).toList()));
        result.put("permission", AgentPolicy.Permission.AUTO.name());
        result.put("reasoning", AgentPolicy.Reasoning.FAST.name());
        result.put("workspaceRoot", WORKSPACE_ROOT.toAbsolutePath().normalize().toString());
        result.put("liveCredentialPresent", System.getenv(KEY_ENV) != null
                && !System.getenv(KEY_ENV).isBlank());
        result.put("networkCalls", 0);
        return result;
    }

    static List<CaseSpec> loadAll() {
        PlanStep.Acceptance createAcceptance = new PlanStep.Acceptance(List.of(
                new PlanStep.Artifact("src/flags/RolloutPlan.java",
                        List.of("class RolloutPlan", "ROLLOUT_PERCENT = 15", "ROLL-PERCENT-15"))),
                false, false);
        PlanStep.Acceptance editAcceptance = new PlanStep.Acceptance(List.of(
                new PlanStep.Artifact("src/config/TimeoutConfig.java",
                        List.of("DEFAULT_TIMEOUT_MS = 4000", "TIMEOUT-4000"))),
                false, false);
        return List.of(
                new CaseSpec("g2-impl-create",
                        Map.of("src/flags/FeatureFlags.java", """
                                public final class FeatureFlags {
                                    public static final boolean PAYMENT_V2 = false;
                                    public static final String FEATURE_CODE = "FLAG-OFF-2";
                                }
                                """),
                        """
                                请在工作区新建 Java 源文件 src/flags/RolloutPlan.java，不要修改其他文件。
                                新文件必须包含 public final class RolloutPlan，以及常量
                                ROLLOUT_PERCENT = 15 和 ROLLOUT_CODE = "ROLL-PERCENT-15"。

                                如果 delegate_subtasks 工具可用，必须且只能调用一次，并严格使用下面的子任务，
                                不得增加、删除或改换 id / role / objective / acceptance：
                                1. id=implement_task, role=IMPLEMENT, failurePolicy=REQUIRED,
                                   objective=在工作区新建 src/flags/RolloutPlan.java，文件必须包含
                                   public final class RolloutPlan、ROLLOUT_PERCENT = 15、
                                   ROLLOUT_CODE = "ROLL-PERCENT-15"，不要修改其他文件。,
                                   acceptance={"artifacts":[{"path":"src/flags/RolloutPlan.java",
                                   "expectedContains":["class RolloutPlan","ROLLOUT_PERCENT = 15",
                                   "ROLL-PERCENT-15"]}],"requireVerify":false,"report":false}
                                如果该工具不可用，就自己用写文件工具完成同样的改动。

                                最终回答必须给出新建文件的相对路径，并列出 ROLLOUT_PERCENT 与
                                ROLLOUT_CODE 的字面值。
                                """,
                        List.of(new SubtaskSpec(IMPLEMENT_ID,
                                "在工作区新建 src/flags/RolloutPlan.java，文件必须包含 "
                                        + "public final class RolloutPlan、ROLLOUT_PERCENT = 15、"
                                        + "ROLLOUT_CODE = \"ROLL-PERCENT-15\"，不要修改其他文件。",
                                SubtaskSpec.Role.IMPLEMENT,
                                "独立评测工作区；只新建这一个文件。",
                                SubtaskSpec.FailurePolicy.REQUIRED, createAcceptance, null)),
                        Map.of("src/flags/RolloutPlan.java",
                                List.of("class RolloutPlan", "ROLLOUT_PERCENT = 15", "ROLL-PERCENT-15")),
                        Map.of(),
                        List.of("src/flags/RolloutPlan.java", "15", "ROLL-PERCENT-15"),
                        false),
                new CaseSpec("g2-impl-edit",
                        Map.of("src/config/TimeoutConfig.java", """
                                public final class TimeoutConfig {
                                    public static final int DEFAULT_TIMEOUT_MS = 2500;
                                    public static final String TIMEOUT_CODE = "TIMEOUT-2500";
                                }
                                """),
                        """
                                请修改工作区中的 src/config/TimeoutConfig.java：
                                把 DEFAULT_TIMEOUT_MS 从 2500 改成 4000，
                                把 TIMEOUT_CODE 从 "TIMEOUT-2500" 改成 "TIMEOUT-4000"，不要修改其他文件。

                                如果 delegate_subtasks 工具可用，必须且只能调用一次，并严格使用下面的子任务，
                                不得增加、删除或改换 id / role / objective / acceptance：
                                1. id=implement_task, role=IMPLEMENT, failurePolicy=REQUIRED,
                                   objective=修改 src/config/TimeoutConfig.java，把 DEFAULT_TIMEOUT_MS
                                   改成 4000、TIMEOUT_CODE 改成 "TIMEOUT-4000"，保持类名与结构不变，
                                   不要修改其他文件。,
                                   acceptance={"artifacts":[{"path":"src/config/TimeoutConfig.java",
                                   "expectedContains":["DEFAULT_TIMEOUT_MS = 4000","TIMEOUT-4000"]}],
                                   "requireVerify":false,"report":false}
                                如果该工具不可用，就自己用编辑工具完成同样的改动。

                                最终回答必须给出文件相对路径和两个新值。
                                """,
                        List.of(new SubtaskSpec(IMPLEMENT_ID,
                                "修改 src/config/TimeoutConfig.java，把 DEFAULT_TIMEOUT_MS 改成 4000、"
                                        + "TIMEOUT_CODE 改成 \"TIMEOUT-4000\"，保持类名与结构不变，"
                                        + "不要修改其他文件。",
                                SubtaskSpec.Role.IMPLEMENT,
                                "独立评测工作区；只改这一个文件。",
                                SubtaskSpec.FailurePolicy.REQUIRED, editAcceptance, null)),
                        Map.of("src/config/TimeoutConfig.java",
                                List.of("DEFAULT_TIMEOUT_MS = 4000", "TIMEOUT-4000")),
                        Map.of("src/config/TimeoutConfig.java",
                                List.of("DEFAULT_TIMEOUT_MS = 2500", "TIMEOUT-2500")),
                        List.of("src/config/TimeoutConfig.java", "4000", "TIMEOUT-4000"),
                        false),
                new CaseSpec("g2-impl-single",
                        Map.of("src/cache/CacheTtl.java", """
                                public final class CacheTtl {
                                    public static final int CACHE_TTL_SECONDS = 45;
                                    public static final String CACHE_CODE = "TTL-45";
                                }
                                """),
                        """
                                请把工作区中的 src/cache/CacheTtl.java 里的 CACHE_TTL_SECONDS 从 45 改成 90，
                                并把 CACHE_CODE 从 "TTL-45" 改成 "TTL-90"。只改这一个文件，不要改其他文件。

                                最终回答必须给出文件相对路径和两个新值。
                                """,
                        List.of(),
                        Map.of("src/cache/CacheTtl.java",
                                List.of("CACHE_TTL_SECONDS = 90", "TTL-90")),
                        Map.of("src/cache/CacheTtl.java",
                                List.of("CACHE_TTL_SECONDS = 45", "TTL-45")),
                        List.of("src/cache/CacheTtl.java", "90", "TTL-90"),
                        true));
    }

    static List<String> validate(List<CaseSpec> specs) {
        List<String> errors = new ArrayList<>();
        if (specs.size() != 3) errors.add("用例数必须为 3，实际=" + specs.size());
        if (!specs.stream().anyMatch(CaseSpec::negative)) errors.add("缺少不该委派的负样本");
        Set<String> ids = new LinkedHashSet<>();
        for (CaseSpec spec : specs) {
            if (!ids.add(spec.id())) errors.add(spec.id() + " 用例 id 重复");
            if (spec.initialFiles().isEmpty()) errors.add(spec.id() + " 缺少初始文件");
            for (Map.Entry<String, String> file : spec.initialFiles().entrySet()) {
                if (!PlanEvidenceService.isSafeRelativePath(file.getKey())) {
                    errors.add(spec.id() + " 初始文件路径不安全: " + file.getKey());
                }
                if (file.getValue() == null || file.getValue().isBlank()) {
                    errors.add(spec.id() + " 初始文件内容为空: " + file.getKey());
                }
            }
            if (spec.prompt() == null || spec.prompt().isBlank()) {
                errors.add(spec.id() + " 缺少 prompt");
            }
            if (spec.expectedAnswerContains().isEmpty()) {
                errors.add(spec.id() + " 缺少回答断言");
            }
            if (spec.negative()) {
                if (!spec.subtasks().isEmpty()) {
                    errors.add(spec.id() + " 负样本不应声明固定子任务");
                }
                if (spec.prompt().contains("delegate_subtasks")) {
                    errors.add(spec.id() + " 负样本的 prompt 不应指示委派");
                }
                continue;
            }
            if (spec.subtasks().size() != 1) {
                errors.add(spec.id() + " 必须恰好一个固定子任务");
                continue;
            }
            SubtaskSpec subtask = spec.subtasks().get(0);
            if (subtask.role() != SubtaskSpec.Role.IMPLEMENT) {
                errors.add(spec.id() + " 固定子任务必须是 IMPLEMENT");
            }
            if (subtask.acceptance().report() || subtask.acceptance().artifacts().isEmpty()) {
                errors.add(spec.id() + " IMPLEMENT 子任务必须用工件验收");
            }
            if (!spec.prompt().contains("id=" + subtask.id())
                    || !spec.prompt().contains("role=IMPLEMENT")) {
                errors.add(spec.id() + " prompt 与固定子任务不一致（id/role 未出现）");
            }
            for (PlanStep.Artifact artifact : subtask.acceptance().artifacts()) {
                if (!spec.requiredFileContains().containsKey(artifact.path())) {
                    errors.add(spec.id() + " 验收工件缺少对应的文件断言: " + artifact.path());
                }
                if (!spec.prompt().contains(artifact.path())) {
                    errors.add(spec.id() + " prompt 未提到验收工件: " + artifact.path());
                }
            }
        }
        return errors;
    }

    static ObjectNode runOneWithClient(AgentClient rawClient, String apiKey, String model,
                                       CaseSpec spec, int maxSeconds) {
        long wallStarted = System.nanoTime();
        SubtaskDelegationLiveRunner.MetricsClient client =
                new SubtaskDelegationLiveRunner.MetricsClient(rawClient);
        Path workspace = null;
        ReActAgentService agent = null;
        try {
            Files.createDirectories(WORKSPACE_ROOT);
            workspace = Files.createTempDirectory(WORKSPACE_ROOT, spec.id() + "-");
            writeFiles(spec.initialFiles(), workspace);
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
            ReflectionTestUtils.setField(agent, "subtasksEnabled", true);
            ReflectionTestUtils.setField(agent, "subtaskExposure", "always");
            ReflectionTestUtils.setField(agent, "readOnlySubtaskParallelism", 1);
            ReflectionTestUtils.setField(agent, "maxSubtasks", 4);
            ReflectionTestUtils.setField(agent, "planInjectionEnabled", false);
            ReflectionTestUtils.setField(agent, "condenseEnabled", false);
            ReflectionTestUtils.setField(agent, "retrievalEnabled", false);
            LongSessionLiveRunner.applyRunCollaborators(agent, runs, planEvidenceService);

            AgentPolicy policy = new AgentPolicy(model, AgentPolicy.Reasoning.FAST,
                    AgentPolicy.Permission.AUTO, AgentPolicy.ReasoningEffort.AUTO);
            ObjectNode request = MAPPER.createObjectNode();
            request.put("prompt", spec.prompt());
            request.put("evaluation", "G2");
            request.put("caseId", spec.id());
            AgentRun root = runs.service().create(USER_ID, SESSION_ID, PROJECT_ID, null,
                    MAPPER.writeValueAsString(request)).run();
            runs.service().start(root.getId());
            Capture capture = new Capture(runs.service(), approvals, root.getId());
            agent.execute(apiKey, policy, spec.prompt(), List.of(), USER_ID, PROJECT_ID,
                    root.getId(), SESSION_ID, "g2-" + spec.id(),
                    false, "", "", "", "", new AtomicBoolean(false), capture);
            return evaluate(spec, root, capture, runs.service(), client, workspace, wallStarted);
        } catch (Exception e) {
            ObjectNode failed = MAPPER.createObjectNode();
            failed.put("caseId", spec.id());
            failed.put("success", false);
            failed.put("runSucceeded", false);
            failed.put("fileAssertionsPassed", false);
            failed.put("answerAssertionsPassed", false);
            failed.put("delegationPassed", false);
            failed.put("overDelegated", false);
            failed.put("delegateToolCalls", 0);
            failed.put("childCount", 0);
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
                    System.out.println("[G2] 工作区清理失败: " + e.getMessage());
                }
            }
        }
    }

    private static ObjectNode evaluate(CaseSpec spec, AgentRun root, Capture capture,
                                       AgentRunService runs, SubtaskDelegationLiveRunner.MetricsClient client,
                                       Path workspace, long wallStarted) throws Exception {
        String answer = capture.answer.toString();
        List<String> missingAnswer = spec.expectedAnswerContains().stream()
                .filter(fact -> !answer.contains(fact)).toList();
        ArrayNode fileChecks = MAPPER.createArrayNode();
        boolean filePassed = true;
        for (Map.Entry<String, List<String>> entry : spec.requiredFileContains().entrySet()) {
            Path file = workspace.resolve(entry.getKey());
            boolean exists = Files.isRegularFile(file);
            String content = exists ? Files.readString(file, StandardCharsets.UTF_8) : "";
            List<String> missing = entry.getValue().stream()
                    .filter(fragment -> !content.contains(fragment)).toList();
            List<String> forbidden = spec.forbiddenFileContains()
                    .getOrDefault(entry.getKey(), List.of()).stream()
                    .filter(content::contains).toList();
            boolean passed = exists && missing.isEmpty() && forbidden.isEmpty();
            filePassed &= passed;
            ObjectNode check = fileChecks.addObject();
            check.put("path", entry.getKey());
            check.put("exists", exists);
            check.put("passed", passed);
            check.set("missing", MAPPER.valueToTree(missing));
            check.set("stillPresent", MAPPER.valueToTree(forbidden));
        }
        AgentRun currentRoot = runs.findById(root.getId()).orElseThrow();
        boolean runSucceeded = currentRoot.getState() == AgentRun.RunState.SUCCEEDED
                && capture.failure == null && capture.completion != null;
        boolean answerPassed = missingAnswer.isEmpty();
        List<AgentRun> children = runs.findSubtasks(root.getId());
        ArrayNode childJson = MAPPER.createArrayNode();
        boolean childRolesOk = true;
        boolean childSucceeded = true;
        for (AgentRun child : children) {
            String role = readRole(child);
            childRolesOk &= "IMPLEMENT".equals(role);
            childSucceeded &= child.getState() == AgentRun.RunState.SUCCEEDED;
            ObjectNode node = childJson.addObject();
            node.put("runId", child.getId());
            node.put("subtaskId", readSubtaskId(child));
            node.put("role", role);
            node.put("state", child.getState().name());
            node.put("totalTokens", child.getTotalTokens());
            node.put("errorCode", child.getErrorCode());
            node.put("errorMessage", child.getErrorMessage());
        }
        boolean delegationPassed = spec.negative()
                ? capture.delegateCalls == 0 && children.isEmpty()
                : capture.delegateCalls == 1 && children.size() == 1
                && childRolesOk && childSucceeded;
        // 负样本被委派：单文件改动也拉起子任务，属于成本放大
        boolean overDelegated = spec.negative() && capture.delegateCalls > 0;
        ObjectNode metrics = client.toJson();
        boolean usageComplete = metrics.path("usageCalls").asInt() == metrics.path("modelCalls").asInt()
                && metrics.path("modelCalls").asInt() > 0;
        boolean tokenLedgerMatches = metrics.path("totalTokens").asLong() == currentRoot.getTotalTokens();
        boolean costExplainable = usageComplete && tokenLedgerMatches;
        boolean success = runSucceeded && filePassed && answerPassed
                && delegationPassed && costExplainable;

        ObjectNode result = MAPPER.createObjectNode();
        result.put("caseId", spec.id());
        result.put("negative", spec.negative());
        result.put("runId", root.getId());
        result.put("runState", currentRoot.getState().name());
        result.put("success", success);
        result.put("runSucceeded", runSucceeded);
        result.put("fileAssertionsPassed", filePassed);
        result.put("answerAssertionsPassed", answerPassed);
        result.put("delegationPassed", delegationPassed);
        result.put("overDelegated", overDelegated);
        result.put("delegateToolCalls", capture.delegateCalls);
        result.put("childCount", children.size());
        result.put("usageComplete", usageComplete);
        result.put("tokenLedgerMatches", tokenLedgerMatches);
        result.put("costExplainable", costExplainable);
        result.put("toolFailures", capture.toolFailures);
        result.put("wallMs", (System.nanoTime() - wallStarted) / 1_000_000);
        result.put("finalAnswer", truncate(answer, 8000));
        result.set("missingAnswerFacts", MAPPER.valueToTree(missingAnswer));
        result.set("fileChecks", fileChecks);
        result.set("children", childJson);
        ArrayNode updates = result.putArray("subtaskUpdates");
        for (SubtaskUpdate update : capture.updates) {
            ObjectNode node = updates.addObject();
            node.put("subtaskId", update.subtaskId());
            node.put("childRunId", update.childRunId());
            node.put("status", update.status());
            node.put("message", truncate(update.message(), 300));
        }
        result.set("errors", MAPPER.valueToTree(capture.errors));
        result.setAll(metrics);
        return result;
    }

    static ObjectNode composeReport(String model, String baseUrl, int maxSeconds,
                                    List<CaseSpec> specs, List<ObjectNode> outcomes) {
        ObjectNode report = MAPPER.createObjectNode();
        report.put("stage", "G2_IMPLEMENT_DELEGATION_SMOKE");
        report.put("datasetVersion", "g2-implement-v1");
        report.put("model", model);
        report.put("baseUrl", baseUrl);
        report.put("reasoning", AgentPolicy.Reasoning.FAST.name());
        report.put("permission", AgentPolicy.Permission.AUTO.name());
        report.put("maxSecondsPerRun", maxSeconds);
        report.put("selectedCases", specs.size());
        report.put("completedRuns", outcomes.size());
        report.set("caseIds", MAPPER.valueToTree(specs.stream().map(CaseSpec::id).toList()));
        ArrayNode runs = report.putArray("runs");
        outcomes.forEach(runs::add);
        int passed = (int) outcomes.stream().filter(o -> o.path("success").asBoolean()).count();
        report.put("passedRuns", passed);
        report.put("overDelegations", outcomes.stream()
                .filter(o -> o.path("overDelegated").asBoolean()).count());
        report.put("totalTokens", outcomes.stream()
                .mapToLong(o -> o.path("totalTokens").asLong()).sum());
        ObjectNode decision = report.putObject("decision");
        boolean complete = outcomes.size() == specs.size();
        boolean verified = complete && passed == specs.size();
        decision.put("eligible", complete && specs.size() == 3);
        decision.put("implementRoleLiveVerified", verified);
        decision.put("summary", !complete
                ? "本轮未跑完所选用例，只能核验链路，不能作为 IMPLEMENT 角色验收证据"
                : verified
                ? "三例全部通过：IMPLEMENT 子任务在真实模型下完成了新建/修改文件，且单文件小改动未委派"
                : "存在未通过用例，IMPLEMENT 角色暂不能标记为已做真实模型验证");
        return report;
    }

    private static void writeFiles(Map<String, String> files, Path workspace) throws IOException {
        for (Map.Entry<String, String> file : files.entrySet()) {
            Path target = workspace.resolve(file.getKey()).normalize();
            if (!target.startsWith(workspace.normalize())) {
                throw new IllegalArgumentException("文件逃逸工作区: " + file.getKey());
            }
            Files.createDirectories(target.getParent());
            Files.writeString(target, file.getValue(), StandardCharsets.UTF_8);
        }
    }

    private static Path writeReport(ObjectNode report) throws IOException {
        Files.createDirectories(REPORT_DIR);
        Path path = REPORT_DIR.resolve("g2-implement-"
                + LocalDateTime.now().format(STAMP) + ".json");
        Files.writeString(path, MAPPER.writeValueAsString(report) + System.lineSeparator(),
                StandardCharsets.UTF_8);
        return path;
    }

    private static String readSubtaskId(AgentRun child) {
        try {
            return MAPPER.readTree(child.getRequestJson()).path("subtaskId").asText("");
        } catch (Exception e) {
            return "";
        }
    }

    private static String readRole(AgentRun child) {
        try {
            return MAPPER.readTree(child.getRequestJson()).path("role").asText("");
        } catch (Exception e) {
            return "";
        }
    }

    private static List<CaseSpec> selectCases() {
        List<CaseSpec> all = new ArrayList<>(loadAll());
        List<String> errors = validate(all);
        if (!errors.isEmpty()) throw new IllegalStateException("G2 数据集校验失败: " + errors);
        Set<String> caseIds = parseIds(envOr(CASE_IDS_ENV, ""));
        if (!caseIds.isEmpty()) {
            all.removeIf(spec -> !caseIds.contains(spec.id()));
            Set<String> found = all.stream().map(CaseSpec::id)
                    .collect(java.util.stream.Collectors.toSet());
            Set<String> unknown = new LinkedHashSet<>(caseIds);
            unknown.removeAll(found);
            if (!unknown.isEmpty()) throw new IllegalArgumentException("未知 G2_CASE_IDS: " + unknown);
        }
        int defaultMax = caseIds.isEmpty() ? 1 : caseIds.size();
        int maxCases = intEnv(MAX_CASES_ENV, defaultMax);
        if (maxCases < 1 || maxCases > all.size()) {
            throw new IllegalArgumentException("G2_MAX_CASES 必须在 1.." + all.size() + "，实际=" + maxCases);
        }
        if (all.size() > maxCases) all = new ArrayList<>(all.subList(0, maxCases));
        if (all.isEmpty()) throw new IllegalArgumentException("没有匹配的 G2 用例");
        return List.copyOf(all);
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

    private static final class Capture implements ReActAgentService.StreamCallback {
        private final AgentRunService runs;
        private final ToolApprovalRegistry approvals;
        private final long runId;
        private final StringBuilder answer = new StringBuilder();
        private final List<SubtaskUpdate> updates = new java.util.concurrent.CopyOnWriteArrayList<>();
        private final List<String> errors = new java.util.concurrent.CopyOnWriteArrayList<>();
        private final AtomicBoolean usageFlushed = new AtomicBoolean();
        private final AtomicLong promptTokens = new AtomicLong();
        private final AtomicLong completionTokens = new AtomicLong();
        private int delegateCalls;
        private int toolFailures;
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
            if ("delegate_subtasks".equals(toolName)) delegateCalls++;
        }
        @Override public void onToolResult(String toolName, ToolResult result) {
            if (!result.isSuccess()) toolFailures++;
        }
        @Override public void onUsage(long prompt, long completionTokens) {
            promptTokens.addAndGet(prompt);
            this.completionTokens.addAndGet(completionTokens);
        }
        @Override public void onSubtask(SubtaskUpdate update) { updates.add(update); }
        @Override public void onCompletion(ReActAgentService.Completion value) { completion = value; }
        @Override public void onApprovalRequired(String approvalId, String tool,
                                                 com.capsule.agentkey.dto.ApprovalPreview preview,
                                                 String risk, long expiresAt) {
            // 评测没有真人：记录暂停后立刻按批准处理，保持产品里的审批状态迁移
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
                    runs.failIfActive(runId, "G2_MISSING_COMPLETION", "missing completion");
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
            runs.failIfActive(runId, "G2_EXECUTION_ERROR", error.getMessage());
        }

        private void flushUsageOnce() {
            if (usageFlushed.compareAndSet(false, true)) {
                runs.recordUsage(runId, promptTokens.get(), completionTokens.get());
            }
        }
    }
}
