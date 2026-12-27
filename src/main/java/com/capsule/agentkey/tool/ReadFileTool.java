package com.capsule.agentkey.tool;

import com.capsule.agentkey.config.Capability;
import com.capsule.agentkey.entity.Project;
import com.capsule.agentkey.service.ProjectService;
import com.capsule.agentkey.service.WorkspaceFileService;
import com.fasterxml.jackson.databind.JsonNode;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.util.HashMap;
import java.util.Map;

/** 读取工作区文件内容（文本），大文件会被截断 */
@Component
@Slf4j
public class ReadFileTool implements BaseTool {

    private final ProjectService projectService;
    private final WorkspaceFileService workspaceFileService;

    /** 工具结果落盘目录：与 ReActAgentService 共用配置，仅允许只读回读该目录内 tool-*.txt */
    @Value("${agent.budget.tool-spill-dir:${user.home}/.lunargold/tool-results}")
    private String toolSpillDir = System.getProperty("user.home") + "/.lunargold/tool-results";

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
        return "读取工作区中某个文件的文本内容。查看代码/文本文件优先用本工具，不要用 run_command 跑 python/shell 去打印文件。" +
                "\n\n不传 offset/limit：返回文件全文（超过 100KB 时截断并提示）。" +
                "\n传 offset（起始行，1 开始）/ limit（行数）：只返回请求的行区间，带行号（形如 42| 代码）；" +
                "无论文件大小都会遵守区间，适合查看大文件局部或精确定位某段代码。" +
                "\n\n也可传入工具结果落盘后的绝对路径读取完整输出（仅限工具落盘目录内的 tool-*.txt，只读，支持 offset/limit）。" +
                "\n\n多文件读取请同一轮并行发起多个 read_file 调用，不要每轮只读一个。不支持图片/二进制。";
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
        offset.put("description", "可选，起始行号（从 1 开始）；配合 limit 只读取指定行区间");
        offset.put("minimum", 1);
        props.put("offset", offset);

        Map<String, Object> limit = new HashMap<>();
        limit.put("type", "integer");
        limit.put("description", "可选，最多读取多少行；不填表示从 offset 读到文件末尾");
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
            String content = isToolSpillPath(path)
                    ? workspaceFileService.readToolSpillFile(toolSpillDir, path, offset, limit)
                    : workspaceFileService.readFile(p.getWorkspacePath(), path, offset, limit);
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

    /** 只有落在工具落盘目录内的绝对路径才进入只读白名单；其余路径仍走工作区沙箱 */
    private boolean isToolSpillPath(String path) {
        if (path == null || path.isBlank() || toolSpillDir == null || toolSpillDir.isBlank()) {
            return false;
        }
        try {
            java.nio.file.Path candidate = java.nio.file.Path.of(path);
            if (!candidate.isAbsolute()) return false;
            java.nio.file.Path root = java.nio.file.Path.of(toolSpillDir).toAbsolutePath().normalize();
            return candidate.normalize().startsWith(root);
        } catch (Exception e) {
            return false;
        }
    }
}
