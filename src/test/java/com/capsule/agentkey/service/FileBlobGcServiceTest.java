package com.capsule.agentkey.service;

import com.capsule.agentkey.config.FileWalStartupDetector;
import com.capsule.agentkey.entity.ChatSession;
import com.capsule.agentkey.entity.PendingFileChange;
import com.capsule.agentkey.entity.Project;
import com.capsule.agentkey.repository.ChatMessageRepository;
import com.capsule.agentkey.repository.ChatSessionRepository;
import com.capsule.agentkey.repository.PendingFileChangeRepository;
import com.capsule.agentkey.repository.ProjectRepository;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.test.util.ReflectionTestUtils;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/** M3 blob GC：只保留未过期 PENDING 记录与 pending WAL 引用的旧内容快照 */
class FileBlobGcServiceTest {

    @TempDir
    Path workspace;

    @TempDir
    Path blobRoot;

    @Test
    void 启动检测触发GC清理无引用与过期记录的快照并保留WAL引用() throws Exception {
        FileBlobStore blobStore = new FileBlobStore(blobRoot);
        String liveHash = store(blobStore, "live");
        String expiredHash = store(blobStore, "expired");
        String orphanHash = store(blobStore, "orphan");
        String walHash = store(blobStore, "wal");

        Project project = new Project();
        project.setId(1L);
        project.setWorkspacePath(workspace.toString());

        PendingFileChangeRepository changeRepo = mock(PendingFileChangeRepository.class);
        PendingFileChange live = record(1L, project.getId(), liveHash, "PENDING", LocalDateTime.now());
        PendingFileChange expired = record(2L, project.getId(), expiredHash, "PENDING",
                LocalDateTime.now().minusDays(40));
        PendingFileChange accepted = record(3L, project.getId(), orphanHash, "ACCEPTED", LocalDateTime.now());
        when(changeRepo.findAll()).thenReturn(List.of(live, expired, accepted));

        ProjectRepository projectRepo = mock(ProjectRepository.class);
        when(projectRepo.findById(project.getId())).thenReturn(Optional.of(project));
        when(projectRepo.findAll()).thenReturn(List.of(project));

        FileWriteWalEntry walEntry = new FileWriteWalEntry();
        walEntry.setId("wal-1");
        walEntry.setFilePath("wal.txt");
        walEntry.setOldBlobHash(walHash);
        FileWriteWalService walService = mock(FileWriteWalService.class);
        when(walService.listPending(workspace)).thenReturn(List.of(walEntry));

        FileBlobGcService gc = new FileBlobGcService(blobStore, changeRepo, projectRepo, walService);
        gc.setMaxAgeDays(30);
        gc.setOrphanGraceSeconds(0);

        // 通过启动 WAL 检测器复用启动流程触发 GC
        FileWalStartupDetector detector = new FileWalStartupDetector(projectRepo, walService);
        detector.setBlobGcService(gc);
        detector.detect();

        FileBlobGcService.GcResult result = gc.collectGarbage();
        assertEquals(2, result.kept(), "PENDING 未过期记录与 WAL 引用各保留 1 个");
        assertEquals(0, result.deleted(), "启动检测已清理无引用快照，二次 GC 无需再删");
        assertTrue(blobStore.exists(workspace, liveHash));
        assertTrue(blobStore.exists(workspace, walHash));
        assertFalse(blobStore.exists(workspace, expiredHash), "超 N 天的记录快照应无条件清理");
        assertFalse(blobStore.exists(workspace, orphanHash), "无引用快照应清理");
    }

    @Test
    void 删除会话时触发GC清理无引用快照() throws Exception {
        FileBlobStore blobStore = new FileBlobStore(blobRoot);
        String orphanHash = store(blobStore, "only-orphan");
        FileBlobGcService gc = mock(FileBlobGcService.class);

        ChatService chatService = new ChatService();
        ChatSessionRepository sessionRepo = mock(ChatSessionRepository.class);
        ChatMessageRepository messageRepo = mock(ChatMessageRepository.class);
        ReflectionTestUtils.setField(chatService, "sessionRepo", sessionRepo);
        ReflectionTestUtils.setField(chatService, "messageRepo", messageRepo);
        ReflectionTestUtils.setField(chatService, "blobGcService", gc);
        ChatSession session = new ChatSession();
        session.setId(9L);
        session.setUserId(7L);
        when(sessionRepo.findById(9L)).thenReturn(Optional.of(session));

        chatService.deleteSession(9L, 7L);

        verify(gc).onSessionEnd(9L);
        // 真实 GC 也能清掉该无引用快照
        PendingFileChangeRepository changeRepo = mock(PendingFileChangeRepository.class);
        ProjectRepository projectRepo = mock(ProjectRepository.class);
        when(changeRepo.findAll()).thenReturn(List.of());
        when(projectRepo.findAll()).thenReturn(List.of());
        FileBlobGcService realGc = new FileBlobGcService(blobStore, changeRepo,
                projectRepo, mock(FileWriteWalService.class));
        realGc.setOrphanGraceSeconds(0);
        FileBlobGcService.GcResult result = realGc.collectGarbage();
        assertEquals(0, result.failed());
        assertFalse(Files.exists(blobStore.blobPath(workspace, orphanHash)));
    }

    @Test
    void 新建未引用blob在宽限期内不被并发GC误删且过期后才清理() throws Exception {
        FileBlobStore blobStore = new FileBlobStore(blobRoot);
        String freshHash = store(blobStore, "fresh-in-flight");
        Path freshBlob = blobStore.blobPath(workspace, freshHash);

        PendingFileChangeRepository changeRepo = mock(PendingFileChangeRepository.class);
        when(changeRepo.findAll()).thenReturn(List.of());
        ProjectRepository projectRepo = mock(ProjectRepository.class);
        when(projectRepo.findAll()).thenReturn(List.of());
        FileBlobGcService gc = new FileBlobGcService(blobStore, changeRepo, projectRepo,
                mock(FileWriteWalService.class));
        gc.setOrphanGraceSeconds(600);

        FileBlobGcService.GcResult protectedRun = gc.collectGarbage();
        assertEquals(1, protectedRun.kept(), "刚写入但尚未被 WAL/记录引用的 blob 应在宽限期内保留");
        assertEquals(0, protectedRun.deleted());
        assertTrue(Files.exists(freshBlob));

        // 超过宽限期仍无引用后才删除
        Files.setLastModifiedTime(freshBlob, java.nio.file.attribute.FileTime.fromMillis(
                System.currentTimeMillis() - 601_000L));
        FileBlobGcService.GcResult cleanedRun = gc.collectGarbage();
        assertEquals(1, cleanedRun.deleted());
        assertFalse(Files.exists(freshBlob));
    }

    private String store(FileBlobStore blobStore, String content) throws Exception {
        Path file = Files.createTempFile(workspace, "src-", ".txt");
        Files.writeString(file, content, StandardCharsets.UTF_8);
        return blobStore.store(workspace, file);
    }

    private PendingFileChange record(Long id, Long projectId, String blobHash, String status,
                                     LocalDateTime createTime) {
        PendingFileChange change = new PendingFileChange();
        change.setId(id);
        change.setProjectId(projectId);
        change.setUserId(1L);
        change.setFilePath("file.txt");
        change.setAction("modify");
        change.setSource("edit_file");
        change.setOldBlobHash(blobHash);
        change.setStatus(status);
        change.setCreateTime(createTime);
        return change;
    }
}
