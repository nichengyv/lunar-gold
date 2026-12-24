package com.capsule.agentkey.tool;

import com.capsule.agentkey.entity.PendingFileChange;
import com.capsule.agentkey.entity.Project;
import com.capsule.agentkey.repository.PendingFileChangeRepository;
import com.capsule.agentkey.service.FileBlobStore;
import com.capsule.agentkey.service.FileWriteWalService;
import com.capsule.agentkey.service.ProjectService;
import com.capsule.agentkey.service.WorkspaceFileService;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.mockito.ArgumentCaptor;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.atLeastOnce;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/** M3 blob 化：write_file / delete_file 新写入也统一落旧内容 blob，不写全文 */
class BlobToolRecordTest {

    private static final ObjectMapper MAPPER = new ObjectMapper();

    @TempDir
    Path workspace;

    @TempDir
    Path blobRoot;

    private FileBlobStore blobStore;
    private WorkspaceFileService files;
    private PendingFileChangeRepository pfcRepo;
    private ProjectService projectService;

    @BeforeEach
    void setUp() throws Exception {
        blobStore = new FileBlobStore(blobRoot);
        files = new WorkspaceFileService();
        org.springframework.test.util.ReflectionTestUtils.setField(files, "maxWriteBytes", 512 * 1024);
        org.springframework.test.util.ReflectionTestUtils.setField(files, "maxReadBytes", 64 * 1024);
        files.setBlobStore(blobStore);
        FileWriteWalService wal = new FileWriteWalService();
        wal.setBlobStore(blobStore);
        files.setWalService(wal);

        pfcRepo = mock(PendingFileChangeRepository.class);
        when(pfcRepo.save(any())).thenAnswer(inv -> inv.getArgument(0));
        projectService = mock(ProjectService.class);
        Project project = new Project();
        project.setId(11L);
        project.setUserId(7L);
        project.setWorkspacePath(workspace.toString());
        when(projectService.getOwned(7L, 11L)).thenReturn(project);

        WorkspaceContext.set(7L, 11L);
        WorkspaceContext.get().setSessionId(23L);
        WorkspaceContext.get().setTurnId("turn-blob");
    }

    @AfterEach
    void tearDown() {
        WorkspaceContext.clear();
    }

    @Test
    void write_file修改与新建都写blob模式记录() throws Exception {
        Path file = Files.writeString(workspace.resolve("f.txt"), "old-content", StandardCharsets.UTF_8);
        WriteFileTool tool = new WriteFileTool(projectService, files, pfcRepo);

        ObjectNode modifyArgs = MAPPER.createObjectNode();
        modifyArgs.put("path", "f.txt");
        modifyArgs.put("content", "new-content");
        ToolResult modifyResult = tool.execute(modifyArgs);
        assertTrue(modifyResult.isSuccess(), modifyResult.getError());

        ObjectNode createArgs = MAPPER.createObjectNode();
        createArgs.put("path", "created.txt");
        createArgs.put("content", "created");
        assertTrue(tool.execute(createArgs).isSuccess());

        ArgumentCaptor<PendingFileChange> captor = ArgumentCaptor.forClass(PendingFileChange.class);
        verify(pfcRepo, atLeastOnce()).save(captor.capture());
        PendingFileChange modify = captor.getAllValues().stream()
                .filter(c -> "modify".equals(c.getAction())).findFirst().orElseThrow();
        assertNull(modify.getOldContent(), "blob 模式不存全文");
        assertNull(modify.getNewContent());
        assertNotNull(modify.getOldBlobHash());
        assertEquals(modify.getOldBlobHash(), modify.getOldHash());
        assertEquals(WorkspaceFileService.sha256Hex("new-content"), modify.getNewHash());
        assertTrue(blobStore.exists(workspace, modify.getOldBlobHash()));
        assertEquals("old-content", Files.readString(blobStore.blobPath(workspace, modify.getOldBlobHash()),
                StandardCharsets.UTF_8));

        PendingFileChange create = captor.getAllValues().stream()
                .filter(c -> "create".equals(c.getAction())).findFirst().orElseThrow();
        assertNull(create.getOldBlobHash());
        assertNull(create.getOldContent());
        assertNull(create.getNewContent());
        assertEquals(WorkspaceFileService.sha256Hex("created"), create.getNewHash());
        assertTrue(Files.isRegularFile(file));
    }

    @Test
    void delete_file新写入只存旧内容blob并可恢复快照() throws Exception {
        Path file = Files.writeString(workspace.resolve("del.txt"), "delete-me", StandardCharsets.UTF_8);
        DeleteFileTool tool = new DeleteFileTool(projectService, files, pfcRepo);
        tool.setBlobStore(blobStore);

        ObjectNode args = MAPPER.createObjectNode();
        args.put("path", "del.txt");
        assertTrue(tool.execute(args).isSuccess());
        assertTrue(!Files.exists(file));

        ArgumentCaptor<PendingFileChange> captor = ArgumentCaptor.forClass(PendingFileChange.class);
        verify(pfcRepo).save(captor.capture());
        PendingFileChange save = captor.getValue();
        assertEquals("delete", save.getAction());
        assertNull(save.getOldContent());
        assertNull(save.getNewContent());
        assertNotNull(save.getOldBlobHash());
        assertEquals(save.getOldBlobHash(), save.getOldHash());
        assertTrue(blobStore.exists(workspace, save.getOldBlobHash()));
        assertEquals("delete-me", Files.readString(blobStore.blobPath(workspace, save.getOldBlobHash()),
                StandardCharsets.UTF_8));
    }
}
