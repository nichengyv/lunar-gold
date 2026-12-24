package com.capsule.agentkey.service;

import com.capsule.agentkey.config.FileWalStartupDetector;
import com.capsule.agentkey.entity.Project;
import com.capsule.agentkey.exception.BusinessException;
import com.capsule.agentkey.repository.ProjectRepository;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * M3 第三阶段：文件写入 WAL 的写前落盘、崩溃模拟检测与回滚/继续/忽略三条恢复路径。
 */
class FileWriteWalServiceTest {

    @TempDir
    Path workspace;

    private FileWriteWalService walService;

    @BeforeEach
    void setUp() {
        walService = new FileWriteWalService();
    }

    @Test
    void 写入前先落WAL写入完成后标记且无备份残留() throws Exception {
        Path file = workspace.resolve("a.txt");
        Files.writeString(file, "OLD", StandardCharsets.UTF_8);
        WorkspaceFileService files = new WorkspaceFileService();
        files.setWalService(walService);

        WorkspaceFileService.EditOutcome outcome =
                files.editFile(workspace.toString(), "a.txt", "OLD", "NEW", false);

        assertEquals("NEW", Files.readString(file));
        assertEquals(WorkspaceFileService.sha256File(file), outcome.newHash());
        assertTrue(walService.listPending(workspace).isEmpty(), "正常完成后不应残留未完成 WAL");
        Path walDir = workspace.resolve(FileWriteWalService.WAL_DIR);
        try (var list = Files.list(walDir)) {
            List<Path> all = list.toList();
            assertTrue(all.stream().anyMatch(p -> p.getFileName().toString().endsWith(".json")),
                    "正常完成也应保留 WAL 审计文件");
            assertTrue(all.stream().noneMatch(p -> p.getFileName().toString().endsWith(".bak")),
                    "完成后应清理旧内容备份");
            assertTrue(all.stream().noneMatch(p -> p.getFileName().toString().endsWith(".tmp")),
                    "不应残留临时文件");
        }
        FileWriteWalEntry completed = walService.find(workspace,
                Files.list(walDir).filter(p -> p.getFileName().toString().endsWith(".json"))
                        .findFirst().orElseThrow().getFileName().toString().replace(".json", ""));
        assertNotNull(completed);
        assertEquals(FileWriteWalEntry.STATUS_COMPLETED, completed.getStatus());
        assertEquals("a.txt", completed.getFilePath());
        assertEquals(outcome.oldHash(), completed.getOldHash());
        assertEquals(outcome.newHash(), completed.getNewHash());
    }

    @Test
    void 批量编辑共享变更集id且完成后全部标记() throws Exception {
        Files.writeString(workspace.resolve("a.txt"), "A1", StandardCharsets.UTF_8);
        Files.writeString(workspace.resolve("b.txt"), "B1", StandardCharsets.UTF_8);
        WorkspaceFileService files = new WorkspaceFileService();
        files.setWalService(walService);

        files.editFiles(workspace.toString(), List.of(
                new WorkspaceFileService.BatchEdit("a.txt", "A1", "A2", false),
                new WorkspaceFileService.BatchEdit("b.txt", "B1", "B2", false)));

        assertTrue(walService.listPending(workspace).isEmpty());
        Path walDir = workspace.resolve(FileWriteWalService.WAL_DIR);
        List<FileWriteWalEntry> entries;
        try (var list = Files.list(walDir)) {
            entries = list.filter(p -> p.getFileName().toString().endsWith(".json"))
                    .map(p -> walService.find(workspace,
                            p.getFileName().toString().replace(".json", ""))).toList();
        }
        assertEquals(2, entries.size());
        assertEquals(1, entries.stream().map(FileWriteWalEntry::getChangeSetId).distinct().count(),
                "同一批多文件编辑应共享 changeSetId");
        assertTrue(entries.stream().allMatch(e -> FileWriteWalEntry.STATUS_COMPLETED.equals(e.getStatus())));
    }

    @Test
    void 写入中崩溃模拟_回滚恢复旧内容并清理备份() throws Exception {
        Path file = workspace.resolve("doc.txt");
        String oldContent = "BEFORE\n".repeat(100);
        String newContent = "AFTER\n".repeat(100);
        Files.writeString(file, oldContent, StandardCharsets.UTF_8);
        String oldHash = WorkspaceFileService.sha256File(file);
        String newHash = WorkspaceFileService.sha256Hex(newContent);

        // 故障注入：WAL 已落盘，随后文件写入完成但进程在标记完成前崩溃
        FileWriteWalEntry entry = walService.begin(workspace, "cs-1", file, "doc.txt", "modify",
                "edit_file", file, oldHash, newHash);
        assertEquals(FileWriteWalEntry.STATUS_PENDING, entry.getStatus());
        assertNotNull(entry.getBackupFile());
        assertTrue(Files.isRegularFile(workspace.resolve(FileWriteWalService.WAL_DIR)
                .resolve(entry.getBackupFile())));
        Files.writeString(file, newContent, StandardCharsets.UTF_8);

        List<FileWriteWalEntry> pending = walService.listPending(workspace);
        assertEquals(1, pending.size());
        assertEquals("doc.txt", pending.get(0).getFilePath());
        assertEquals(oldHash, pending.get(0).getOldHash());
        assertEquals(newHash, pending.get(0).getNewHash());

        FileWriteWalService.ResolveResult result = walService.resolve(workspace, entry.getId(), "ROLLBACK");

        assertTrue(result.ok(), result.message());
        assertEquals("ROLLBACK", result.action());
        assertEquals(FileWriteWalEntry.STATUS_ROLLED_BACK, result.status());
        assertEquals(oldContent, Files.readString(file));
        assertTrue(walService.listPending(workspace).isEmpty());
        assertFalse(Files.exists(workspace.resolve(FileWriteWalService.WAL_DIR)
                .resolve(entry.getBackupFile())), "回滚完成后应删除旧内容备份");
    }

    @Test
    void 写入中崩溃模拟_选择继续保留新内容并标记() throws Exception {
        Path file = workspace.resolve("doc.txt");
        Files.writeString(file, "OLD", StandardCharsets.UTF_8);
        String oldHash = WorkspaceFileService.sha256File(file);
        String newHash = WorkspaceFileService.sha256Hex("NEW");
        FileWriteWalEntry entry = walService.begin(workspace, "cs-2", file, "doc.txt", "modify",
                "edit_file", file, oldHash, newHash);
        Files.writeString(file, "NEW", StandardCharsets.UTF_8);

        FileWriteWalService.ResolveResult result = walService.resolve(workspace, entry.getId(), "CONTINUE");

        assertTrue(result.ok(), result.message());
        assertEquals("CONTINUE", result.action());
        assertEquals(FileWriteWalEntry.STATUS_CONTINUED, result.status());
        assertEquals("NEW", Files.readString(file), "继续必须保留当前文件状态");
        assertTrue(walService.listPending(workspace).isEmpty());
    }

    @Test
    void 写入中崩溃模拟_忽略不修改文件并标记() throws Exception {
        Path file = workspace.resolve("doc.txt");
        Files.writeString(file, "OLD", StandardCharsets.UTF_8);
        String oldHash = WorkspaceFileService.sha256File(file);
        String newHash = WorkspaceFileService.sha256Hex("NEW");
        FileWriteWalEntry entry = walService.begin(workspace, "cs-3", file, "doc.txt", "modify",
                "edit_file", file, oldHash, newHash);
        Files.writeString(file, "NEW", StandardCharsets.UTF_8);

        FileWriteWalService.ResolveResult result = walService.resolve(workspace, entry.getId(), "IGNORE");

        assertTrue(result.ok(), result.message());
        assertEquals("IGNORE", result.action());
        assertEquals(FileWriteWalEntry.STATUS_IGNORED, result.status());
        assertEquals("NEW", Files.readString(file));
        assertTrue(walService.listPending(workspace).isEmpty());
    }

    @Test
    void 崩溃后文件被外部修改时回滚拒绝覆盖且记录保留待用户决定() throws Exception {
        Path file = workspace.resolve("doc.txt");
        Files.writeString(file, "OLD", StandardCharsets.UTF_8);
        String oldHash = WorkspaceFileService.sha256File(file);
        FileWriteWalEntry entry = walService.begin(workspace, "cs-4", file, "doc.txt", "modify",
                "edit_file", file, oldHash, WorkspaceFileService.sha256Hex("NEW"));
        Files.writeString(file, "EXTERNAL", StandardCharsets.UTF_8);

        FileWriteWalService.ResolveResult result = walService.resolve(workspace, entry.getId(), "ROLLBACK");

        assertFalse(result.ok());
        assertTrue(result.message().contains("外部修改"), result.message());
        assertEquals("EXTERNAL", Files.readString(file));
        assertEquals(1, walService.listPending(workspace).size(), "冲突时不能静默丢弃待恢复记录");
    }

    @Test
    void 新建文件与删除操作均可回滚且继续路径不影响磁盘() throws Exception {
        // 新建文件崩溃：回滚删除文件
        Path created = workspace.resolve("new.txt");
        String newHash = WorkspaceFileService.sha256Hex("created");
        FileWriteWalEntry createEntry = walService.begin(workspace, "cs-create", created, "new.txt",
                "create", "write_file", null, null, newHash);
        Files.writeString(created, "created", StandardCharsets.UTF_8);
        FileWriteWalService.ResolveResult createRollback =
                walService.resolve(workspace, createEntry.getId(), "ROLLBACK");
        assertTrue(createRollback.ok(), createRollback.message());
        assertFalse(Files.exists(created));

        // 删除文件崩溃：回滚从备份恢复
        Path deleted = workspace.resolve("gone.txt");
        Files.writeString(deleted, "important", StandardCharsets.UTF_8);
        String oldHash = WorkspaceFileService.sha256File(deleted);
        FileWriteWalEntry deleteEntry = walService.begin(workspace, "cs-delete", deleted, "gone.txt",
                "delete", "delete_entry", deleted, oldHash, null);
        Files.delete(deleted);
        FileWriteWalService.ResolveResult deleteRollback =
                walService.resolve(workspace, deleteEntry.getId(), "ROLLBACK");
        assertTrue(deleteRollback.ok(), deleteRollback.message());
        assertEquals("important", Files.readString(deleted));
    }

    @Test
    void 启动检测发现未完成WAL但不静默修改文件() throws Exception {
        Path file = workspace.resolve("startup.txt");
        Files.writeString(file, "OLD", StandardCharsets.UTF_8);
        String oldHash = WorkspaceFileService.sha256File(file);
        FileWriteWalEntry entry = walService.begin(workspace, "cs-startup", file, "startup.txt",
                "modify", "edit_file", file, oldHash, WorkspaceFileService.sha256Hex("NEW"));
        Files.writeString(file, "NEW", StandardCharsets.UTF_8);

        Project project = new Project();
        project.setId(9L);
        project.setWorkspacePath(workspace.toString());
        ProjectRepository projectRepo = mock(ProjectRepository.class);
        when(projectRepo.findAll()).thenReturn(List.of(project));
        FileWalStartupDetector detector = new FileWalStartupDetector(projectRepo, walService);

        assertEquals(1, detector.detect());
        assertEquals(1, detector.getStartupPendingCount());
        assertEquals("NEW", Files.readString(file), "启动检测只能提示，不能静默修改用户文件");
        assertEquals(1, walService.listPending(workspace).size());
        assertNotNull(walService.find(workspace, entry.getId()));
    }

    @Test
    void 写入失败后中止WAL且不残留备份与临时文件() throws Exception {
        Path file = workspace.resolve("fail.txt");
        Files.writeString(file, "OLD", StandardCharsets.UTF_8);
        WorkspaceFileService failing = new WorkspaceFileService() {
            @Override
            void commit(Path temp, Path target) throws IOException {
                throw new IOException("模拟磁盘失败");
            }
        };
        failing.setWalService(walService);

        assertThrows(BusinessException.class,
                () -> failing.editFile(workspace.toString(), "fail.txt", "OLD", "NEW", false));

        assertEquals("OLD", Files.readString(file));
        assertTrue(walService.listPending(workspace).isEmpty());
        Path walDir = workspace.resolve(FileWriteWalService.WAL_DIR);
        try (var list = Files.list(walDir)) {
            assertTrue(list.noneMatch(p -> p.getFileName().toString().endsWith(".bak")
                    || p.getFileName().toString().endsWith(".tmp")));
        }
    }
}
