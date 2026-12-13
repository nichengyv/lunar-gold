package com.capsule.agentkey.tool;

import com.capsule.agentkey.config.Capability;
import com.capsule.agentkey.entity.PendingFileChange;
import com.capsule.agentkey.entity.Project;
import com.capsule.agentkey.repository.PendingFileChangeRepository;
import com.capsule.agentkey.service.ProjectService;
import com.capsule.agentkey.service.WorkspaceFileService;
import com.capsule.agentkey.util.SimpleDiff;
import com.fasterxml.jackson.databind.JsonNode;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 多文件批量编辑：一次调用修改多个文件，任一处原文找不到则整批不写入。
 * 适合跨文件重构（改类名、改方法签名、批量替换调用点）。
 */
@Component
@Slf4j
public class EditFilesTool implements BaseTool {

    private final ProjectService projectService;
    private final WorkspaceFileService workspaceFileService;
    private final PendingFileChangeRepository pfcRepo;

    public EditFilesTool(ProjectService projectService, WorkspaceFileService workspaceFileService,
                         PendingFileChangeRepository pfcRepo) {
        this.projectService = projectService;
        this.workspaceFileService = workspaceFileService;
        this.pfcRepo = pfcRepo;
    }

    @Override
    public String getName() { return "edit_files"; }

    @Override
    public Capability requiredCapability() { return Capability.LOCAL_WORKSPACE; }

    @Override
    public String getDescription() {
        return "一次修改多个文件（跨文件重构用）。edits 按数组顺序应用，同一文件可以写多条。" +
                "oldText 必须在目标文件中唯一；出现多处时请扩大 oldText 范围，或显式设置 replaceAll=true。" +
                "所有 oldText 必须能在对应文件中找到，否则整批不写入——不会出现改了一半的状态。" +
                "单次最多 12 个文件 / 40 条。小范围单文件修改仍用 edit_file。";
    }

    @Override
    public Map<String, Object> getParametersSchema() {
        Map<String, Object> schema = new HashMap<>();
        schema.put("type", "object");

        Map<String, Object> editProps = new HashMap<>();
        Map<String, Object> path = new HashMap<>();
        path.put("type", "string");
        path.put("description", "相对于工作区根的文件路径");
        editProps.put("path", path);
        Map<String, Object> oldText = new HashMap<>();
        oldText.put("type", "string");
        oldText.put("description", "要被替换的原文片段，必须与文件中的内容完全一致");
        editProps.put("oldText", oldText);
        Map<String, Object> newText = new HashMap<>();
        newText.put("type", "string");
        newText.put("description", "替换后的新文本");
        editProps.put("newText", newText);
        Map<String, Object> replaceAll = new HashMap<>();
        replaceAll.put("type", "boolean");
        replaceAll.put("description", "可选，true 表示替换该文件内所有匹配；默认 false 只替换第一处");
        editProps.put("replaceAll", replaceAll);

        Map<String, Object> editItem = new HashMap<>();
        editItem.put("type", "object");
        editItem.put("properties", editProps);
        editItem.put("required", List.of("path", "oldText", "newText"));

        Map<String, Object> edits = new HashMap<>();
        edits.put("type", "array");
        edits.put("description", "按顺序应用的编辑列表，最多 20 条");
        edits.put("items", editItem);

        Map<String, Object> props = new HashMap<>();
        props.put("edits", edits);
        schema.put("properties", props);
        schema.put("required", new String[]{"edits"});
        return schema;
    }

    @Override
    public ToolResult execute(JsonNode arguments) {
        try {
            WorkspaceContext ctx = WorkspaceContext.get();
            if (ctx == null) return ToolResult.fail("工作区上下文丢失");
            Project p = projectService.getOwned(ctx.userId(), ctx.projectId());
            if (p.getWorkspacePath() == null) return ToolResult.fail("项目未绑定工作区");

            JsonNode array = arguments.path("edits");
            if (!array.isArray() || array.isEmpty()) {
                return ToolResult.fail("edits 不能为空");
            }
            Path root = Paths.get(p.getWorkspacePath());
            List<WorkspaceFileService.BatchEdit> edits = new ArrayList<>();
            Map<String, String> before = new LinkedHashMap<>();
            for (JsonNode item : array) {
                String path = item.path("path").asText();
                String oldText = item.path("oldText").asText();
                String newText = item.path("newText").asText("");
                boolean replaceAll = item.path("replaceAll").asBoolean(false);
                if (path.isBlank()) return ToolResult.fail("edits 中存在空路径");
                if (oldText.isEmpty()) return ToolResult.fail("edits 中存在空的 oldText（" + path + "）");
                String rel = root.relativize(workspaceFileService.resolveInWorkspace(root, path))
                        .toString().replace('\\', '/');
                if (!before.containsKey(rel)) {
                    before.put(rel, workspaceFileService.readFileForEdit(p.getWorkspacePath(), rel));
                }
                edits.add(new WorkspaceFileService.BatchEdit(rel, oldText, newText, replaceAll));
            }

            List<WorkspaceFileService.FileEditOutcome> outcomes =
                    workspaceFileService.editFiles(p.getWorkspacePath(), edits);

            int total = 0;
            List<String> changed = new ArrayList<>();
            for (WorkspaceFileService.FileEditOutcome outcome : outcomes) {
                String rel = outcome.relativePath();
                String oldContent = before.get(rel);
                String newContent = workspaceFileService.readFileForEdit(p.getWorkspacePath(), rel);
                SimpleDiff.Result diff = SimpleDiff.compute(oldContent, newContent, 400);
                if (!diff.text().isEmpty()) {
                    changed.add(rel);
                    WorkspaceContext.recordFileChange(new FileChange(
                            rel, "modify", "edit_files",
                            diff.additions(), diff.deletions(), diff.text()));
                    persistChange(ctx, rel, oldContent, newContent, diff);
                }
                total += outcome.replaced();
            }

            String detail = changed.size() <= 5
                    ? String.join("、", changed)
                    : String.join("、", changed.subList(0, 5)) + " 等 " + changed.size() + " 个文件";
            return ToolResult.ok("批量替换成功：" + changed.size() + " 个文件，共 " + total + " 处（"
                    + detail + "）");
        } catch (Exception e) {
            return ToolResult.fail(e.getMessage());
        }
    }

    private void persistChange(WorkspaceContext ctx, String rel, String before, String after,
                               SimpleDiff.Result diff) {
        try {
            PendingFileChange pfc = new PendingFileChange();
            pfc.setProjectId(ctx.projectId());
            pfc.setSessionId(ctx.sessionId());
            pfc.setTurnId(ctx.turnId());
            pfc.setUserId(ctx.userId());
            pfc.setFilePath(rel);
            pfc.setAction("modify");
            pfc.setSource("edit_files");
            pfc.setOldContent(before);
            pfc.setNewContent(after);
            pfc.setDiffText(diff.text());
            pfc.setAdditions(diff.additions());
            pfc.setDeletions(diff.deletions());
            pfcRepo.save(pfc);
        } catch (Exception ex) {
            log.warn("PendingFileChange 落库失败: {}", ex.getMessage());
        }
    }
}
