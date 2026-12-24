package com.capsule.agentkey.tool;

import com.capsule.agentkey.entity.PendingFileChange;
import com.capsule.agentkey.entity.Project;
import com.capsule.agentkey.repository.PendingFileChangeRepository;
import com.capsule.agentkey.service.CommandService;
import com.capsule.agentkey.service.FileBlobStore;
import com.capsule.agentkey.service.ProjectService;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.mockito.ArgumentCaptor;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.nullable;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/** M3 blob 化：run_command 产生的可识别文本副作用也走旧内容 blob，不写全文 */
class RunCommandBlobRecordTest {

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
    void 命令副作用记录oldBlobHash与新内容hash() throws Exception {
        Project project = new Project();
        project.setId(2L);
        project.setUserId(1L);
        project.setWorkspacePath(workspace.toString());
        ProjectService projectService = mock(ProjectService.class);
        when(projectService.getOwned(1L, 2L)).thenReturn(project);
        CommandService commandService = mock(CommandService.class);
        when(commandService.run(anyString(), anyString(), nullable(String.class), any(), any()))
                .thenAnswer(inv -> {
                    Files.writeString(workspace.resolve("a.txt"), "B");
                    Files.delete(workspace.resolve("gone.txt"));
                    Files.writeString(workspace.resolve("new.txt"), "created");
                    CommandService.CommandResult r = mock(CommandService.CommandResult.class);
                    when(r.exitCode()).thenReturn(0);
                    when(r.output()).thenReturn("");
                    when(r.durationMs()).thenReturn(1L);
                    return r;
                });
        Files.writeString(workspace.resolve("a.txt"), "A");
        Files.writeString(workspace.resolve("gone.txt"), "G");

        PendingFileChangeRepository changeRepo = mock(PendingFileChangeRepository.class);
        FileBlobStore blobStore = new FileBlobStore(blobRoot);
        RunCommandTool tool = new RunCommandTool(projectService, commandService, changeRepo);
        tool.setBlobStore(blobStore);
        WorkspaceContext.set(1L, 2L);
        WorkspaceContext.get().setSessionId(3L);
        WorkspaceContext.get().setTurnId("turn-blob-cmd");

        var args = MAPPER.createObjectNode();
        args.put("command", "echo ok");
        ToolResult result = tool.execute(args);
        assertTrue(result.isSuccess(), result.getError());

        @SuppressWarnings("unchecked")
        ArgumentCaptor<List<PendingFileChange>> captor = ArgumentCaptor.forClass(List.class);
        verify(changeRepo).saveAll(captor.capture());
        List<PendingFileChange> audits = captor.getValue();
        assertEquals(3, audits.size());
        PendingFileChange modify = audits.stream().filter(c -> "a.txt".equals(c.getFilePath()))
                .findFirst().orElseThrow();
        assertEquals("modify", modify.getAction());
        assertNull(modify.getOldContent());
        assertNull(modify.getNewContent());
        assertNotNull(modify.getOldBlobHash());
        assertEquals(modify.getOldBlobHash(), modify.getOldHash());
        assertEquals(com.capsule.agentkey.service.WorkspaceFileService.sha256Hex("B"), modify.getNewHash());
        assertTrue(blobStore.exists(workspace, modify.getOldBlobHash()));

        PendingFileChange create = audits.stream().filter(c -> "new.txt".equals(c.getFilePath()))
                .findFirst().orElseThrow();
        assertEquals("create", create.getAction());
        assertNull(create.getOldBlobHash());
        assertNull(create.getNewContent());
        assertEquals(com.capsule.agentkey.service.WorkspaceFileService.sha256Hex("created"), create.getNewHash());

        PendingFileChange delete = audits.stream().filter(c -> "gone.txt".equals(c.getFilePath()))
                .findFirst().orElseThrow();
        assertEquals("delete", delete.getAction());
        assertNotNull(delete.getOldBlobHash());
        assertNull(delete.getNewHash());
    }
}
