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
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.mockito.ArgumentCaptor;
import org.springframework.test.util.ReflectionTestUtils;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * M3 blob 化：超过 512KB 的大文件经 edit_file 修改后，新写入统一记录旧内容 blob hash 与前后 hash，
 * 不再写全文或逆补丁；审查与撤回统一由 ChangeSetService 处理。
 */
class EditFileToolLargeChangeRecordTest {

    private static final ObjectMapper MAPPER = new ObjectMapper();

    @TempDir
    Path workspace;

    @TempDir
    Path blobRoot;

    @AfterEach
    void clearContext() {
        WorkspaceContext.clear();
    }

    @Test
    void 大文件编辑写入旧内容blob变更记录且可恢复原文() throws Exception {
        Path file = workspace.resolve("large.txt");
        StringBuilder content = new StringBuilder("HEADER\n");
        for (int i = 0; i < 15_000; i++) {
            content.append("line ").append(i).append("：大文件内容填充用于跨越 512KB 阈值\n");
        }
        content.append("OLD-NEEDLE\nTAIL\n");
        Files.writeString(file, content.toString(), StandardCharsets.UTF_8);
        assertTrue(Files.size(file) > 512 * 1024);

        Project project = new Project();
        project.setId(2L);
        project.setUserId(1L);
        project.setWorkspacePath(workspace.toString());
        ProjectService projectService = mock(ProjectService.class);
        when(projectService.getOwned(1L, 2L)).thenReturn(project);

        WorkspaceFileService fileService = new WorkspaceFileService();
        ReflectionTestUtils.setField(fileService, "maxEditBytes", 16L * 1024 * 1024);
        FileBlobStore blobStore = new FileBlobStore(blobRoot);
        fileService.setBlobStore(blobStore);
        FileWriteWalService walService = new FileWriteWalService();
        walService.setBlobStore(blobStore);
        fileService.setWalService(walService);
        PendingFileChangeRepository pfcRepo = mock(PendingFileChangeRepository.class);
        when(pfcRepo.save(any())).thenAnswer(inv -> inv.getArgument(0));

        EditFileTool tool = new EditFileTool(projectService, fileService, pfcRepo);
        WorkspaceContext.set(1L, 2L);
        ObjectNode args = MAPPER.createObjectNode();
        args.put("path", "large.txt");
        args.put("oldText", "OLD-NEEDLE");
        args.put("newText", "NEW-NEEDLE");

        ToolResult result = tool.execute(args);

        assertTrue(result.isSuccess(), result.getError());
        assertTrue(result.getContent().contains("替换成功"));
        ArgumentCaptor<PendingFileChange> captor = ArgumentCaptor.forClass(PendingFileChange.class);
        verify(pfcRepo).save(captor.capture());
        PendingFileChange saved = captor.getValue();
        assertEquals("large.txt", saved.getFilePath());
        assertEquals("modify", saved.getAction());
        assertNull(saved.getOldContent(), "新写入不得把全文塞进变更记录");
        assertNull(saved.getNewContent());
        assertNull(saved.getInversePatch(), "新写入不再写逆补丁");
        assertNotNull(saved.getOldBlobHash());
        assertEquals(saved.getOldBlobHash(), saved.getOldHash());
        assertNotNull(saved.getNewHash());
        assertTrue(saved.getDiffText().contains("NEW-NEEDLE"));
        assertTrue(blobStore.exists(workspace, saved.getOldBlobHash()));

        // blob 快照可恢复原文
        Path temp = blobStore.stageRestore(workspace, saved.getOldBlobHash(), file);
        try {
            assertEquals(saved.getOldHash(), WorkspaceFileService.sha256File(temp));
            assertEquals(content.toString(), Files.readString(temp, StandardCharsets.UTF_8));
        } finally {
            Files.deleteIfExists(temp);
        }
        assertTrue(walService.listPending(workspace).isEmpty());
    }
}
