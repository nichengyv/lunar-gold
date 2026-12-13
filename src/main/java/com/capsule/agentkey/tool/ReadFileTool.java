package com.capsule.agentkey.tool;

import com.capsule.agentkey.config.Capability;
import com.capsule.agentkey.entity.Project;
import com.capsule.agentkey.service.ProjectService;
import com.capsule.agentkey.service.WorkspaceFileService;
import com.fasterxml.jackson.databind.JsonNode;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

import java.util.HashMap;
import java.util.Map;

/** 读取工作区文件内容（文本），大文件会被截断 */
@Component
@Slf4j
public class ReadFileTool implements BaseTool {

    private final ProjectService projectService;
    private final WorkspaceFileService workspaceFileService;

    public ReadFileTool(ProjectService projectService, WorkspaceFileService workspaceFileService) {
        this.projectService = projectService;
        this.workspaceFileService = workspaceFileService;
    }

    @Override
    public String getName() { return "read_file"; }

    /** P5-08：只读，可与其他连续只读调用并发 */
    @Override
    public boolean readOnly() { return true; }

    @Override
    public Capability requiredCapability() { return Capability.LOCAL_WORKSPACE; }

    @Override
    public String getDescription() {
        return "读取工作区中某个文件的文本内容。" +
                "大文件可用 offset/limit 只读指定行区间，返回内容会带行号，便于精确修改。" +
                "不支持图片/二进制；整文件读取过大时会截断，此时请用 offset/limit 或 search_files 定位。";
    }

    @Override
    public Map<String, Object> getParametersSchema() {
        Map<String, Object> schema = new HashMap<>();
        schema.put("type", "object");
        Map<String, Object> props = new HashMap<>();
        Map<String, Object> path = new HashMap<>();
        path.put("type", "string");
        path.put("description", "相对于工作区根的文件路径，如 'src/main/java/com/example/App.java'");
        props.put("path", path);

        Map<String, Object> offset = new HashMap<>();
        offset.put("type", "integer");
        offset.put("description", "可选，起始行号（从 1 开始）；配合 limit 读取大文件的指定片段");
        offset.put("minimum", 1);
        props.put("offset", offset);

        Map<String, Object> limit = new HashMap<>();
        limit.put("type", "integer");
        limit.put("description", "可选，最多读取多少行；不填表示读到文件末尾");
        limit.put("minimum", 1);
        props.put("limit", limit);

        schema.put("properties", props);
        schema.put("required", new String[]{"path"});
        return schema;
    }

    @Override
    public ToolResult execute(JsonNode arguments) {
        try {
            WorkspaceContext ctx = WorkspaceContext.get();
            if (ctx == null) return ToolResult.fail("工作区上下文丢失");
            Project p = projectService.getOwned(ctx.userId(), ctx.projectId());
            if (p.getWorkspacePath() == null) return ToolResult.fail("项目未绑定工作区");
            String path = arguments.path("path").asText();
            Integer offset = optionalInt(arguments, "offset");
            Integer limit = optionalInt(arguments, "limit");
            String content = workspaceFileService.readFile(p.getWorkspacePath(), path, offset, limit);
            return ToolResult.ok(content);
        } catch (Exception e) {
            return ToolResult.fail(e.getMessage());
        }
    }

    private static Integer optionalInt(JsonNode arguments, String field) {
        JsonNode node = arguments.get(field);
        if (node == null || node.isNull()) return null;
        int value = node.asInt(0);
        return value > 0 ? value : null;
    }
}
