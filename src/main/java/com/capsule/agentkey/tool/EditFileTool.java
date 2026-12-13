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
import java.util.HashMap;
import java.util.Map;

/** 精确编辑：把文件中第一处出现的 oldText 替换为 newText */
@Component
@Slf4j
public class EditFileTool implements BaseTool {

    private final ProjectService projectService;
    private final WorkspaceFileService workspaceFileService;
    private final PendingFileChangeRepository pfcRepo;

    public EditFileTool(ProjectService projectService, WorkspaceFileService workspaceFileService,
                        PendingFileChangeRepository pfcRepo) {
        this.projectService = projectService;
        this.workspaceFileService = workspaceFileService;
        this.pfcRepo = pfcRepo;
    }

    @Override
    public String getName() { return "edit_file"; }

    @Override
    public Capability requiredCapability() { return Capability.LOCAL_WORKSPACE; }

    @Override
    public String getDescription() {
        return "精确替换文件中的一段文本。" +
                "默认只替换第一处匹配；有多处相同内容时可通过 replaceAll=true 全部替换。" +
                "如果原文中找不到 oldText，会返回失败——此时请先用 read_file 查看实际内容。" +
                "适合做小范围修改；大范围改动请用 write_file 整体覆盖。";
    }

    @Override
    public Map<String, Object> getParametersSchema() {
        Map<String, Object> schema = new HashMap<>();
        schema.put("type", "object");
        Map<String, Object> props = new HashMap<>();

        Map<String, Object> path = new HashMap<>();
        path.put("type", "string");
        path.put("description", "相对于工作区根的文件路径");
        props.put("path", path);

        Map<String, Object> oldText = new HashMap<>();
        oldText.put("type", "string");
        oldText.put("description", "要被替换的原文片段，必须与文件中的内容完全一致");
        props.put("oldText", oldText);

        Map<String, Object> newText = new HashMap<>();
        newText.put("type", "string");
        newText.put("description", "替换后的新文本");
        props.put("newText", newText);

        Map<String, Object> replaceAll = new HashMap<>();
        replaceAll.put("type", "boolean");
        replaceAll.put("description", "可选，true 表示替换所有匹配；默认 false 只替换第一处");
        props.put("replaceAll", replaceAll);

        schema.put("properties", props);
        schema.put("required", new String[]{"path", "oldText", "newText"});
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
            String oldText = arguments.path("oldText").asText();
            String newText = arguments.path("newText").asText("");
            boolean replaceAll = arguments.path("replaceAll").asBoolean(false);

            //编辑前后各读一次内容，用于向前端展示这次改了哪几行
            Path root = Paths.get(p.getWorkspacePath());
            Path file = workspaceFileService.resolveInWorkspace(root, path);
            String relative = root.relativize(file).toString().replace('\\', '/');
            // 与编辑链路一致：用完整内容计算 diff，避免大文件对比建立在截断文本上
            String before = workspaceFileService.readFileForEdit(p.getWorkspacePath(), path);

            WorkspaceFileService.EditOutcome outcome =
                    workspaceFileService.editFile(p.getWorkspacePath(), path, oldText, newText, replaceAll);

            String after = workspaceFileService.readFileForEdit(p.getWorkspacePath(), path);
            SimpleDiff.Result diff = SimpleDiff.compute(before, after, 400);
            if (!diff.text().isEmpty()) {
                WorkspaceContext.recordFileChange(new FileChange(
                        relative, "modify", "edit_file",
                        diff.additions(), diff.deletions(), diff.text()));

                // 审查流落库
                try {
                    WorkspaceContext ctxAfter = WorkspaceContext.get();
                    if (ctxAfter != null) {
                        PendingFileChange pfc = new PendingFileChange();
                        pfc.setProjectId(ctxAfter.projectId());
                        pfc.setSessionId(ctxAfter.sessionId());
                        pfc.setTurnId(ctxAfter.turnId());
                        pfc.setUserId(ctxAfter.userId());
                        pfc.setFilePath(relative);
                        pfc.setAction("modify");
                        pfc.setSource("edit_file");
                        pfc.setOldContent(before);
                        pfc.setNewContent(after);
                        pfc.setDiffText(diff.text());
                        pfc.setAdditions(diff.additions());
                        pfc.setDeletions(diff.deletions());
                        pfcRepo.save(pfc);
                    }
                } catch (Exception ex) {
                    log.warn("PendingFileChange 落库失败: {}", ex.getMessage());
                }
            }
            String message = outcome.replaced() == 1 && outcome.occurrences() > 1
                    ? "替换成功：共 " + outcome.occurrences() + " 处相同内容，已替换第一处；"
                    + "如需全部替换请设置 replaceAll=true"
                    : "替换成功：替换了 " + outcome.replaced() + " 处";
            return ToolResult.ok(message + "（" + path + "）");
        } catch (Exception e) {
            return ToolResult.fail(e.getMessage());
        }
    }
}
