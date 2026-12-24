package com.capsule.agentkey.service;

import com.capsule.agentkey.tool.WorkspaceContext;
import com.fasterxml.jackson.databind.ObjectMapper;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.UUID;

/**
 * M3 第三阶段：文件写入写前日志（WAL）。
 *
 * <p>写前日志文件落在 {@code <workspace>/.lunargold/wal/}（隐藏目录不参与索引/搜索），
 * 与数据库中的变更集（PendingFileChange）互不替代：WAL 负责「写入前先落盘、崩溃后能判断
 * 文件处于编辑前还是编辑后并恢复」，变更集负责正常审查/撤回。</p>
 */
@Service
@Slf4j
public class FileWriteWalService {

    public static final String WAL_DIR = ".lunargold/wal";
    private static final ObjectMapper MAPPER = new ObjectMapper();

    /** 回滚后刷新文件快照，避免同进程后续编辑误报外部修改；纯单测装配时为 null */
    @Autowired(required = false)
    private WorkspaceFileService workspaceFileService;

    /** blob 化后 WAL 回滚优先从内容寻址快照恢复；纯单测未注入时退回备份文件 */
    @Autowired(required = false)
    private FileBlobStore blobStore;

    public void setBlobStore(FileBlobStore blobStore) {
        this.blobStore = blobStore;
    }

    public void setWorkspaceFileService(WorkspaceFileService workspaceFileService) {
        this.workspaceFileService = workspaceFileService;
    }

    public record ResolveResult(boolean ok, String action, String id, String filePath,
                                String status, String message) {
    }

    /** 兼容旧调用：没有 blob 引用时仍使用文件备份 */
    public FileWriteWalEntry begin(Path workspaceRoot, String changeSetId, Path target,
                                   String relativePath, String action, String source,
                                   Path backupSource, String oldHash, String newHash) {
        return begin(workspaceRoot, changeSetId, target, relativePath, action, source,
                backupSource, oldHash, newHash, null);
    }

    /**
     * 在真实写入前落 WAL；blob 化后调用方必须先把旧内容写入 blob 并 fsync，
     * 再把 oldBlobHash 传入这里（顺序不可反）。
     */
    public FileWriteWalEntry begin(Path workspaceRoot, String changeSetId, Path target,
                                   String relativePath, String action, String source,
                                   Path backupSource, String oldHash, String newHash,
                                   String oldBlobHash) {
        try {
            Path root = workspaceRoot.toAbsolutePath().normalize();
            Path walDir = walDir(root);
            Files.createDirectories(walDir);
            long now = System.currentTimeMillis();
            FileWriteWalEntry entry = new FileWriteWalEntry();
            entry.setId(UUID.randomUUID().toString());
            entry.setChangeSetId(changeSetId == null || changeSetId.isBlank()
                    ? entry.getId() : changeSetId);
            entry.setFilePath(relativePath);
            entry.setAction(action);
            entry.setSource(source);
            entry.setOldHash(oldHash);
            entry.setOldBlobHash(oldBlobHash);
            entry.setNewHash(newHash);
            entry.setExistedBefore((backupSource != null && Files.isRegularFile(backupSource))
                    || (oldBlobHash != null && !oldBlobHash.isBlank()));
            entry.setStatus(FileWriteWalEntry.STATUS_PENDING);
            entry.setCreatedAt(now);
            entry.setUpdatedAt(now);
            attachContext(entry);
            if (backupSource != null && Files.isRegularFile(backupSource)) {
                Path backupTemp = Files.createTempFile(walDir, entry.getId() + "-", ".bak.tmp");
                try {
                    Files.copy(backupSource, backupTemp, StandardCopyOption.REPLACE_EXISTING);
                    Path backup = walDir.resolve(entry.getId() + ".bak");
                    moveReplacing(backupTemp, backup);
                    entry.setBackupFile(backup.getFileName().toString());
                } catch (Exception e) {
                    Files.deleteIfExists(backupTemp);
                    throw e;
                }
            }
            writeEntry(walDir, entry);
            return entry;
        } catch (Exception e) {
            throw new IllegalStateException("写前日志落盘失败：" + e.getMessage(), e);
        }
    }

    /** 写入完成后标记；备份不再需要 */
    public void complete(Path workspaceRoot, FileWriteWalEntry entry) {
        finish(workspaceRoot, entry, FileWriteWalEntry.STATUS_COMPLETED, "写入完成");
    }

    /** 写入失败且已回滚时标记，不进入启动未完成列表 */
    public void abort(Path workspaceRoot, FileWriteWalEntry entry) {
        finish(workspaceRoot, entry, FileWriteWalEntry.STATUS_ABORTED, "写入失败，已中止");
    }

    private void finish(Path workspaceRoot, FileWriteWalEntry entry, String status, String resolution) {
        if (entry == null) {
            return;
        }
        try {
            Path root = workspaceRoot.toAbsolutePath().normalize();
            Path walDir = walDir(root);
            long now = System.currentTimeMillis();
            entry.setStatus(status);
            entry.setUpdatedAt(now);
            entry.setResolvedAt(now);
            entry.setResolution(resolution);
            writeEntry(walDir, entry);
            deleteBackup(walDir, entry);
        } catch (Exception e) {
            log.warn("更新 WAL 状态失败 id={}: {}", entry.getId(), e.getMessage());
        }
    }

    /** 扫描指定工作区的未完成 WAL 条目 */
    public List<FileWriteWalEntry> listPending(Path workspaceRoot) {
        List<FileWriteWalEntry> result = new ArrayList<>();
        if (workspaceRoot == null) {
            return result;
        }
        Path root = workspaceRoot.toAbsolutePath().normalize();
        Path walDir = walDir(root);
        if (!Files.isDirectory(walDir)) {
            return result;
        }
        try (var stream = Files.list(walDir)) {
            stream.filter(p -> p.getFileName().toString().endsWith(".json"))
                    .forEach(file -> {
                        FileWriteWalEntry entry = readEntry(file);
                        if (entry != null && entry.isPending()) {
                            result.add(entry);
                        }
                    });
        } catch (IOException e) {
            log.warn("扫描 WAL 目录失败 {}: {}", walDir, e.getMessage());
        }
        result.sort(Comparator.comparingLong(FileWriteWalEntry::getCreatedAt)
                .thenComparing(FileWriteWalEntry::getId));
        return result;
    }

    public FileWriteWalEntry find(Path workspaceRoot, String id) {
        if (workspaceRoot == null || id == null || !isSafeId(id)) {
            return null;
        }
        Path root = workspaceRoot.toAbsolutePath().normalize();
        Path walDir = walDir(root);
        Path file = walDir.resolve(id + ".json");
        if (!Files.isRegularFile(file)) {
            return null;
        }
        return readEntry(file);
    }

    /**
     * 处理一条未完成的 WAL：
     * <ul>
     *   <li>ROLLBACK：按磁盘当前 hash 判断写入是否生效，恢复旧内容备份或删除新建文件；</li>
     *   <li>CONTINUE：接受当前磁盘状态并标记完成，不修改文件；</li>
     *   <li>IGNORE：忽略该记录并标记，不修改文件。</li>
     * </ul>
     */
    public ResolveResult resolve(Path workspaceRoot, String id, String action) {
        if (id == null || !isSafeId(id)) {
            return new ResolveResult(false, action, id, null, null, "WAL id 非法");
        }
        String normalizedAction = action == null ? "" : action.trim().toUpperCase(java.util.Locale.ROOT);
        FileWriteWalEntry entry = find(workspaceRoot, id);
        if (entry == null) {
            return new ResolveResult(false, normalizedAction, id, null, null, "写前日志不存在");
        }
        if (!entry.isPending()) {
            return new ResolveResult(false, normalizedAction, id, entry.getFilePath(),
                    entry.getStatus(), "该写前日志已处理（" + entry.getStatus() + "）");
        }
        Path root = workspaceRoot.toAbsolutePath().normalize();
        Path walDir = walDir(root);
        Path target;
        try {
            target = safeResolve(root, entry.getFilePath());
        } catch (Exception e) {
            return new ResolveResult(false, normalizedAction, id, entry.getFilePath(),
                    entry.getStatus(), "目标路径非法：" + e.getMessage());
        }
        try {
            return switch (normalizedAction) {
                case "ROLLBACK" -> rollback(root, walDir, target, entry);
                case "CONTINUE" -> finishUserAction(walDir, entry, normalizedAction,
                        FileWriteWalEntry.STATUS_CONTINUED, "用户选择继续，保留当前文件状态");
                case "IGNORE" -> finishUserAction(walDir, entry, normalizedAction,
                        FileWriteWalEntry.STATUS_IGNORED, "用户选择忽略，未修改文件");
                default -> new ResolveResult(false, normalizedAction, id, entry.getFilePath(),
                        entry.getStatus(), "不支持的处理动作：" + action);
            };
        } catch (Exception e) {
            log.warn("处理 WAL 失败 id={}, action={}: {}", id, normalizedAction, e.getMessage());
            return new ResolveResult(false, normalizedAction, id, entry.getFilePath(),
                    entry.getStatus(), "处理失败：" + e.getMessage());
        }
    }

    private ResolveResult rollback(Path root, Path walDir, Path target, FileWriteWalEntry entry)
            throws IOException {
        String action = entry.getAction() == null ? "" : entry.getAction().toLowerCase(java.util.Locale.ROOT);
        boolean exists = Files.isRegularFile(target);
        String currentHash = exists ? WorkspaceFileService.sha256File(target) : null;
        Path backup = backupPath(walDir, entry);

        if ("create".equals(action)) {
            if (!exists) {
                return markResolved(root, walDir, entry, FileWriteWalEntry.STATUS_ROLLED_BACK,
                        "文件已不存在，无需回滚");
            }
            if (entry.getNewHash() != null && entry.getNewHash().equalsIgnoreCase(currentHash)) {
                Files.delete(target);
                return markResolved(root, walDir, entry, FileWriteWalEntry.STATUS_ROLLED_BACK,
                        "已删除未完成的新建文件");
            }
            return new ResolveResult(false, "ROLLBACK", entry.getId(), entry.getFilePath(),
                    entry.getStatus(), "文件在写入后被外部修改，拒绝覆盖，请选择继续或忽略");
        }

        if ("delete".equals(action)) {
            if (!hasRestoreSource(backup, entry)) {
                return new ResolveResult(false, "ROLLBACK", entry.getId(), entry.getFilePath(),
                        entry.getStatus(), "缺少旧内容备份，无法回滚删除");
            }
            if (exists) {
                if (entry.getOldHash() != null && entry.getOldHash().equalsIgnoreCase(currentHash)) {
                    return markResolved(root, walDir, entry, FileWriteWalEntry.STATUS_ROLLED_BACK,
                            "文件已是删除前内容，无需回滚");
                }
                return new ResolveResult(false, "ROLLBACK", entry.getId(), entry.getFilePath(),
                        entry.getStatus(), "文件已存在且内容不同，拒绝覆盖，请选择继续或忽略");
            }
            restoreFromSource(root, target, backup, entry);
            return markResolved(root, walDir, entry, FileWriteWalEntry.STATUS_ROLLED_BACK,
                    "已从备份恢复被删除文件");
        }

        // modify（默认）
        if (!exists) {
            return new ResolveResult(false, "ROLLBACK", entry.getId(), entry.getFilePath(),
                    entry.getStatus(), "文件已不存在，无法回滚修改");
        }
        if (entry.getOldHash() != null && entry.getOldHash().equalsIgnoreCase(currentHash)) {
            return markResolved(root, walDir, entry, FileWriteWalEntry.STATUS_ROLLED_BACK,
                    "文件已是编辑前内容，无需回滚");
        }
        if (entry.getNewHash() == null || !entry.getNewHash().equalsIgnoreCase(currentHash)) {
            return new ResolveResult(false, "ROLLBACK", entry.getId(), entry.getFilePath(),
                    entry.getStatus(), "文件在写入后被外部修改，拒绝覆盖，请选择继续或忽略");
        }
        if (!hasRestoreSource(backup, entry)) {
            return new ResolveResult(false, "ROLLBACK", entry.getId(), entry.getFilePath(),
                    entry.getStatus(), "缺少旧内容备份，无法回滚修改");
        }
        restoreFromSource(root, target, backup, entry);
        return markResolved(root, walDir, entry, FileWriteWalEntry.STATUS_ROLLED_BACK,
                "已从备份恢复编辑前内容");
    }

    private boolean hasRestoreSource(Path backup, FileWriteWalEntry entry) {
        if (backup != null && Files.isRegularFile(backup)) {
            return true;
        }
        return blobStore != null && entry.getOldBlobHash() != null
                && !entry.getOldBlobHash().isBlank();
    }

    private void restoreFromSource(Path root, Path target, Path backup, FileWriteWalEntry entry)
            throws IOException {
        // blob 化后优先用内容寻址快照，旧 WAL 没有 oldBlobHash 时继续用 .bak 备份
        if (entry.getOldBlobHash() != null && !entry.getOldBlobHash().isBlank()
                && blobStore != null) {
            Path temp = blobStore.stageRestore(root, entry.getOldBlobHash(), target);
            try {
                if (entry.getOldHash() != null && !entry.getOldHash().isBlank()
                        && !entry.getOldHash().equalsIgnoreCase(WorkspaceFileService.sha256File(temp))) {
                    throw new IOException("旧内容快照 hash 与 WAL 记录不一致");
                }
                moveReplacing(temp, target);
            } catch (IOException | RuntimeException e) {
                try {
                    Files.deleteIfExists(temp);
                } catch (IOException ignored) {
                    // 忽略清理失败
                }
                throw e;
            }
            return;
        }
        restoreFromBackup(root, target, backup, entry.getOldHash());
    }

    private ResolveResult finishUserAction(Path walDir, FileWriteWalEntry entry, String action,
                                           String status, String message) throws IOException {
        entry.setStatus(status);
        entry.setUpdatedAt(System.currentTimeMillis());
        entry.setResolvedAt(entry.getUpdatedAt());
        entry.setResolution(message);
        writeEntry(walDir, entry);
        deleteBackup(walDir, entry);
        return new ResolveResult(true, action, entry.getId(), entry.getFilePath(), status, message);
    }

    private ResolveResult markResolved(Path root, Path walDir, FileWriteWalEntry entry,
                                       String status, String message) throws IOException {
        entry.setStatus(status);
        entry.setUpdatedAt(System.currentTimeMillis());
        entry.setResolvedAt(entry.getUpdatedAt());
        entry.setResolution(message);
        writeEntry(walDir, entry);
        deleteBackup(walDir, entry);
        refreshWorkspaceSnapshot(root, entry);
        return new ResolveResult(true, "ROLLBACK", entry.getId(), entry.getFilePath(), status, message);
    }

    private void refreshWorkspaceSnapshot(Path root, FileWriteWalEntry entry) {
        if (workspaceFileService == null || root == null || entry.getFilePath() == null) {
            return;
        }
        workspaceFileService.rememberFileState(root.toString(), entry.getFilePath());
    }

    private void restoreFromBackup(Path root, Path target, Path backup, String expectedHash)
            throws IOException {
        Path parent = target.getParent();
        if (parent != null) {
            Files.createDirectories(parent);
        }
        Path temp = Files.createTempFile(parent, ".agentkey-wal-restore-", ".tmp");
        try {
            Files.copy(backup, temp, StandardCopyOption.REPLACE_EXISTING);
            if (expectedHash != null && !expectedHash.isBlank()) {
                String restored = WorkspaceFileService.sha256File(temp);
                if (!expectedHash.equalsIgnoreCase(restored)) {
                    throw new IOException("备份恢复后 hash 与旧内容不一致");
                }
            }
            moveReplacing(temp, target);
        } catch (IOException | RuntimeException e) {
            try {
                Files.deleteIfExists(temp);
            } catch (IOException ignored) {
                // 忽略清理失败
            }
            throw e;
        }
    }

    private Path backupPath(Path walDir, FileWriteWalEntry entry) {
        if (entry.getBackupFile() == null || entry.getBackupFile().isBlank()) {
            return null;
        }
        Path backup = walDir.resolve(entry.getBackupFile()).normalize();
        if (!backup.startsWith(walDir)) {
            return null;
        }
        return backup;
    }

    private void deleteBackup(Path walDir, FileWriteWalEntry entry) {
        Path backup = backupPath(walDir, entry);
        if (backup == null) {
            return;
        }
        try {
            Files.deleteIfExists(backup);
        } catch (IOException e) {
            log.debug("WAL 备份清理失败 {}: {}", backup, e.getMessage());
        }
    }

    private void attachContext(FileWriteWalEntry entry) {
        try {
            WorkspaceContext ctx = WorkspaceContext.get();
            if (ctx == null) {
                return;
            }
            entry.setProjectId(ctx.projectId());
            entry.setSessionId(ctx.sessionId());
            entry.setTurnId(ctx.turnId());
            entry.setUserId(ctx.userId());
        } catch (Exception e) {
            log.debug("读取 WAL 上下文失败: {}", e.getMessage());
        }
    }

    private Path walDir(Path root) {
        return root.resolve(WAL_DIR).normalize();
    }

    private Path safeResolve(Path root, String relativePath) {
        if (relativePath == null || relativePath.isBlank()) {
            throw new IllegalArgumentException("路径为空");
        }
        Path relative = Paths.get(relativePath);
        if (relative.isAbsolute()) {
            throw new IllegalArgumentException("不允许绝对路径");
        }
        Path resolved = root.resolve(relative).normalize();
        if (!resolved.startsWith(root)) {
            throw new IllegalArgumentException("路径越界");
        }
        return resolved;
    }

    private static boolean isSafeId(String id) {
        return id.matches("[A-Za-z0-9-]+");
    }

    private void writeEntry(Path walDir, FileWriteWalEntry entry) throws IOException {
        Files.createDirectories(walDir);
        Path target = walDir.resolve(entry.getId() + ".json");
        Path temp = Files.createTempFile(walDir, ".wal-", ".json.tmp");
        byte[] bytes = MAPPER.writeValueAsBytes(entry);
        try {
            try (FileChannel channel = FileChannel.open(temp, StandardOpenOption.WRITE,
                    StandardOpenOption.TRUNCATE_EXISTING)) {
                channel.write(ByteBuffer.wrap(bytes));
                channel.force(true);
            }
            moveReplacing(temp, target);
        } catch (IOException | RuntimeException e) {
            try {
                Files.deleteIfExists(temp);
            } catch (IOException ignored) {
                // 忽略清理失败
            }
            throw e;
        }
    }

    private FileWriteWalEntry readEntry(Path file) {
        try {
            return MAPPER.readValue(file.toFile(), FileWriteWalEntry.class);
        } catch (Exception e) {
            log.warn("读取 WAL 条目失败 {}: {}", file.getFileName(), e.getMessage());
            return null;
        }
    }

    private static void moveReplacing(Path temp, Path target) throws IOException {
        try {
            Files.move(temp, target, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
        } catch (AtomicMoveNotSupportedException e) {
            Files.move(temp, target, StandardCopyOption.REPLACE_EXISTING);
        }
    }
}
