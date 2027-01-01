package com.capsule.agentkey.tool;

import com.capsule.agentkey.config.Capability;
import com.capsule.agentkey.entity.Project;
import com.capsule.agentkey.service.ProjectService;
import com.capsule.agentkey.service.WorkspaceGitService;
import com.fasterxml.jackson.databind.JsonNode;
import org.springframework.stereotype.Component;

import java.util.HashMap;
import java.util.Map;

/** 查看工作区 Git 分支与未提交改动状态（只读，免审批）。 */
@Component
public class GitStatusTool implements BaseTool {

    private final ProjectService projectService;
    private final WorkspaceGitService workspaceGitService;

    public GitStatusTool(ProjectService projectService, WorkspaceGitService workspaceGitService) {
        this.projectService = projectService;
        this.workspaceGitService = workspaceGitService;
    }

    @Override
    public String getName() { return "git_status"; }

    @Override
    public boolean readOnly() { return true; }

    @Override
    public Capability requiredCapability() { return Capability.GIT; }

    @Override
    public String getDescription() {
        return "查看工作区 Git 分支与未提交改动状态（只读）。";
    }

    @Override
    public Map<String, Object> getParametersSchema() {
        Map<String, Object> schema = new HashMap<>();
        schema.put("type", "object");
        schema.put("properties", new HashMap<>());
        return schema;
    }

    @Override
    public ToolResult execute(JsonNode arguments) {
        try {
            WorkspaceContext ctx = WorkspaceContext.get();
            if (ctx == null) return ToolResult.fail("工作区上下文丢失");
            Project project = projectService.getOwned(ctx.userId(), ctx.projectId());
            if (project.getWorkspacePath() == null || project.getWorkspacePath().isBlank()) {
                return ToolResult.fail("项目未绑定工作区");
            }
            return ToolResult.ok(workspaceGitService.status(project.getWorkspacePath()));
        } catch (Exception e) {
            return ToolResult.fail(e.getMessage() == null ? "读取 Git 状态失败" : e.getMessage());
        }
    }
}
