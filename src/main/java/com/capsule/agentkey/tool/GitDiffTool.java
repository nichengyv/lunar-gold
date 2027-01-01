package com.capsule.agentkey.tool;

import com.capsule.agentkey.config.Capability;
import com.capsule.agentkey.entity.Project;
import com.capsule.agentkey.service.ProjectService;
import com.capsule.agentkey.service.WorkspaceGitService;
import com.fasterxml.jackson.databind.JsonNode;
import org.springframework.stereotype.Component;

import java.util.HashMap;
import java.util.Map;

/** 查看工作区 Git 改动差异（只读，免审批）。 */
@Component
public class GitDiffTool implements BaseTool {

    private final ProjectService projectService;
    private final WorkspaceGitService workspaceGitService;

    public GitDiffTool(ProjectService projectService, WorkspaceGitService workspaceGitService) {
        this.projectService = projectService;
        this.workspaceGitService = workspaceGitService;
    }

    @Override
    public String getName() { return "git_diff"; }

    @Override
    public boolean readOnly() { return true; }

    @Override
    public Capability requiredCapability() { return Capability.GIT; }

    @Override
    public String getDescription() {
        return "查看工作区 Git 改动差异（只读，可限定单文件或暂存区）。";
    }

    @Override
    public Map<String, Object> getParametersSchema() {
        Map<String, Object> schema = new HashMap<>();
        schema.put("type", "object");
        Map<String, Object> props = new HashMap<>();

        Map<String, Object> path = new HashMap<>();
        path.put("type", "string");
        path.put("description", "可选，工作区相对路径；留空查看全部改动");
        props.put("path", path);

        Map<String, Object> staged = new HashMap<>();
        staged.put("type", "boolean");
        staged.put("description", "可选，是否查看暂存区差异，默认 false");
        props.put("staged", staged);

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
            String path = args.path("path").asText("");
            boolean staged = args.path("staged").asBoolean(false);
            return ToolResult.ok(workspaceGitService.diff(project.getWorkspacePath(), path, staged));
        } catch (Exception e) {
            return ToolResult.fail(e.getMessage() == null ? "查看 Git 差异失败" : e.getMessage());
        }
    }
}
