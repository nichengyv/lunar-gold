package com.capsule.agentkey.tool;

import com.capsule.agentkey.entity.Project;
import com.capsule.agentkey.exception.BusinessException;
import com.capsule.agentkey.service.BackgroundCommandService;
import com.capsule.agentkey.service.BackgroundCommandService.LogResult;
import com.capsule.agentkey.service.BackgroundCommandService.TaskView;
import com.capsule.agentkey.service.ProjectService;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.doNothing;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * M2：background_command 工具的动作分发、参数映射、提示与审批风险分类。
 */
class BackgroundCommandToolTest {

    private static final long USER_ID = 1L;
    private static final long PROJECT_ID = 2L;
    private static final ObjectMapper MAPPER = new ObjectMapper();

    @TempDir
    Path workspace;

    private BackgroundCommandService backgroundService;
    private BackgroundCommandTool tool;
    private WorkspaceContext context;

    @BeforeEach
    void setUp() {
        Project project = new Project();
        project.setId(PROJECT_ID);
        project.setUserId(USER_ID);
        project.setWorkspacePath(workspace.toString());
        ProjectService projectService = mock(ProjectService.class);
        when(projectService.getOwned(USER_ID, PROJECT_ID)).thenReturn(project);
        backgroundService = mock(BackgroundCommandService.class);
        tool = new BackgroundCommandTool(projectService, backgroundService);
        context = new WorkspaceContext(USER_ID, PROJECT_ID, new AtomicBoolean());
    }

    @Test
    void startMapsCwdAndReturnsActionableHints() {
        TaskView view = task("bg-1", "RUNNING", true, null, List.of(5173));
        when(backgroundService.start(eq(workspace.toString()), eq("npm run dev"), isNull()))
                .thenReturn(view);

        ToolResult result = execute("{\"action\":\"start\",\"command\":\"npm run dev\",\"cwd\":\".\"}");

        assertThat(result.isSuccess()).isTrue();
        assertThat(result.getContent()).contains("taskId: bg-1", "状态: RUNNING",
                "nextOffset", "action=stop", "监听端口: [5173]");
        assertThat(result.getSideEffectNotice()).contains("后台命令", "action=stop");
        verify(backgroundService).start(workspace.toString(), "npm run dev", null);
    }

    @Test
    void logsPassesOffsetAndReportsIncrementalNextOffset() {
        TaskView running = task("bg-1", "RUNNING", true, null, List.of(5173));
        when(backgroundService.logs("bg-1", workspace.toString(), 12L, null))
                .thenReturn(new LogResult(running, "server ready\n", false, false, 25));

        ToolResult result = execute("{\"action\":\"logs\",\"taskId\":\"bg-1\",\"offset\":12}");

        assertThat(result.isSuccess()).isTrue();
        assertThat(result.getContent()).contains("12 → nextOffset=25", "server ready");
        verify(backgroundService).logs("bg-1", workspace.toString(), 12L, null);
    }

    @Test
    void logsWithoutOffsetShowsNoNewOutputAndTrimNotice() {
        TaskView running = task("bg-1", "RUNNING", true, null, List.of());
        when(backgroundService.logs(eq("bg-1"), eq(workspace.toString()), isNull(), isNull()))
                .thenReturn(new LogResult(running, "", false, false, 0));
        assertThat(execute("{\"action\":\"logs\",\"taskId\":\"bg-1\"}").getContent())
                .contains("暂无新输出");

        when(backgroundService.logs(eq("bg-1"), eq(workspace.toString()), isNull(), isNull()))
                .thenReturn(new LogResult(running, "tail", true, true, 9));
        String content = execute("{\"action\":\"logs\",\"taskId\":\"bg-1\"}").getContent();
        assertThat(content).contains("超出缓冲区", "仅返回末尾", "tail");
    }

    @Test
    void statusListInputStopDispatchToService() {
        TaskView running = task("bg-1", "RUNNING", true, null, List.of(5173));
        when(backgroundService.status("bg-1", workspace.toString())).thenReturn(running);
        assertThat(execute("{\"action\":\"status\",\"taskId\":\"bg-1\"}").getContent())
                .contains("后台任务状态", "累计", "nextOffset=");

        when(backgroundService.list(workspace.toString())).thenReturn(List.of(running));
        assertThat(execute("{\"action\":\"list\"}").getContent())
                .contains("当前工作区后台任务（1 个）", "bg-1", "npm run dev", "端口=[5173]");
        when(backgroundService.list(workspace.toString())).thenReturn(List.of());
        assertThat(execute("{\"action\":\"list\"}").getContent()).contains("没有后台任务");

        when(backgroundService.input("bg-1", workspace.toString(), "y")).thenReturn(running);
        assertThat(execute("{\"action\":\"input\",\"taskId\":\"bg-1\",\"input\":\"y\"}").getContent())
                .contains("写入输入", "1 字符");
        verify(backgroundService).input("bg-1", workspace.toString(), "y");

        TaskView stopped = task("bg-1", "STOPPED", false, 0, List.of());
        when(backgroundService.stop("bg-1", workspace.toString())).thenReturn(stopped);
        when(backgroundService.logs("bg-1", workspace.toString(), null, 2000))
                .thenReturn(new LogResult(stopped, "bye\n", false, false, 4));
        ToolResult stopResult = execute("{\"action\":\"stop\",\"taskId\":\"bg-1\"}");
        assertThat(stopResult.isSuccess()).isTrue();
        assertThat(stopResult.getContent()).contains("已停止并清理", "STOPPED", "bye");
        verify(backgroundService).stop("bg-1", workspace.toString());
    }

    @Test
    void unknownActionAndServiceErrorsReturnFailure() {
        assertThat(execute("{\"action\":\"restart\"}").isSuccess()).isFalse();
        when(backgroundService.logs("bg-9", workspace.toString(), null, null))
                .thenThrow(new BusinessException("缺少 taskId（可用 action=list 查看当前工作区的后台任务）"));
        assertThat(execute("{\"action\":\"logs\",\"taskId\":\"bg-9\"}").getError())
                .contains("缺少 taskId");

        when(backgroundService.status("bg-9", workspace.toString()))
                .thenThrow(new BusinessException("后台任务不存在或不属于当前工作区：bg-9"));
        ToolResult failed = execute("{\"action\":\"status\",\"taskId\":\"bg-9\"}");
        assertThat(failed.isSuccess()).isFalse();
        assertThat(failed.getError()).contains("不存在");
    }

    @Test
    void preflightOnlyValidatesStartAction() {
        doNothing().when(backgroundService).validateStart(workspace.toString(), "npm run dev", null);
        JsonNode start = MAPPER.valueToTree(java.util.Map.of(
                "action", "start", "command", "npm run dev", "cwd", "."));
        assertThat(WorkspaceContext.callIn(context, () -> tool.preflight(start))).isNull();
        verify(backgroundService).validateStart(workspace.toString(), "npm run dev", null);

        doThrow(new BusinessException("命令不在白名单内：rm"))
                .when(backgroundService).validateStart(workspace.toString(), "rm -rf tmp", null);
        JsonNode blocked = MAPPER.valueToTree(java.util.Map.of(
                "action", "start", "command", "rm -rf tmp"));
        assertThat(WorkspaceContext.callIn(context, () -> tool.preflight(blocked))).contains("白名单");

        JsonNode logs = MAPPER.valueToTree(java.util.Map.of("action", "logs", "taskId", "bg-1"));
        assertThat(WorkspaceContext.callIn(context, () -> tool.preflight(logs))).isNull();
        verify(backgroundService).validateStart(workspace.toString(), "npm run dev", null);
        verify(backgroundService).validateStart(workspace.toString(), "rm -rf tmp", null);
    }

    @Test
    void approvalRiskOnlyRequiresExecuteForMutatingActions() {
        assertThat(com.capsule.agentkey.service.ToolApprovalRegistry.riskOf("background_command"))
                .isEqualTo("EXECUTE");
        assertThat(com.capsule.agentkey.service.ToolApprovalRegistry.riskOf(
                "background_command", "{\"action\":\"start\",\"command\":\"npm run dev\"}"))
                .isEqualTo("EXECUTE");
        assertThat(com.capsule.agentkey.service.ToolApprovalRegistry.riskOf(
                "background_command", "{\"action\":\"stop\",\"taskId\":\"bg-1\"}"))
                .isEqualTo("EXECUTE");
        assertThat(com.capsule.agentkey.service.ToolApprovalRegistry.riskOf(
                "background_command", "{\"action\":\"logs\",\"taskId\":\"bg-1\"}")).isNull();
        assertThat(com.capsule.agentkey.service.ToolApprovalRegistry.riskOf(
                "background_command", "{\"action\":\"status\",\"taskId\":\"bg-1\"}")).isNull();
        assertThat(com.capsule.agentkey.service.ToolApprovalRegistry.riskOf(
                "background_command", "{\"action\":\"list\"}")).isNull();
    }

    private ToolResult execute(String json) {
        JsonNode args = MAPPER.valueToTree(readMap(json));
        return WorkspaceContext.callIn(context, () -> tool.execute(args));
    }

    private JsonNode args(String json) {
        return MAPPER.valueToTree(readMap(json));
    }

    private Object readMap(String json) {
        try {
            return MAPPER.readValue(json, Object.class);
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    private TaskView task(String id, String state, boolean running, Integer exitCode, List<Integer> ports) {
        long now = System.currentTimeMillis();
        return new TaskView(id, "npm run dev", "", state, running, exitCode,
                1234L, now - 1500, 1500, ports, 20, 20);
    }
}
