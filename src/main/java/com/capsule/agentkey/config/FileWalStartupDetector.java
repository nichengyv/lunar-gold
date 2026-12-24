package com.capsule.agentkey.config;

import com.capsule.agentkey.entity.Project;
import com.capsule.agentkey.repository.ProjectRepository;
import com.capsule.agentkey.service.FileWriteWalEntry;
import com.capsule.agentkey.service.FileWriteWalService;
import lombok.extern.slf4j.Slf4j;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.stereotype.Component;

import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.List;

/**
 * M3 第三阶段：启动时检测未完成的文件写入 WAL。
 *
 * <p>只检测并记录告警，不静默修改任何用户文件；前端加载后会调用
 * {@code GET /api/file-wal/pending} 提示用户选择回滚 / 继续 / 忽略。</p>
 */
@Component
@Slf4j
public class FileWalStartupDetector implements ApplicationRunner {

    private final ProjectRepository projectRepo;
    private final FileWriteWalService walService;
    private volatile int startupPendingCount;

    /** M3 blob 化：复用启动 WAL 检测流程做一次无引用 blob GC；纯单测可为 null */
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private com.capsule.agentkey.service.FileBlobGcService blobGcService;

    public void setBlobGcService(com.capsule.agentkey.service.FileBlobGcService blobGcService) {
        this.blobGcService = blobGcService;
    }

    public FileWalStartupDetector(ProjectRepository projectRepo, FileWriteWalService walService) {
        this.projectRepo = projectRepo;
        this.walService = walService;
    }

    @Override
    public void run(ApplicationArguments args) {
        try {
            detect();
        } catch (Exception e) {
            log.warn("启动检测未完成 WAL 失败（不阻断启动）: {}", e.getMessage());
        }
    }

    /** 扫描所有项目工作区，返回未完成 WAL 数量 */
    public int detect() {
        int count = 0;
        List<Project> projects = projectRepo.findAll();
        for (Project project : projects) {
            if (project.getWorkspacePath() == null || project.getWorkspacePath().isBlank()) {
                continue;
            }
            Path root = Paths.get(project.getWorkspacePath());
            List<FileWriteWalEntry> pending = walService.listPending(root);
            if (!pending.isEmpty()) {
                count += pending.size();
                log.warn("检测到 {} 条未完成文件写入写前日志 projectId={} workspace={}，等待用户选择回滚/继续/忽略",
                        pending.size(), project.getId(), project.getWorkspacePath());
            }
        }
        startupPendingCount = count;
        if (count > 0) {
            log.warn("启动检测到 {} 条未完成 WAL，不会静默修改用户文件", count);
        }
        if (blobGcService != null) {
            try {
                blobGcService.collectGarbage();
            } catch (Exception e) {
                log.warn("启动 blob GC 失败（不阻断启动）: {}", e.getMessage());
            }
        }
        return count;
    }

    public int getStartupPendingCount() {
        return startupPendingCount;
    }
}
