package com.capsule.agentkey.tool;

import com.capsule.agentkey.config.Capability;
import com.capsule.agentkey.entity.Project;
import com.capsule.agentkey.service.ProjectService;
import com.capsule.agentkey.service.RepoMapService;
import com.fasterxml.jackson.databind.JsonNode;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

import java.util.HashMap;
import java.util.Map;

/** 查看项目结构地图（目录 + 关键符号）；可按子目录聚焦，避免系统提示里的地图被截断后无法深入。 */
@Component
@Slf4j
public class RepoMapTool implements BaseTool {

    private final ProjectService projectService;
    private final RepoMapService repoMapService;

    public RepoMapTool(ProjectService projectService, RepoMapService repoMapService) {
        this.projectService = projectService;
        this.repoMapService = repoMapService;
    }

    @Override
    public String getName() { return "repo_map"; }

    /** 只读，可与连续只读调用并发 */
    @Override
    public boolean readOnly() { return true; }

    @Override
    public Capability requiredCapability() { return Capability.LOCAL_WORKSPACE; }

    @Override
    public String getDescription() {
        return "查看项目结构地图：目录树 + 每个文件的关键符号（类/方法/函数）。" +
                "系统提示里的仓库地图被截断、或只想看某个深层子目录时用它，" +
                "比逐层 list_dir 更快。可选 path 限定子目录，如 'src/main/java/com/x/service'。";
    }

    @Override
    public Map<String, Object> getParametersSchema() {
        Map<String, Object> schema = new HashMap<>();
        schema.put("type", "object");
        Map<String, Object> props = new HashMap<>();

        Map<String, Object> path = new HashMap<>();
        path.put("type", "string");
        path.put("description", "可选，工作区内要聚焦的子目录，如 'src/main/java'；留空表示整个工作区");
        props.put("path", path);

        schema.put("properties", props);
        return schema;
    }

    @Override
    public ToolResult execute(JsonNode arguments) {
        try {
            WorkspaceContext ctx = WorkspaceContext.get();
            if (ctx == null) return ToolResult.fail("工作区上下文丢失");
            Project p = projectService.getOwned(ctx.userId(), ctx.projectId());
            if (p.getWorkspacePath() == null) return ToolResult.fail("项目未绑定工作区");

            String path = arguments.path("path").asText("");
            String map = repoMapService.build(p.getWorkspacePath(), path);
            if (map.isBlank()) {
                String target = path.isBlank() ? "工作区" : "目录「" + path + "」";
                return ToolResult.ok(target + "没有可索引的文件或目录不存在；可用 list_dir 确认路径。");
            }
            String header = path.isBlank() ? "" : "目录：" + path.trim() + "\n";
            return ToolResult.ok(header + map);
        } catch (Exception e) {
            return ToolResult.fail(e.getMessage());
        }
    }
}
