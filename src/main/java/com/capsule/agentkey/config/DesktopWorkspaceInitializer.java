package com.capsule.agentkey.config;

import com.capsule.agentkey.entity.Project;
import com.capsule.agentkey.service.ProjectService;
import com.capsule.agentkey.service.desktop.LocalUserService;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.context.annotation.Profile;
import org.springframework.stereotype.Component;

import java.nio.file.Files;
import java.nio.file.Path;

/**
 * 桌面端默认工作区：在软件数据目录下创建 workspace，并在默认项目尚未绑定文件夹时补上。
 *
 * <p>目的：用户不需要先选文件夹就能直接对话；已有绑定绝不覆盖。
 * 目录创建失败只告警，不阻断应用启动。</p>
 */
@Component
@Profile("desktop")
@Slf4j
public class DesktopWorkspaceInitializer implements ApplicationRunner {

    private final LocalUserService localUserService;
    private final ProjectService projectService;
    private final String dataDir;

    public DesktopWorkspaceInitializer(LocalUserService localUserService,
                                       ProjectService projectService,
                                       @Value("${app.desktop.data-dir:${user.home}/.lunargold/desktop}")
                                       String dataDir) {
        this.localUserService = localUserService;
        this.projectService = projectService;
        this.dataDir = dataDir;
    }

    @Override
    public void run(ApplicationArguments args) {
        try {
            Path workspace = Path.of(dataDir).toAbsolutePath().normalize().resolve("workspace");
            Files.createDirectories(workspace);
            Long userId = localUserService.localUserId();
            Project project = projectService.ensureDefault(userId);
            if (project.getWorkspacePath() == null || project.getWorkspacePath().isBlank()) {
                projectService.setWorkspacePath(userId, project.getId(), workspace.toString());
                log.info("默认工作区已就绪 [path={}]", workspace);
            }
        } catch (Exception e) {
            log.warn("默认工作区初始化失败，跳过（不影响使用）: {}", e.getMessage());
        }
    }
}
