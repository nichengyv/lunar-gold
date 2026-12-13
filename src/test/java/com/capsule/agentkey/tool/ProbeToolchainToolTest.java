package com.capsule.agentkey.tool;

import com.capsule.agentkey.config.Capability;
import com.capsule.agentkey.entity.Project;
import com.capsule.agentkey.service.CommandService;
import com.capsule.agentkey.service.ProjectService;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Consumer;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class ProbeToolchainToolTest {

    private static final long USER_ID = 1L;
    private static final long PROJECT_ID = 2L;
    private static final ObjectMapper MAPPER = new ObjectMapper();

    @TempDir
    Path workspace;

    private CommandService commandService;
    private ProbeToolchainTool tool;
    private WorkspaceContext context;

    @BeforeEach
    void setUp() {
        Project project = new Project();
        project.setId(PROJECT_ID);
        project.setUserId(USER_ID);
        project.setWorkspacePath(workspace.toString());
        ProjectService projectService = mock(ProjectService.class);
        when(projectService.getOwned(USER_ID, PROJECT_ID)).thenReturn(project);
        commandService = mock(CommandService.class);
        when(commandService.programSearchDirs()).thenReturn(List.of(workspace));
        tool = new ProbeToolchainTool(projectService, commandService,
                new com.capsule.agentkey.service.sandbox.SandboxSettings());
        context = new WorkspaceContext(USER_ID, PROJECT_ID, new AtomicBoolean());
    }

    @Test
    void 只读且名字与能力声明稳定() {
        assertThat(tool.getName()).isEqualTo("probe_toolchain");
        assertThat(tool.readOnly()).isTrue();
        assertThat(tool.requiredCapability()).isEqualTo(Capability.LOCAL_WORKSPACE);
        assertThat(tool.getParametersSchema()).containsKey("properties");
    }

    @Test
    void 定位到程序时给出路径并说明沙箱状态() {
        Path fakeMvn = workspace.resolve("mvn.cmd");
        when(commandService.locateProgram("mvn")).thenReturn(Optional.of(fakeMvn));

        ToolResult result = execute(node -> {
            node.putArray("tools").add("mvn");
            node.put("versions", false);
        });

        assertThat(result.isSuccess()).isTrue();
        assertThat(result.getContent()).contains("工作区: " + workspace);
        assertThat(result.getContent()).contains("mvn  " + fakeMvn);
        // 没注入启动器 = 当前环境只具备进程级防护
        assertThat(result.getContent()).contains("进程级防护");
    }

    @Test
    void 未安装的程序单独列出并给出补救路径() {
        when(commandService.locateProgram("gradle")).thenReturn(Optional.empty());

        ToolResult result = execute(node -> {
            node.putArray("tools").add("gradle");
            node.put("versions", false);
        });

        assertThat(result.isSuccess()).isTrue();
        assertThat(result.getContent()).contains("gradle  未找到");
        assertThat(result.getContent()).contains("extra-path");
    }

    @Test
    void 带路径的非法程序名被忽略并回落到默认集合() {
        when(commandService.locateProgram(anyString())).thenReturn(Optional.empty());

        ToolResult result = execute(node -> {
            node.putArray("tools").add("../evil.exe");
            node.put("versions", false);
        });

        assertThat(result.isSuccess()).isTrue();
        // 回落默认集合后至少会探测 java
        assertThat(result.getContent()).contains("java");
    }

    @Test
    void 默认进程级防护时说明无文件隔离() {
        Project project = new Project();
        project.setId(PROJECT_ID);
        project.setUserId(USER_ID);
        project.setWorkspacePath(workspace.toString());
        ProjectService projectService = mock(ProjectService.class);
        when(projectService.getOwned(USER_ID, PROJECT_ID)).thenReturn(project);
        ProbeToolchainTool jobObjectTool = new ProbeToolchainTool(projectService, commandService,
                new com.capsule.agentkey.service.sandbox.SandboxSettings());

        ToolResult result = WorkspaceContext.callIn(context, () -> jobObjectTool.execute(
                MAPPER.createObjectNode().put("versions", false)));

        assertThat(result.getContent()).contains("进程级防护");
        assertThat(result.getContent()).contains("不做文件隔离");
    }

    private ToolResult execute(Consumer<ObjectNode> customizer) {
        ObjectNode node = MAPPER.createObjectNode();
        customizer.accept(node);
        return WorkspaceContext.callIn(context, () -> tool.execute(node));
    }
}
