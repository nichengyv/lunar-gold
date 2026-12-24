package com.capsule.agentkey.tool;

import com.capsule.agentkey.entity.Project;
import com.capsule.agentkey.repository.PendingFileChangeRepository;
import com.capsule.agentkey.repository.ProjectRepository;
import com.capsule.agentkey.service.FileBlobGcService;
import com.capsule.agentkey.service.FileBlobStore;
import com.capsule.agentkey.service.FileWriteWalEntry;
import com.capsule.agentkey.service.FileWriteWalService;
import com.capsule.agentkey.service.ProjectService;
import com.capsule.agentkey.service.WorkspaceFileService;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.test.util.ReflectionTestUtils;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * 回归：文件已写入但 PendingFileChange 落库失败/进程崩溃时，WAL 必须保持 PENDING，
 * 启动可恢复，并且 GC 不得删除 WAL 引用的旧内容快照。
 */
class ReviewRecordFailureWalWindowTest {

    private static final ObjectMapper MAPPER = new ObjectMapper();

    @TempDir
    Path workspace;

    @TempDir
    Path blobRoot;

    @AfterEach
    void tearDown() {
        WorkspaceContext.clear();
    }

    @Test
    void edit_file审查记录落库失败时保留PENDING_WAL且GC不删blob并可回滚() throws Exception {
        FileBlobStore blobStore = new FileBlobStore(blobRoot);
        WorkspaceFileService files = new WorkspaceFileService();
        ReflectionTestUtils.setField(files, "maxWriteBytes", 512 * 1024);
        ReflectionTestUtils.setField(files, "maxReadBytes", 64 * 1024);
        ReflectionTestUtils.setField(files, "maxEditBytes", 16L * 1024 * 1024);
        files.setBlobStore(blobStore);
        FileWriteWalService wal = new FileWriteWalService();
        wal.setBlobStore(blobStore);
        wal.setWorkspaceFileService(files);
        files.setWalService(wal);

        Project project = new Project();
        project.setId(5L);
        project.setUserId(9L);
        project.setWorkspacePath(workspace.toString());
        ProjectService projectService = mock(ProjectService.class);
        when(projectService.getOwned(9L, 5L)).thenReturn(project);

        PendingFileChangeRepository pfcRepo = mock(PendingFileChangeRepository.class);
        when(pfcRepo.save(any())).thenThrow(new RuntimeException("仿真数据库落库失败"));

        WorkspaceContext.set(9L, 5L);
        WorkspaceContext.get().setSessionId(31L);
        WorkspaceContext.get().setTurnId("turn-window");
        Path file = Files.writeString(workspace.resolve("f.txt"), "before-content", StandardCharsets.UTF_8);

        EditFileTool tool = new EditFileTool(projectService, files, pfcRepo);
        ObjectNode args = MAPPER.createObjectNode();
        args.put("path", "f.txt");
        args.put("oldText", "before-content");
        args.put("newText", "after-content");
        ToolResult result = tool.execute(args);
        assertTrue(result.isSuccess(), result.getError());
        assertEquals("after-content", Files.readString(file, StandardCharsets.UTF_8));

        // 审查记录没写成功：WAL 必须仍是 PENDING，且带 oldBlobHash
        List<FileWriteWalEntry> pending = wal.listPending(workspace);
        assertEquals(1, pending.size(), "审查记录落库失败时 WAL 不得被标记完成");
        FileWriteWalEntry entry = pending.get(0);
        assertTrue(entry.isPending());
        assertTrue(entry.getOldBlobHash() != null && !entry.getOldBlobHash().isBlank());
        assertTrue(blobStore.exists(workspace, entry.getOldBlobHash()));

        // 并发/启动 GC：虽然还没有 PendingFileChange，但 pending WAL 引用必须保留 blob
        PendingFileChangeRepository changeRepo = mock(PendingFileChangeRepository.class);
        when(changeRepo.findAll()).thenReturn(List.of());
        ProjectRepository projectRepo = mock(ProjectRepository.class);
        when(projectRepo.findAll()).thenReturn(List.of(project));
        FileBlobGcService gc = new FileBlobGcService(blobStore, changeRepo, projectRepo, wal);
        gc.setOrphanGraceSeconds(0);
        FileBlobGcService.GcResult gcResult = gc.collectGarbage();
        assertEquals(0, gcResult.deleted());
        assertTrue(blobStore.exists(workspace, entry.getOldBlobHash()));

        // 启动检测能看到这条未完成 WAL，并可回滚到编辑前内容
        assertEquals(1, wal.listPending(workspace).size());
        FileWriteWalService.ResolveResult rollback = wal.resolve(workspace, entry.getId(), "ROLLBACK");
        assertTrue(rollback.ok(), rollback.message());
        assertEquals("before-content", Files.readString(file, StandardCharsets.UTF_8));
        assertTrue(wal.listPending(workspace).isEmpty());
        assertFalse(Files.exists(blobStore.blobPath(workspace, "0".repeat(64))));
    }

    @Test
    void write_file审查记录落库失败时保留PENDING_WAL() throws Exception {
        FileBlobStore blobStore = new FileBlobStore(blobRoot);
        WorkspaceFileService files = new WorkspaceFileService();
        ReflectionTestUtils.setField(files, "maxWriteBytes", 512 * 1024);
        ReflectionTestUtils.setField(files, "maxReadBytes", 64 * 1024);
        files.setBlobStore(blobStore);
        FileWriteWalService wal = new FileWriteWalService();
        wal.setBlobStore(blobStore);
        files.setWalService(wal);

        Project project = new Project();
        project.setId(5L);
        project.setUserId(9L);
        project.setWorkspacePath(workspace.toString());
        ProjectService projectService = mock(ProjectService.class);
        when(projectService.getOwned(9L, 5L)).thenReturn(project);
        PendingFileChangeRepository pfcRepo = mock(PendingFileChangeRepository.class);
        when(pfcRepo.save(any())).thenThrow(new RuntimeException("仿真数据库落库失败"));

        WorkspaceContext.set(9L, 5L);
        WorkspaceContext.get().setSessionId(32L);
        WorkspaceContext.get().setTurnId("turn-window-write");
        Path file = Files.writeString(workspace.resolve("w.txt"), "w-before", StandardCharsets.UTF_8);

        WriteFileTool tool = new WriteFileTool(projectService, files, pfcRepo);
        ObjectNode args = MAPPER.createObjectNode();
        args.put("path", "w.txt");
        args.put("content", "w-after");
        ToolResult result = tool.execute(args);
        assertTrue(result.isSuccess(), result.getError());
        assertEquals("w-after", Files.readString(file, StandardCharsets.UTF_8));

        List<FileWriteWalEntry> pending = wal.listPending(workspace);
        assertEquals(1, pending.size(), "write_file 审查记录失败时 WAL 必须保持 PENDING");
        assertTrue(blobStore.exists(workspace, pending.get(0).getOldBlobHash()));
        FileWriteWalService.ResolveResult rollback = wal.resolve(workspace, pending.get(0).getId(), "ROLLBACK");
        assertTrue(rollback.ok(), rollback.message());
        assertEquals("w-before", Files.readString(file, StandardCharsets.UTF_8));
    }
}
