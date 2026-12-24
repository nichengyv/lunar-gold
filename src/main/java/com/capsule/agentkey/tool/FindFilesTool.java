package com.capsule.agentkey.tool;

import com.capsule.agentkey.config.Capability;
import com.capsule.agentkey.entity.Project;
import com.capsule.agentkey.service.ProjectService;
import com.capsule.agentkey.service.WorkspaceFileService;
import com.fasterxml.jackson.databind.JsonNode;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

import java.util.HashMap;
import java.util.List;
import java.util.Map;

/** 按 glob 查找文件：知道大概文件名、但不知道路径时先定位。 */
@Component
@Slf4j
public class FindFilesTool implements BaseTool {

    private final ProjectService projectService;
    private final WorkspaceFileService workspaceFileService;

    public FindFilesTool(ProjectService projectService, WorkspaceFileService workspaceFileService) {
        this.projectService = projectService;
        this.workspaceFileService = workspaceFileService;
    }

    @Override
    public String getName() { return "find_files"; }

    /** 只读，可与其他连续只读调用并发 */
    @Override
    public boolean readOnly() { return true; }

    @Override
    public Capability requiredCapability() { return Capability.LOCAL_WORKSPACE; }

    @Override
    public String getDescription() {
        return "按文件名或路径的 glob 查找文件（类似 find）。" +
                "只知道文件名、不确定在哪个目录时优先用这个工具。" +
                "pattern 不含 '/' 时匹配文件名，如 '*.java'、'pom.xml'；" +
                "含 '/' 时匹配工作区相对路径，如 '**/*Service.java'、'src/**/*.ts'。" +
                "会自动跳过 .git、node_modules、target 等依赖/构建目录。";
    }

    @Override
    public Map<String, Object> getParametersSchema() {
        Map<String, Object> schema = new HashMap<>();
        schema.put("type", "object");
        Map<String, Object> props = new HashMap<>();

        Map<String, Object> pattern = new HashMap<>();
        pattern.put("type", "string");
        pattern.put("description", "glob 表达式，如 '*.java'、'pom.xml'、'**/*Service.java'、'src/**/*.ts'");
        props.put("pattern", pattern);

        Map<String, Object> path = new HashMap<>();
        path.put("type", "string");
        path.put("description", "可选，限定在某个工作区子目录内查找，如 'src/main/java'；留空表示整个工作区");
        props.put("path", path);

        Map<String, Object> limit = new HashMap<>();
        limit.put("type", "integer");
        limit.put("description", "可选，最多返回多少个文件，默认 50，最大 200");
        limit.put("minimum", 1);
        limit.put("maximum", 200);
        props.put("limit", limit);

        schema.put("properties", props);
        schema.put("required", new String[]{"pattern"});
        return schema;
    }

    @Override
    public ToolResult execute(JsonNode arguments) {
        try {
            WorkspaceContext ctx = WorkspaceContext.get();
            if (ctx == null) return ToolResult.fail("工作区上下文丢失");
            Project p = projectService.getOwned(ctx.userId(), ctx.projectId());
            if (p.getWorkspacePath() == null) return ToolResult.fail("项目未绑定工作区");
            String pattern = arguments.path("pattern").asText();
            String path = arguments.path("path").asText("");
            int limit = arguments.path("limit").asInt(50);

            WorkspaceFileService.FindFilesOutcome outcome =
                    workspaceFileService.findFilesByGlob(p.getWorkspacePath(), pattern, path, limit);
            List<WorkspaceFileService.FileNode> files = outcome.files();
            String stopReason = outcome.stopReason() == null ? "达到扫描上限" : outcome.stopReason();
            if (files.isEmpty()) {
                if (outcome.truncated()) {
                    return ToolResult.ok("没有找到匹配 " + pattern + " 的文件"
                            + "（truncated=true，已扫描 " + outcome.scannedFiles() + " 个文件后" + stopReason + "，结果不完整；"
                            + "请缩小 path 或调高扫描预算）");
                }
                return ToolResult.ok("没有找到匹配 " + pattern + " 的文件（已扫描 "
                        + outcome.scannedFiles() + " 个文件；可用 list_dir 确认目录）");
            }
            StringBuilder sb = new StringBuilder();
            sb.append("找到 ").append(files.size()).append(" 个文件：\n");
            for (WorkspaceFileService.FileNode file : files) {
                sb.append(file.relativePath()).append('\n');
            }
            if (outcome.truncated()) {
                sb.append("（truncated=true，已扫描 ").append(outcome.scannedFiles())
                        .append(" 个文件后").append(stopReason).append("，结果可能不完整）\n");
            }
            return ToolResult.ok(sb.toString());
        } catch (Exception e) {
            return ToolResult.fail(e.getMessage());
        }
    }
}
