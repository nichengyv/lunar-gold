package com.capsule.agentkey.service;

import com.capsule.agentkey.agent.run.PlanStep;
import com.capsule.agentkey.config.AgentRepoMapProperties;
import com.capsule.agentkey.config.AgentVerifyProperties;
import com.capsule.agentkey.entity.Project;
import com.capsule.agentkey.eval.ScriptedAgentClient;
import com.capsule.agentkey.exception.BusinessException;
import com.capsule.agentkey.repository.AgentRuleRepository;
import com.capsule.agentkey.tool.BaseTool;
import com.capsule.agentkey.tool.ReadFileTool;
import com.capsule.agentkey.tool.ToolRegistry;
import com.capsule.agentkey.tool.ToolResult;
import com.capsule.agentkey.tool.WorkspaceContext;
import com.capsule.agentkey.verify.VerifyService;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.context.ApplicationContext;
import org.springframework.mock.env.MockEnvironment;
import org.springframework.test.util.ReflectionTestUtils;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * Bug 1 离线复现：长工具结果中间内容丢失，以及落盘文件无法被 read_file 读回。
 */
class ToolResultSpillIntegrationTest {

    private static final long USER_ID = 1L;
    private static final long PROJECT_ID = 2L;
    private static final long SESSION_ID = 3L;
    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final Pattern SPILL_PATH = Pattern.compile("已落盘：([^\\r\\n]+)");

    @TempDir
    Path tempRoot;

    @Test
    void 八千字搜索结果中间内容落盘后可通过read_file读回() throws Exception {
        Path spillDir = tempRoot.resolve("tool-results");
        String marker = "MIDDLE_MARKER_8K";
        StringBuilder payload = new StringBuilder();
        payload.append("H".repeat(3900)).append(marker).append("T".repeat(8000 - 3900 - marker.length()));
        assertEquals(8000, payload.length());

        ScriptedAgentClient client = new ScriptedAgentClient(List.of(
                ScriptedAgentClient.ScriptedTurn.ofTools(List.of(
                        new ScriptedAgentClient.ToolCallSpec("search_files", "{\"pattern\":\"x\"}"))),
                ScriptedAgentClient.ScriptedTurn.ofText("完成")));
        ReActAgentService agent = newAgent(client, List.of(fakeTool("search_files", ToolResult.ok(payload.toString()))),
                spillDir);

        runAgent(agent, "turn-spill-8k");

        String toolMessage = lastToolMessage(client);
        String spilledPath = extractSpillPath(toolMessage);
        assertNotNull(spilledPath, "超过 limit 的工具结果必须落盘并给出可读取路径：" + toolMessage);
        assertTrue(Files.exists(Path.of(spilledPath)), "落盘文件必须存在");
        assertTrue(Path.of(spilledPath).normalize().startsWith(spillDir.toAbsolutePath().normalize()),
                "落盘文件必须位于 toolSpillDir 下");

        WorkspaceFileService fileService = newWorkspaceFileService();
        ReadFileTool readFileTool = newReadFileTool(fileService, spillDir);
        WorkspaceContext.set(USER_ID, PROJECT_ID);
        try {
            ToolResult read = readFileTool.execute(pathArgs(spilledPath));
            assertTrue(read.isSuccess(), "read_file 必须能读取落盘结果，实际：" + read.getError());
            assertTrue(read.getContent().contains(marker), "落盘后中间内容必须完整可读");
        } finally {
            WorkspaceContext.clear();
        }
    }

    @Test
    void 三万字命令输出落盘后read_file可分段读取且落盘文件禁止写入() throws Exception {
        Path spillDir = tempRoot.resolve("tool-results");
        StringBuilder payload = new StringBuilder();
        for (int i = 1; i <= 600; i++) {
            if (i == 300) {
                payload.append("line300 MIDDLE_30K\n");
            } else if (i == 600) {
                payload.append("FINAL_ERROR_STACK\n");
            } else {
                payload.append("line").append(i).append(' ').append("x".repeat(40)).append('\n');
            }
        }
        assertTrue(payload.length() > 20000, "复现需要超过旧落盘阈值的输出");

        ScriptedAgentClient client = new ScriptedAgentClient(List.of(
                ScriptedAgentClient.ScriptedTurn.ofTools(List.of(
                        new ScriptedAgentClient.ToolCallSpec("run_command", "{\"command\":\"echo ok\"}"))),
                ScriptedAgentClient.ScriptedTurn.ofText("完成")));
        ReActAgentService agent = newAgent(client, List.of(fakeTool("run_command", ToolResult.ok(payload.toString()))),
                spillDir);

        runAgent(agent, "turn-spill-30k");

        String toolMessage = lastToolMessage(client);
        String spilledPath = extractSpillPath(toolMessage);
        assertNotNull(spilledPath, "超长命令输出必须落盘");
        assertTrue(toolMessage.contains("FINAL_ERROR_STACK"),
                "run_command 的上下文预览必须保留末尾报错栈：" + toolMessage);

        WorkspaceFileService fileService = newWorkspaceFileService();
        ReadFileTool readFileTool = newReadFileTool(fileService, spillDir);
        WorkspaceContext.set(USER_ID, PROJECT_ID);
        try {
            ObjectNode range = MAPPER.createObjectNode();
            range.put("path", spilledPath);
            range.put("offset", 300);
            range.put("limit", 1);
            ToolResult read = readFileTool.execute(range);
            assertTrue(read.isSuccess(), "read_file 必须能按区间读取落盘结果，实际：" + read.getError());
            assertTrue(read.getContent().contains("300| line300 MIDDLE_30K"), "区间读取必须命中目标行");
        } finally {
            WorkspaceContext.clear();
        }

        // 落盘目录只读：工作区恰好包含落盘目录时也不允许通过写/改/删工具篡改
        String fileName = Path.of(spilledPath).getFileName().toString();
        String relativeSpill = tempRoot.relativize(Path.of(spilledPath)).toString().replace('\\', '/');
        BusinessException writeError = assertThrows(BusinessException.class,
                () -> fileService.writeFile(tempRoot.toString(), relativeSpill, "tampered"));
        assertTrue(writeError.getMessage().contains("只读"), "拒绝原因必须是只读白名单：" + writeError.getMessage());
        assertEquals(payload.toString(), Files.readString(Path.of(spilledPath)), "落盘内容不能被改写：" + fileName);
    }

    @Test
    void 启动清理只删除超过七天的工具落盘文件() throws Exception {
        Path spillDir = tempRoot.resolve("cleanup-tool-results");
        Files.createDirectories(spillDir);
        Path oldTool = spillDir.resolve("tool-old.txt");
        Path freshTool = spillDir.resolve("tool-fresh.txt");
        Path oldOther = spillDir.resolve("other-old.txt");
        Files.writeString(oldTool, "old");
        Files.writeString(freshTool, "fresh");
        Files.writeString(oldOther, "other");
        long oldTime = System.currentTimeMillis() - 8L * 86_400_000L;
        Files.setLastModifiedTime(oldTool, java.nio.file.attribute.FileTime.fromMillis(oldTime));
        Files.setLastModifiedTime(oldOther, java.nio.file.attribute.FileTime.fromMillis(oldTime));

        int removed = ReActAgentService.cleanupExpiredToolResults(spillDir.toString(), 7);

        assertEquals(1, removed);
        assertFalse(Files.exists(oldTool), "超过 7 天的 tool-*.txt 应被清理");
        assertTrue(Files.exists(freshTool), "未过期的工具结果必须保留");
        assertTrue(Files.exists(oldOther), "非 tool-*.txt 文件不属于清理范围");
    }

    @Test
    void 落盘白名单拒绝越界路径非工具文件名与符号链接跳出() throws Exception {
        Path spillDir = tempRoot.resolve("whitelist-tool-results");
        Files.createDirectories(spillDir);
        Path outside = tempRoot.resolve("secret.txt");
        Files.writeString(outside, "secret");
        Path nonTool = spillDir.resolve("secret.txt");
        Files.writeString(nonTool, "not spill");
        WorkspaceFileService service = newWorkspaceFileService();

        assertThrows(BusinessException.class,
                () -> service.readToolSpillFile(spillDir.toString(), outside.toString(), null, null));
        assertThrows(BusinessException.class,
                () -> service.readToolSpillFile(spillDir.toString(),
                        spillDir.resolve("../secret.txt").toString(), null, null));
        assertThrows(BusinessException.class,
                () -> service.readToolSpillFile(spillDir.toString(), nonTool.toString(), null, null));

        Path link = spillDir.resolve("tool-link.txt");
        assumeTrue(createLink(link, outside), "当前系统不允许创建软链接");
        assertThrows(BusinessException.class,
                () -> service.readToolSpillFile(spillDir.toString(), link.toString(), null, null));

        // 子目录即使文件名合法也不在白名单内
        Path subDir = spillDir.resolve("sub");
        Files.createDirectories(subDir);
        Path nested = subDir.resolve("tool-nested.txt");
        Files.writeString(nested, "nested");
        assertThrows(BusinessException.class,
                () -> service.readToolSpillFile(spillDir.toString(), nested.toString(), null, null));
    }

    @Test
    void 落盘目录祖先不可删除且软链接父目录下新建文件也被拒绝() throws Exception {
        Path spillDir = tempRoot.resolve(".lunargold/tool-results");
        Files.createDirectories(spillDir);
        WorkspaceFileService service = newWorkspaceFileService();
        ReflectionTestUtils.setField(service, "toolSpillDir", spillDir.toString());

        BusinessException ancestorError = assertThrows(BusinessException.class,
                () -> service.deleteEntry(tempRoot.toString(), ".lunargold"));
        assertTrue(ancestorError.getMessage().contains("只读"),
                "递归删除落盘目录祖先必须被拒绝：" + ancestorError.getMessage());

        Path linkParent = tempRoot.resolve("link-to-spill");
        assumeTrue(createLink(linkParent, spillDir), "当前系统不允许创建软链接");
        BusinessException symlinkError = assertThrows(BusinessException.class,
                () -> service.writeFile(tempRoot.toString(), "link-to-spill/tool-new.txt", "tampered"));
        assertTrue(symlinkError.getMessage().contains("只读"),
                "通过软链接父目录在落盘目录内新建文件必须被拒绝：" + symlinkError.getMessage());
    }

    private boolean createLink(Path link, Path target) {
        try {
            Files.createSymbolicLink(link, target);
            return true;
        } catch (Exception | LinkageError e) {
            return false;
        }
    }

    private ReActAgentService newAgent(ScriptedAgentClient client, List<BaseTool> tools, Path spillDir) {
        Project project = new Project();
        project.setId(PROJECT_ID);
        project.setUserId(USER_ID);
        project.setWorkspacePath(tempRoot.toString());
        ProjectService projectService = mock(ProjectService.class);
        when(projectService.resolveProjectId(USER_ID, PROJECT_ID)).thenReturn(PROJECT_ID);
        when(projectService.getOwned(USER_ID, PROJECT_ID)).thenReturn(project);

        AgentRuleRepository ruleRepo = mock(AgentRuleRepository.class);
        when(ruleRepo.findEffectiveRules(USER_ID, PROJECT_ID, SESSION_ID)).thenReturn(List.of());
        CapabilityService capabilities = mock(CapabilityService.class);
        when(capabilities.has(any())).thenReturn(true);
        ToolRegistry registry = new ToolRegistry(mock(ApplicationContext.class),
                new SimpleMeterRegistry(), capabilities);
        tools.forEach(registry::register);

        ReActAgentService agent = new ReActAgentService(client, registry,
                projectService, mock(WorkspaceFileService.class), mock(com.capsule.agentkey.mcp.McpToolBridge.class),
                ruleRepo, mock(com.capsule.agentkey.service.AgentRulesFileService.class),
                new ToolApprovalRegistry(), new ScopeConstraintService(),
                new SessionPermissionTracker(), new PromptCatalog(new MockEnvironment()),
                mock(com.capsule.agentkey.diagnostics.DiagnosticsService.class),
                new VerifyService(new AgentVerifyProperties(), mock(CommandService.class)),
                new RepoMapService(new AgentRepoMapProperties(),
                        new com.capsule.agentkey.service.index.CodeIndexService(
                                new com.capsule.agentkey.service.index.LightweightCodeIndexer())));
        ReflectionTestUtils.setField(agent, "toolSpillDir", spillDir.toString());
        return agent;
    }

    private WorkspaceFileService newWorkspaceFileService() {
        WorkspaceFileService service = new WorkspaceFileService();
        ReflectionTestUtils.setField(service, "maxReadBytes", 102400);
        ReflectionTestUtils.setField(service, "maxWriteBytes", 524288);
        ReflectionTestUtils.setField(service, "maxEditBytes", 16L * 1024 * 1024);
        ReflectionTestUtils.setField(service, "maxSearchResults", 50);
        ReflectionTestUtils.setField(service, "maxScanFiles", 20000);
        ReflectionTestUtils.setField(service, "maxListDepth", 64);
        ReflectionTestUtils.setField(service, "maxSearchMillis", 60000L);
        ReflectionTestUtils.setField(service, "toolSpillDir", tempRoot.resolve("tool-results").toString());
        return service;
    }

    private ReadFileTool newReadFileTool(WorkspaceFileService fileService, Path spillDir) {
        Project project = new Project();
        project.setId(PROJECT_ID);
        project.setUserId(USER_ID);
        project.setWorkspacePath(tempRoot.toString());
        ProjectService projectService = mock(ProjectService.class);
        when(projectService.getOwned(USER_ID, PROJECT_ID)).thenReturn(project);
        ReadFileTool tool = new ReadFileTool(projectService, fileService);
        ReflectionTestUtils.setField(tool, "toolSpillDir", spillDir.toString());
        return tool;
    }

    private static void runAgent(ReActAgentService agent, String turnId) {
        try {
            agent.execute("test-key",
                    new AgentPolicy("scripted", AgentPolicy.Reasoning.STANDARD, AgentPolicy.Permission.FULL),
                    "执行脚本", List.of(), USER_ID, PROJECT_ID, SESSION_ID,
                    turnId, "", "", "", "", new AtomicBoolean(false), new Capture());
        } finally {
            agent.shutdownReadOnlyToolPool();
        }
    }

    private static String lastToolMessage(ScriptedAgentClient client) {
        List<List<ObjectNode>> snapshots = client.messageSnapshots();
        assertTrue(snapshots.size() >= 2, "至少应有工具结果回灌后的第二次模型调用");
        for (int i = snapshots.size() - 1; i >= 0; i--) {
            for (ObjectNode message : snapshots.get(i)) {
                if ("tool".equals(message.path("role").asText())) {
                    return message.path("content").asText();
                }
            }
        }
        throw new AssertionError("未找到 tool 消息");
    }

    private static String extractSpillPath(String message) {
        Matcher matcher = SPILL_PATH.matcher(message);
        return matcher.find() ? matcher.group(1).trim() : null;
    }

    private static JsonNode pathArgs(String absolutePath) {
        ObjectNode args = MAPPER.createObjectNode();
        args.put("path", absolutePath);
        return args;
    }

    private static BaseTool fakeTool(String name, ToolResult result) {
        return new BaseTool() {
            @Override public String getName() { return name; }
            @Override public String getDescription() { return name; }
            @Override public Map<String, Object> getParametersSchema() { return Map.of("type", "object"); }
            @Override public ToolResult execute(JsonNode arguments) { return result; }
        };
    }

    private static final class Capture implements ReActAgentService.StreamCallback {
        final List<String> chunks = new ArrayList<>();
        ReActAgentService.Completion completion;

        @Override public void onThinking(String thought) {}
        @Override public void onToolCall(String toolName, String arguments) {}
        @Override public void onToolResult(String toolName, ToolResult result) {}
        @Override public void onChunk(String chunk) { chunks.add(chunk); }
        @Override public void onContextCompacted(ReActAgentService.ContextCompaction compaction) {}
        @Override public void onPlan(List<PlanStep> steps) {}
        @Override public void onCompletion(ReActAgentService.Completion completion) { this.completion = completion; }
        @Override public void onNoProgress(ReActAgentService.NoProgress noProgress) {}
        @Override public void onComplete() {}
        @Override public void onError(Throwable t) { throw new IllegalStateException(t); }
    }
}
