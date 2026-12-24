package com.capsule.agentkey.service;

import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import java.io.IOException;
import java.io.InputStream;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.security.DigestInputStream;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.stream.Stream;

/**
 * M3 第三阶段（blob 化）：内容寻址的旧内容快照存储。
 *
 * <p>存储位置：应用数据目录，不落工作区，避免污染 git status、被用户误删或被 agent 自身操作波及。
 * Windows 默认 {@code %APPDATA%/lunargold/blobs}，其他系统默认 {@code ~/.lunargold/blobs}，
 * 可用 {@code agent.blob.dir} 覆盖。按 workspace 路径 hash 建子目录，再按 SHA-256 前两位分桶，
 * 避免单目录文件数过多。</p>
 *
 * <p>写入顺序约定：调用方必须先 {@link #store}（内部 fsync）成功，再把返回的 oldBlobHash 写入 WAL
 * 与变更记录；顺序反了会在崩溃恢复时出现 blob 缺失。</p>
 */
@Service
@Slf4j
public class FileBlobStore {

    /** 单文件熔断阈值：超过 256MB 不保存旧内容快照，标记为不支持撤销 */
    public static final long MAX_BLOB_BYTES = 256L * 1024 * 1024;

    private final Path root;

    @Autowired
    public FileBlobStore(@Value("${agent.blob.dir:}") String configuredDir) {
        this(resolveRoot(configuredDir));
    }

    public FileBlobStore(Path root) {
        this.root = root.toAbsolutePath().normalize();
    }

    public Path getRoot() {
        return root;
    }

    /** 是否在可保存快照的大小范围内（熔断判断） */
    public boolean canStore(Path sourceFile) {
        try {
            return Files.isRegularFile(sourceFile) && Files.size(sourceFile) <= MAX_BLOB_BYTES;
        } catch (IOException e) {
            return false;
        }
    }

    /** 当前工作区的 blob 根目录（按 workspace 路径 hash 分子目录） */
    public Path workspaceBlobDir(Path workspaceRoot) {
        return root.resolve(workspaceKey(workspaceRoot));
    }

    /**
     * 把 sourceFile 的当前内容写入内容寻址 blob，并在落盘前 fsync。
     *
     * @return 内容 SHA-256（也等于 blob 文件名）；同内容已存在时直接复用
     */
    public String store(Path workspaceRoot, Path sourceFile) throws IOException {
        if (!Files.isRegularFile(sourceFile)) {
            throw new IOException("源文件不存在：" + sourceFile);
        }
        long size = Files.size(sourceFile);
        if (size > MAX_BLOB_BYTES) {
            throw new IOException("单文件超过 256MB，不保存撤回快照：" + size);
        }
        Path bucketDir = workspaceBlobDir(workspaceRoot);
        Files.createDirectories(bucketDir);
        // 先写临时文件并计算 hash；桶目录需等 hash 出来后才能确定，因此临时文件放在 workspace 目录下
        Path temp = Files.createTempFile(bucketDir, ".blob-", ".tmp");
        String hash;
        try {
            hash = copyAndHash(sourceFile, temp);
            if (!isValidHash(hash)) {
                throw new IOException("无法计算内容哈希");
            }
            Path bucket = bucketDir.resolve(hash.substring(0, 2));
            Files.createDirectories(bucket);
            Path target = bucket.resolve(hash);
            if (Files.isRegularFile(target) && Files.size(target) == size) {
                Files.deleteIfExists(temp);
                return hash;
            }
            moveReplacing(temp, target);
            return hash;
        } catch (IOException | RuntimeException e) {
            try {
                Files.deleteIfExists(temp);
            } catch (IOException ignored) {
                // 忽略清理失败
            }
            throw e;
        }
    }

    /** 从内存字节写入 blob（命令副作用快照等已有旧内容文本的场景），同样 fsync 后原子落盘 */
    public String storeBytes(Path workspaceRoot, byte[] bytes) throws IOException {
        if (bytes == null) {
            bytes = new byte[0];
        }
        if (bytes.length > MAX_BLOB_BYTES) {
            throw new IOException("单文件超过 256MB，不保存撤回快照");
        }
        MessageDigest digest;
        try {
            digest = MessageDigest.getInstance("SHA-256");
        } catch (NoSuchAlgorithmException e) {
            throw new IOException("SHA-256 不可用", e);
        }
        String hash = toHex(digest.digest(bytes));
        Path bucketDir = workspaceBlobDir(workspaceRoot);
        Files.createDirectories(bucketDir);
        Path target = bucketDir.resolve(hash.substring(0, 2)).resolve(hash);
        if (Files.isRegularFile(target) && Files.size(target) == bytes.length) {
            return hash;
        }
        Files.createDirectories(target.getParent());
        Path temp = Files.createTempFile(bucketDir, ".blob-", ".tmp");
        try {
            try (FileChannel out = FileChannel.open(temp, StandardOpenOption.WRITE,
                    StandardOpenOption.TRUNCATE_EXISTING)) {
                ByteBuffer buffer = ByteBuffer.wrap(bytes);
                while (buffer.hasRemaining()) {
                    out.write(buffer);
                }
                out.force(true);
            }
            moveReplacing(temp, target);
            return hash;
        } catch (IOException | RuntimeException e) {
            try {
                Files.deleteIfExists(temp);
            } catch (IOException ignored) {
                // 忽略清理失败
            }
            throw e;
        }
    }

    public boolean exists(Path workspaceRoot, String hash) {
        if (!isValidHash(hash)) {
            return false;
        }
        Path path = blobPath(workspaceRoot, hash);
        return Files.isRegularFile(path);
    }

    public Path blobPath(Path workspaceRoot, String hash) {
        if (!isValidHash(hash)) {
            throw new IllegalArgumentException("非法 blob hash：" + hash);
        }
        return workspaceBlobDir(workspaceRoot).resolve(hash.substring(0, 2)).resolve(hash);
    }

    /**
     * 把 blob 流式复制到 target 同目录的临时文件并校验 hash，供撤回原子提交。
     * 调用方负责提交或清理返回的临时文件。
     */
    public Path stageRestore(Path workspaceRoot, String hash, Path target) throws IOException {
        Path blob = blobPath(workspaceRoot, hash);
        if (!Files.isRegularFile(blob)) {
            throw new IOException("旧内容快照不存在（hash=" + hash + "）");
        }
        Path parent = target.getParent();
        if (parent != null) {
            Files.createDirectories(parent);
        }
        Path temp = Files.createTempFile(parent, ".agentkey-blob-restore-", ".tmp");
        try {
            try (InputStream in = Files.newInputStream(blob)) {
                Files.copy(in, temp, StandardCopyOption.REPLACE_EXISTING);
            }
            String actual = WorkspaceFileService.sha256File(temp);
            if (!hash.equalsIgnoreCase(actual)) {
                throw new IOException("旧内容快照校验失败（期望 " + hash + "，实际 " + actual + "）");
            }
            return temp;
        } catch (IOException | RuntimeException e) {
            try {
                Files.deleteIfExists(temp);
            } catch (IOException ignored) {
                // 忽略清理失败
            }
            throw e;
        }
    }

    /** 枚举所有工作区下的 blob 文件，供 GC 使用 */
    public List<BlobRef> listAllBlobs() {
        List<BlobRef> result = new ArrayList<>();
        if (!Files.isDirectory(root)) {
            return result;
        }
        try (Stream<Path> wsDirs = Files.list(root)) {
            for (Path wsDir : wsDirs.toList()) {
                if (!Files.isDirectory(wsDir)) {
                    continue;
                }
                String workspaceKey = wsDir.getFileName().toString();
                try (Stream<Path> bucketDirs = Files.list(wsDir)) {
                    for (Path bucketDir : bucketDirs.toList()) {
                        if (!Files.isDirectory(bucketDir)) {
                            continue;
                        }
                        try (Stream<Path> blobs = Files.list(bucketDir)) {
                            for (Path blob : blobs.toList()) {
                                String name = blob.getFileName().toString();
                                if (!Files.isRegularFile(blob) || !isValidHash(name)) {
                                    continue;
                                }
                                long lastModified;
                                long size;
                                try {
                                    lastModified = Files.getLastModifiedTime(blob).toMillis();
                                    size = Files.size(blob);
                                } catch (IOException e) {
                                    continue;
                                }
                                result.add(new BlobRef(workspaceKey, name, blob, size, lastModified));
                            }
                        }
                    }
                }
            }
        } catch (IOException e) {
            log.warn("枚举 blob 失败 {}: {}", root, e.getMessage());
        }
        result.sort(Comparator.comparing(BlobRef::workspaceKey).thenComparing(BlobRef::hash));
        return result;
    }

    public boolean deleteBlob(BlobRef ref) {
        try {
            boolean deleted = Files.deleteIfExists(ref.path());
            cleanupEmptyParents(ref.path());
            return deleted;
        } catch (IOException e) {
            log.warn("删除无引用 blob 失败 {}: {}", ref.path(), e.getMessage());
            return false;
        }
    }

    /** 工作区路径 hash：使用绝对规范路径（Windows 下忽略大小写差异）的 SHA-256 */
    public String workspaceKey(Path workspaceRoot) {
        String normalized = workspaceRoot.toAbsolutePath().normalize().toString();
        if (isWindows()) {
            normalized = normalized.toLowerCase(Locale.ROOT);
        }
        return sha256Hex(normalized);
    }

    private static Path resolveRoot(String configuredDir) {
        if (configuredDir != null && !configuredDir.isBlank()) {
            return Path.of(configuredDir.trim()).toAbsolutePath().normalize();
        }
        if (isWindows()) {
            String appData = System.getenv("APPDATA");
            if (appData != null && !appData.isBlank()) {
                return Path.of(appData, "lunargold", "blobs").toAbsolutePath().normalize();
            }
        }
        return Path.of(System.getProperty("user.home", "."), ".lunargold", "blobs")
                .toAbsolutePath().normalize();
    }

    private static boolean isWindows() {
        return System.getProperty("os.name", "").toLowerCase(Locale.ROOT).contains("win");
    }

    /** 复制并计算 hash，落盘后对文件执行 fsync */
    private static String copyAndHash(Path source, Path temp) throws IOException {
        MessageDigest digest;
        try {
            digest = MessageDigest.getInstance("SHA-256");
        } catch (NoSuchAlgorithmException e) {
            throw new IOException("SHA-256 不可用", e);
        }
        try (InputStream raw = Files.newInputStream(source);
             DigestInputStream in = new DigestInputStream(raw, digest);
             FileChannel out = FileChannel.open(temp, StandardOpenOption.WRITE,
                     StandardOpenOption.TRUNCATE_EXISTING)) {
            byte[] buffer = new byte[64 * 1024];
            int read;
            while ((read = in.read(buffer)) >= 0) {
                if (read > 0) {
                    ByteBuffer byteBuffer = ByteBuffer.wrap(buffer, 0, read);
                    while (byteBuffer.hasRemaining()) {
                        out.write(byteBuffer);
                    }
                }
            }
            out.force(true);
        }
        return toHex(digest.digest());
    }

    private void cleanupEmptyParents(Path blob) {
        try {
            Path bucket = blob.getParent();
            if (bucket != null && Files.isDirectory(bucket)) {
                try (Stream<Path> list = Files.list(bucket)) {
                    if (list.findAny().isEmpty()) {
                        Files.deleteIfExists(bucket);
                    }
                }
            }
            Path wsDir = bucket == null ? null : bucket.getParent();
            if (wsDir != null && Files.isDirectory(wsDir)) {
                try (Stream<Path> list = Files.list(wsDir)) {
                    if (list.findAny().isEmpty()) {
                        Files.deleteIfExists(wsDir);
                    }
                }
            }
        } catch (IOException ignored) {
            // 清理空目录失败不影响 GC 结果
        }
    }

    private static void moveReplacing(Path temp, Path target) throws IOException {
        try {
            Files.move(temp, target, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
        } catch (AtomicMoveNotSupportedException e) {
            Files.move(temp, target, StandardCopyOption.REPLACE_EXISTING);
        }
    }

    private static boolean isValidHash(String hash) {
        return hash != null && hash.matches("[0-9a-f]{64}");
    }

    private static String sha256Hex(String value) {
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            return toHex(digest.digest(value.getBytes(java.nio.charset.StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 不可用", e);
        }
    }

    private static String toHex(byte[] bytes) {
        StringBuilder sb = new StringBuilder(bytes.length * 2);
        for (byte b : bytes) {
            sb.append(String.format("%02x", b));
        }
        return sb.toString();
    }

    /** GC 看到的一条 blob 引用信息 */
    public record BlobRef(String workspaceKey, String hash, Path path, long size, long lastModified) {
    }
}
