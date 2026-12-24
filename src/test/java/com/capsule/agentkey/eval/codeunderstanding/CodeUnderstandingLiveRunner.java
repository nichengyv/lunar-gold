package com.capsule.agentkey.eval.codeunderstanding;

import com.capsule.agentkey.client.ProviderCircuitBreaker;
import com.capsule.agentkey.client.SpringAiAgentClient;
import com.capsule.agentkey.config.AgentDiagnosticsProperties;
import com.capsule.agentkey.config.AgentRepoMapProperties;
import com.capsule.agentkey.config.AgentVerifyProperties;
import com.capsule.agentkey.config.SpringAiChatModelConfig;
import com.capsule.agentkey.diagnostics.DiagnosticsService;
import com.capsule.agentkey.diagnostics.JavacDiagnosticsProvider;
import com.capsule.agentkey.entity.Project;
import com.capsule.agentkey.mcp.McpToolBridge;
import com.capsule.agentkey.repository.AgentRuleRepository;
import com.capsule.agentkey.repository.PendingFileChangeRepository;
import com.capsule.agentkey.service.AgentPolicy;
import com.capsule.agentkey.service.AgentRulesFileService;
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
import com.capsule.agentkey.service.index.CodeIndexService;
import com.capsule.agentkey.service.index.LightweightCodeIndexer;
import com.capsule.agentkey.tool.FileChange;
import com.capsule.agentkey.tool.FindFilesTool;
import com.capsule.agentkey.tool.FindReferencesTool;
import com.capsule.agentkey.tool.ListDirTool;
import com.capsule.agentkey.tool.ReadFileTool;
import com.capsule.agentkey.tool.RepoMapTool;
import com.capsule.agentkey.tool.SearchFilesTool;
import com.capsule.agentkey.tool.ToolRegistry;
import com.capsule.agentkey.tool.ToolResult;
import com.capsule.agentkey.tool.UpdatePlanTool;
import com.capsule.agentkey.verify.VerifyService;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import com.fasterxml.jackson.databind.node.ObjectNode;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.Test;
import org.springframework.ai.chat.model.ChatModel;
import org.springframework.ai.model.tool.ToolCallingManager;
import org.springframework.ai.openai.OpenAiChatModel;
import org.springframework.ai.openai.OpenAiChatOptions;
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
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assumptions.assumeTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * A1-05 真实模型小样本：模型会不会主动用 {@code find_references} / {@code repo_map}。
 *
 * <p>只验证「工具选择与事实正确性」，不做 gate；缺 Key 默认跳过。
 * 运行：设置 {@code LUNARGOLD_LIVE_API_KEY} / {@code LUNARGOLD_LIVE_BASE_URL} /
 * {@code LUNARGOLD_LIVE_MODEL} 后执行 {@code mvn -Dtest=CodeUnderstandingLiveRunner test}。</p>
 */
public class CodeUnderstandingLiveRunner {

    private static final String KEY_ENV = "LUNARGOLD_LIVE_API_KEY";
    private static final String BASE_URL_ENV = "LUNARGOLD_LIVE_BASE_URL";
    private static final String MODEL_ENV = "LUNARGOLD_LIVE_MODEL";
    private static final long USER_ID = 1L;
    private static final long PROJECT_ID = 2L;
    private static final long SESSION_ID = 3L;
    private static final Path REPORT_DIR = Paths.get("eval", "runtime-reports");
    private static final ObjectMapper MAPPER = new ObjectMapper().enable(SerializationFeature.INDENT_OUTPUT);
    private static final DateTimeFormatter STAMP = DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss-SSS");

    private static final String PROMPT = """
            先不要修改任何文件。请查一下 OrderService 的 save 方法在整个项目里被哪些地方调用，
            给出文件路径和行号；顺便确认项目里有没有别的方法也叫 save，避免混淆。
            """;

    @Test
    public void runLive() throws IOException {
        String apiKey = System.getenv(KEY_ENV);
        assumeTrue(apiKey != null && !apiKey.isBlank(), "缺少 " + KEY_ENV + "，跳过真实模型小样本");
        String baseUrl = envOr(BASE_URL_ENV, "https://api.deepseek.com");
        String model = envOr(MODEL_ENV, "deepseek-chat");

        Path workspace = Files.createTempDirectory("a1-code-understanding-");
        try {
            writeFixture(workspace);
            Observation observation = runAgent(workspace, apiKey, baseUrl, model);
            ObjectNode report = buildReport(model, baseUrl, observation);
            Path path = writeReport(report);
            System.out.println("\n========== A1-05 代码理解真实模型小样本 ==========");
            System.out.println("工具序列: " + observation.tools);
            System.out.println("用了 find_references: " + observation.usedFindReferences);
            System.out.println("用了 repo_map: " + observation.usedRepoMap);
            System.out.println("答案命中 OrderController/OrderReportService: "
                    + observation.mentionsController + "/" + observation.mentionsReport);
            System.out.println("答案:\n" + observation.answer);
            System.out.println("报告: " + path);
            assertFalse(observation.answer.toString().isBlank(), "模型没有返回最终答案");
        } finally {
            deleteRecursively(workspace);
        }
    }

    private Observation runAgent(Path workspace, String apiKey, String baseUrl, String model) {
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
        CodeIndexService codeIndex = new CodeIndexService(new LightweightCodeIndexer());
        tools.register(new ReadFileTool(projectService, fileService));
        tools.register(new ListDirTool(projectService, fileService));
        tools.register(new SearchFilesTool(projectService, fileService));
        tools.register(new FindFilesTool(projectService, fileService));
        tools.register(new FindReferencesTool(projectService,
                new com.capsule.agentkey.service.codegraph.CodeReferenceService(fileService)));
        RepoMapService repoMapService = new RepoMapService(new AgentRepoMapProperties(), codeIndex);
        tools.register(new RepoMapTool(projectService, repoMapService));
        tools.register(new UpdatePlanTool());

        ToolApprovalRegistry approvals = new ToolApprovalRegistry();
        DiagnosticsService diagnostics = new DiagnosticsService(
                new AgentDiagnosticsProperties(), List.of(new JavacDiagnosticsProvider()));
        ReActAgentService agent = new ReActAgentService(
                new SpringAiAgentClient(new EvalChatModelConfig(baseUrl), new ProviderCircuitBreaker(5, 30_000)),
                tools, mock(DocumentService.class), projectService, fileService, mock(McpToolBridge.class),
                ruleRepo, mock(AgentRulesFileService.class), approvals, new ScopeConstraintService(),
                new SessionPermissionTracker(), new PromptCatalog(new MockEnvironment()), diagnostics,
                new VerifyService(new AgentVerifyProperties(), mock(CommandService.class)), repoMapService);

        Observation observation = new Observation();
        AgentPolicy policy = new AgentPolicy(model, AgentPolicy.Reasoning.FAST, AgentPolicy.Permission.AUTO);
        AtomicBoolean cancelled = new AtomicBoolean(false);
        AtomicLong promptTokens = new AtomicLong();
        AtomicLong completionTokens = new AtomicLong();
        agent.execute(apiKey, policy, PROMPT, List.of(), USER_ID, PROJECT_ID, SESSION_ID,
                "turn-a1-live", false, "", "", "", "", cancelled,
                new ReActAgentService.StreamCallback() {
                    @Override public void onThinking(String thought) {}
                    @Override public void onChunk(String chunk) { observation.answer.append(chunk); }
                    @Override public void onToolCall(String toolName, String arguments) {
                        observation.tools.add(toolName);
                    }
                    @Override public void onToolResult(String toolName, ToolResult result) {
                        if ("find_references".equals(toolName)) observation.findReferencesOk = result.isSuccess();
                    }
                    @Override public void onFileChange(FileChange change) {}
                    @Override public void onPlan(List<com.capsule.agentkey.agent.run.PlanStep> steps) {}
                    @Override public void onUsage(long prompt, long completion) {
                        promptTokens.addAndGet(prompt);
                        completionTokens.addAndGet(completion);
                    }
                    @Override public void onApprovalRequired(String approvalId, String tool,
                                                             com.capsule.agentkey.dto.ApprovalPreview preview,
                                                             String risk, long expiresAt) {}
                    @Override public void onApprovalResolved(String approvalId, String decision,
                                                             String source, String batchId) {}
                    @Override public void onNoProgress(ReActAgentService.NoProgress event) {}
                    @Override public void onCompletion(ReActAgentService.Completion value) {}
                    @Override public void onComplete() {}
                    @Override public void onError(Throwable error) {
                        observation.error = String.valueOf(error.getMessage());
                    }
                });
        observation.promptTokens = promptTokens.get();
        observation.completionTokens = completionTokens.get();
        String answer = observation.answer.toString();
        observation.usedFindReferences = observation.tools.contains("find_references");
        observation.usedRepoMap = observation.tools.contains("repo_map");
        observation.mentionsController = answer.contains("OrderController.java");
        observation.mentionsReport = answer.contains("OrderReportService.java");
        return observation;
    }

    private ObjectNode buildReport(String model, String baseUrl, Observation observation) {
        ObjectNode report = MAPPER.createObjectNode();
        report.put("case", "a1-code-understanding");
        report.put("model", model);
        report.put("base_url", baseUrl);
        report.put("timestamp", LocalDateTime.now().toString());
        report.put("tools", String.join(",", observation.tools));
        report.put("used_find_references", observation.usedFindReferences);
        report.put("used_repo_map", observation.usedRepoMap);
        report.put("find_references_ok", observation.findReferencesOk);
        report.put("mentions_controller", observation.mentionsController);
        report.put("mentions_report", observation.mentionsReport);
        report.put("answer", observation.answer.toString());
        report.put("error", observation.error);
        report.put("prompt_tokens", observation.promptTokens);
        report.put("completion_tokens", observation.completionTokens);
        report.put("verdict", verdict(observation));
        return report;
    }

    private static String verdict(Observation observation) {
        if (observation.error != null) return "ERROR";
        if (observation.usedFindReferences && observation.mentionsController && observation.mentionsReport) {
            return "PASS";
        }
        return "FAIL";
    }

    private static Path writeReport(ObjectNode report) throws IOException {
        Files.createDirectories(REPORT_DIR);
        Path path = REPORT_DIR.resolve("code-understanding-" + LocalDateTime.now().format(STAMP) + ".json");
        Files.writeString(path, MAPPER.writeValueAsString(report) + System.lineSeparator(), StandardCharsets.UTF_8);
        return path;
    }

    private static void writeFixture(Path workspace) throws IOException {
        write(workspace, "src/main/java/demo/order/Order.java", """
                package demo.order;

                public class Order {
                    private String id;
                }
                """);
        write(workspace, "src/main/java/demo/order/OrderService.java", """
                package demo.order;

                public class OrderService {
                    public void save(Order order) {
                        // persist order
                    }
                }
                """);
        write(workspace, "src/main/java/demo/order/OrderController.java", """
                package demo.order;

                public class OrderController {
                    private final OrderService orderService = new OrderService();

                    public void submit(Order order) {
                        orderService.save(order);
                    }
                }
                """);
        write(workspace, "src/main/java/demo/order/OrderReportService.java", """
                package demo.order;

                public class OrderReportService {
                    private final OrderService orders = new OrderService();

                    public void flush(Order order) {
                        orders.save(order);
                    }
                }
                """);
        write(workspace, "src/main/java/demo/cache/CacheService.java", """
                package demo.cache;

                public class CacheService {
                    public void save(String key) {
                    }
                }
                """);
        write(workspace, "README.md", """
                # Demo

                调用 OrderService.save 前先校验库存。
                """);
    }

    private static void write(Path workspace, String relative, String content) throws IOException {
        Path file = workspace.resolve(relative);
        Files.createDirectories(file.getParent());
        Files.writeString(file, content, StandardCharsets.UTF_8);
    }

    private static WorkspaceFileService workspaceFileService() {
        WorkspaceFileService service = new WorkspaceFileService();
        ReflectionTestUtils.setField(service, "maxReadBytes", 102400);
        ReflectionTestUtils.setField(service, "maxWriteBytes", 524288);
        ReflectionTestUtils.setField(service, "maxSearchResults", 50);
        ReflectionTestUtils.setField(service, "maxListDepth", 16);
        ReflectionTestUtils.setField(service, "maxScanFiles", 2000);
        return service;
    }

    private static void deleteRecursively(Path dir) throws IOException {
        if (dir == null || !Files.exists(dir)) return;
        try (var stream = Files.walk(dir)) {
            stream.sorted(java.util.Comparator.reverseOrder()).forEach(p -> {
                try {
                    Files.deleteIfExists(p);
                } catch (IOException ignored) {
                    // best effort
                }
            });
        }
    }

    private static String envOr(String name, String fallback) {
        String value = System.getenv(name);
        return value == null || value.isBlank() ? fallback : value;
    }

    private static final class Observation {
        private final List<String> tools = new ArrayList<>();
        private final StringBuilder answer = new StringBuilder();
        private boolean usedFindReferences;
        private boolean usedRepoMap;
        private boolean findReferencesOk;
        private boolean mentionsController;
        private boolean mentionsReport;
        private String error;
        private long promptTokens;
        private long completionTokens;
    }

    /** 评测固定打评测地址；base 不带 /v1，由这里补 */
    private static final class EvalChatModelConfig extends SpringAiChatModelConfig {
        private final String evalBaseUrl;

        EvalChatModelConfig(String baseUrl) {
            super(baseUrl, "/v1/chat/completions", "", 3, 500, 60, 60,
                    io.micrometer.observation.ObservationRegistry.NOOP);
            this.evalBaseUrl = baseUrl.replaceAll("/+$", "") + "/v1";
        }

        @Override
        public ChatModel create(String apiKey, String model) {
            return create(apiKey, model, null);
        }

        @Override
        public ChatModel create(String apiKey, String model, String baseUrl) {
            return OpenAiChatModel.builder().options(OpenAiChatOptions.builder().model(model).apiKey(apiKey)
                            .baseUrl(evalBaseUrl)
                            .streamOptions(OpenAiChatOptions.StreamOptions.builder().includeUsage(true).build()).build())
                    .toolCallingManager(ToolCallingManager.builder().build())
                    .observationRegistry(io.micrometer.observation.ObservationRegistry.NOOP).build();
        }
    }
}
