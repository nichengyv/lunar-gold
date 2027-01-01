package com.capsule.agentkey.tool;

import com.capsule.agentkey.config.Capability;
import com.capsule.agentkey.entity.Project;
import com.capsule.agentkey.service.ProjectService;
import com.capsule.agentkey.service.WorkspaceGitService;
import com.fasterxml.jackson.databind.JsonNode;
import org.springframework.stereotype.Component;

import java.util.HashMap;
import java.util.Map;

/** 查看工作区最近 Git 提交历史（只读，免审批）。 */
@Component
public class GitLogTool implements BaseTool {

    private final ProjectService projectService;
    private final WorkspaceGitService workspaceGitService;

    public GitLogTool(ProjectService projectService, WorkspaceGitService workspaceGitService) {
        this.projectService = projectService;
        this.workspaceGitService = workspaceGitService;
    }

    @Override
    public String getName() { return "git_log"; }

    @Override
    public boolean readOnly() { return true; }

    @Override
    public Capability requiredCapability() { return Capability.GIT; }

    @Override
    public String getDescription() {
        return "查看工作区最近 Git 提交历史（只读）。";
    }

    @Override
    public Map<String, Object> getParametersSchema() {
        Map<String, Object> schema = new HashMap<>();
        schema.put("type", "object");
        Map<String, Object> props = new HashMap<>();

        Map<String, Object> limit = new HashMap<>();
        limit.put("type", "integer");
        limit.put("description", "可选，提交条数 1–30，默认 10");
        props.put("limit", limit);

        Map<String, Object> path = new HashMap<>();
        path.put("type", "string");
        path.put("description", "可选，工作区相对路径；留空查看全部历史");
        props.put("path", path);

        schema.put("properties", props);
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
            JsonNode args = arguments == null ? BaseTool.SCHEMA_MAPPER.nullNode() : arguments;
            int limit = args.path("limit").asInt(10);
            String path = args.path("path").asText("");
            return ToolResult.ok(workspaceGitService.log(project.getWorkspacePath(), path, limit));
        } catch (Exception e) {
            return ToolResult.fail(e.getMessage() == null ? "查看 Git 提交历史失败" : e.getMessage());
        }
    }
}
