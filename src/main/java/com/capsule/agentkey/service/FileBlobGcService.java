package com.capsule.agentkey.service;

import com.capsule.agentkey.entity.PendingFileChange;
import com.capsule.agentkey.entity.Project;
import com.capsule.agentkey.repository.PendingFileChangeRepository;
import com.capsule.agentkey.repository.ProjectRepository;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import java.nio.file.Path;
import java.nio.file.Paths;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * M3 blob 化：旧内容快照 GC。
 *
 * <p>存活集合 = 未过期且仍待审查（PENDING）的 PendingFileChange.oldBlobHash
 * + 尚未完成 WAL 记录里的 oldBlobHash。其余无引用 blob 一律删除；
 * 记录超过 N 天视为过期，其残留 blob 即使变更行仍在也会被无条件清理。</p>
 */
@Service
@Slf4j
public class FileBlobGcService {

    private final FileBlobStore blobStore;
    private final PendingFileChangeRepository changeRepo;
    private final ProjectRepository projectRepo;
    private final FileWriteWalService walService;

    /** 记录/快照过期天数：超过后视为未引用，启动与会话结束时无条件清理 */
    @Value("${agent.blob.gc-max-age-days:30}")
    private long maxAgeDays = 30;

    /**
     * 新建无引用 blob 的宽限期（秒）：blob 先落盘、后写 WAL/变更记录之间存在毫秒级窗口，
     * 多会话并发 GC 时不能仅因“此刻未引用”就删掉刚写入的快照。
     */
    @Value("${agent.blob.gc-orphan-grace-seconds:600}")
    private long orphanGraceSeconds = 600;

    public FileBlobGcService(FileBlobStore blobStore,
                             PendingFileChangeRepository changeRepo,
                             ProjectRepository projectRepo,
                             FileWriteWalService walService) {
        this.blobStore = blobStore;
        this.changeRepo = changeRepo;
        this.projectRepo = projectRepo;
        this.walService = walService;
    }

    public void setMaxAgeDays(long maxAgeDays) {
        this.maxAgeDays = maxAgeDays;
    }

    public void setOrphanGraceSeconds(long orphanGraceSeconds) {
        this.orphanGraceSeconds = Math.max(0, orphanGraceSeconds);
    }

    public GcResult collectGarbage() {
        long now = System.currentTimeMillis();
        long cutoff = now - Math.max(1, maxAgeDays) * 24L * 60L * 60L * 1000L;
        Set<String> live = new HashSet<>();
        Map<Long, String> workspaceKeyCache = new HashMap<>();
        try {
            for (PendingFileChange change : changeRepo.findAll()) {
                String hash = change.getOldBlobHash();
                if (hash == null || hash.isBlank()) {
                    continue;
                }
                if (!"PENDING".equals(change.getStatus())) {
                    continue;
                }
                if (isExpired(change.getCreateTime(), cutoff)) {
                    continue;
                }
                String workspaceKey = workspaceKeyForProject(change.getProjectId(), workspaceKeyCache);
                if (workspaceKey != null) {
                    live.add(referenceKey(workspaceKey, hash));
                }
            }
        } catch (Exception e) {
            log.warn("GC 扫描 PendingFileChange 失败，本次跳过 blob 清理: {}", e.getMessage());
            return new GcResult(0, 0, 0, 0);
        }
        try {
            List<Project> projects = projectRepo.findAll();
            for (Project project : projects) {
                if (project.getWorkspacePath() == null || project.getWorkspacePath().isBlank()) {
                    continue;
                }
                Path root = Paths.get(project.getWorkspacePath());
                String workspaceKey = blobStore.workspaceKey(root);
                if (walService == null) {
                    continue;
                }
                try {
                    for (FileWriteWalEntry entry : walService.listPending(root)) {
                        if (entry.getOldBlobHash() != null && !entry.getOldBlobHash().isBlank()) {
                            live.add(referenceKey(workspaceKey, entry.getOldBlobHash()));
                        }
                    }
                } catch (Exception e) {
                    log.debug("GC 读取 pending WAL 失败 workspace={}: {}", project.getWorkspacePath(), e.getMessage());
                }
            }
        } catch (Exception e) {
            log.warn("GC 扫描项目工作区失败（继续按变更记录清理）: {}", e.getMessage());
        }

        int scanned = 0;
        int kept = 0;
        int deleted = 0;
        int failed = 0;
        long graceMillis = orphanGraceSeconds * 1000L;
        for (FileBlobStore.BlobRef blob : blobStore.listAllBlobs()) {
            scanned++;
            if (live.contains(referenceKey(blob.workspaceKey(), blob.hash()))) {
                kept++;
                continue;
            }
            // 刚写入但尚未被 WAL/变更记录引用的快照给宽限期，避免并发 GC 误删 in-flight blob
            if (graceMillis > 0 && now - blob.lastModified() < graceMillis) {
                kept++;
                continue;
            }
            if (blobStore.deleteBlob(blob)) {
                deleted++;
            } else {
                failed++;
            }
        }
        if (deleted > 0 || failed > 0) {
            log.info("blob GC 完成：扫描 {}，保留 {}，删除无引用 {}，失败 {}", scanned, kept, deleted, failed);
        }
        return new GcResult(scanned, kept, deleted, failed);
    }

    /** 会话结束（删除会话/清空任务态）时触发清理；失败只记录，不影响主流程 */
    public GcResult onSessionEnd(Long sessionId) {
        try {
            GcResult result = collectGarbage();
            if (result.deleted() > 0) {
                log.info("会话结束触发 blob GC sessionId={}：删除 {} 个无引用快照", sessionId, result.deleted());
            }
            return result;
        } catch (Exception e) {
            log.warn("会话结束触发 blob GC 失败 sessionId={}: {}", sessionId, e.getMessage());
            return new GcResult(0, 0, 0, 0);
        }
    }

    private String workspaceKeyForProject(Long projectId, Map<Long, String> cache) {
        if (projectId == null) {
            return null;
        }
        if (cache.containsKey(projectId)) {
            return cache.get(projectId);
        }
        String key = null;
        try {
            Project project = projectRepo.findById(projectId).orElse(null);
            if (project != null && project.getWorkspacePath() != null
                    && !project.getWorkspacePath().isBlank()) {
                key = blobStore.workspaceKey(Paths.get(project.getWorkspacePath()));
            }
        } catch (Exception e) {
            log.debug("GC 解析项目工作区失败 projectId={}: {}", projectId, e.getMessage());
        }
        cache.put(projectId, key);
        return key;
    }

    private static boolean isExpired(LocalDateTime createTime, long cutoffMillis) {
        if (createTime == null) {
            return false;
        }
        long created = createTime.atZone(ZoneId.systemDefault()).toInstant().toEpochMilli();
        return created < cutoffMillis;
    }

    private static String referenceKey(String workspaceKey, String hash) {
        return workspaceKey + ":" + hash;
    }

    public record GcResult(int scanned, int kept, int deleted, int failed) {
    }
}
