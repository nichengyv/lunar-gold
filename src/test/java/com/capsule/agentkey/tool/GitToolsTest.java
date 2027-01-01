package com.capsule.agentkey.tool;

import com.capsule.agentkey.config.Capability;
import com.capsule.agentkey.entity.Project;
import com.capsule.agentkey.exception.BusinessException;
import com.capsule.agentkey.service.ProjectService;
import com.capsule.agentkey.service.ToolApprovalRegistry;
import com.capsule.agentkey.service.WorkspaceGitService;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * B6b：3 个极简只读 Git 工具元数据、正常调用与非 Git 降级测试。
 */
class GitToolsTest {

    private final ObjectMapper mapper = new ObjectMapper();
    private ProjectService projectService;
    private WorkspaceGitService gitService;
    private GitStatusTool statusTool;
    private GitDiffTool diffTool;
    private GitLogTool logTool;

    @BeforeEach
    void setUp() {
        projectService = mock(ProjectService.class);
        gitService = mock(WorkspaceGitService.class);
        Project project = new Project();
        project.setWorkspacePath("D:\\repo");
        when(projectService.getOwned(7L, 11L)).thenReturn(project);
        statusTool = new GitStatusTool(projectService, gitService);
        diffTool = new GitDiffTool(projectService, gitService);
        logTool = new GitLogTool(projectService, gitService);
        WorkspaceContext.set(7L, 11L);
    }

    @AfterEach
    void tearDown() {
        WorkspaceContext.clear();
    }

    @Test
    void 三个工具均为只读GIT能力且描述只有一句话并免审批() {
        BaseTool[] tools = {statusTool, diffTool, logTool};
        String[] names = {"git_status", "git_diff", "git_log"};
        int totalDescriptionChars = 0;
        for (int i = 0; i < tools.length; i++) {
            BaseTool tool = tools[i];
            assertEquals(names[i], tool.getName());
            assertTrue(tool.readOnly());
            assertEquals(Capability.GIT, tool.requiredCapability());
            assertNull(ToolApprovalRegistry.riskOf(tool.getName()));
            String description = tool.getDescription();
            assertFalse(description.contains("\n"));
            assertEquals(1, description.chars().filter(ch -> ch == '。').count(),
                    "工具描述应严格为 1 句话: " + description);
            assertTrue(description.length() <= 40, "描述过长: " + description);
            totalDescriptionChars += description.length();
        }
        // 3 个工具描述合计远小于 250 tokens（按 1 汉字 ≈ 1 token 保守估算）
        assertTrue(totalDescriptionChars < 250);
    }

    @Test
    void 正常调用返回ToolResultOk并透传参数() {
        when(gitService.status("D:\\repo")).thenReturn("## main");
        when(gitService.diff("D:\\repo", "src/A.java", true)).thenReturn("diff --git a/src/A.java b/src/A.java");
        when(gitService.log("D:\\repo", "src/A.java", 5)).thenReturn("abc123 feat: test");

        ToolResult status = statusTool.execute(mapper.createObjectNode());
        ObjectNode diffArgs = mapper.createObjectNode().put("path", "src/A.java").put("staged", true);
        ToolResult diff = diffTool.execute(diffArgs);
        ObjectNode logArgs = mapper.createObjectNode().put("path", "src/A.java").put("limit", 5);
        ToolResult log = logTool.execute(logArgs);

        assertTrue(status.isSuccess());
        assertEquals("## main", status.getContent());
        assertTrue(diff.isSuccess());
        assertTrue(diff.getContent().contains("diff --git"));
        assertTrue(log.isSuccess());
        assertEquals("abc123 feat: test", log.getContent());
        verify(gitService).status("D:\\repo");
        verify(gitService).diff("D:\\repo", "src/A.java", true);
        verify(gitService).log("D:\\repo", "src/A.java", 5);
    }

    @Test
    void log默认limit为10且diff默认非暂存() {
        when(gitService.diff("D:\\repo", "", false)).thenReturn("没有差异");
        when(gitService.log("D:\\repo", "", 10)).thenReturn("暂无提交记录");

        ToolResult diff = diffTool.execute(mapper.createObjectNode());
        ToolResult log = logTool.execute(mapper.createObjectNode());

        assertTrue(diff.isSuccess());
        assertTrue(log.isSuccess());
        verify(gitService).diff("D:\\repo", "", false);
        verify(gitService).log("D:\\repo", "", 10);
    }

    @Test
    void 非Git仓库返回清晰fail而不抛未捕获异常() {
        when(gitService.status(anyString())).thenThrow(new BusinessException("读取 Git 状态失败：fatal: not a git repository"));
        when(gitService.diff(anyString(), anyString(), org.mockito.ArgumentMatchers.anyBoolean()))
                .thenThrow(new BusinessException("查看 Git 差异失败：fatal: not a git repository"));
        when(gitService.log(anyString(), anyString(), org.mockito.ArgumentMatchers.anyInt()))
                .thenThrow(new BusinessException("查看 Git 提交历史失败：fatal: not a git repository"));

        ToolResult status = statusTool.execute(mapper.createObjectNode());
        ToolResult diff = diffTool.execute(mapper.createObjectNode());
        ToolResult log = logTool.execute(mapper.createObjectNode());

        assertFalse(status.isSuccess());
        assertTrue(status.getError().contains("not a git repository"));
        assertFalse(diff.isSuccess());
        assertTrue(diff.getError().contains("not a git repository"));
        assertFalse(log.isSuccess());
        assertTrue(log.getError().contains("not a git repository"));
    }

    @Test
    void 上下文缺失或项目未绑定工作区时返回fail() {
        WorkspaceContext.clear();
        assertFalse(statusTool.execute(mapper.createObjectNode()).isSuccess());

        WorkspaceContext.set(7L, 11L);
        Project project = new Project();
        when(projectService.getOwned(7L, 11L)).thenReturn(project);
        ToolResult result = statusTool.execute(mapper.createObjectNode());
        assertFalse(result.isSuccess());
        assertTrue(result.getError().contains("未绑定工作区"));
    }
}
