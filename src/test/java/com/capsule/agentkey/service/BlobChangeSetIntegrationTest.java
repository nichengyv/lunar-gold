package com.capsule.agentkey.service;

import com.capsule.agentkey.entity.PendingFileChange;
import com.capsule.agentkey.entity.Project;
import com.capsule.agentkey.repository.AgentRunEventRepository;
import com.capsule.agentkey.repository.AgentRunRepository;
import com.capsule.agentkey.repository.ChatMessageRepository;
import com.capsule.agentkey.repository.PendingFileChangeRepository;
import com.capsule.agentkey.repository.ProjectRepository;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.test.util.ReflectionTestUtils;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * M3 blob 化：新写入统一走旧内容快照 + hash 校验；旧全文/逆补丁记录保持只读兼容；
 * 不支持撤销记录冲突；WAL 回滚优先读 blob；blob 落盘失败时拒绝进入 WAL/写入。
 */
class BlobChangeSetIntegrationTest {

    @TempDir
    Path workspace;

    @TempDir
    Path blobRoot;

    private FileBlobStore blobStore;
    private WorkspaceFileService files;
    private FileWriteWalService wal;
    private PendingFileChangeRepository changeRepo;
    private ProjectRepository projectRepo;
    private ChangeSetService changeSetService;

    @BeforeEach
    void setUp() {
        blobStore = new FileBlobStore(blobRoot);
        files = new WorkspaceFileService();
        files.setBlobStore(blobStore);
        ReflectionTestUtils.setField(files, "maxEditBytes", 16L * 1024 * 1024);
        ReflectionTestUtils.setField(files, "maxWriteBytes", 512 * 1024);
        ReflectionTestUtils.setField(files, "maxReadBytes", 64 * 1024);
        wal = new FileWriteWalService();
        wal.setBlobStore(blobStore);
        wal.setWorkspaceFileService(files);
        files.setWalService(wal);

        changeRepo = mock(PendingFileChangeRepository.class);
        when(changeRepo.save(any())).thenAnswer(inv -> inv.getArgument(0));
        projectRepo = mock(ProjectRepository.class);
        Project project = new Project();
        project.setId(1L);
        project.setUserId(1L);
        project.setWorkspacePath(workspace.toString());
        when(projectRepo.findById(1L)).thenReturn(Optional.of(project));

        changeSetService = new ChangeSetService(changeRepo, mock(AgentRunRepository.class),
                mock(AgentRunEventRepository.class), mock(ChatMessageRepository.class),
                projectRepo, files, new ObjectMapper());
        changeSetService.setBlobStore(blobStore);
    }

    @Test
    void 编辑新写入只存oldBlobHash且可按blob撤回() throws Exception {
        Path file = workspace.resolve("large.txt");
        StringBuilder original = new StringBuilder("HEADER\n");
        for (int i = 0; i < 15_000; i++) {
            original.append("line ").append(i).append("：跨越 512KB 的大文件内容\n");
        }
        original.append("OLD-NEEDLE\nTAIL\n");
        Files.writeString(file, original.toString(), StandardCharsets.UTF_8);

        WorkspaceFileService.EditOutcome outcome =
                files.editFile(workspace.toString(), "large.txt", "OLD-NEEDLE", "NEW-NEEDLE", false);
        assertNotNull(outcome.oldBlobHash());
        assertEquals(outcome.oldHash(), outcome.oldBlobHash());
        assertTrue(blobStore.exists(workspace, outcome.oldBlobHash()));
        assertTrue(Files.readString(file, StandardCharsets.UTF_8).contains("NEW-NEEDLE"));

        PendingFileChange change = new PendingFileChange();
        change.setId(101L);
        change.setProjectId(1L);
        change.setUserId(1L);
        change.setSessionId(5L);
        change.setFilePath("large.txt");
        change.setAction("modify");
        change.setSource("edit_file");
        change.setOldBlobHash(outcome.oldBlobHash());
        change.setOldHash(outcome.oldHash());
        change.setNewHash(outcome.newHash());
        change.setStatus("PENDING");
        when(changeRepo.findById(101L)).thenReturn(Optional.of(change));

        ChangeSetService.RevertResult result = changeSetService.revertSingle(101L, 1L);

        assertTrue(result.ok(), () -> "撤回应成功：" + result.conflicts());
        assertEquals(1, result.count());
        assertEquals("REVERTED", change.getStatus());
        assertEquals(original.toString(), Files.readString(file, StandardCharsets.UTF_8));
    }

    @Test
    void 批量编辑新写入走blob并可逐文件撤回() throws Exception {
        Path a = Files.writeString(workspace.resolve("a.txt"), "A1", StandardCharsets.UTF_8);
        Path b = Files.writeString(workspace.resolve("b.txt"), "B1", StandardCharsets.UTF_8);

        List<WorkspaceFileService.FileEditOutcome> outcomes = files.editFiles(workspace.toString(), List.of(
                new WorkspaceFileService.BatchEdit("a.txt", "A1", "A2", false, null, null),
                new WorkspaceFileService.BatchEdit("b.txt", "B1", "B2", false, null, null)));

        assertEquals(2, outcomes.size());
        for (WorkspaceFileService.FileEditOutcome outcome : outcomes) {
            assertNotNull(outcome.oldBlobHash());
            assertEquals(outcome.oldHash(), outcome.oldBlobHash());
            assertTrue(blobStore.exists(workspace, outcome.oldBlobHash()));
        }
        assertEquals("A2", Files.readString(a, StandardCharsets.UTF_8));
        assertEquals("B2", Files.readString(b, StandardCharsets.UTF_8));

        for (int i = 0; i < outcomes.size(); i++) {
            WorkspaceFileService.FileEditOutcome outcome = outcomes.get(i);
            PendingFileChange change = new PendingFileChange();
            change.setId(601L + i);
            change.setProjectId(1L);
            change.setUserId(1L);
            change.setFilePath(outcome.relativePath());
            change.setAction("modify");
            change.setSource("edit_files");
            change.setOldBlobHash(outcome.oldBlobHash());
            change.setOldHash(outcome.oldHash());
            change.setNewHash(outcome.newHash());
            change.setStatus("PENDING");
            when(changeRepo.findById(change.getId())).thenReturn(Optional.of(change));
            ChangeSetService.RevertResult result = changeSetService.revertSingle(change.getId(), 1L);
            assertTrue(result.ok(), () -> "批量编辑逐文件撤回失败：" + result.conflicts());
        }
        assertEquals("A1", Files.readString(a, StandardCharsets.UTF_8));
        assertEquals("B1", Files.readString(b, StandardCharsets.UTF_8));
    }

    @Test
    void 旧全文记录后接新blob记录可链式撤回() throws Exception {
        Path file = workspace.resolve("mixed.txt");
        Files.writeString(file, "B", StandardCharsets.UTF_8);

        // 新 blob 记录：B -> C（替换后文件为 C）
        WorkspaceFileService.EditOutcome newer =
                files.editFile(workspace.toString(), "mixed.txt", "B", "C", false);
        assertNotNull(newer.oldBlobHash());
        PendingFileChange legacy = new PendingFileChange();
        legacy.setId(201L);
        legacy.setProjectId(1L);
        legacy.setUserId(1L);
        legacy.setSessionId(7L);
        legacy.setFilePath("mixed.txt");
        legacy.setAction("modify");
        legacy.setSource("edit_file");
        legacy.setOldContent("A");
        legacy.setNewContent("B");
        legacy.setStatus("PENDING");
        legacy.setCreateTime(LocalDateTime.now().minusMinutes(1));

        PendingFileChange blob = new PendingFileChange();
        blob.setId(202L);
        blob.setProjectId(1L);
        blob.setUserId(1L);
        blob.setSessionId(7L);
        blob.setFilePath("mixed.txt");
        blob.setAction("modify");
        blob.setSource("edit_file");
        blob.setOldBlobHash(newer.oldBlobHash());
        blob.setOldHash(newer.oldHash());
        blob.setNewHash(newer.newHash());
        blob.setStatus("PENDING");
        blob.setCreateTime(LocalDateTime.now());

        when(changeRepo.findBySessionIdOrderByCreateTimeDescIdDesc(7L)).thenReturn(List.of(blob, legacy));

        ChangeSetService.RevertResult result = changeSetService.revertSession(7L);

        assertTrue(result.ok(), () -> "新旧记录链式撤回应成功：" + result.conflicts());
        assertEquals(2, result.count());
        assertEquals("A", Files.readString(file, StandardCharsets.UTF_8));
        assertEquals("REVERTED", legacy.getStatus());
        assertEquals("REVERTED", blob.getStatus());
    }

    @Test
    void 不支持撤销记录直接冲突且不改文件() throws Exception {
        Path file = workspace.resolve("huge.bin");
        Files.writeString(file, "keep", StandardCharsets.UTF_8);
        PendingFileChange change = new PendingFileChange();
        change.setId(301L);
        change.setProjectId(1L);
        change.setUserId(1L);
        change.setFilePath("huge.bin");
        change.setAction("modify");
        change.setSource("edit_file");
        change.setStatus("PENDING");
        change.setRevertUnsupportedReason("文件超过 256MB，不支持撤销");
        when(changeRepo.findById(301L)).thenReturn(Optional.of(change));

        ChangeSetService.RevertResult result = changeSetService.revertSingle(301L, 1L);

        assertFalse(result.ok());
        assertTrue(result.conflicts().get(0).reason().contains("256MB"));
        assertEquals("PENDING", change.getStatus());
        assertEquals("keep", Files.readString(file, StandardCharsets.UTF_8));
    }

    @Test
    void blob缺失时拒绝撤回且不改文件() throws Exception {
        Path file = workspace.resolve("a.txt");
        String current = "current";
        Files.writeString(file, current, StandardCharsets.UTF_8);
        PendingFileChange change = new PendingFileChange();
        change.setId(401L);
        change.setProjectId(1L);
        change.setUserId(1L);
        change.setFilePath("a.txt");
        change.setAction("modify");
        change.setSource("edit_file");
        change.setOldBlobHash("f".repeat(64));
        change.setOldHash("f".repeat(64));
        change.setNewHash(WorkspaceFileService.sha256Hex(current));
        change.setStatus("PENDING");
        when(changeRepo.findById(401L)).thenReturn(Optional.of(change));

        ChangeSetService.RevertResult result = changeSetService.revertSingle(401L, 1L);

        assertFalse(result.ok());
        assertTrue(result.conflicts().get(0).reason().contains("旧内容快照不存在"));
        assertEquals(current, Files.readString(file, StandardCharsets.UTF_8));
    }

    @Test
    void blob删除与新建记录可撤回() throws Exception {
        Path deleted = workspace.resolve("deleted.txt");
        String oldContent = "deleted content";
        Files.writeString(deleted, oldContent, StandardCharsets.UTF_8);
        String oldHash = blobStore.store(workspace, deleted);
        Files.delete(deleted);

        PendingFileChange deleteChange = new PendingFileChange();
        deleteChange.setId(501L);
        deleteChange.setProjectId(1L);
        deleteChange.setUserId(1L);
        deleteChange.setFilePath("deleted.txt");
        deleteChange.setAction("delete");
        deleteChange.setSource("delete_file");
        deleteChange.setOldBlobHash(oldHash);
        deleteChange.setOldHash(oldHash);
        deleteChange.setStatus("PENDING");
        when(changeRepo.findById(501L)).thenReturn(Optional.of(deleteChange));

        ChangeSetService.RevertResult restored = changeSetService.revertSingle(501L, 1L);
        assertTrue(restored.ok(), () -> "删除撤回失败：" + restored.conflicts());
        assertEquals(oldContent, Files.readString(deleted, StandardCharsets.UTF_8));

        Path created = workspace.resolve("created.txt");
        String newContent = "new file";
        Files.writeString(created, newContent, StandardCharsets.UTF_8);
        PendingFileChange createChange = new PendingFileChange();
        createChange.setId(502L);
        createChange.setProjectId(1L);
        createChange.setUserId(1L);
        createChange.setFilePath("created.txt");
        createChange.setAction("create");
        createChange.setSource("write_file");
        createChange.setNewHash(WorkspaceFileService.sha256Hex(newContent));
        createChange.setStatus("PENDING");
        when(changeRepo.findById(502L)).thenReturn(Optional.of(createChange));

        ChangeSetService.RevertResult deletedNew = changeSetService.revertSingle(502L, 1L);
        assertTrue(deletedNew.ok(), () -> "新建撤回失败：" + deletedNew.conflicts());
        assertFalse(Files.exists(created));
    }

    @Test
    void 延后完成WAL在审查记录落库前保持PENDING并携带oldBlobHash() throws Exception {
        Path single = Files.writeString(workspace.resolve("defer.txt"), "OLD", StandardCharsets.UTF_8);
        WorkspaceFileService.EditOutcome edit =
                files.editFileDeferred(workspace.toString(), "defer.txt", "OLD", "NEW", false,
                        null, null);
        assertNotNull(edit.walEntryId());
        List<FileWriteWalEntry> pendingAfterEdit = wal.listPending(workspace);
        assertEquals(1, pendingAfterEdit.size());
        assertEquals(edit.walEntryId(), pendingAfterEdit.get(0).getId());
        assertEquals(edit.oldBlobHash(), pendingAfterEdit.get(0).getOldBlobHash());
        assertEquals("NEW", Files.readString(single, StandardCharsets.UTF_8));
        files.completeWal(workspace.toString(), edit.walEntryId());
        assertTrue(wal.listPending(workspace).isEmpty());

        Path written = Files.writeString(workspace.resolve("write-defer.txt"), "W1", StandardCharsets.UTF_8);
        WorkspaceFileService.WriteOutcome write =
                files.writeFileTracked(workspace.toString(), "write-defer.txt", "W2");
        assertNotNull(write.walEntryId());
        List<FileWriteWalEntry> pendingAfterWrite = wal.listPending(workspace);
        assertEquals(1, pendingAfterWrite.size());
        assertEquals(write.oldBlobHash(), pendingAfterWrite.get(0).getOldBlobHash());
        assertEquals("W2", Files.readString(written, StandardCharsets.UTF_8));
        files.completeWal(workspace.toString(), write.walEntryId());
        assertTrue(wal.listPending(workspace).isEmpty());

        Path a = Files.writeString(workspace.resolve("batch-a.txt"), "A1", StandardCharsets.UTF_8);
        Path b = Files.writeString(workspace.resolve("batch-b.txt"), "B1", StandardCharsets.UTF_8);
        List<WorkspaceFileService.FileEditOutcome> batch = files.editFilesDeferred(workspace.toString(), List.of(
                new WorkspaceFileService.BatchEdit("batch-a.txt", "A1", "A2", false, null, null),
                new WorkspaceFileService.BatchEdit("batch-b.txt", "B1", "B2", false, null, null)));
        assertEquals(2, wal.listPending(workspace).size(), "审查记录未保存前批量 WAL 必须全部保持 PENDING");
        for (WorkspaceFileService.FileEditOutcome outcome : batch) {
            assertNotNull(outcome.walEntryId());
            files.completeWal(workspace.toString(), outcome.walEntryId());
        }
        assertTrue(wal.listPending(workspace).isEmpty());
        assertEquals("A2", Files.readString(a, StandardCharsets.UTF_8));
        assertEquals("B2", Files.readString(b, StandardCharsets.UTF_8));
    }

    @Test
    void WAL回滚优先从blob恢复旧内容() throws Exception {
        Path file = workspace.resolve("wal.txt");
        String oldContent = "before-wal";
        Files.writeString(file, oldContent, StandardCharsets.UTF_8);
        String oldHash = WorkspaceFileService.sha256File(file);
        String oldBlobHash = blobStore.store(workspace, file);
        String newContent = "after-wal";
        String newHash = WorkspaceFileService.sha256Hex(newContent);

        FileWriteWalEntry entry = wal.begin(workspace, null, file, "wal.txt", "modify", "edit_file",
                null, oldHash, newHash, oldBlobHash);
        assertTrue(Files.isRegularFile(blobStore.blobPath(workspace, oldBlobHash)));
        Files.writeString(file, newContent, StandardCharsets.UTF_8);

        FileWriteWalService.ResolveResult result = wal.resolve(workspace, entry.getId(), "ROLLBACK");

        assertTrue(result.ok(), result.message());
        assertEquals(FileWriteWalEntry.STATUS_ROLLED_BACK, result.status());
        assertEquals(oldContent, Files.readString(file, StandardCharsets.UTF_8));
    }

    @Test
    void blob落盘失败时拒绝写入且不产生WAL() throws Exception {
        FileBlobStore failing = new FileBlobStore(blobRoot) {
            @Override
            public String store(Path workspaceRoot, Path sourceFile) throws IOException {
                throw new IOException("仿真 blob 落盘失败");
            }
        };
        WorkspaceFileService failingFiles = new WorkspaceFileService();
        failingFiles.setBlobStore(failing);
        ReflectionTestUtils.setField(failingFiles, "maxEditBytes", 16L * 1024 * 1024);
        failingFiles.setWalService(wal);
        Path file = workspace.resolve("safe.txt");
        Files.writeString(file, "OLD", StandardCharsets.UTF_8);

        Exception error = assertThrows(Exception.class,
                () -> failingFiles.editFile(workspace.toString(), "safe.txt", "OLD", "NEW", false));

        assertTrue(error.getMessage().contains("保存旧内容快照失败"), error.getMessage());
        assertEquals("OLD", Files.readString(file, StandardCharsets.UTF_8));
        assertTrue(wal.listPending(workspace).isEmpty(), "blob 未落盘前不得写 WAL");
    }
}
