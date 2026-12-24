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

    /** 超过该大小不整文件读取/对比，只做流式编辑与片段 diff */
    private static final long SMALL_DIFF_MAX_BYTES = 512 * 1024;

    @Override
    public String getDescription() {
        return "精确替换文件中的一段文本（支持大文件流式编辑，不会把全文读回）。" +
                "oldText 必须在文件中唯一匹配；出现多处相同内容时会拒绝写入并给出行号提示，" +
                "请扩大 oldText 范围使其唯一，或显式设置 replaceAll=true 全部替换。" +
                "如果找不到 oldText 会返回失败——此时请先用 read_file 查看实际内容。" +
                "编辑前后会校验文件 mtime/size/hash：若文件在读取后被外部修改会拒绝写入，请重新 read_file 后再改。" +
                "大范围改动或整文件重写请用 write_file。";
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

        Map<String, Object> expectedHash = new HashMap<>();
        expectedHash.put("type", "string");
        expectedHash.put("description", "可选，期望的文件 SHA-256；与实际不符说明文件被外部修改，将拒绝写入");
        props.put("expectedHash", expectedHash);

        Map<String, Object> expectedMtime = new HashMap<>();
        expectedMtime.put("type", "integer");
        expectedMtime.put("description", "可选，期望的文件修改时间（毫秒时间戳）；与实际不符将拒绝写入");
        props.put("expectedMtime", expectedMtime);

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
            String expectedHash = arguments.hasNonNull("expectedHash")
                    ? arguments.path("expectedHash").asText() : null;
            Long expectedMtime = arguments.hasNonNull("expectedMtime")
                    ? arguments.path("expectedMtime").asLong() : null;

            // 小文件编辑前后各读一次内容用于完整 diff；大文件只做流式编辑与片段 diff，不整文件读回
            Path root = Paths.get(p.getWorkspacePath());
            Path file = workspaceFileService.resolveInWorkspace(root, path);
            String relative = root.relativize(file).toString().replace('\\', '/');
            long fileSize = java.nio.file.Files.isRegularFile(file) ? java.nio.file.Files.size(file) : 0L;
            boolean smallFile = fileSize <= SMALL_DIFF_MAX_BYTES;
            String before = null;
            if (smallFile) {
                try {
                    before = workspaceFileService.readFileForEdit(p.getWorkspacePath(), path);
                } catch (Exception e) {
                    smallFile = false;
                }
            }
            // 工具读取与真正写入之间若被外部改动，用刚才读到的内容哈希兜底拦截
            if ((expectedHash == null || expectedHash.isBlank())
                    && expectedMtime == null && before != null) {
                expectedHash = WorkspaceFileService.sha256Hex(before);
            }

            WorkspaceFileService.EditOutcome outcome =
                    workspaceFileService.editFileDeferred(p.getWorkspacePath(), path, oldText, newText,
                            replaceAll, expectedHash, expectedMtime);

            SimpleDiff.Result diff;
            String after = null;
            if (smallFile) {
                after = workspaceFileService.readFileForEdit(p.getWorkspacePath(), path);
                diff = SimpleDiff.compute(before, after, 400);
            } else {
                // 大文件：仅对本次替换片段生成有界 diff，不把全文保留在内存或消息里
                diff = SimpleDiff.compute(oldText, newText == null ? "" : newText, 200);
            }
            boolean pfcSaveFailed = false;
            if (!diff.text().isEmpty()) {
                WorkspaceContext.recordFileChange(new FileChange(
                        relative, "modify", "edit_file",
                        diff.additions(), diff.deletions(), diff.text()));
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
                        pfc.setDiffText(diff.text());
                        pfc.setAdditions(diff.additions());
                        pfc.setDeletions(diff.deletions());
                        if (workspaceFileService.isBlobStoreEnabled()) {
                            // 新写入 100% 走 blob；不再保存全文或逆补丁
                            pfc.setOldHash(outcome.oldHash());
                            pfc.setNewHash(outcome.newHash());
                            pfc.setOldBlobHash(outcome.oldBlobHash());
                            if (outcome.oldBlobHash() == null) {
                                pfc.setRevertUnsupportedReason(outcome.revertUnsupportedReason() != null
                                        ? outcome.revertUnsupportedReason() : "旧内容快照不可用，不支持撤销");
                            }
                        } else if (smallFile) {
                            // 非 Spring/旧单测装配：保留旧全文记录兼容
                            pfc.setOldContent(before);
                            pfc.setNewContent(after);
                        } else if (outcome.inverseStep() != null) {
                            // 旧单测装配：保留逆补丁记录兼容（生产环境不再写入）
                            pfc.setOldHash(outcome.oldHash());
                            pfc.setNewHash(outcome.newHash());
                            pfc.setInversePatch(FileInversePatch.ofSteps(
                                    java.util.List.of(outcome.inverseStep())).toJson());
                        }
                        pfcRepo.save(pfc);
                    }
                } catch (Exception ex) {
                    // 审查记录落库失败：保留 WAL 为 PENDING，启动时可回滚/继续/忽略，GC 也会保留 blob
                    pfcSaveFailed = true;
                    log.warn("PendingFileChange 落库失败，WAL 保持 PENDING 待恢复 id={}: {}",
                            outcome.walEntryId(), ex.getMessage());
                }
            }
            if (!pfcSaveFailed) {
                workspaceFileService.completeWal(p.getWorkspacePath(), outcome.walEntryId());
            }
            String message = outcome.replaced() == 1 && outcome.occurrences() > 1
                    ? "替换成功：共 " + outcome.occurrences() + " 处相同内容，已替换第一处；"
                    + "如需全部替换请设置 replaceAll=true"
                    : "替换成功：替换了 " + outcome.replaced() + " 处";
            if (!smallFile) {
                message += "（大文件流式编辑，未整文件读回）";
            }
            return ToolResult.ok(message + "（" + path + "）");
        } catch (Exception e) {
            return ToolResult.fail(e.getMessage());
        }
    }
}
