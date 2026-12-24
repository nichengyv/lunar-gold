package com.capsule.agentkey.tool;

import com.capsule.agentkey.config.Capability;
import com.capsule.agentkey.entity.PendingFileChange;
import com.capsule.agentkey.entity.Project;
import com.capsule.agentkey.repository.PendingFileChangeRepository;
import com.capsule.agentkey.service.FileInversePatch;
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

    /** 超过该大小不整文件读取/对比，只记录片段 diff */
    private static final long SMALL_DIFF_MAX_BYTES = 512 * 1024;

    @Override
    public String getDescription() {
        return "一次修改多个文件（跨文件重构用，支持大文件流式编辑）。edits 按数组顺序应用，同一文件可以写多条。" +
                "oldText 必须在目标文件中唯一；出现多处时请扩大 oldText 范围，或显式设置 replaceAll=true。" +
                "所有 oldText 必须能在对应文件中找到，且编辑前后会校验文件是否被外部修改；" +
                "任一校验或提交失败都会整批回滚，不会出现改了一半的状态。" +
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
        Map<String, Object> expectedHash = new HashMap<>();
        expectedHash.put("type", "string");
        expectedHash.put("description", "可选，期望的目标文件 SHA-256；不符说明文件被外部修改，整批拒绝");
        editProps.put("expectedHash", expectedHash);
        Map<String, Object> expectedMtime = new HashMap<>();
        expectedMtime.put("type", "integer");
        expectedMtime.put("description", "可选，期望的目标文件修改时间（毫秒时间戳）；不符整批拒绝");
        editProps.put("expectedMtime", expectedMtime);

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
            Map<String, Long> fileSizes = new LinkedHashMap<>();
            Map<String, List<String[]>> editSnippets = new LinkedHashMap<>();
            for (JsonNode item : array) {
                String path = item.path("path").asText();
                String oldText = item.path("oldText").asText();
                String newText = item.path("newText").asText("");
                boolean replaceAll = item.path("replaceAll").asBoolean(false);
                String expectedHash = item.hasNonNull("expectedHash")
                        ? item.path("expectedHash").asText() : null;
                Long expectedMtime = item.hasNonNull("expectedMtime")
                        ? item.path("expectedMtime").asLong() : null;
                if (path.isBlank()) return ToolResult.fail("edits 中存在空路径");
                if (oldText.isEmpty()) return ToolResult.fail("edits 中存在空的 oldText（" + path + "）");
                Path file = workspaceFileService.resolveInWorkspace(root, path);
                String rel = root.relativize(file).toString().replace('\\', '/');
                long size = java.nio.file.Files.isRegularFile(file) ? java.nio.file.Files.size(file) : 0L;
                fileSizes.putIfAbsent(rel, size);
                editSnippets.computeIfAbsent(rel, k -> new ArrayList<>()).add(new String[]{oldText, newText});
                if (size <= SMALL_DIFF_MAX_BYTES) {
                    if (!before.containsKey(rel)) {
                        try {
                            before.put(rel, workspaceFileService.readFileForEdit(p.getWorkspacePath(), rel));
                        } catch (Exception e) {
                            before.put(rel, null);
                        }
                    }
                    String beforeContent = before.get(rel);
                    if ((expectedHash == null || expectedHash.isBlank()) && expectedMtime == null
                            && beforeContent != null) {
                        // 以刚才读到的内容哈希兜底检测读取与写入之间的外部改动
                        expectedHash = WorkspaceFileService.sha256Hex(beforeContent);
                    }
                }
                edits.add(new WorkspaceFileService.BatchEdit(rel, oldText, newText, replaceAll,
                        expectedHash, expectedMtime));
            }

            List<WorkspaceFileService.FileEditOutcome> outcomes =
                    workspaceFileService.editFilesDeferred(p.getWorkspacePath(), edits);

            int total = 0;
            List<String> changed = new ArrayList<>();
            for (WorkspaceFileService.FileEditOutcome outcome : outcomes) {
                String rel = outcome.relativePath();
                long size = fileSizes.getOrDefault(rel, 0L);
                boolean smallFile = size <= SMALL_DIFF_MAX_BYTES && before.get(rel) != null;
                SimpleDiff.Result diff;
                boolean blobMode = workspaceFileService.isBlobStoreEnabled();
                boolean pfcSaveFailed = false;
                if (smallFile) {
                    String oldContent = before.get(rel);
                    String newContent = workspaceFileService.readFileForEdit(p.getWorkspacePath(), rel);
                    diff = SimpleDiff.compute(oldContent, newContent, 400);
                    if (!diff.text().isEmpty()) {
                        changed.add(rel);
                        WorkspaceContext.recordFileChange(new FileChange(
                                rel, "modify", "edit_files",
                                diff.additions(), diff.deletions(), diff.text()));
                        pfcSaveFailed = !(blobMode
                                ? persistBlobChange(ctx, rel, outcome, diff)
                                : persistChange(ctx, rel, oldContent, newContent, diff));
                    }
                } else {
                    // 大文件：仅对本次编辑片段生成有界 diff，不整文件读回
                    List<String[]> snippets = editSnippets.getOrDefault(rel, List.of());
                    StringBuilder oldSnippet = new StringBuilder();
                    StringBuilder newSnippet = new StringBuilder();
                    for (int i = 0; i < snippets.size(); i++) {
                        if (i > 0) {
                            oldSnippet.append('\n');
                            newSnippet.append('\n');
                        }
                        oldSnippet.append(snippets.get(i)[0]);
                        newSnippet.append(snippets.get(i)[1]);
                    }
                    diff = SimpleDiff.compute(oldSnippet.toString(), newSnippet.toString(), 200);
                    if (!diff.text().isEmpty()) {
                        changed.add(rel);
                        WorkspaceContext.recordFileChange(new FileChange(
                                rel, "modify", "edit_files",
                                diff.additions(), diff.deletions(), diff.text()));
                        pfcSaveFailed = !(blobMode
                                ? persistBlobChange(ctx, rel, outcome, diff)
                                : persistPatchChange(ctx, rel, outcome, diff));
                    }
                }
                if (pfcSaveFailed) {
                    // 该文件审查记录未落库：保留其 WAL 为 PENDING，启动可恢复且 GC 不删 blob
                    log.warn("批量 PendingFileChange 落库失败，WAL 保持 PENDING 待恢复 id={}, file={}",
                            outcome.walEntryId(), rel);
                } else {
                    workspaceFileService.completeWal(p.getWorkspacePath(), outcome.walEntryId());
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

    /** 新路径：记录旧内容 blob hash 与前后 hash，撤回由 ChangeSetService 统一处理 */
    private boolean persistBlobChange(WorkspaceContext ctx, String rel,
                                      WorkspaceFileService.FileEditOutcome outcome,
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
            pfc.setOldHash(outcome.oldHash());
            pfc.setNewHash(outcome.newHash());
            pfc.setOldBlobHash(outcome.oldBlobHash());
            if (outcome.oldBlobHash() == null) {
                pfc.setRevertUnsupportedReason(outcome.revertUnsupportedReason() != null
                        ? outcome.revertUnsupportedReason() : "旧内容快照不可用，不支持撤销");
            }
            pfc.setDiffText(diff.text());
            pfc.setAdditions(diff.additions());
            pfc.setDeletions(diff.deletions());
            pfcRepo.save(pfc);
            return true;
        } catch (Exception ex) {
            log.warn("批量 PendingFileChange 落库失败: {}", ex.getMessage());
            return false;
        }
    }

    /** 旧路径（仅非 blob 装配兼容）：大文件批量编辑记录逆补丁与前后 hash */
    private boolean persistPatchChange(WorkspaceContext ctx, String rel,
                                       WorkspaceFileService.FileEditOutcome outcome,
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
            pfc.setOldHash(outcome.oldHash());
            pfc.setNewHash(outcome.newHash());
            pfc.setInversePatch(FileInversePatch.ofSteps(outcome.inverseSteps()).toJson());
            pfc.setDiffText(diff.text());
            pfc.setAdditions(diff.additions());
            pfc.setDeletions(diff.deletions());
            pfcRepo.save(pfc);
            return true;
        } catch (Exception ex) {
            log.warn("大文件批量 PendingFileChange 落库失败: {}", ex.getMessage());
            return false;
        }
    }

    private boolean persistChange(WorkspaceContext ctx, String rel, String before, String after,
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
            return true;
        } catch (Exception ex) {
            log.warn("PendingFileChange 落库失败: {}", ex.getMessage());
            return false;
        }
    }
}
