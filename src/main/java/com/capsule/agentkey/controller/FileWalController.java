package com.capsule.agentkey.controller;

import com.capsule.agentkey.config.Capability;
import com.capsule.agentkey.config.RequiresCapability;
import com.capsule.agentkey.entity.Project;
import com.capsule.agentkey.exception.BusinessException;
import com.capsule.agentkey.repository.ProjectRepository;
import com.capsule.agentkey.service.FileWriteWalEntry;
import com.capsule.agentkey.service.FileWriteWalService;
import com.capsule.agentkey.service.ProjectService;
import com.capsule.agentkey.util.CurrentUser;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.List;

/**
 * M3 第三阶段：文件写入 WAL 崩溃恢复 API。
 *
 * <p>仅按当前用户拥有的项目工作区扫描，不信任调用方传入的任意路径；
 * 发现未完成 WAL 时由用户显式选择回滚 / 继续 / 忽略，不静默修改用户文件。</p>
 */
@RestController
@RequestMapping("/api/file-wal")
@RequiresCapability(Capability.LOCAL_WORKSPACE)
public class FileWalController {

    private final ProjectRepository projectRepo;
    private final ProjectService projectService;
    private final FileWriteWalService walService;

    public FileWalController(ProjectRepository projectRepo, ProjectService projectService,
                             FileWriteWalService walService) {
        this.projectRepo = projectRepo;
        this.projectService = projectService;
        this.walService = walService;
    }

    public record PendingWalView(String id, String changeSetId, Long projectId, String workspacePath,
                                 Long sessionId, String turnId, String filePath, String action,
                                 String source, String oldHash, String newHash, boolean existedBefore,
                                 String status, long createdAt, String resolution) {
    }

    /** 当前用户所有项目工作区里未完成的写前日志 */
    @GetMapping("/pending")
    public List<PendingWalView> pending() {
        Long userId = CurrentUser.requireId();
        List<PendingWalView> result = new ArrayList<>();
        for (Project project : projectRepo.findByUserIdOrderByDefaultFlagDescCreateTimeAsc(userId)) {
            if (project.getWorkspacePath() == null || project.getWorkspacePath().isBlank()) {
                continue;
            }
            Path root = Paths.get(project.getWorkspacePath());
            for (FileWriteWalEntry entry : walService.listPending(root)) {
                result.add(new PendingWalView(entry.getId(), entry.getChangeSetId(), project.getId(),
                        project.getWorkspacePath(), entry.getSessionId(), entry.getTurnId(),
                        entry.getFilePath(), entry.getAction(), entry.getSource(), entry.getOldHash(),
                        entry.getNewHash(), entry.isExistedBefore(), entry.getStatus(),
                        entry.getCreatedAt(), entry.getResolution()));
            }
        }
        return result;
    }

    /** 对指定 WAL 执行回滚 / 继续 / 忽略 */
    @PostMapping("/{id}/resolve")
    public FileWriteWalService.ResolveResult resolve(@PathVariable String id,
                                                     @RequestParam Long projectId,
                                                     @RequestParam String action) {
        Long userId = CurrentUser.requireId();
        Project project = projectService.getOwned(userId, projectId);
        if (project.getWorkspacePath() == null || project.getWorkspacePath().isBlank()) {
            throw new BusinessException("该项目尚未绑定工作区");
        }
        Path root = Paths.get(project.getWorkspacePath());
        FileWriteWalEntry entry = walService.find(root, id);
        if (entry == null) {
            return new FileWriteWalService.ResolveResult(false, action, id, null, null,
                    "写前日志不存在或不属于当前工作区");
        }
        return walService.resolve(root, id, action);
    }
}
