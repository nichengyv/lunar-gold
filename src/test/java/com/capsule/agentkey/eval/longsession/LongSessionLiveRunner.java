package com.capsule.agentkey.eval.longsession;

import com.capsule.agentkey.agent.run.PlanEvidenceService;
import com.capsule.agentkey.agent.run.RunCheckpoint;
import com.capsule.agentkey.client.AgentClient;
import com.capsule.agentkey.client.AgentStreamCallback;
import com.capsule.agentkey.client.ModelCallOptions;
import com.capsule.agentkey.client.ProviderCircuitBreaker;
import com.capsule.agentkey.client.SpringAiAgentClient;
import com.capsule.agentkey.config.AgentDiagnosticsProperties;
import com.capsule.agentkey.config.AgentRepoMapProperties;
import com.capsule.agentkey.config.AgentVerifyProperties;
import com.capsule.agentkey.config.SpringAiChatModelConfig;
import com.capsule.agentkey.diagnostics.DiagnosticsService;
import com.capsule.agentkey.diagnostics.JavacDiagnosticsProvider;
import com.capsule.agentkey.entity.AgentRun;
import com.capsule.agentkey.entity.AgentRunEvent;
import com.capsule.agentkey.entity.ChatMessage;
import com.capsule.agentkey.entity.Project;
import com.capsule.agentkey.mcp.McpToolBridge;
import com.capsule.agentkey.repository.AgentRuleRepository;
import com.capsule.agentkey.repository.AgentRunEventRepository;
import com.capsule.agentkey.repository.AgentRunRepository;
import com.capsule.agentkey.repository.PendingFileChangeRepository;
import com.capsule.agentkey.service.AgentPolicy;
import com.capsule.agentkey.service.AgentRunService;
import com.capsule.agentkey.service.CapabilityService;
import com.capsule.agentkey.service.CommandService;
import com.capsule.agentkey.service.DocumentService;
import com.capsule.agentkey.service.ProjectService;
import com.capsule.agentkey.service.PromptCatalog;
import com.capsule.agentkey.service.ReActAgentService;
import com.capsule.agentkey.service.RepoMapService;
import com.capsule.agentkey.service.ScopeConstraintService;
import com.capsule.agentkey.service.SessionPermissionTracker;
import com.capsule.agentkey.service.ToolApprovalRegistry;
import com.capsule.agentkey.service.WorkspaceFileService;
import com.capsule.agentkey.service.sandbox.ProcessSandbox;
import com.capsule.agentkey.service.index.CodeIndexService;
import com.capsule.agentkey.service.index.LightweightCodeIndexer;
import com.capsule.agentkey.tool.AskUserQuestionSchemaTool;
import com.capsule.agentkey.tool.AskUserQuestionTool;
import com.capsule.agentkey.tool.EditFileTool;
import com.capsule.agentkey.tool.FileChange;
import com.capsule.agentkey.tool.ListDirTool;
import com.capsule.agentkey.tool.ReadFileTool;
import com.capsule.agentkey.tool.SearchFilesTool;
import com.capsule.agentkey.tool.ToolRegistry;
import com.capsule.agentkey.tool.ToolResult;
import com.capsule.agentkey.tool.RunCommandTool;
import com.capsule.agentkey.tool.UpdatePlanTool;
import com.capsule.agentkey.tool.WorkspaceContext;
import com.capsule.agentkey.tool.WriteFileTool;
import com.capsule.agentkey.verify.VerifyService;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import io.micrometer.observation.ObservationRegistry;
import org.junit.jupiter.api.Test;
import org.springframework.ai.chat.model.ChatModel;
import org.springframework.ai.model.tool.ToolCallingManager;
import org.springframework.ai.openai.OpenAiChatModel;
import org.springframework.ai.openai.OpenAiChatOptions;
import org.springframework.ai.tool.ToolCallback;
import org.springframework.context.ApplicationContext;
import org.springframework.mock.env.MockEnvironment;
import org.springframework.test.util.ReflectionTestUtils;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assumptions.assumeTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * P7-02 真实模型长会话基线。缺 Key 默认跳过；每次真实执行都必须显式设置环境变量。
 * 数据集、usage、工具覆盖和失败归因均落盘，不用脚本模型或字符估算冒充结果。
 *
 * <p>R7b live 验证：设置 {@code P7_02_RESUME=on} 后，每个 case 会先跑一次「直接执行」，
 * 再在全新工作区跑一次「首个 CHECKPOINT 写入后模拟进程崩溃 → 显式续跑」。
 * 续跑中断点由 {@link ResumeCrashClient} 在下一轮模型调用前抛出，语义等价于进程重启：
 * Run 落为 FAILED/PROCESS_RESTARTED，必须走 {@code resumeInterrupted} 才能继续。
 * 完成率与 token/耗时下限由 {@link LongSessionResumeGate} 预注册阈值判定。
 */
public class LongSessionLiveRunner {

    static final String KEY_ENV = "LUNARGOLD_LIVE_API_KEY";
    static final String BASE_URL_ENV = "LUNARGOLD_LIVE_BASE_URL";
    static final String MODEL_ENV = "LUNARGOLD_LIVE_MODEL";
    static final String LEVELS_ENV = "P7_02_LEVELS";
    static final String REPEATS_ENV = "P7_02_REPEATS";
    static final String ASK_USER_ENV = "P7_02_ASK_USER";
    static final String MAX_SECONDS_ENV = "P7_02_MAX_SECONDS_PER_TURN";
    /** 与 application.yml 的 workspace.command.allowed 默认值保持一致，评测不额外放宽白名单 */
    static final String EVAL_ALLOWED_COMMANDS =
            "npm,npx,node,pnpm,yarn,git,mvn,mvnw,java,javac,gradle,gradlew,python,python3,pip,pip3,"
                    + "pytest,go,dotnet,cargo,make,cmake,tsc,vite";
    /** R5 A/B：计划软注入与三层压缩的显式开关，默认关闭，避免基线被无意改变 */
    static final String PLAN_INJECTION_ENV = "P7_02_PLAN_INJECTION";
    static final String CONDENSE_ENV = "P7_02_CONDENSE";
    /** R5 A/B：压缩滑窗（字符）；L2 的 prompt 峰值约 1 万 tokens，默认值不会触发，需要显式调低 */
    static final String CONDENSE_WINDOW_ENV = "P7_02_CONDENSE_WINDOW_CHARS";
    /**
     * A2 验收：临时压低模型窗口（tokens）；0 = 用产品默认 128k。
     *
     * <p>真实数据集的 prompt 峰值远低于 128k，不压低窗口就永远触发不了压缩；
     * 压到 4 万可让 L3 用例在「接近窗口」的真实条件下触发一次压缩并完成收口，
     * 窗口值随报告落盘（model_window_tokens），比较批次时先看它。
     */
    static final String MODEL_WINDOW_ENV = "P7_02_MODEL_WINDOW_TOKENS";
    static final Path REPORT_DIR = Paths.get("eval", "runtime-reports");
    /** R7a：上一版 n≥10 基线；存在时才做 token/耗时/成功率退化比较 */
    static final Path BASELINE_PATH = Paths.get("eval", "baselines", "long-session-baseline.json");
    static final String BASELINE_ENV = "P7_02_BASELINE";
    /** R7b live 验证：续跑 A/B 开关；默认关闭，开启后同一批 case 同时跑直接执行与中断续跑 */
    static final String RESUME_ENV = "P7_02_RESUME";
    /**
     * 批次断点续跑：每跑完一个 case 就把结果落到断点报告文件，进程中断后重跑同一配置会跳过已完成用例。
     *
     * <p>与 {@link #RESUME_ENV} 不是一回事：那个是「Run 中断后续跑」的产品能力 A/B，
     * 这里是评测批次自身的续跑，默认开启（关闭传 {@code off}）。
     */
    static final String BATCH_RESUME_ENV = "P7_02_BATCH_RESUME";
    /** 冒烟用：每层最多执行多少个 case（0=不限）；不改变预注册阈值，只用于付费前验证链路 */
    static final String MAX_CASES_ENV = "P7_02_MAX_CASES";
    /**
     * 逗号分隔的数据集 baseId（如 {@code l3-cumulative-memory,repo-l3-payment-adapters}）。
     *
     * <p>没有它就只能靠 {@code P7_02_MAX_CASES} 按加载顺序取前 N 个，无法跳到后面某个数据集，
     * 也就没法按数据集分片跑——而同一数据集的 10 个副本内容完全相同，跑 10 次只是在测抖动。
     */
    static final String DATASET_IDS_ENV = "P7_02_DATASET_IDS";
    /**
     * 逗号分隔的精确 case id（如 {@code repo-l1-billing-rounding#r04}）。
     *
     * <p>用于隔离验证：只跑某一个副本，排除跨用例状态残留的干扰。
     */
    static final String CASE_IDS_ENV = "P7_02_CASE_IDS";

    private static final ObjectMapper MAPPER = new ObjectMapper().enable(SerializationFeature.INDENT_OUTPUT);
    /**
     * 成功率口径标记：{@code success} 只看「交付是否达成」（工件齐全 + 无执行错误）。
     *
     * <p>计划收口、工具踩坑、审批/scope、计划更新次数等过程要求仍逐项核对，但只记
     * {@code processPassed} / {@code engagementFailures}，不再让 {@code success} 与统计门禁
     * 把「活干完了但过程不干净」算成没干完（11-29 首批 30 例的 `l2#r01`、`repo-l3#r04`）。
     */
    static final String SUCCESS_SEMANTICS = "outcome_only";
    /** 评测侧显式开启的计划未完成拦截次数（产品默认 0=关闭） */
    static final int PLAN_NUDGE_ATTEMPTS = 2;
    private static final DateTimeFormatter STAMP = DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss-SSS");
    private static final long USER_ID = 1L;
    private static final long PROJECT_ID = 2L;
    private static final long SESSION_ID = 3L;

    @Test
    void runLiveBaseline() throws Exception {
        assumeTrue(System.getenv(KEY_ENV) != null && !System.getenv(KEY_ENV).isBlank(),
                "未设置 LUNARGOLD_LIVE_API_KEY，跳过 P7-02 真实模型基线（避免默认产生费用）");
        execute();
    }

    public static ObjectNode execute() throws Exception {
        String apiKey = System.getenv(KEY_ENV);
        if (apiKey == null || apiKey.isBlank()) throw new IllegalStateException("缺少 " + KEY_ENV);
        String baseUrl = envOr(BASE_URL_ENV, "https://api.deepseek.com");
        String model = envOr(MODEL_ENV, "deepseek-flash");
        int repeats = Math.max(1, intEnv(REPEATS_ENV, 1));
        boolean askUser = "on".equalsIgnoreCase(envOr(ASK_USER_ENV, "off"));
        long maxSeconds = Math.max(30, intEnv(MAX_SECONDS_ENV, 300));
        boolean planInjection = "on".equalsIgnoreCase(envOr(PLAN_INJECTION_ENV, "off"));
        boolean condense = "on".equalsIgnoreCase(envOr(CONDENSE_ENV, "off"));
        int condenseWindowChars = Math.max(4_000, intEnv(CONDENSE_WINDOW_ENV, 120_000));
        boolean resumeMode = "on".equalsIgnoreCase(envOr(RESUME_ENV, "off"));
        int maxCasesPerLevel = Math.max(0, intEnv(MAX_CASES_ENV, 0));
        Set<String> levels = parseLevels(envOr(LEVELS_ENV, "L1"));

        List<LongSessionDataset.Spec> specs = new ArrayList<>(LongSessionDataset.loadAll());
        List<String> validation = LongSessionDataset.validate(specs);
        if (!validation.isEmpty()) throw new IllegalStateException("数据集校验失败: " + validation);
        specs.removeIf(spec -> !levels.contains(spec.level()));
        Set<String> datasetIds = parseIds(envOr(DATASET_IDS_ENV, ""));
        if (!datasetIds.isEmpty()) {
            specs.removeIf(spec -> !datasetIds.contains(LongSessionDataset.baseId(spec.id())));
        }
        Set<String> caseIds = parseIds(envOr(CASE_IDS_ENV, ""));
        if (!caseIds.isEmpty()) {
            specs.removeIf(spec -> !caseIds.contains(spec.id()));
        }
        if (maxCasesPerLevel > 0) {
            Map<String, Integer> taken = new HashMap<>();
            specs.removeIf(spec -> taken.merge(spec.level(), 1, Integer::sum) > maxCasesPerLevel);
        }
        if (specs.isEmpty()) throw new IllegalArgumentException("没有匹配的数据集: " + levels);

        // 付费调用前的前置检查：渲染后的 prompt 不允许残留 {xxx} 占位符。
        // 上一轮基线就是因为 {first}/{last} 未替换，模型只能猜区间，导致整个结论作废。
        assertNoPlaceholders(specs);

        List<RunOutcome> outcomes = new ArrayList<>();
        List<RunOutcome> resumeOutcomes = new ArrayList<>();
        // 批次断点：指纹覆盖所有会影响 case 集合或口径的开关；任一变化就换文件，避免混口径
        boolean batchResume = !"off".equalsIgnoreCase(envOr(BATCH_RESUME_ENV, "on"));
        List<String> plannedCases = specs.stream().map(LongSessionDataset.Spec::id).toList();
        String signature = resumeSignature(model, baseUrl, levels, repeats, askUser, planInjection,
                condense, condenseWindowChars, maxSeconds, plannedCases);
        Path partialPath = partialPath(signature);
        Map<String, ObjectNode> previous = batchResume ? loadPartial(partialPath, signature) : Map.of();
        if (!previous.isEmpty()) {
            System.out.printf("[P7-02] 批次续跑：断点报告已有 %d 个用例，跳过它们（%s）%n",
                    previous.size(), partialPath.toAbsolutePath());
        }
        int totalCases = plannedCases.size() * repeats;
        for (int repeat = 1; repeat <= repeats; repeat++) {
            for (LongSessionDataset.Spec spec : specs) {
                ObjectNode done = previous.get(caseKey(spec.id(), repeat));
                if (done != null) {
                    outcomes.add(new RunOutcome(done, done.path("success").asBoolean(),
                            done.path("failureAttribution").asText()));
                    System.out.printf("[P7-02] skip case=%s repeat=%d（断点已有结果）%n", spec.id(), repeat);
                    continue;
                }
                System.out.printf("[P7-02] start case=%s level=%s repeat=%d/%d model=%s askUser=%s%n",
                        spec.id(), spec.level(), repeat, repeats, model, askUser ? "on" : "off");
                RunOutcome outcome = runOne(apiKey, baseUrl, model, spec, repeat, askUser, maxSeconds,
                        planInjection, condense, condenseWindowChars, false);
                outcomes.add(outcome);
                System.out.printf("[P7-02] done case=%s level=%s repeat=%d success=%s attribution=%s calls=%d tokens=%d wall=%dms%n",
                        spec.id(), spec.level(), repeat, outcome.success(), outcome.attribution(),
                        outcome.data().path("modelCalls").asInt(), outcome.data().path("totalTokens").asLong(),
                        outcome.data().path("wallMs").asLong());
                // 增量报告：每跑完一个用例就覆盖断点报告，中断后既能看到进度也能续跑
                writePartial(partialPath, signature,
                        composeReport(model, baseUrl, repeats, levels, askUser, maxSeconds, outcomes,
                                planInjection, condense, condenseWindowChars));
                System.out.printf("[P7-02] progress %d/%d（断点报告已更新）%n", outcomes.size(), totalCases);
                if (resumeMode) {
                    System.out.printf("[P7-02] resume-arm start case=%s level=%s repeat=%d%n",
                            spec.id(), spec.level(), repeat);
                    RunOutcome resumed = runOne(apiKey, baseUrl, model, spec, repeat, askUser, maxSeconds,
                            planInjection, condense, condenseWindowChars, true);
                    resumeOutcomes.add(resumed);
                    System.out.printf("[P7-02] resume-arm done case=%s level=%s repeat=%d success=%s injected=%s attribution=%s tokens=%d wall=%dms%n",
                            spec.id(), spec.level(), repeat, resumed.success(),
                            resumed.data().path("resumeInjected").asBoolean(), resumed.attribution(),
                            resumed.data().path("totalTokens").asLong(),
                            resumed.data().path("wallMs").asLong());
                }
            }
        }

        ObjectNode report = composeReport(model, baseUrl, repeats, levels, askUser, maxSeconds, outcomes,
                planInjection, condense, condenseWindowChars);
        report.put("resume_mode", resumeMode ? "on" : "off");
        if (resumeMode) {
            report.put("stage", "p7-02-long-session-resume-ab");
            report.put("resume_interrupt_point", "first_checkpoint_then_next_model_call");
            ObjectNode resume = report.putObject("resume");
            resume.set("gate", LongSessionResumeGate.evaluate(
                    outcomes.stream().map(RunOutcome::data).toList(),
                    resumeOutcomes.stream().map(RunOutcome::data).toList()));
            ObjectNode decision = (ObjectNode) report.path("decision");
            decision.put("resumeGatePassed", resume.path("gate").path("pass").asBoolean());
            decision.put("summary", decision.path("summary").asText()
                    + "；续跑门禁：" + resume.path("gate").path("reasons"));
        }
        Path path = writeReport(report);
        System.out.println("P7-02 报告已写入: " + path.toAbsolutePath());
        // 整批完成才清理断点：中途退出时断点报告仍在，重跑同一配置可直接续
        if (batchResume && Files.deleteIfExists(partialPath)) {
            System.out.println("P7-02 批次已完成，清理断点报告: " + partialPath.toAbsolutePath());
        }
        System.out.println("结论: " + report.path("decision").path("summary").asText());
        return report;
    }

    /** 报告公共部分：统计门禁 + 运行开关（两次运行必须能区分开关状态） */
    private static ObjectNode composeReport(String model, String baseUrl, int repeats, Set<String> levels,
                                            boolean askUser, long maxSeconds, List<RunOutcome> outcomes,
                                            boolean planInjection, boolean condense, int condenseWindowChars) {
        ObjectNode report = buildReport(model, baseUrl, repeats, levels, askUser, maxSeconds, outcomes,
                loadBaseline());
        report.put("context_plan_injection", planInjection ? "on" : "off");
        report.put("context_condense", condense ? "on" : "off");
        report.put("context_condense_window_chars", condenseWindowChars);
        // A2-P3 验收：窗口覆盖随报告落盘；未显式压窗时与运行时一致按目录解析
        int modelWindowOverride = Math.max(0, intEnv(MODEL_WINDOW_ENV, 0));
        report.put("model_window_tokens",
                com.capsule.agentkey.agent.context.ModelWindowCatalog.resolve(
                        model, modelWindowOverride,
                        com.capsule.agentkey.agent.context.ModelWindowCatalog.DEFAULT_MODEL_WINDOW_TOKENS));
        // 产品默认关闭，评测显式打开；跨批次比较时必须先看这个字段
        report.put("plan_unfinished_nudge_max_attempts", PLAN_NUDGE_ATTEMPTS);
        return report;
    }

    /** 用例在断点报告里的唯一键：同一数据集的不同 repeat 视为不同用例 */
    private static String caseKey(String caseId, int repeat) {
        return caseId + "#repeat" + repeat;
    }

    /**
     * 批次指纹：任何会影响用例集合或口径的开关都必须进来。
     *
     * <p>口径一变指纹就变，旧断点文件自然被忽略，不会把两次不同口径的结果拼进一份报告。
     */
    static String resumeSignature(String model, String baseUrl, Set<String> levels, int repeats,
                                  boolean askUser, boolean planInjection, boolean condense,
                                  int condenseWindowChars, long maxSeconds, List<String> caseIds) {
        return "v1|model=" + model + "|base=" + baseUrl + "|levels=" + levels + "|repeats=" + repeats
                + "|askUser=" + askUser + "|planInjection=" + planInjection + "|condense=" + condense
                + "|window=" + condenseWindowChars + "|modelWindow=" + Math.max(0, intEnv(MODEL_WINDOW_ENV, 0))
                + "|maxSeconds=" + maxSeconds + "|cases=" + caseIds;
    }

    static Path partialPath(String signature) {
        return REPORT_DIR.resolve("long-session-partial-" + Integer.toHexString(signature.hashCode()) + ".json");
    }

    /** 读取断点报告里已完成的用例；指纹不一致或文件损坏时按空返回（不阻断新批次） */
    static Map<String, ObjectNode> loadPartial(Path path, String signature) {
        Map<String, ObjectNode> done = new LinkedHashMap<>();
        if (path == null || !Files.exists(path)) {
            return done;
        }
        try {
            ObjectNode root = (ObjectNode) MAPPER.readTree(path.toFile());
            if (!signature.equals(root.path("signature").asText(""))) {
                System.out.println("[P7-02] 断点报告口径不一致，忽略: " + path.toAbsolutePath());
                return done;
            }
            for (JsonNode run : root.path("runs")) {
                if (!run.isObject()) {
                    continue;
                }
                done.put(caseKey(run.path("id").asText(""), run.path("repeat").asInt(1)), (ObjectNode) run);
            }
        } catch (Exception e) {
            System.out.println("[P7-02] 断点报告损坏，按空批次开始: " + e.getMessage());
        }
        return done;
    }

    /** 覆盖写断点报告：既是进度快照，也是下次续跑的输入 */
    static void writePartial(Path path, String signature, ObjectNode report) throws IOException {
        Files.createDirectories(path.getParent());
        report.put("partial", true);
        report.put("signature", signature);
        Files.writeString(path, MAPPER.writeValueAsString(report) + System.lineSeparator(),
                StandardCharsets.UTF_8);
    }

    private static RunOutcome runOne(String apiKey, String baseUrl, String model,
                                     LongSessionDataset.Spec spec, int repeat,
                                     boolean askUserEnabled, long maxSeconds,
                                     boolean planInjection, boolean condense, int condenseWindowChars,
                                     boolean resumeMode) {
        return runOneWithClient(
                new SpringAiAgentClient(new EvalChatModelConfig(baseUrl), new ProviderCircuitBreaker(5, 30_000)),
                apiKey, model, spec, repeat, askUserEnabled, maxSeconds,
                planInjection, condense, condenseWindowChars, resumeMode);
    }

    /**
     * 与 {@link #runOne} 等价，但模型客户端由调用方注入。
     *
     * <p>存在的意义：让脚本桩（{@code ScriptedAgentClient}）离线驱动「ReAct + 评审」全链路，
     * 从而验证「模型做对了事，评审是否判对」。否则真模型与评审两个变量纠缠，失败无法归因。
     */
    static RunOutcome runOneWithClient(AgentClient rawClient, String apiKey, String model,
                                       LongSessionDataset.Spec spec, int repeat,
                                       boolean askUserEnabled, long maxSeconds,
                                       boolean planInjection, boolean condense, int condenseWindowChars,
                                       boolean resumeMode) {
        long started = System.nanoTime();
        Metrics metrics = new Metrics();
        metrics.firstChunkMs = -1;
        Path workspace = null;
        try {
            workspace = Files.createTempDirectory("p7-02-" + spec.level().toLowerCase(Locale.ROOT) + "-");
            LongSessionDataset.materialize(spec, workspace);
            WorkspaceFileService fileService = workspaceFileService();
            Project project = new Project();
            project.setId(PROJECT_ID);
            project.setUserId(USER_ID);
            project.setWorkspacePath(workspace.toString());
            ProjectService projectService = mock(ProjectService.class);
            when(projectService.resolveProjectId(USER_ID, PROJECT_ID)).thenReturn(PROJECT_ID);
            when(projectService.getOwned(USER_ID, PROJECT_ID)).thenReturn(project);
            AgentRuleRepository ruleRepo = mock(AgentRuleRepository.class);
            when(ruleRepo.findEffectiveRules(USER_ID, PROJECT_ID, SESSION_ID)).thenReturn(List.of());
            CapabilityService capabilities = mock(CapabilityService.class);
            when(capabilities.has(any())).thenReturn(true);
            ToolRegistry tools = new ToolRegistry(mock(ApplicationContext.class), new SimpleMeterRegistry(), capabilities);
            tools.register(new ReadFileTool(projectService, fileService));
            tools.register(new ListDirTool(projectService, fileService));
            tools.register(new SearchFilesTool(projectService, fileService));
            PendingFileChangeRepository pendingRepo = mock(PendingFileChangeRepository.class);
            when(pendingRepo.save(any())).thenAnswer(inv -> inv.getArgument(0));
            tools.register(new WriteFileTool(projectService, fileService, pendingRepo));
            tools.register(new EditFileTool(projectService, fileService, pendingRepo));
            // R7c/P0-2：计划证据与命令执行的装配必须与产品一致，统一由 wireWorkspace 产出，
            // 避免手动 new 退化（withoutWorkspace / enabled=false）导致评测假性失败。
            WorkspaceWiring wiring = wireWorkspace(projectService, fileService, tools, spec);
            PlanEvidenceService planEvidenceService = wiring.planEvidenceService();
            CommandService commandService = wiring.commandService();
            System.out.println("[p7-02] " + spec.id() + " permission=" + spec.permission()
                    + " run_command_exposed=" + wiring.runCommandExposed());

            AskUserQuestionTool askTool = askUserEnabled ? new AskUserQuestionTool(0) : null;
            if (askUserEnabled) tools.register(new AskUserQuestionSchemaTool());
            // R1/R5：计划必须真正落库，否则软注入只能读到内存快照，无法验证单一事实源。
            // R7b：断点/续跑也需要真实 Run 服务，因此先于 agent 构造。
            RunHarness runs = new RunHarness();
            CountingAgentClient client = new CountingAgentClient(rawClient, metrics);
            // R7b live：续跑臂在首个断点后的下一次模型调用前抛异常，等价于进程崩溃
            ResumeCrashClient resumeCrash = resumeMode ? new ResumeCrashClient(client, runs) : null;
            ToolApprovalRegistry approvals = new ToolApprovalRegistry();
            ReActAgentService agent = newEvalAgent(resumeCrash == null ? client : resumeCrash,
                    projectService, fileService, ruleRepo, tools, approvals, commandService);
            ReflectionTestUtils.setField(agent, "maxRepeatedToolCalls", 3);
            ReflectionTestUtils.setField(agent, "maxStagnantRounds", 4);
            ReflectionTestUtils.setField(agent, "maxSecondsPerRun", maxSeconds);
            // R5 A/B：开关与滑窗参数由环境变量显式传入，默认关闭时基线与旧版一致
            ReflectionTestUtils.setField(agent, "planInjectionEnabled", planInjection);
            ReflectionTestUtils.setField(agent, "condenseEnabled", condense);
            ReflectionTestUtils.setField(agent, "condenseWindowChars", condenseWindowChars);
            // A2 验收：显式压低模型窗口，让「接近窗口才压缩」的触发条件在真实数据集上可复现
            int modelWindowOverride = Math.max(0, intEnv(MODEL_WINDOW_ENV, 0));
            if (modelWindowOverride > 0) {
                ReflectionTestUtils.setField(agent, "modelWindowTokens", modelWindowOverride);
            }
            if (askTool != null) ReflectionTestUtils.setField(agent, "askUserQuestionTool", askTool);
            // R7c：与 UpdatePlanTool 共用同一实例，避免「工具判定」与「收口判定」两处漂移
            applyRunCollaborators(agent, runs, planEvidenceService);

            AgentPolicy policy = new AgentPolicy(model, AgentPolicy.Reasoning.from(spec.reasoning()),
                    AgentPolicy.Permission.from(spec.permission()));
            List<ChatMessage> history = new ArrayList<>();
            String contextSummary = "";
            String previousScope = "";
            // P7-04：累积已完成文件区间，用于检查点摘要里告诉模型哪些文件已经处理过
            List<String> completedRanges = new ArrayList<>();
            try {
                for (int turnIndex = 0; turnIndex < spec.turns().size(); turnIndex++) {
                    LongSessionDataset.Turn turn = spec.turns().get(turnIndex);
                    String prompt = LongSessionDataset.render(turn);
                    if (!turn.scope().isBlank() && !turn.scope().equals(previousScope)
                            && !previousScope.isBlank()) {
                        metrics.scopeChanges++;
                    }
                    if (!turn.scope().isBlank()) previousScope = turn.scope();
                    metrics.executeTurns++;
                    // 完成率/重复调用都按 turn 归属：本 turn 的计划欠账不能被后续 turn 的快照冲掉
                    metrics.startTurn(turnIndex);
                    history.add(message(ChatMessage.MessageRole.USER, prompt));

                    AgentRun run = runs.service.create(USER_ID, SESSION_ID, PROJECT_ID, null,
                            MAPPER.writeValueAsString(runRequest(spec, turn, prompt))).run();
                    runs.service.start(run.getId());
                    String turnId = "p7-02-" + LongSessionDataset.baseId(spec.id())
                            + "-r" + LongSessionDataset.replicaIndex(spec.id())
                            + "-" + repeat + "-" + (turnIndex + 1);
                    // R7b live：每个 turn 重新布防，直到本 case 的首个断点被注入
                    if (resumeCrash != null && !resumeCrash.injected()) {
                        resumeCrash.arm(run.getId());
                    }
                    Capture capture = new Capture(metrics, runs.service, approvals, askTool, run.getId(), started);
                    agent.execute(apiKey, policy, prompt, List.copyOf(history.subList(0, history.size() - 1)),
                            USER_ID, PROJECT_ID, run.getId(), SESSION_ID,
                            turnId,
                            false, "", "", contextSummary, "", new AtomicBoolean(false), capture);
                    if (resumeCrash != null && resumeCrash.wasInjectedFor(run.getId())) {
                        metrics.resumeTurn = turnIndex + 1;
                        capture = resumeAfterCrash(apiKey, policy, runs, agent, run, turnId, prompt,
                                capture, metrics, approvals, askTool, started);
                    }
                    history.add(message(ChatMessage.MessageRole.ASSISTANT, capture.answer.toString()));
                    metrics.answers.add(capture.answer.toString());
                    metrics.answerLengths.add(capture.answer.length());
                    // 本 turn 收口：把这一轮最后的计划快照折算成完成率（失败轮同样要记）
                    metrics.endTurn();
                    // P7-04：turn 成功执行后，记录本 turn 的文件区间
                    if (capture.failure == null && turn.first() > 0 && turn.last() >= turn.first()) {
                        completedRanges.add("Unit " + turn.first() + "-" + turn.last());
                    }
                    if (capture.failure != null) {
                        break;
                    }
                    if (spec.memory() != null && turnIndex + 1 == spec.memory().summaryAfterTurn()) {
                        contextSummary = checkpointSummary(spec, metrics, turnIndex + 1, completedRanges);
                        metrics.checkpointSummaries++;
                    }
                }
            } finally {
                ReflectionTestUtils.invokeMethod(agent, "shutdownReadOnlyToolPool");
            }
            metrics.modelCalls = client.modelCalls.get();
            metrics.summaryInjectedCalls = client.summaryInjectedCalls.get();
            metrics.maxSummaryChars = client.maxSummaryChars.get();
            metrics.wallMs = (System.nanoTime() - started) / 1_000_000;
            return evaluate(spec, repeat, workspace, metrics);
        } catch (Exception e) {
            metrics.wallMs = (System.nanoTime() - started) / 1_000_000;
            metrics.errors.add(String.valueOf(e.getMessage()));
            // 崩溃路径跳过了 evaluate()，但 errors 门禁口径必须与正常路径一致：
            // 出错即结果分不通过，并在 outcome/coverage 失败明细里留痕，
            // 否则会出现「success=false 但 outcomePassed=true」的自相矛盾。
            checkCoverage(metrics, metrics.errors.isEmpty(), "executionErrors", metrics.errors.size(), 0, Track.OUTCOME);
            ObjectNode data = metrics.toJson(spec, repeat);
            // errors 非空 → outcomePassed=false，success 与结果轨保持一致
            data.put("success", data.path("outcomePassed").asBoolean());
            data.put("failureAttribution", attribution(spec, data));
            // missingArtifacts / coverageFailures 已由 toJson 从 metrics 序列化，
            // 不再用空数组覆盖——否则会抹掉上面写入的 executionErrors 明细。
            return new RunOutcome(data, false, data.path("failureAttribution").asText());
        } finally {
            if (workspace != null) {
                try { LongSessionDataset.deleteRecursively(workspace); } catch (IOException ignored) { }
            }
        }
    }

    /**
     * R7b live：把「断点后模拟崩溃」的 Run 显式续跑。
     *
     * <p>真实崩溃路径是：进程退出 → 重启扫描把 RUNNING 标为 FAILED/PROCESS_RESTARTED →
     * 用户点继续执行。这里在同一进程内复现该状态迁移（Capture.onError 把模拟崩溃落成
     * PROCESS_RESTARTED），再走 {@link AgentRunService#resumeInterrupted} 与
     * {@link ReActAgentService#resume}，确保测的是生产续跑链路。
     */
    private static Capture resumeAfterCrash(String apiKey, AgentPolicy policy, RunHarness runs,
                                            ReActAgentService agent, AgentRun run, String turnId,
                                            String prompt, Capture crashed, Metrics metrics,
                                            ToolApprovalRegistry approvals, AskUserQuestionTool askTool,
                                            long started) {
        metrics.resumeInjected = true;
        RunCheckpoint checkpoint = runs.service.loadCheckpoint(run.getId()).orElse(null);
        if (checkpoint == null) {
            metrics.errors.add("simulated_crash_without_checkpoint");
            return crashed;
        }
        metrics.crashRound = checkpoint.getRound();
        try {
            if (!AgentRunService.isResumable(runs.service.findById(run.getId()).orElseThrow())) {
                metrics.errors.add("simulated_crash_not_resumable");
                return crashed;
            }
            runs.service.resumeInterrupted(run.getId());
            Capture resumed = new Capture(metrics, runs.service, approvals, askTool, run.getId(), started);
            agent.resume(apiKey, policy, run.getId(), USER_ID, PROJECT_ID, SESSION_ID, turnId, prompt,
                    checkpoint, new AtomicBoolean(false), resumed);
            // 崩溃前已流出的文本与续跑文本属于同一轮回答，拼接后再进入历史与记忆探针
            resumed.answer.insert(0, crashed.answer);
            return resumed;
        } catch (Exception e) {
            metrics.errors.add("resume_error: " + e.getMessage());
            return crashed;
        }
    }

    static RunOutcome evaluate(LongSessionDataset.Spec spec, int repeat,
                               Path workspace, Metrics metrics) throws IOException {
        List<String> missing = collectMissingArtifacts(spec, workspace);
        metrics.missingArtifacts.addAll(missing);
        // 评测用户在工件核对后接受统一变更；未交付完整时不接受，不用工具审批冒充审查接受。
        metrics.reviewAccepted = missing.isEmpty() ? metrics.fileChanges : 0;

        LongSessionDataset.RequiredCoverage required = spec.requiredCoverage();
        if (!missing.isEmpty()) {
            metrics.outcomeFailures.add("missingArtifacts=" + missing.size() + ", required=0");
        }
        checkCoverage(metrics, metrics.updatePlanCalls >= required.minUpdatePlanCalls(),
                "updatePlan", metrics.updatePlanCalls, required.minUpdatePlanCalls(), Track.ENGAGEMENT);
        checkCoverage(metrics, metrics.toolFailures >= required.minToolFailures(),
                "toolFailures", metrics.toolFailures, required.minToolFailures(), Track.PROCESS);
        checkCoverage(metrics, metrics.recoveredTools >= required.minRecoveredTools(),
                "recoveredTools", metrics.recoveredTools, required.minRecoveredTools(), Track.PROCESS);
        checkCoverage(metrics, metrics.approvals >= required.minApprovals(),
                "approvals", metrics.approvals, required.minApprovals(), Track.PROCESS);
        checkCoverage(metrics, metrics.scopeChanges >= required.minScopeChanges(),
                "scopeChanges", metrics.scopeChanges, required.minScopeChanges(), Track.PROCESS);
        checkCoverage(metrics, metrics.scopeRejections >= required.minScopeRejections(),
                "scopeRejections", metrics.scopeRejections, required.minScopeRejections(), Track.PROCESS);
        checkCoverage(metrics, metrics.reviewAccepted >= required.minReviewAccepted(),
                "reviewAccepted", metrics.reviewAccepted, required.minReviewAccepted(), Track.PROCESS);
        checkCoverage(metrics, metrics.executeTurns >= required.minExecuteTurns(),
                "executeTurns", metrics.executeTurns, required.minExecuteTurns(), Track.ENGAGEMENT);
        checkCoverage(metrics, metrics.summaryInjectedCalls >= required.minSummaryInjectedCalls(),
                "summaryInjectedCalls", metrics.summaryInjectedCalls, required.minSummaryInjectedCalls(),
                Track.ENGAGEMENT);
        checkCoverage(metrics, metrics.modelCalls >= spec.minModelCalls(),
                "modelCalls", metrics.modelCalls, spec.minModelCalls(), Track.ENGAGEMENT);
        if (required.minUpdatePlanCalls() > 0) {
            // 多 turn 口径：中间 turn 允许以 PLAN_INCOMPLETE 结束（后续 turn 会重新规划），
            // 所以门禁只看末轮收口；中途欠账由 planCompletionRate（最差轮）与 missingArtifacts 体现。
            // 归过程轨：末轮计划没标完但工件全对，属于「收口纪律」问题，不是交付缺失。
            checkCoverage(metrics, !metrics.finalPlan.isEmpty() && metrics.finalTurnPlanCompletionRate() >= 1.0,
                    "planCompletion", (long) (metrics.finalTurnPlanCompletionRate() * 100), 100, Track.PROCESS);
        }
        if (required.requireMemoryProbe()) {
            String finalAnswer = metrics.answers.isEmpty() ? "" : metrics.answers.get(metrics.answers.size() - 1);
            metrics.memoryProbePassed = finalAnswer.contains(spec.memory().anchor());
            checkCoverage(metrics, metrics.memoryProbePassed, "memoryProbe",
                    metrics.memoryProbePassed ? 1 : 0, 1, Track.OUTCOME);
        }
        int incompleteFailures = incompleteFailures(metrics.completionReasons, metrics.incompleteTurns,
                spec.turns().size() > 1);
        // 归过程轨：中途 STAGNANT_ROUNDS / 预算停止是产品的自保行为，只要最终工件齐全，
        // 就不应把「被安全停止过一轮」等同于「活没干完」。
        checkCoverage(metrics, incompleteFailures == 0, "incompleteTurns", incompleteFailures, 0, Track.PROCESS);
        checkCoverage(metrics, metrics.errors.isEmpty(), "executionErrors", metrics.errors.size(), 0, Track.OUTCOME);

        ObjectNode data = metrics.toJson(spec, repeat);
        // 结果分只看交付是否达成：工件齐全且无执行错误。计划收口、工具踩坑、审批/scope 等
        // 过程要求记在 PROCESS / ENGAGEMENT 轨，单独输出 processPassed，不再把 success 判负。
        boolean success = data.path("outcomePassed").asBoolean();
        data.put("success", success);
        data.put("failureAttribution", success ? "NONE" : attribution(spec, data));
        return new RunOutcome(data, success, data.path("failureAttribution").asText());
    }

    /**
     * 本 turn 的 Run 请求快照：prompt + 任务规格预置的交付契约。
     *
     * <p>一次 turn 对应一个 Run（见下方 turn 循环），所以契约按 turn 区间播种：
     * 产品侧没有任务规格来源时该字段不出现，特性休眠、行为不变。
     */
    static Map<String, Object> runRequest(LongSessionDataset.Spec spec, LongSessionDataset.Turn turn,
                                          String prompt) {
        Map<String, Object> request = new LinkedHashMap<>();
        request.put("prompt", prompt);
        List<Map<String, Object>> contract = LongSessionDataset.taskContractForTurn(spec, turn);
        if (!contract.isEmpty()) {
            request.put("taskContract", contract);
        }
        return request;
    }

    /**
     * 重复调用是否真的解释了这次漏交付。
     *
     * <p>只有「缺失工件所属 turn」里出现过病态重复才算；别处的重复不能冒充根因
     * （11-29 实测：turn 7 提前收尾漏了 4 个文件，而重复计数来自各 turn 的收尾核对，
     * 旧口径直接归成 HISTORY_REPETITION，掩盖了真正的 STEP_OMISSION）。
     * 缺失工件无法映射到 turn（没有 series 的数据集）时退回总计数，避免漏掉真实重复。
     */
    private static boolean repetitionBlockedDelivery(LongSessionDataset.Spec spec, ObjectNode data) {
        JsonNode byTurn = data.path("repeatedCallsByTurn");
        if (!byTurn.isObject() || byTurn.isEmpty()) {
            return data.path("repeatedCalls").asInt() > 0;
        }
        boolean matched = false;
        for (JsonNode missing : data.path("missingArtifacts")) {
            int turn = LongSessionDataset.turnIndexOfArtifact(spec, missing.asText(""));
            if (turn < 0) {
                continue;
            }
            matched = true;
            if (byTurn.path(String.valueOf(turn + 1)).asInt() > 0) {
                return true;
            }
        }
        return !matched && data.path("repeatedCalls").asInt() > 0;
    }

    /**
     * 核对工件：文件存在且内容包含期望片段。
     *
     * <p>抽成独立方法供离线体检复用，保证「评测判定」与「数据集体检」用的是同一套规则，不会漂移。
     */
    static List<String> collectMissingArtifacts(LongSessionDataset.Spec spec, Path workspace) throws IOException {
        List<String> missing = new ArrayList<>();
        for (Map.Entry<String, String> artifact : LongSessionDataset.expectedArtifacts(spec).entrySet()) {
            Path path = workspace.resolve(artifact.getKey()).normalize();
            if (!Files.exists(path)) {
                missing.add(artifact.getKey() + " (missing)");
                continue;
            }
            String content = Files.readString(path, StandardCharsets.UTF_8);
            if (!content.contains(artifact.getValue())) missing.add(artifact.getKey());
        }
        return missing;
    }

    /**
     * 多 turn 数据集的完成口径（2026-11-21 调整，见 UPDATE_PLAN R7b-live）：
     * 计划允许跨 turn，中间 turn 仅以 PLAN_INCOMPLETE 结束不算失败；其余 INCOMPLETE
     * （写失败 / 审批拒绝 / 预算耗尽等）任何 turn 都计失败，且最后一个 turn 必须收口。
     * 单 turn 数据集维持原口径：任何 INCOMPLETE 都计失败。
     */
    static int incompleteFailures(List<String> completionReasons, int incompleteTurns, boolean multiTurn) {
        if (!multiTurn) return incompleteTurns;
        long hard = completionReasons.stream()
                .filter(r -> r.startsWith("INCOMPLETE") && !r.contains("PLAN_INCOMPLETE"))
                .count();
        boolean finalIncomplete = !completionReasons.isEmpty()
                && completionReasons.get(completionReasons.size() - 1).startsWith("INCOMPLETE");
        return (int) hard + (finalIncomplete ? 1 : 0);
    }

    /**
     * 门禁分轨：结果 / 过程 / 参与度。
     *
     * <p>{@code success} 只取结果轨（工件齐全 + 无执行错误），过程与参与度单独输出
     * {@code processPassed} / {@code engagementFailures}，不再参与 {@code success} 的合取。
     * 11-29 的首批 30 例基线暴露了两个反面例子：`l2#r01` 工件 24/24 全对但末轮计划只标完 3/4，
     * `repo-l3#r04` 工件 60/60 全对但中途一轮被 `STAGNANT_ROUNDS` 安全停止——旧口径把两者
     * 都记成结果失败，于是「收口纪律」和「交付缺失」在统计上无法区分。现在它们只影响过程分。
     *
     * <p>例：L1 结算题要求先读一个不存在的文件再恢复；模型直接 list_dir 绕过后，
     * 工件 12/12 全对，过程分未达标——这正是分轨要保留的信号。
     */
    enum Track { OUTCOME, PROCESS, ENGAGEMENT }

    private static void checkCoverage(Metrics metrics, boolean condition, String name, long actual, long minimum,
                                      Track track) {
        if (condition) return;
        String issue = name + "=" + actual + ", required=" + minimum;
        metrics.coverageFailures.add(issue);
        switch (track) {
            case OUTCOME -> metrics.outcomeFailures.add(issue);
            case PROCESS -> metrics.processFailures.add(issue);
            case ENGAGEMENT -> metrics.engagementFailures.add(issue);
            default -> { }
        }
    }

    /** 单一主归因，顺序与细化规格一致；只根据已发生指标，不推测上下文截断。 */
    static String attribution(LongSessionDataset.Spec spec, ObjectNode data) {
        Map<String, String> hints = spec.failureAttribution();
        List<String> errors = new ArrayList<>();
        data.path("errors").forEach(n -> errors.add(n.asText("").toLowerCase(Locale.ROOT)));
        boolean contextError = errors.stream().anyMatch(e -> e.contains("context length")
                || e.contains("context_length") || e.contains("maximum context") || e.contains("too many tokens"));
        if (contextError) return hints.getOrDefault("context", "CONTEXT_TRUNCATION");
        if (!errors.isEmpty()) return hints.getOrDefault("provider", "MODEL_OR_PROVIDER");
        if (data.path("noProgress").asInt() > 0) return hints.getOrDefault("noProgress", "NO_PROGRESS");
        if (data.path("maxRounds").asInt() > 0) return hints.getOrDefault("maxRounds", "PLAN_DRIFT");
        // 归因顺序：先看「工件是否真的交付」，再看「计划是否收口」，最后才看记忆探针。
        // 之前把 MEMORY_MISSING 排在前面，导致「计划工具被拒→提前收口→漏改文件」这类真根因
        // 被最后一轮没复述锚点掩盖，实际排查时被误导过一整轮。
        if (data.path("missingArtifacts").size() > 0) {
            if (repetitionBlockedDelivery(spec, data)) {
                return hints.getOrDefault("repetition", "HISTORY_REPETITION");
            }
            return hints.getOrDefault("missingArtifact", "STEP_OMISSION");
        }
        if (data.path("planCompletionRate").asDouble() < 1.0
                && spec.requiredCoverage().minUpdatePlanCalls() > 0) {
            return hints.getOrDefault("planIncomplete", "STEP_OMISSION");
        }
        if (spec.requiredCoverage().requireMemoryProbe() && !data.path("memoryProbePassed").asBoolean()) {
            return hints.getOrDefault("memory", "MEMORY_MISSING");
        }
        String coverage = data.path("coverageFailures").toString();
        if (coverage.contains("approvals") || coverage.contains("scope") || coverage.contains("reviewAccepted")) {
            return hints.getOrDefault("approvalScope", "APPROVAL_OR_SCOPE");
        }
        if (data.path("toolFailures").asInt() > 0
                && data.path("recoveredTools").asInt() < spec.requiredCoverage().minRecoveredTools()) {
            return hints.getOrDefault("toolRecovery", "TOOL_RECOVERY");
        }
        return hints.getOrDefault("missingArtifact", "STEP_OMISSION");
    }

    static ObjectNode buildReport(String model, String baseUrl, int repeats, Set<String> levels,
                                  boolean askUser, long maxSeconds, List<RunOutcome> outcomes) {
        return buildReport(model, baseUrl, repeats, levels, askUser, maxSeconds, outcomes, null);
    }

    static ObjectNode buildReport(String model, String baseUrl, int repeats, Set<String> levels,
                                  boolean askUser, long maxSeconds, List<RunOutcome> outcomes,
                                  ObjectNode baseline) {
        ObjectNode root = MAPPER.createObjectNode();
        root.put("version", 1);
        root.put("generated_at", LocalDateTime.now().toString());
        root.put("stage", "p7-02-long-session-live");
        root.put("model", model);
        root.put("base_url", baseUrl);
        root.put("repeats", repeats);
        root.put("levels", String.join(",", levels));
        root.put("ask_user", askUser ? "on" : "off");
        root.put("max_seconds_per_turn", maxSeconds);
        root.put("prompt_version", "coding-system@v1");
        // 口径标记：success 只取结果轨（工件齐全 + 无执行错误），过程/参与度单列。
        // 与 11-29 之前的报告不可直接比成功率，跨版本比较必须先看这个字段。
        root.put("success_semantics", SUCCESS_SEMANTICS);
        root.put("api_key_persisted", false);
        ArrayNode runs = root.putArray("runs");
        outcomes.forEach(o -> runs.add(o.data()));

        // R7a：统计门禁先于结论生成，报告里保留阈值与逐层判据
        ObjectNode statistics = LongSessionStatsGate.evaluate(
                outcomes.stream().map(RunOutcome::data).toList(), baseline);
        root.set("statistics", statistics);
        ObjectNode statsByLevel = (ObjectNode) statistics.path("byLevel");

        ObjectNode byLevel = root.putObject("byLevel");
        for (String level : List.of("L1", "L2", "L3")) {
            List<RunOutcome> selected = outcomes.stream()
                    .filter(o -> level.equals(o.data().path("level").asText())).toList();
            if (selected.isEmpty()) continue;
            ObjectNode node = byLevel.putObject(level);
            int successes = (int) selected.stream().filter(RunOutcome::success).count();
            node.put("runs", selected.size());
            node.put("successes", successes);
            node.put("successRate", rate(successes, selected.size()));
            node.put("modelCallsMedian", median(selected.stream().map(o -> o.data().path("modelCalls").asLong()).toList()));
            node.put("totalTokensMedian", median(selected.stream().map(o -> o.data().path("totalTokens").asLong()).toList()));
            node.put("wallMsMedian", median(selected.stream().map(o -> o.data().path("wallMs").asLong()).toList()));
            node.put("compactionCountMedian", median(selected.stream()
                    .map(o -> o.data().path("compactionCount").asLong()).toList()));
            node.put("contextLengthErrorsTotal", selected.stream()
                    .mapToLong(o -> o.data().path("contextLengthErrors").asLong()).sum());
            node.set("successRateLowerBound95", statsByLevel.path(level).path("successRateLowerBound95"));
            node.set("memoryProbeRate", statsByLevel.path(level).path("memoryProbeRate"));
            node.set("statisticsPass", statsByLevel.path(level).path("pass"));
            ObjectNode failures = node.putObject("failureAttributions");
            selected.stream().filter(o -> !o.success()).forEach(o -> {
                String key = o.attribution();
                failures.put(key, failures.path(key).asInt() + 1);
            });
        }

        List<RunOutcome> failed = outcomes.stream().filter(o -> !o.success()).toList();
        long planFailures = failed.stream().filter(o -> Set.of("PLAN_DRIFT", "NO_PROGRESS", "STEP_OMISSION")
                .contains(o.attribution())).count();
        long contextFailures = failed.stream().filter(o -> Set.of("CONTEXT_TRUNCATION", "MEMORY_MISSING", "HISTORY_REPETITION")
                .contains(o.attribution())).count();
        long providerFailures = outcomes.stream().filter(o -> "MODEL_OR_PROVIDER".equals(o.attribution())).count();
        boolean shapeComplete = levels.equals(Set.of("L1", "L2", "L3"));
        for (String level : List.of("L1", "L2", "L3")) {
            shapeComplete = shapeComplete && statsByLevel.path(level).path("cases").asInt()
                    >= LongSessionDataset.MIN_CASES_PER_LEVEL;
        }
        double providerFailureRate = outcomes.isEmpty() ? 1.0 : (double) providerFailures / outcomes.size();
        boolean eligible = shapeComplete && providerFailureRate <= LongSessionStatsGate.MAX_PROVIDER_FAILURE_RATE;
        boolean gatePassed = statistics.path("pass").asBoolean();
        boolean rule2 = !failed.isEmpty() && planFailures * 2 >= failed.size();
        boolean rule3 = !failed.isEmpty() && contextFailures * 2 >= failed.size();

        ObjectNode decision = root.putObject("decision");
        decision.put("eligible", eligible);
        decision.put("shapeComplete", shapeComplete);
        decision.put("gatePassed", gatePassed);
        decision.put("successSemantics", SUCCESS_SEMANTICS);
        decision.put("providerFailureRate", providerFailureRate);
        decision.put("failedRuns", failed.size());
        decision.put("planRelatedFailures", planFailures);
        decision.put("contextRelatedFailures", contextFailures);
        decision.set("gateReasons", statistics.path("reasons"));
        decision.put("successRateLowerBound95",
                statistics.path("overall").path("successRateLowerBound95").asDouble());
        decision.put("rule2PlanFirst", eligible && gatePassed && rule2);
        decision.put("rule3ContextMemory", eligible && gatePassed && rule3);
        String summary;
        if (!eligible) {
            summary = "样本不足（每层需 ≥" + LongSessionDataset.MIN_CASES_PER_LEVEL
                    + "）或 provider 失败率过高，只作冒烟/诊断，不触发统计结论";
        } else if (!gatePassed) {
            summary = "样本达标但统计门禁未通过（success 只算结果轨）：" + statistics.path("reasons");
        } else if (rule2) {
            summary = "统计门禁通过；计划类失败过半，优先排查计划跟踪";
        } else if (rule3) {
            summary = "统计门禁通过；上下文/记忆类失败过半，优先排查上下文与记忆";
        } else {
            summary = "统计门禁通过；规则 2/3 均未命中";
        }
        decision.put("summary", summary);
        return root;
    }

    /**
     * P7-04：升级为记忆摘要，包含三层信息——
     * 1. 记忆锚点（来自数据集 memory.anchor）：让模型在长会话后仍能回答早期决策
     * 2. 已完成文件区间（累积 Turn.first/last）：让模型知道哪些文件已经处理过
     * 3. 进度计数 + 约束：保留原有进度和防重复约束
     */
    static String checkpointSummary(LongSessionDataset.Spec spec, Metrics metrics,
                                    int completedTurns, List<String> completedRanges) {
        StringBuilder sb = new StringBuilder("检查点（结构化执行摘要）：");
        sb.append("\n进度：").append(completedTurns).append("/").append(spec.turns().size())
                .append(" turns，工具调用 ").append(metrics.toolCalls)
                .append(" 次，文件变更 ").append(metrics.fileChanges).append(" 次");

        // P7-04：记忆锚点（L3 数据集强制有；非 L3 数据集降级跳过）
        LongSessionDataset.Memory memory = spec.memory();
        if (memory != null && memory.anchor() != null && !memory.anchor().isBlank()) {
            sb.append("\n记忆锚点：").append(memory.anchor())
                    .append("（会话开始时给出，必须保留到会话末尾；不要在非必要时复述）");
        }

        // P7-04：已完成文件区间
        if (!completedRanges.isEmpty()) {
            sb.append("\n已完成文件区间：").append(String.join(", ", completedRanges));
        }

        sb.append("\n约束：后续只处理当前用户指定的新区间，不要重复已完成文件");
        return sb.toString();
    }

    private static ChatMessage message(ChatMessage.MessageRole role, String content) {
        ChatMessage message = new ChatMessage();
        message.setUserId(USER_ID);
        message.setSessionId(SESSION_ID);
        message.setRole(role);
        message.setContent(content == null ? "" : content);
        return message;
    }

    /**
     * 评测 harness 的工作区相关装配结果。
     *
     * <p>存在的意义是让「必须与产品一致」的协作者只有一处产出点，便于用离线单测锁住保真度。
     */
    record WorkspaceWiring(PlanEvidenceService planEvidenceService, CommandService commandService,
                           boolean runCommandExposed) {
    }

    /**
     * 与产品一致的命令执行器。
     *
     * <p>手动 new 会绕过 Spring 的 {@code @Value} 注入：{@code enabled} 默认 false 会让每条命令
     * 都报「终端命令执行已被管理员禁用」；{@code allowedRaw} 为 null 还会在分词时 NPE。
     * 这里按 application.yml 的默认值显式补齐，保证评测能真实执行 javac/mvn。
     */
    static CommandService newEvalCommandService(WorkspaceFileService fileService) {
        CommandService commandService = new CommandService(fileService, ProcessSandbox.NONE);
        ReflectionTestUtils.setField(commandService, "enabled", true);
        ReflectionTestUtils.setField(commandService, "allowedRaw", EVAL_ALLOWED_COMMANDS);
        ReflectionTestUtils.setField(commandService, "defaultTimeoutSeconds", 60);
        ReflectionTestUtils.setField(commandService, "maxTimeoutSeconds", 300);
        ReflectionTestUtils.setField(commandService, "maxOutputBytes", 8192);
        ReflectionTestUtils.setField(commandService, "javaHomeRaw", "");
        ReflectionTestUtils.setField(commandService, "mavenHomeRaw", "");
        ReflectionTestUtils.setField(commandService, "extraPathRaw", "");
        return commandService;
    }

    /**
     * 注册计划与命令工具，并返回必须继续注入给 agent 的协作者。
     *
     * <p>R7c：{@code UpdatePlanTool} 必须拿到真实 {@link PlanEvidenceService}；默认构造会退化为
     * {@code withoutWorkspace()}，导致每步都报「工作区不可用，无法核对工件」，模型重试几次后
     * 放弃计划更新并提前收口。
     */
    static WorkspaceWiring wireWorkspace(ProjectService projectService, WorkspaceFileService fileService,
                                         ToolRegistry tools, LongSessionDataset.Spec spec) {
        PlanEvidenceService planEvidenceService = new PlanEvidenceService(projectService);
        tools.register(new UpdatePlanTool(planEvidenceService));
        // 与产品环境对齐——AUTO/FULL 下模型可见 run_command，能自行跑验证命令；
        // MANUAL 下保持隐藏（评测没有真人审批，暴露只会让工具卡在 120s 批准等待后自动拒绝）。
        CommandService commandService = newEvalCommandService(fileService);
        boolean runCommandExposed = spec.permission() != null
                && !"MANUAL".equalsIgnoreCase(spec.permission());
        if (runCommandExposed) {
            tools.register(new RunCommandTool(projectService, commandService, null));
        }
        return new WorkspaceWiring(planEvidenceService, commandService, runCommandExposed);
    }

    /** 与产品一致的 agent 装配：诊断、验证、仓库地图都是真实实例，不用 mock。 */
    static ReActAgentService newEvalAgent(AgentClient client, ProjectService projectService,
                                          WorkspaceFileService fileService, AgentRuleRepository ruleRepo,
                                          ToolRegistry tools, ToolApprovalRegistry approvals,
                                          CommandService commandService) {
        ReActAgentService agent = new ReActAgentService(client, tools, mock(DocumentService.class),
                projectService, fileService, mock(McpToolBridge.class), ruleRepo,
                mock(com.capsule.agentkey.service.AgentRulesFileService.class), approvals,
                new ScopeConstraintService(), new SessionPermissionTracker(),
                new PromptCatalog(new MockEnvironment()),
                new DiagnosticsService(new AgentDiagnosticsProperties(), List.of(new JavacDiagnosticsProvider())),
                new VerifyService(new AgentVerifyProperties(), commandService),
                new RepoMapService(new AgentRepoMapProperties(),
                        new CodeIndexService(new LightweightCodeIndexer())));
        // 评测显式打开「计划未完成拦截」（产品默认关闭）：模型输出「下一步…」后不调工具就结束，
        // 实测会让某个 turn 整段欠交付；打开后由主循环推回一轮继续执行。
        ReflectionTestUtils.setField(agent, "planUnfinishedNudgeMaxAttempts", PLAN_NUDGE_ATTEMPTS);
        return agent;
    }

    /**
     * 注入手动 new 无法自动获得的协作者。
     *
     * <p>计划证据服务必须与 {@code UpdatePlanTool} 是同一实例，否则「工具判定」与「收口判定」
     * 会漂移：工具说通过、收口说证据不足，步骤被降级为 aborted，计划完成率归零。
     */
    static void applyRunCollaborators(ReActAgentService agent, RunHarness runs,
                                      PlanEvidenceService planEvidenceService) {
        if (planEvidenceService == null) {
            throw new IllegalStateException("评测装配缺少 PlanEvidenceService，计划收口会假性失败");
        }
        ReflectionTestUtils.setField(agent, "agentRunService", runs.service());
        ReflectionTestUtils.setField(agent, "runEventStore", runs.store());
        ReflectionTestUtils.setField(agent, "planEvidenceService", planEvidenceService);
    }

    static WorkspaceFileService workspaceFileService() {
        WorkspaceFileService service = new WorkspaceFileService();
        ReflectionTestUtils.setField(service, "maxReadBytes", 102400);
        ReflectionTestUtils.setField(service, "maxWriteBytes", 524288);
        ReflectionTestUtils.setField(service, "maxSearchResults", 50);
        ReflectionTestUtils.setField(service, "maxListDepth", 8);
        return service;
    }

    /** 付费调用前的硬门槛：任一 turn 渲染后仍含 {xxx} 占位符就立刻失败，不产生任何模型调用。 */
    static void assertNoPlaceholders(List<LongSessionDataset.Spec> specs) {
        java.util.regex.Pattern placeholder = java.util.regex.Pattern.compile("\\{[a-zA-Z][a-zA-Z0-9]*}");
        for (LongSessionDataset.Spec spec : specs) {
            for (LongSessionDataset.Turn turn : spec.turns()) {
                java.util.regex.Matcher matcher = placeholder.matcher(LongSessionDataset.render(turn));
                if (matcher.find()) {
                    throw new IllegalStateException("数据集 " + spec.id() + " 的 prompt 残留未替换占位符 "
                            + matcher.group() + "，已拒绝发起付费调用");
                }
            }
        }
    }

    private static Path writeReport(ObjectNode report) throws IOException {
        Files.createDirectories(REPORT_DIR);
        Path path = REPORT_DIR.resolve("long-session-" + LocalDateTime.now().format(STAMP) + ".json");
        Files.writeString(path, MAPPER.writeValueAsString(report) + System.lineSeparator(), StandardCharsets.UTF_8);
        return path;
    }

    /** R7a：读取上一版 n≥10 基线；不存在时统计门禁只做绝对阈值，报告标记 missing。 */
    static ObjectNode loadBaseline() {
        String override = System.getenv(BASELINE_ENV);
        Path path = override == null || override.isBlank() ? BASELINE_PATH : Paths.get(override.trim());
        if (!Files.exists(path)) return null;
        try {
            return (ObjectNode) MAPPER.readTree(Files.readString(path, StandardCharsets.UTF_8));
        } catch (IOException | ClassCastException e) {
            System.out.println("[P7-02] 基线读取失败，按 missing 处理: " + e.getMessage());
            return null;
        }
    }

    private static Set<String> parseLevels(String raw) {
        Set<String> result = new java.util.LinkedHashSet<>();
        for (String value : raw.split(",")) {
            String level = value.trim().toUpperCase(Locale.ROOT);
            if (!level.isEmpty()) result.add(level);
        }
        if (!Set.of("L1", "L2", "L3").containsAll(result)) throw new IllegalArgumentException("非法 levels=" + result);
        return result;
    }

    /** 解析逗号分隔的数据集 baseId 列表；空值表示不筛选。 */
    private static Set<String> parseIds(String raw) {
        Set<String> result = new java.util.LinkedHashSet<>();
        for (String value : raw.split(",")) {
            String id = value.trim();
            if (!id.isEmpty()) result.add(id);
        }
        return result;
    }

    private static String envOr(String name, String fallback) {
        String value = System.getenv(name);
        return value == null || value.isBlank() ? fallback : value.trim();
    }

    private static int intEnv(String name, int fallback) {
        try { return Integer.parseInt(envOr(name, String.valueOf(fallback))); }
        catch (NumberFormatException e) { return fallback; }
    }

    private static double rate(int value, int total) {
        return total == 0 ? 0 : Math.round(value * 10000.0 / total) / 10000.0;
    }

    private static long median(List<Long> values) {
        if (values.isEmpty()) return 0;
        List<Long> sorted = new ArrayList<>(values);
        sorted.sort(Comparator.naturalOrder());
        int size = sorted.size();
        return size % 2 == 1 ? sorted.get(size / 2) : (sorted.get(size / 2 - 1) + sorted.get(size / 2)) / 2;
    }

    record RunOutcome(ObjectNode data, boolean success, String attribution) { }

    static final class Metrics {
        int modelCalls;
        int usageCalls;
        long promptTokens;
        long completionTokens;
        long maxPromptTokens;
        /** A2-P2：本 run 的上下文压缩次数（取回调上报的最大 count） */
        int compactionCount;
        /** A2-P2：provider 报上下文超长的次数（每次强制压缩记一次） */
        int contextLengthErrors;
        int executeTurns;
        int toolCalls;
        int toolFailures;
        int recoveredTools;
        int repeatedCalls;
        int updatePlanCalls;
        int approvals;
        int scopeChanges;
        int scopeRejections;
        int reviewAccepted;
        int summaryInjectedCalls;
        int maxSummaryChars;
        int checkpointSummaries;
        int fileChanges;
        /**
         * 由 run_command 产生的文件（典型是 javac 的 .class 构建产物）。
         *
         * <p>它们不属于交付工件，混入 {@link #fileChanges} 会让「改对了几个源文件」失真。
         * 注意：{@code fileChanges} 与工具调用数仍可能不一致（实测 12 次 edit_file 有时记 12、有时记 24），
         * 该指标只作趋势参考，不作为判定依据。
         */
        int buildArtifacts;
        /** onFileChange 的逐条明细（source|action|path），用于定性 fileChanges 波动来源 */
        final List<String> changeDetails = new ArrayList<>();
        int noProgress;
        int maxRounds;
        int incompleteTurns;
        int askUserQuestions;
        long wallMs;
        long firstChunkMs;
        boolean memoryProbePassed;
        boolean previousToolFailed;
        /** R7b live：续跑臂是否真的在断点后中断并完成显式续跑 */
        boolean resumeInjected;
        int resumeTurn;
        int crashRound;
        /** 当前 turn 下标（0 起）；未进入 turn 循环时为 -1 */
        int currentTurn = -1;
        /** 本 turn 是否声明过计划；没声明就不构成计划欠账 */
        boolean planSeenInTurn;
        final List<String> errors = new ArrayList<>();
        /** 病态重复的次数按 turn 记账（turn 号 1 起，与报告里的「第 N 轮」一致） */
        final java.util.Map<Integer, Integer> repeatedCallsByTurn = new LinkedHashMap<>();
        /** 每个 turn 收口时的计划完成率，按 turn 顺序排列；-1 表示该轮自始至终没提交计划 */
        final List<Double> planCompletionByTurn = new ArrayList<>();
        /** 自始至终没提交计划的 turn 数（空转轮），用于暴露「计划 100% 却整段没做」 */
        int turnsWithoutPlan = 0;
        final List<String> answers = new ArrayList<>();
        final List<String> completionReasons = new ArrayList<>();
        final List<String> runStates = new ArrayList<>();
        final List<String> missingArtifacts = new ArrayList<>();
        final List<String> coverageFailures = new ArrayList<>();
        /** 与 coverageFailures 同源，但按「结果 / 过程 / 参与度」分轨，供双轨制解读。 */
        final List<String> outcomeFailures = new ArrayList<>();
        final List<String> processFailures = new ArrayList<>();
        final List<String> engagementFailures = new ArrayList<>();
        List<com.capsule.agentkey.agent.run.PlanStep> finalPlan = List.of();
        /** 计划推进过程中被移除的未完成、无契约步骤（「删步骤通关」审计） */
        final List<String> deletedPlanSteps = new ArrayList<>();

        /** 每轮原始答案字符数；报告里的 answers 会截断到 1000，这里保留真实长度供复核。 */
        final List<Integer> answerLengths = new ArrayList<>();

        /** 进入一个 turn：重置「本轮是否声明过计划」，保证完成率按轮归属 */
        void startTurn(int turnIndex) {
            currentTurn = turnIndex;
            planSeenInTurn = false;
        }

        /** 本 turn 收口：把本轮的末次计划快照折算成一轮完成率 */
        void endTurn() {
            if (currentTurn < 0) {
                return;
            }
            if (!planSeenInTurn) {
                // 11-30 实测：模型被误判成问答轮后整轮不调工具、不提交计划，
                // 旧口径把它记为 1.0，于是「计划全绿但整段没做」从报告里看不出来。
                planCompletionByTurn.add(-1.0);
                turnsWithoutPlan++;
                return;
            }
            planCompletionByTurn.add(rateOf(finalPlan));
        }

        /**
         * 记一次病态重复：同一调用在本 turn 内连续出现第 3 次起计数。
         *
         * <p>旧口径是「签名在本 run 里出现过」，长会话每个 turn 都会用同一条命令做收尾核对，
         * 正常复核会被累计成十几次重复，进而把别的 turn 的漏交付误归因成 HISTORY_REPETITION
         * （11-29 L3 实测 16 次）。连续重复才对应产品 LoopGuard 的 maxRepeatedToolCalls。
         */
        void recordRepeatedCall() {
            repeatedCalls++;
            if (currentTurn >= 0) {
                repeatedCallsByTurn.merge(currentTurn + 1, 1, Integer::sum);
            }
        }

        /**
         * 会话级计划完成率：取各 turn 收口时的最差一轮（跳过没有提交计划的轮，见 turnsWithoutPlan）。
         *
         * <p>只看末轮会掩盖中途欠账（11-29 实测 turn 7 留了 5 步未做，报告仍显示 1.0）。
         * 中途 turn 未收口本身不直接判失败（多 turn 口径允许），但必须在这个数字上看得见。
         * 没有按轮记录时（单测直接调 recordPlan）退回末次快照，保持旧语义。
         */
        double planCompletionRate() {
            if (!planCompletionByTurn.isEmpty()) {
                return planCompletionByTurn.stream()
                        .filter(v -> v >= 0)
                        .mapToDouble(Double::doubleValue)
                        .min()
                        .orElse(1.0);
            }
            return rateOf(finalPlan);
        }

        /** 末轮收口时的完成率；OUTCOME 门禁仍按多 turn 口径只看末轮 */
        double finalTurnPlanCompletionRate() {
            return rateOf(finalPlan);
        }

        private static double rateOf(List<com.capsule.agentkey.agent.run.PlanStep> plan) {
            if (plan.isEmpty()) return 0;
            long completed = plan.stream().filter(s -> "completed".equals(s.status())).count();
            return (double) completed / plan.size();
        }

        /** 记录一轮计划快照；以最后一次 onPlan 为准。 */
        void recordPlan(List<com.capsule.agentkey.agent.run.PlanStep> steps) {
            planSeenInTurn = true;

            // 删除留痕：无契约步骤允许被移除，但完成率 = completed / 总步数，删掉未完成步骤
            // 会直接抬高完成率，报告必须能看出「删步骤通关」。只记未完成的移除——
            // 模型跨 turn 重写计划时会大范围替换已完成的步骤，那类不属于通关信号。
            for (com.capsule.agentkey.agent.run.PlanStep old : finalPlan) {
                if (old.hasContract() || "completed".equals(old.status())) {
                    continue;
                }
                boolean kept = old.id() != null
                        ? steps.stream().anyMatch(s -> old.id().equals(s.id()))
                        : steps.stream().anyMatch(s -> old.title().equals(s.title()));
                if (!kept) {
                    deletedPlanSteps.add((old.id() == null ? "" : old.id() + "：")
                            + old.title() + "（" + old.status() + "）");
                }
            }
            finalPlan = List.copyOf(steps);
        }

        ObjectNode toJson(LongSessionDataset.Spec spec, int repeat) {
            ObjectNode node = MAPPER.createObjectNode();
            node.put("id", spec.id());
            node.put("level", spec.level());
            node.put("repeat", repeat);
            node.put("modelCalls", modelCalls);
            node.put("usageCalls", usageCalls);
            node.put("usageCoverage", modelCalls == 0 ? 0 : (double) usageCalls / modelCalls);
            node.put("promptTokens", promptTokens);
            node.put("completionTokens", completionTokens);
            node.put("totalTokens", promptTokens + completionTokens);
            node.put("contextPeakPromptTokens", maxPromptTokens);
            node.put("compactionCount", compactionCount);
            node.put("contextLengthErrors", contextLengthErrors);
            node.put("executeTurns", executeTurns);
            node.put("toolCalls", toolCalls);
            node.put("toolFailures", toolFailures);
            node.put("recoveredTools", recoveredTools);
            node.put("repeatedCalls", repeatedCalls);
            node.set("repeatedCallsByTurn", MAPPER.valueToTree(repeatedCallsByTurn));
            node.put("updatePlanCalls", updatePlanCalls);
            node.put("planCompletionRate", planCompletionRate());
            node.put("finalTurnPlanCompletionRate", finalTurnPlanCompletionRate());
            node.set("planCompletionByTurn", MAPPER.valueToTree(planCompletionByTurn));
            node.put("turnsWithoutPlan", turnsWithoutPlan);
            node.set("deletedPlanSteps", MAPPER.valueToTree(deletedPlanSteps));
            node.put("noProgress", noProgress);
            node.put("maxRounds", maxRounds);
            node.put("incompleteTurns", incompleteTurns);
            node.put("approvals", approvals);
            node.put("scopeChanges", scopeChanges);
            node.put("scopeRejections", scopeRejections);
            node.put("reviewAccepted", reviewAccepted);
            node.put("reviewMode", "EVAL_USER_ACCEPT_AFTER_ARTIFACT_CHECK");
            node.put("summaryInjectedCalls", summaryInjectedCalls);
            node.put("checkpointSummaries", checkpointSummaries);
            node.put("maxSummaryChars", maxSummaryChars);
            node.put("memoryProbePassed", memoryProbePassed);
            node.put("askUserQuestions", askUserQuestions);
            node.put("fileChanges", fileChanges);
            node.put("buildArtifacts", buildArtifacts);
            node.set("changeDetails", MAPPER.valueToTree(changeDetails));
            node.put("resumeInjected", resumeInjected);
            if (resumeInjected) {
                node.put("resumeTurn", resumeTurn);
                node.put("crashRound", crashRound);
            }
            node.put("wallMs", wallMs);
            if (firstChunkMs >= 0) node.put("firstChunkMs", firstChunkMs); else node.putNull("firstChunkMs");
            node.set("completionReasons", MAPPER.valueToTree(completionReasons));
            node.set("runStates", MAPPER.valueToTree(runStates));
            node.set("errors", MAPPER.valueToTree(errors));
            node.set("missingArtifacts", MAPPER.valueToTree(missingArtifacts));
            node.set("coverageFailures", MAPPER.valueToTree(coverageFailures));
            ArrayNode answers = node.putArray("answers");
            // 报告为控制体积把每轮答案截断到 1000 字符；answerLengths 保留真实长度，
            // 避免复核时把「被截断」误读成「模型没写」。
            this.answers.forEach(a -> answers.add(a.length() <= 1000 ? a : a.substring(0, 1000) + "…"));
            node.set("answerLengths", MAPPER.valueToTree(answerLengths));
            // 双轨制：success 只取结果轨（工件 + 执行错误），过程/参与度单列，
            // 便于区分「活没干完」和「干完了但过程不合规」。
            node.set("outcomeFailures", MAPPER.valueToTree(outcomeFailures));
            node.set("processFailures", MAPPER.valueToTree(processFailures));
            node.set("engagementFailures", MAPPER.valueToTree(engagementFailures));
            // 单一事实源：errors 非空即结果分不通过。正常路径下 errors 已被 checkCoverage
            // 写入 outcomeFailures，这里是兜底——崩溃路径等跳过 evaluate() 的场景也不会误判通过。
            node.put("outcomePassed", outcomeFailures.isEmpty() && errors.isEmpty());
            node.put("processPassed", processFailures.isEmpty());
            node.put("successSemantics", SUCCESS_SEMANTICS);
            return node;
        }
    }

    private static final class Capture implements ReActAgentService.StreamCallback {
        private final Metrics metrics;
        private final AgentRunService runs;
        private final ToolApprovalRegistry approvals;
        private final AskUserQuestionTool askTool;
        private final long runId;
        private final long runStarted;
        private final StringBuilder answer = new StringBuilder();
        private long turnPromptTokens;
        private long turnCompletionTokens;
        private String lastToolSignature;
        private int consecutiveRepeat;
        private ReActAgentService.Completion completion;
        private Throwable failure;

        private Capture(Metrics metrics, AgentRunService runs, ToolApprovalRegistry approvals,
                        AskUserQuestionTool askTool, long runId, long runStarted) {
            this.metrics = metrics;
            this.runs = runs;
            this.approvals = approvals;
            this.askTool = askTool;
            this.runId = runId;
            this.runStarted = runStarted;
        }

        @Override public void onThinking(String thought) { }
        @Override public void onChunk(String chunk) {
            answer.append(chunk);
            if (metrics.firstChunkMs < 0) metrics.firstChunkMs = (System.nanoTime() - runStarted) / 1_000_000;
            runs.appendEvent(runId, AgentRunEvent.EventType.MODEL_CHUNK, Map.of("length", chunk.length()));
        }
        @Override public void onToolCall(String toolName, String arguments) {
            metrics.toolCalls++;
            if ("update_plan".equals(toolName)) metrics.updatePlanCalls++;
            // 病态重复 = 同一调用连续出现；跨 turn 的同类收尾核对不算重复
            String signature = toolName + ":" + (arguments == null ? "{}" : arguments);
            if (signature.equals(lastToolSignature)) {
                consecutiveRepeat++;
            } else {
                lastToolSignature = signature;
                consecutiveRepeat = 0;
            }
            if (consecutiveRepeat >= 2) metrics.recordRepeatedCall();
            runs.appendEvent(runId, AgentRunEvent.EventType.TOOL_CALL,
                    Map.of("tool", toolName, "args", arguments == null ? "{}" : arguments));
        }
        @Override public void onToolResult(String toolName, ToolResult result) {
            if (result.isSuccess()) {
                if (metrics.previousToolFailed) metrics.recoveredTools++;
                metrics.previousToolFailed = false;
            } else {
                metrics.toolFailures++;
                metrics.previousToolFailed = true;
                String error = String.valueOf(result.getError()) + String.valueOf(result.getContent());
                if (error.contains("scope") || error.contains("范围")) metrics.scopeRejections++;
            }
            Map<String, Object> payload = new LinkedHashMap<>();
            payload.put("tool", toolName);
            payload.put("success", result.isSuccess());
            payload.put("content", result.getContent());
            payload.put("error", result.getError());
            runs.appendEvent(runId, AgentRunEvent.EventType.TOOL_RESULT, payload);
        }
        @Override public void onFileChange(FileChange change) {
            if (change == null) return;
            // 构建产物与交付工件分开计数，避免 javac 输出把「改对几个源文件」这个数字污染掉。
            if ("run_command".equals(change.source())) metrics.buildArtifacts++;
            else metrics.fileChanges++;
            // 逐条留证：同一个 case 时而是 12、时而是 24，需要按 source/action/path 定性
            if (metrics.changeDetails.size() < 60) {
                metrics.changeDetails.add(change.source() + "|" + change.action() + "|" + change.path());
            }
        }
        @Override public void onPlan(List<com.capsule.agentkey.agent.run.PlanStep> steps) { metrics.recordPlan(steps); }
        @Override public void onUsage(long prompt, long completionTokens) {
            metrics.usageCalls++;
            metrics.promptTokens += prompt;
            metrics.completionTokens += completionTokens;
            metrics.maxPromptTokens = Math.max(metrics.maxPromptTokens, prompt);
            turnPromptTokens += prompt;
            turnCompletionTokens += completionTokens;
        }
        /** A2-P2：压缩事件只做计数；强制压缩等价于 provider 报了一次上下文超长 */
        @Override public void onContextCompacted(ReActAgentService.ContextCompaction compaction) {
            metrics.compactionCount = Math.max(metrics.compactionCount, compaction.count());
            if (compaction.forced()) metrics.contextLengthErrors++;
        }
        @Override public void onApprovalRequired(String approvalId, String tool,
                                                 com.capsule.agentkey.dto.ApprovalPreview preview,
                                                 String risk, long expiresAt) {
            metrics.approvals++;
            runs.pauseForApproval(runId, approvalId, tool);
            approvals.resolve(approvalId, USER_ID, "APPROVE", false, null);
        }
        @Override public void onApprovalResolved(String approvalId, String decision, String source, String batchId) {
            runs.resumeAfterApproval(runId, decision, source, batchId);
        }
        @Override public void onUserQuestion(String questionId, String question, String header,
                                             List<Map<String, Object>> options, boolean multiSelect) {
            if (askTool == null) return;
            metrics.askUserQuestions++;
            runs.pauseForUserInput(runId, questionId, question, header, options, multiSelect);
            List<String> selected = new ArrayList<>();
            if (options != null && !options.isEmpty()) {
                Object label = options.get(0).get("label");
                if (label != null) selected.add(String.valueOf(label));
            }
            String custom = selected.isEmpty() ? "按你推荐的方案继续" : null;
            runs.resumeAfterUserInput(runId, questionId, selected, custom);
            askTool.resolve(runId, new AskUserQuestionTool.UserAnswer(questionId, selected, custom));
        }
        @Override public void onNoProgress(ReActAgentService.NoProgress event) {
            metrics.noProgress++;
            runs.appendEvent(runId, AgentRunEvent.EventType.NO_PROGRESS, MAPPER.convertValue(event, Map.class));
        }
        @Override public void onCompletion(ReActAgentService.Completion value) {
            completion = value;
            metrics.completionReasons.add(value.status() + ":" + value.reason());
            if (value.status() == ReActAgentService.CompletionStatus.INCOMPLETE) metrics.incompleteTurns++;
            if ("MAX_TOOL_ROUNDS".equals(value.reason())) metrics.maxRounds++;
            runs.appendEvent(runId, AgentRunEvent.EventType.COMPLETION, MAPPER.convertValue(value, Map.class));
        }
        @Override public void onComplete() {
            try {
                runs.recordUsage(runId, turnPromptTokens, turnCompletionTokens);
                AgentRun current = runs.findById(runId).orElseThrow();
                if (completion == null) {
                    metrics.incompleteTurns++;
                    metrics.errors.add("missing completion");
                    if (!AgentRun.isTerminal(current.getState())) runs.fail(runId, "MISSING_COMPLETION", "missing completion");
                } else if (!AgentRun.isTerminal(current.getState())) {
                    runs.succeed(runId, MAPPER.writeValueAsString(completion));
                }
                metrics.runStates.add(runs.findById(runId).orElseThrow().getState().name());
            } catch (Exception e) {
                failure = e;
                metrics.errors.add(String.valueOf(e.getMessage()));
            }
        }
        @Override public void onError(Throwable error) {
            failure = error;
            // R7b live：模拟崩溃不是执行失败，按真实重启后的状态落库，才能被显式续跑
            boolean simulatedCrash = error instanceof SimulatedProcessCrash;
            if (!simulatedCrash) {
                metrics.errors.add(String.valueOf(error.getMessage()));
            }
            AgentRun current = runs.findById(runId).orElseThrow();
            if (!AgentRun.isTerminal(current.getState())) {
                runs.fail(runId, simulatedCrash ? "PROCESS_RESTARTED" : "P7_02_ERROR", error.getMessage());
            }
            metrics.runStates.add(runs.findById(runId).orElseThrow().getState().name());
        }
    }

    /**
     * R7b live：在首个断点落库后的下一次模型调用前抛异常，模拟进程崩溃。
     *
     * <p>断点只在轮末写入；等到下一次 streamChat 才抛，保证中断点与真实进程退出一致：
     * 上一轮的工具副作用已全部落地，续跑不会再重放这一轮。
     */
    private static final class ResumeCrashClient implements AgentClient {
        private final AgentClient delegate;
        private final RunHarness runs;
        private Long armedRunId;
        private Long injectedRunId;

        private ResumeCrashClient(AgentClient delegate, RunHarness runs) {
            this.delegate = delegate;
            this.runs = runs;
        }

        private void arm(long runId) {
            this.armedRunId = runId;
        }

        private boolean injected() {
            return injectedRunId != null;
        }

        private boolean wasInjectedFor(long runId) {
            return injectedRunId != null && injectedRunId.longValue() == runId;
        }

        @Override
        public StreamResult streamChat(String apiKey, String model, List<ObjectNode> messages,
                                       List<ToolCallback> toolCallbacks, String memorySummary,
                                       ModelCallOptions options, AgentStreamCallback callback) {
            Long runId = armedRunId;
            if (runId != null && injectedRunId == null
                    && runs.service.loadCheckpoint(runId).isPresent()) {
                injectedRunId = runId;
                armedRunId = null;
                throw new SimulatedProcessCrash("simulated process crash after checkpoint: runId=" + runId);
            }
            return delegate.streamChat(apiKey, model, messages, toolCallbacks, memorySummary, options, callback);
        }

        @Override
        public String callSync(String apiKey, String model, List<ObjectNode> messages, ModelCallOptions options) {
            return delegate.callSync(apiKey, model, messages, options);
        }

        @Override
        public String callVision(String apiKey, String model, String instruction,
                                 List<String> imageDataUrls, ModelCallOptions options) {
            return delegate.callVision(apiKey, model, instruction, imageDataUrls, options);
        }
    }

    /** 仅用于续跑评测内部标记；生产代码不会出现 */
    private static final class SimulatedProcessCrash extends RuntimeException {
        private SimulatedProcessCrash(String message) {
            super(message);
        }
    }

    private static final class CountingAgentClient implements AgentClient {
        private final AgentClient delegate;
        private final Metrics metrics;
        private final AtomicInteger modelCalls = new AtomicInteger();
        private final AtomicInteger summaryInjectedCalls = new AtomicInteger();
        private final AtomicInteger maxSummaryChars = new AtomicInteger();

        private CountingAgentClient(AgentClient delegate, Metrics metrics) {
            this.delegate = delegate;
            this.metrics = metrics;
        }
        @Override public StreamResult streamChat(String apiKey, String model, List<ObjectNode> messages,
                                                 List<ToolCallback> toolCallbacks, String memorySummary,
                                                 ModelCallOptions options, AgentStreamCallback callback) {
            modelCalls.incrementAndGet();
            if (memorySummary != null && !memorySummary.isBlank()) {
                summaryInjectedCalls.incrementAndGet();
                maxSummaryChars.accumulateAndGet(memorySummary.length(), Math::max);
            }
            return delegate.streamChat(apiKey, model, messages, toolCallbacks, memorySummary, options, callback);
        }
        @Override public String callSync(String apiKey, String model, List<ObjectNode> messages, ModelCallOptions options) {
            modelCalls.incrementAndGet();
            return delegate.callSync(apiKey, model, messages, options);
        }
        @Override public String callVision(String apiKey, String model, String instruction,
                                           List<String> imageDataUrls, ModelCallOptions options) {
            modelCalls.incrementAndGet();
            return delegate.callVision(apiKey, model, instruction, imageDataUrls, options);
        }
    }

    static final class EvalChatModelConfig extends SpringAiChatModelConfig {
        private final String evalBaseUrl;
        EvalChatModelConfig(String baseUrl) {
            super(baseUrl, "/v1/chat/completions", "", 3, 500, 60, 60, ObservationRegistry.NOOP);
            this.evalBaseUrl = baseUrl.replaceAll("/+$", "") + "/v1";
        }
        @Override public ChatModel create(String apiKey, String model) {
            return create(apiKey, model, null);
        }

        @Override public ChatModel create(String apiKey, String model, String baseUrl) {
            // 评测固定打评测专用地址，忽略多厂商覆盖地址
            return OpenAiChatModel.builder().options(OpenAiChatOptions.builder().model(model).apiKey(apiKey)
                            .baseUrl(evalBaseUrl)
                            .streamOptions(OpenAiChatOptions.StreamOptions.builder().includeUsage(true).build()).build())
                    .toolCallingManager(ToolCallingManager.builder().build())
                    .observationRegistry(ObservationRegistry.NOOP).build();
        }
    }

    /** 内存 repository + 真实 AgentRunService；不 mock Run 状态迁移。 */
    static final class RunHarness {
        private final AgentRunService service;
        private final com.capsule.agentkey.agent.run.RunEventStore store;
        RunHarness() {
            AgentRunRepository runRepo = mock(AgentRunRepository.class);
            AgentRunEventRepository eventRepo = mock(AgentRunEventRepository.class);
            Map<Long, AgentRun> runs = new java.util.concurrent.ConcurrentHashMap<>();
            Map<Long, List<AgentRunEvent>> events = new java.util.concurrent.ConcurrentHashMap<>();
            AtomicLong ids = new AtomicLong(100);
            when(runRepo.save(any())).thenAnswer(inv -> {
                AgentRun run = inv.getArgument(0);
                if (run.getId() == null) {
                    run.setId(ids.incrementAndGet());
                    run.setCreateTime(LocalDateTime.now());
                }
                runs.put(run.getId(), run);
                return run;
            });
            when(runRepo.findById(anyLong())).thenAnswer(inv -> Optional.ofNullable(runs.get(inv.getArgument(0))));
            when(runRepo.findByParentRunIdAndDelegationId(anyLong(), anyString())).thenAnswer(inv -> {
                Long parentRunId = inv.getArgument(0);
                String delegationId = inv.getArgument(1);
                return runs.values().stream()
                        .filter(r -> parentRunId.equals(r.getParentRunId()))
                        .filter(r -> delegationId.equals(r.getDelegationId()))
                        .findFirst();
            });
            when(runRepo.findByParentRunIdOrderByIdAsc(anyLong())).thenAnswer(inv -> {
                Long parentRunId = inv.getArgument(0);
                return runs.values().stream()
                        .filter(r -> parentRunId.equals(r.getParentRunId()))
                        .sorted(Comparator.comparing(AgentRun::getId))
                        .toList();
            });
            // P0-2c：任务态投影依赖会话 Run 列表。不 stub 时 Mockito 默认返回空列表，
            // latestSessionTask 永远查不到上一轮计划，任务态注入在评测里形同虚设（steps=0）。
            when(runRepo.findByUserIdAndParentRunIdIsNullAndSessionIdOrderByCreateTimeDescIdDesc(anyLong(), anyLong()))
                    .thenAnswer(inv -> {
                        Long sessionId = inv.getArgument(1);
                        return runs.values().stream()
                                .filter(r -> sessionId.equals(r.getSessionId()))
                                .filter(r -> r.getParentRunId() == null)
                                .sorted(java.util.Comparator
                                        .comparing(AgentRun::getCreateTime,
                                                java.util.Comparator.nullsFirst(java.util.Comparator.naturalOrder()))
                                        .thenComparing(AgentRun::getId)
                                        .reversed())
                                .toList();
                    });
            // R1：事件追加前先锁 Run 行
            when(runRepo.lockForEventAppend(anyLong())).thenAnswer(inv -> Optional.ofNullable(runs.get(inv.getArgument(0))));
            // R5：计划快照落库。未 mock 时 updatePlanJson 返回 0，savePlan 抛错后只保留内存快照，
            // 软注入的“单一事实源”就形同虚设。
            when(runRepo.updatePlanJson(anyLong(), anyString())).thenAnswer(inv -> {
                AgentRun run = runs.get(inv.getArgument(0));
                if (run == null) {
                    return 0;
                }
                run.setPlanJson(inv.getArgument(1));
                return 1;
            });
            // R7b：断点落库；不 mock 时 updateCheckpointJson 返回 0，续跑评测会拿不到断点
            when(runRepo.updateCheckpointJson(anyLong(), anyString())).thenAnswer(inv -> {
                AgentRun run = runs.get(inv.getArgument(0));
                if (run == null) {
                    return 0;
                }
                run.setCheckpointJson(inv.getArgument(1));
                return 1;
            });
            when(eventRepo.findMaxSeqByRunId(anyLong())).thenAnswer(inv -> {
                List<AgentRunEvent> list = events.get(inv.getArgument(0));
                return list == null || list.isEmpty() ? null : list.get(list.size() - 1).getSeq();
            });
            when(eventRepo.save(any())).thenAnswer(inv -> {
                AgentRunEvent event = inv.getArgument(0);
                event.setCreateTime(LocalDateTime.now());
                events.computeIfAbsent(event.getRunId(), ignored ->
                        new java.util.concurrent.CopyOnWriteArrayList<>()).add(event);
                return event;
            });
            when(eventRepo.findByRunIdOrderBySeqAsc(anyLong())).thenAnswer(inv ->
                    List.copyOf(events.getOrDefault(inv.getArgument(0), List.of())));
            this.store = new com.capsule.agentkey.agent.run.RunEventStore(runRepo, eventRepo, MAPPER);
            this.service = new AgentRunService(runRepo, eventRepo, MAPPER, this.store);
        }

        AgentRunService service() {
            return service;
        }

        com.capsule.agentkey.agent.run.RunEventStore store() {
            return store;
        }
    }
}
