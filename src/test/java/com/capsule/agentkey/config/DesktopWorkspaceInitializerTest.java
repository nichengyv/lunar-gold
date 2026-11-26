package com.capsule.agentkey.config;

import com.capsule.agentkey.entity.Project;
import com.capsule.agentkey.service.ProjectService;
import com.capsule.agentkey.service.desktop.LocalUserService;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/** P8-01：默认工作区只补空值，不覆盖用户已有绑定。 */
@ExtendWith(MockitoExtension.class)
class DesktopWorkspaceInitializerTest {

    @Mock
    private LocalUserService localUserService;

    @Mock
    private ProjectService projectService;

    @TempDir
    Path tempDir;

    @Test
    void 默认项目未绑定工作区时写入软件数据目录下的workspace() throws Exception {
        Project project = new Project();
        project.setId(7L);
        when(localUserService.localUserId()).thenReturn(1L);
        when(projectService.ensureDefault(1L)).thenReturn(project);

        new DesktopWorkspaceInitializer(localUserService, projectService, tempDir.toString()).run(null);

        Path expected = tempDir.toAbsolutePath().normalize().resolve("workspace");
        assertTrue(Files.isDirectory(expected));
        verify(projectService).setWorkspacePath(1L, 7L, expected.toString());
    }

    @Test
    void 默认项目已有绑定时不覆盖() {
        Project project = new Project();
        project.setId(7L);
        project.setWorkspacePath("C:/existing-workspace");
        when(localUserService.localUserId()).thenReturn(1L);
        when(projectService.ensureDefault(1L)).thenReturn(project);

        new DesktopWorkspaceInitializer(localUserService, projectService, tempDir.toString()).run(null);

        verify(projectService, never()).setWorkspacePath(eq(1L), eq(7L), anyString());
    }
}
