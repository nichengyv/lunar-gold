package com.capsule.agentkey.service;

import com.capsule.agentkey.config.AgentDiagnosticsProperties;
import com.capsule.agentkey.config.AgentVerifyProperties;
import com.capsule.agentkey.dto.ApprovalPreview;
import com.capsule.agentkey.entity.Project;
import com.capsule.agentkey.eval.ScriptedAgentClient;
import com.capsule.agentkey.eval.ScriptedAgentClient.ScriptedTurn;
import com.capsule.agentkey.eval.ScriptedAgentClient.ToolCallSpec;
import com.capsule.agentkey.mcp.McpToolBridge;
import com.capsule.agentkey.repository.AgentRuleRepository;
import com.capsule.agentkey.repository.PendingFileChangeRepository;
import com.capsule.agentkey.tool.EditFileTool;
import com.capsule.agentkey.tool.FileChange;
import com.capsule.agentkey.tool.ReadFileTool;
import com.capsule.agentkey.tool.ToolRegistry;
import com.capsule.agentkey.tool.UpdatePlanTool;
import com.capsule.agentkey.tool.WriteFileTool;
import com.capsule.agentkey.verify.VerifyResult;
import com.capsule.agentkey.verify.VerifyService;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.context.ApplicationContext;
import org.springframework.mock.env.MockEnvironment;
import org.springframework.test.util.ReflectionTestUtils;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * M3 第三阶段：真实 ReAct 循环的 20+ 轮多文件长任务回归。
 *
 * <p>覆盖：多文件读写与编辑、上下文压缩（80% 阈值 + 规则优先摘要 + 关键信息保留 +
 * 净节省统计）、验证失败重试后通过、WAL 全程写入并完成后清理。</p>
 */
class ReActLongTaskCompressionIntegrationTest {

    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final long USER_ID = 1L;
    private static final long PROJECT_ID = 2L;
    private static final long SESSION_ID = 3L;

    @TempDir
    Path workspace;

    @Test
    void 二十轮多文件长任务触发压缩且验证失败重试后通过() throws Exception {
        writeVerifyConfig();
        CommandService commandService = mock(CommandService.class);
        // 前两次验证失败（回灌修复），之后全部通过
        when(commandService.run(anyString(), anyString(), anyString(), any(), any()))
                .thenReturn(failure("Login.java:12: cannot find symbol"),
                        failure("Order.java:8: incompatible types"),
                        success());

        List<String> files = List.of(
                "src/main/java/demo/Login.java",
                "src/main/java/demo/Order.java",
                "src/main/java/demo/Report.java",
                "src/main/java/demo/Util.java");
        List<ScriptedTurn> turns = new ArrayList<>();
        turns.add(ScriptedTurn.ofTools(List.of(new ToolCallSpec("update_plan", planJson()))));
        for (int r = 0; r < 20; r++) {
            if (r < 4) {
                turns.add(ScriptedTurn.ofTools(List.of(new ToolCallSpec("write_file",
                        writeArgs(files.get(r), fileContent(files.get(r), r))))));
            } else {
                int i = r - 4;
                String target = files.get(i % 4);
                String readTarget = files.get((i + 1) % 4);
                int slot = i / 4;
                turns.add(ScriptedTurn.ofTools(List.of(
                        new ToolCallSpec("read_file", pathArgs(readTarget)),
                        new ToolCallSpec("edit_file", editArgs(target,
                                "// slot-" + slot,
                                "// slot-" + slot + " refactored in round " + (r + 1))))));
            }
        }
        turns.add(ScriptedTurn.ofTools(List.of(new ToolCallSpec("update_plan", planDoneJson()))));
        turns.add(ScriptedTurn.ofText("已完成四个文件的二十轮修改，验证通过。"));

        ScriptedAgentClient client = new ScriptedAgentClient(turns);
        WorkspaceFileService fileService = workspaceFileService();
        FileWriteWalService walService = new FileWriteWalService();
        fileService.setWalService(walService);

        Project project = new Project();
        project.setId(PROJECT_ID);
        project.setUserId(USER_ID);
        project.setWorkspacePath(workspace.toString());
        ProjectService projectService = mock(ProjectService.class);
        when(projectService.resolveProjectId(USER_ID, PROJECT_ID)).thenReturn(PROJECT_ID);
        when(projectService.getOwned(USER_ID, PROJECT_ID)).thenReturn(project);

        AgentRuleRepository ruleRepo = mock(AgentRuleRepository.class);
        when(ruleRepo.findEffectiveRules(anyLong(), anyLong(), anyLong())).thenReturn(List.of());
        CapabilityService capabilities = mock(CapabilityService.class);
        when(capabilities.has(any())).thenReturn(true);

        ToolRegistry tools = new ToolRegistry(mock(ApplicationContext.class),
                new SimpleMeterRegistry(), capabilities);
        PendingFileChangeRepository pendingRepo = mock(PendingFileChangeRepository.class);
        when(pendingRepo.save(any())).thenAnswer(inv -> inv.getArgument(0));
        tools.register(new WriteFileTool(projectService, fileService, pendingRepo));
        tools.register(new EditFileTool(projectService, fileService, pendingRepo));
        tools.register(new ReadFileTool(projectService, fileService));
        tools.register(new UpdatePlanTool());

        VerifyService verifyService = new VerifyService(new AgentVerifyProperties(), commandService);
        AgentDiagnosticsProperties diagnosticsProperties = new AgentDiagnosticsProperties();
        diagnosticsProperties.setProvider("none");
        ToolApprovalRegistry approvals = new ToolApprovalRegistry();
        ReActAgentService agent = new ReActAgentService(client, tools, mock(DocumentService.class),
                projectService, fileService, mock(McpToolBridge.class), ruleRepo,
                mock(AgentRulesFileService.class), approvals, new ScopeConstraintService(),
                new SessionPermissionTracker(), new PromptCatalog(new MockEnvironment()),
                new com.capsule.agentkey.diagnostics.DiagnosticsService(diagnosticsProperties,
                        List.of(new com.capsule.agentkey.diagnostics.JavacDiagnosticsProvider())),
                verifyService,
                new RepoMapService(new com.capsule.agentkey.config.AgentRepoMapProperties(),
                        new com.capsule.agentkey.service.index.CodeIndexService(
                                new com.capsule.agentkey.service.index.LightweightCodeIndexer())));

        // 小窗口使 20 轮累积触发多次真实压缩；规则提取足够时摘要 token 成本为 0
        ReflectionTestUtils.setField(agent, "modelWindowTokens", 1400);
        ReflectionTestUtils.setField(agent, "condenseOutputReserveTokens", 1);
        ReflectionTestUtils.setField(agent, "condenseSafetyMarginTokens", 0);
        ReflectionTestUtils.setField(agent, "condenseKeepRecentMessages", 6);
        ReflectionTestUtils.setField(agent, "condenseMaxRetries", 3);
        ReflectionTestUtils.setField(agent, "condenseThrashGuardCount", 3);
        ReflectionTestUtils.setField(agent, "maxRepeatedToolCalls", 100);
        ReflectionTestUtils.setField(agent, "maxStagnantRounds", 100);

        AtomicReference<ReActAgentService.Completion> completion = new AtomicReference<>();
        AtomicReference<Throwable> failure = new AtomicReference<>();
        List<VerifyResult> verifies = new ArrayList<>();
        List<FileChange> changes = new ArrayList<>();
        List<ReActAgentService.ContextCompaction> compactions = new ArrayList<>();
        AtomicBoolean cancelled = new AtomicBoolean(false);
        try {
            agent.execute("test-key", new AgentPolicy("scripted",
                    AgentPolicy.Reasoning.STANDARD, AgentPolicy.Permission.AUTO),
                    "把四个模块的边界逻辑重构并确保验证通过", List.of(), USER_ID, PROJECT_ID,
                    SESSION_ID, "turn-long", false, "", "", "", "", cancelled,
                    new ReActAgentService.StreamCallback() {
                        @Override public void onThinking(String thought) { }
                        @Override public void onChunk(String chunk) { }
                        @Override public void onToolCall(String toolName, String arguments) { }
                        @Override public void onToolResult(String toolName,
                                                           com.capsule.agentkey.tool.ToolResult result) { }
                        @Override public void onFileChange(FileChange change) { changes.add(change); }
                        @Override public void onVerify(VerifyResult result) { verifies.add(result); }
                        @Override public void onApprovalRequired(String approvalId, String tool,
                                ApprovalPreview preview, String risk, long expiresAt) {
                            approvals.resolve(approvalId, USER_ID, "APPROVE", false, null);
                        }
                        @Override public void onContextCompacted(
                                ReActAgentService.ContextCompaction compaction) {
                            compactions.add(compaction);
                        }
                        @Override public void onCompletion(ReActAgentService.Completion value) {
                            completion.set(value);
                        }
                        @Override public void onComplete() { }
                        @Override public void onError(Throwable t) { failure.set(t); }
                    });
        } finally {
            agent.shutdownReadOnlyToolPool();
        }

        if (failure.get() != null) {
            throw new AssertionError("长任务执行失败", failure.get());
        }
        assertNotNull(completion.get());
        assertEquals(ReActAgentService.CompletionStatus.COMPLETED, completion.get().status());
        assertEquals("VERIFY_PASSED", completion.get().reason());
        assertTrue(client.toolRounds() >= 20, "至少执行 20 轮工具调用，实际 " + client.toolRounds());

        // 验证确实经历失败重试后通过
        assertEquals(VerifyResult.Status.FAILED, verifies.get(0).status());
        assertEquals(VerifyResult.Status.FAILED, verifies.get(1).status());
        assertTrue(verifies.stream().anyMatch(v -> v.status() == VerifyResult.Status.PASSED));

        // 四个文件都产生了变更并保留最终编辑结果
        assertTrue(changes.size() >= 20, "多轮文件变更记录应 >=20，实际 " + changes.size());
        for (int idx = 0; idx < files.size(); idx++) {
            Path file = workspace.resolve(files.get(idx));
            assertTrue(Files.isRegularFile(file), "文件应存在：" + files.get(idx));
            String content = Files.readString(file, StandardCharsets.UTF_8);
            assertTrue(content.contains("refactored in round"), "应保留最终编辑结果：" + files.get(idx));
            assertTrue(content.length() > 500, "文件内容应足以产生上下文压力");
        }

        // 长会话真实触发上下文压缩，规则优先且关键信息 100% 保留、净节省为正
        assertFalse(compactions.isEmpty(), "20 轮多文件长任务应触发上下文压缩");
        ReActAgentService.ContextCompaction ruleCompaction = compactions.stream()
                .filter(c -> "rules".equals(c.summarySource()))
                .findFirst().orElseThrow(() -> new AssertionError(
                        "规则提取足够时应走规则摘要，实际来源："
                                + compactions.stream().map(ReActAgentService.ContextCompaction::summarySource).toList()));
        assertEquals(0, ruleCompaction.summaryTokens(), "规则摘要不应产生模型摘要 token 成本");
        assertTrue(ruleCompaction.netSavedTokens() > 0, "压缩净节省必须为正");
        assertTrue(ruleCompaction.keyInfoTotal() > 0, "应提取到关键信息清单");
        assertEquals(ruleCompaction.keyInfoTotal(), ruleCompaction.keyInfoRetained(),
                "规则摘要必须保留全部关键信息");
        assertTrue(compactions.stream().anyMatch(c -> c.netSavedTokens() > 0));

        // 后续轮次的请求快照里能看到压缩摘要且保留关键文件与未完成步骤
        boolean summarySeen = client.messageSnapshots().stream()
                .flatMap(List::stream)
                .map(m -> m.path("content").asText(""))
                .anyMatch(c -> c.contains("【较早上下文摘要】")
                        && c.contains("Login.java")
                        && c.contains("重构登录校验"));
        assertTrue(summarySeen, "压缩后的消息快照应保留关键文件与未完成步骤");

        // WAL 在长任务中真实落盘并全部标记完成，无未完成记录、备份或临时文件残留
        Path walDir = workspace.resolve(FileWriteWalService.WAL_DIR);
        assertTrue(Files.isDirectory(walDir), "编辑操作应写入 WAL 目录");
        assertTrue(walService.listPending(workspace).isEmpty(), "正常完成后不应残留未完成 WAL");
        try (var list = Files.list(walDir)) {
            List<Path> entries = list.toList();
            assertTrue(entries.stream().anyMatch(p -> p.getFileName().toString().endsWith(".json")));
            assertTrue(entries.stream().noneMatch(p -> p.getFileName().toString().endsWith(".bak")
                    || p.getFileName().toString().endsWith(".tmp")));
        }
    }

    private void writeVerifyConfig() throws Exception {
        Path dir = workspace.resolve(".lunargold");
        Files.createDirectories(dir);
        Files.writeString(dir.resolve("verify.json"), """
                {"commands":[{"name":"compile","command":"mvn -q compile","required":true}]}
                """);
    }

    private static String planJson() throws Exception {
        ObjectNode root = MAPPER.createObjectNode();
        ArrayNode steps = root.putArray("steps");
        steps.addObject().put("title", "重构登录校验并修复边界").put("status", "in_progress");
        steps.addObject().put("title", "更新订单计算与报表").put("status", "pending");
        steps.addObject().put("title", "补充回归测试").put("status", "pending");
        return MAPPER.writeValueAsString(root);
    }

    private static String planDoneJson() throws Exception {
        ObjectNode root = MAPPER.createObjectNode();
        ArrayNode steps = root.putArray("steps");
        steps.addObject().put("title", "重构登录校验并修复边界").put("status", "completed");
        steps.addObject().put("title", "更新订单计算与报表").put("status", "completed");
        steps.addObject().put("title", "补充回归测试").put("status", "completed");
        return MAPPER.writeValueAsString(root);
    }

    private static String fileContent(String path, int index) {
        StringBuilder sb = new StringBuilder();
        sb.append("// ").append(path).append(" generated in round ").append(index + 1).append('\n');
        sb.append("package demo;\n\npublic class ")
                .append(path.substring(path.lastIndexOf('/') + 1).replace(".java", "")).append(" {\n");
        for (int slot = 0; slot < 4; slot++) {
            sb.append("    // slot-").append(slot).append('\n');
            sb.append("    public static String value").append(slot)
                    .append("() { return \"模块 ").append(path).append(" 槽位 ").append(slot)
                    .append(" 的初始实现，用于验证多文件长任务压缩与关键信息保留\"; }\n");
        }
        for (int line = 0; line < 12; line++) {
            sb.append("    // padding line ").append(line)
                    .append("：这是用于增加上下文压力的说明文本，不参与业务逻辑。\n");
        }
        sb.append("}\n");
        return sb.toString();
    }

    private static String pathArgs(String path) throws Exception {
        ObjectNode node = MAPPER.createObjectNode();
        node.put("path", path);
        return MAPPER.writeValueAsString(node);
    }

    private static String writeArgs(String path, String content) throws Exception {
        ObjectNode node = MAPPER.createObjectNode();
        node.put("path", path);
        node.put("content", content);
        return MAPPER.writeValueAsString(node);
    }

    private static String editArgs(String path, String oldText, String newText) throws Exception {
        ObjectNode node = MAPPER.createObjectNode();
        node.put("path", path);
        node.put("oldText", oldText);
        node.put("newText", newText);
        return MAPPER.writeValueAsString(node);
    }

    private static CommandService.CommandResult success() {
        return new CommandService.CommandResult(0, "BUILD SUCCESS", false, false, false, 15);
    }

    private static CommandService.CommandResult failure(String output) {
        return new CommandService.CommandResult(1, output, false, false, false, 15);
    }

    private static WorkspaceFileService workspaceFileService() {
        WorkspaceFileService service = new WorkspaceFileService();
        ReflectionTestUtils.setField(service, "maxReadBytes", 102400);
        ReflectionTestUtils.setField(service, "maxWriteBytes", 524288);
        ReflectionTestUtils.setField(service, "maxSearchResults", 50);
        ReflectionTestUtils.setField(service, "maxListDepth", 3);
        ReflectionTestUtils.setField(service, "maxEditBytes", 16L * 1024 * 1024);
        return service;
    }
}
