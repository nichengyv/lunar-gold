package com.capsule.agentkey.tool;

import com.capsule.agentkey.entity.PendingFileChange;
import com.capsule.agentkey.entity.Project;
import com.capsule.agentkey.repository.PendingFileChangeRepository;
import com.capsule.agentkey.service.CommandService;
import com.capsule.agentkey.service.ProjectService;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.mockito.ArgumentCaptor;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Function;
import java.util.stream.Collectors;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.nullable;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class RunCommandToolTest {

    private static final long USER_ID = 1L;
    private static final long PROJECT_ID = 2L;
    private static final ObjectMapper MAPPER = new ObjectMapper();

    @TempDir
    Path workspace;

    private CommandService commandService;
    private PendingFileChangeRepository changeRepo;
    private RunCommandTool tool;
    private WorkspaceContext context;

    @BeforeEach
    void setUp() {
        Project project = new Project();
        project.setId(PROJECT_ID);
        project.setUserId(USER_ID);
        project.setWorkspacePath(workspace.toString());
        ProjectService projectService = mock(ProjectService.class);
        when(projectService.getOwned(USER_ID, PROJECT_ID)).thenReturn(project);
        commandService = mock(CommandService.class);
        changeRepo = mock(PendingFileChangeRepository.class);
        tool = new RunCommandTool(projectService, commandService, changeRepo);
        context = new WorkspaceContext(USER_ID, PROJECT_ID, new AtomicBoolean());
        context.setSessionId(3L);
        context.setTurnId("turn-command");
    }

    @Test
    void capturesModifyDeleteCreateAndMoveWithRevertContents() throws Exception {
        Files.writeString(workspace.resolve("modify.txt"), "before");
        Files.writeString(workspace.resolve("delete.txt"), "deleted");
        Files.writeString(workspace.resolve("old.txt"), "moved");
        when(commandService.run(anyString(), anyString(), nullable(String.class), any(), any()))
                .thenAnswer(invocation -> {
                    Files.writeString(workspace.resolve("modify.txt"), "after");
                    Files.delete(workspace.resolve("delete.txt"));
                    Files.writeString(workspace.resolve("create.txt"), "created");
                    Files.move(workspace.resolve("old.txt"), workspace.resolve("new.txt"));
                    return result(0);
                });

        ToolResult result = execute();
        List<FileChange> changes = drainChanges();
        List<PendingFileChange> audits = savedChanges();

        assertThat(result.isSuccess()).isTrue();
        assertThat(result.getSideEffectNotice()).contains("网络、数据库、外部服务");
        assertThat(changes).extracting(FileChange::action)
                .contains("modify", "delete", "create");
        assertThat(changes).hasSize(5);
        assertThat(audits).hasSize(5);
        Map<String, PendingFileChange> byPath = audits.stream().collect(Collectors.toMap(
                PendingFileChange::getFilePath, Function.identity()));
        assertThat(byPath.get("modify.txt").getOldContent()).isEqualTo("before");
        assertThat(byPath.get("modify.txt").getNewContent()).isEqualTo("after");
        assertThat(byPath.get("delete.txt").getAction()).isEqualTo("delete");
        assertThat(byPath.get("delete.txt").getOldContent()).isEqualTo("deleted");
        assertThat(byPath.get("create.txt").getOldContent()).isNull();
        assertThat(byPath.get("old.txt").getAction()).isEqualTo("delete");
        assertThat(byPath.get("new.txt").getAction()).isEqualTo("create");
        assertThat(byPath.get("new.txt").getNewContent()).isEqualTo("moved");
        assertThat(audits).allSatisfy(change -> {
            assertThat(change.getSource()).isEqualTo("run_command");
            assertThat(change.getTurnId()).isEqualTo("turn-command");
        });
    }

    @Test
    void failedCommandStillRecordsChangesAndBoundaryNotice() throws Exception {
        Files.writeString(workspace.resolve("a.txt"), "A");
        when(commandService.run(anyString(), anyString(), nullable(String.class), any(), any()))
                .thenAnswer(invocation -> {
                    Files.writeString(workspace.resolve("a.txt"), "B");
                    return result(2);
                });

        ToolResult result = execute();

        assertThat(result.isSuccess()).isFalse();
        assertThat(result.getError()).contains("退出码 2");
        assertThat(result.getSideEffectNotice()).contains("不可撤回");
        assertThat(savedChanges()).singleElement().satisfies(change -> {
            assertThat(change.getOldContent()).isEqualTo("A");
            assertThat(change.getNewContent()).isEqualTo("B");
        });
    }

    @Test
    void fileGrowingBeyondContentLimitIsModifyButNeverRevertible() throws Exception {
        Files.writeString(workspace.resolve("large.bin"), "A");
        when(commandService.run(anyString(), anyString(), nullable(String.class), any(), any()))
                .thenAnswer(invocation -> {
                    Files.write(workspace.resolve("large.bin"), new byte[512 * 1024 + 1]);
                    return result(0);
                });

        ToolResult result = execute();

        assertThat(drainChanges()).singleElement().satisfies(change -> {
            assertThat(change.action()).isEqualTo("modify");
            assertThat(change.path()).isEqualTo("large.bin");
        });
        assertThat(result.getSideEffectNotice()).contains("无法安全快照");
        verify(changeRepo, never()).saveAll(any());
    }

    private ToolResult execute() {
        return WorkspaceContext.callIn(context, () -> tool.execute(
                MAPPER.createObjectNode().put("command", "test-command")));
    }

    private List<FileChange> drainChanges() {
        return WorkspaceContext.callIn(context, WorkspaceContext::drainFileChanges);
    }

    private List<PendingFileChange> savedChanges() {
        @SuppressWarnings({"rawtypes", "unchecked"})
        ArgumentCaptor<Iterable<PendingFileChange>> captor = ArgumentCaptor.forClass((Class) Iterable.class);
        verify(changeRepo).saveAll(captor.capture());
        List<PendingFileChange> result = new ArrayList<>();
        captor.getValue().forEach(result::add);
        return result;
    }

    private CommandService.CommandResult result(int exitCode) {
        return new CommandService.CommandResult(exitCode, "", false, false, false, 1);
    }
}
