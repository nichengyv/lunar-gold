package com.capsule.agentkey.service;

import com.capsule.agentkey.exception.BusinessException;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Lazy;
import org.springframework.stereotype.Service;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.nio.file.attribute.BasicFileAttributes;
import java.nio.file.attribute.FileTime;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.*;
import java.util.regex.Pattern;
import java.util.regex.PatternSyntaxException;
import java.util.stream.Stream;

/**
 * 工作区文件操作服务（沙箱）。
 *
 * 沙箱核心原则：所有操作的目标路径必须落在 workspaceRoot 之内，
 * 任何 ".." 逃逸或符号链接跳转都直接拒绝。
 */
@Service
@Slf4j
public class WorkspaceFileService {

    @Value("${workspace.max-read-bytes:102400}")
    private int maxReadBytes;

    /** 工具结果落盘目录（只读白名单）：read_file 仅允许只读回读此目录内 tool-*.txt，写入链路拒绝改写 */
    @Value("${agent.budget.tool-spill-dir:${user.home}/.lunargold/tool-results}")
    private String toolSpillDir = System.getProperty("user.home") + "/.lunargold/tool-results";

    @Value("${workspace.max-write-bytes:524288}")
    private int maxWriteBytes;

    /** 单文件流式 edit_file 的大小上限（字节）；边读边写，不整文件载入内存 */
    @Value("${workspace.max-edit-bytes:16777216}")
    private long maxEditBytes = 16L * 1024 * 1024;

    @Value("${workspace.max-search-results:50}")
    private int maxSearchResults;

    /** 单次检索最多扫描的文本文件数；达到上限提前停止并标记截断，避免大仓库无限遍历 */
    @Value("${workspace.max-scan-files:20000}")
    private int maxScanFiles;

    /** 目录遍历深度安全上限；默认 64 层，对常见项目等同不限制，0 表示不设上限 */
    @Value("${workspace.max-list-depth:64}")
    private int maxListDepth;

    /** 已知二进制扩展名：直接拒绝，避免乱码和上下文污染 */
    private static final Set<String> BINARY_EXTENSIONS = Set.of(
            "png", "jpg", "jpeg", "gif", "webp", "ico", "bmp", "pdf",
            "zip", "tar", "gz", "7z", "rar", "jar", "war", "class",
            "exe", "dll", "so", "dylib", "bin", "wasm",
            "mp3", "mp4", "avi", "mov",
            "woff", "woff2", "ttf", "otf", "eot",
            "db", "sqlite", "sqlite3", "pyc", "o", "a", "obj"
    );

    /** 已知文本扩展名：直接放行；未知扩展名再按前 8KB 是否含 NUL 探测 */
    private static final Set<String> TEXT_EXTENSIONS = Set.of(
            "txt", "md", "markdown", "json", "xml", "yaml", "yml", "toml", "ini", "conf", "cfg",
            "java", "kt", "scala", "py", "js", "ts", "tsx", "jsx", "vue", "html", "htm", "css",
            "scss", "less", "go", "rs", "c", "h", "cpp", "hpp", "cs", "php", "rb", "sh", "bash",
            "sql", "proto", "gradle", "properties", "csv", "log", "env", "gitignore", "dockerfile",
            "lua", "ps1", "bat", "cmd", "cjs", "mjs", "ftl", "vm", "jsp", "graphql", "prisma",
            "tf", "svg", "kts", "groovy", "dart", "swift", "r"
    );

    /** 未知扩展名文本探测窗口：读取前 8KB，不含 NUL 字节即按文本放行 */
    private static final int TEXT_PROBE_BYTES = 8192;

    /** 单次检索/文件遍历的时间预算（毫秒）；<=0 表示不限制 */
    @Value("${workspace.max-search-millis:60000}")
    private long maxSearchMillis = 60000;

    /** 可替换时钟，供离线单测稳定验证时间预算 */
    private java.util.function.LongSupplier nanoClock = System::nanoTime;

    /** 最近读取/写入的文件状态快照（mtime + size + SHA-256），用于编辑前检测外部修改 */
    private final Map<String, FileState> fileSnapshots = new java.util.concurrent.ConcurrentHashMap<>();
    private static final int MAX_FILE_SNAPSHOTS = 4096;

    /**
     * M3 第三阶段：写前日志；无 Spring/单测手工 new 时为 null（不启用 WAL）。
     * FileWriteWalService 回滚时又需要本服务刷新快照，用 @Lazy 代理打破启动期循环依赖。
     */
    @Lazy
    @Autowired(required = false)
    private FileWriteWalService walService;

    /** 测试/手工装配入口：注入 WAL 服务 */
    public void setWalService(FileWriteWalService walService) {
        this.walService = walService;
    }

    /**
     * 完成一条被延后的 WAL：只有 PendingFileChange（或“无变更”判定）落库后才调用，
     * 确保「文件已改但审查记录未写」的崩溃窗口内 WAL 仍为 PENDING，启动可恢复且 GC 不删快照。
     */
    public void completeWal(String workspaceRoot, String walEntryId) {
        if (walService == null || walEntryId == null || walEntryId.isBlank()) {
            return;
        }
        try {
            Path root = Paths.get(workspaceRoot).toAbsolutePath().normalize();
            FileWriteWalEntry entry = walService.find(root, walEntryId);
            if (entry != null) {
                walService.complete(root, entry);
            }
        } catch (Exception e) {
            log.warn("完成延后 WAL 失败 id={}: {}", walEntryId, e.getMessage());
        }
    }

    /** M3 blob 化：旧内容快照存储；Spring 注入，纯单测手工 new 时为 null（保留旧备份路径） */
    @Autowired(required = false)
    private FileBlobStore blobStore;

    public void setBlobStore(FileBlobStore blobStore) {
        this.blobStore = blobStore;
    }

    public boolean isBlobStoreEnabled() {
        return blobStore != null;
    }

    /**
     * 写入前把旧内容存入 blob 并 fsync；返回旧内容 hash。
     * 文件超过 256MB 熔断返回 null；blob 落盘失败抛错拒绝写入（避免出现无法撤回的静默变更）。
     */
    private String storeOldBlob(Path root, Path source) {
        if (blobStore == null || !Files.isRegularFile(source)) {
            return null;
        }
        try {
            if (!blobStore.canStore(source)) {
                return null;
            }
            return blobStore.store(root, source);
        } catch (Exception e) {
            throw new BusinessException("保存旧内容快照失败，已拒绝写入：" + e.getMessage());
        }
    }

    private static String unsupportedReasonFor(Path source) {
        try {
            if (Files.isRegularFile(source) && Files.size(source) > FileBlobStore.MAX_BLOB_BYTES) {
                return "文件超过 256MB，不支持撤销";
            }
        } catch (IOException ignored) {
            // 忽略大小探测失败
        }
        return null;
    }

    private FileWriteWalEntry walBegin(Path root, Path target, String relativePath, String action,
                                       String source, Path backupSource, String oldHash, String newHash,
                                       String changeSetId, String oldBlobHash) {
        if (walService == null) {
            return null;
        }
        try {
            return walService.begin(root, changeSetId, target, relativePath, action, source,
                    backupSource, oldHash, newHash, oldBlobHash);
        } catch (Exception e) {
            throw new BusinessException("写前日志落盘失败，已拒绝写入：" + e.getMessage());
        }
    }

    private void walComplete(Path root, FileWriteWalEntry entry) {
        if (walService != null && entry != null) {
            walService.complete(root, entry);
        }
    }

    private void walAbort(Path root, FileWriteWalEntry entry) {
        if (walService != null && entry != null) {
            walService.abort(root, entry);
        }
    }

    private static String walRelative(Path root, Path target) {
        Path normalizedRoot = root.toAbsolutePath().normalize();
        Path normalizedTarget = target.toAbsolutePath().normalize();
        return normalizedRoot.relativize(normalizedTarget).toString().replace('\\', '/');
    }

    /** 文件状态快照：大小、修改时间与 SHA-256 */
    public record FileState(long size, long mtimeMillis, String sha256) {
        public boolean sameAs(FileState other) {
            return other != null
                    && this.size == other.size
                    && this.mtimeMillis == other.mtimeMillis
                    && Objects.equals(this.sha256, other.sha256);
        }
    }

    // ==================== 外部修改检测与快照 ====================

    private String snapshotKey(Path root, Path file) {
        Path normalizedRoot = root.toAbsolutePath().normalize();
        Path normalizedFile = file.toAbsolutePath().normalize();
        return normalizedRoot + "|" + normalizedRoot.relativize(normalizedFile).toString().replace('\\', '/');
    }

    static FileState computeFileState(Path file) throws IOException {
        BasicFileAttributes attr = Files.readAttributes(file, BasicFileAttributes.class);
        MessageDigest digest;
        try {
            digest = MessageDigest.getInstance("SHA-256");
        } catch (NoSuchAlgorithmException e) {
            throw new IOException("SHA-256 不可用", e);
        }
        try (InputStream in = Files.newInputStream(file)) {
            byte[] buffer = new byte[8192];
            int read;
            while ((read = in.read(buffer)) >= 0) {
                if (read > 0) {
                    digest.update(buffer, 0, read);
                }
            }
        }
        return new FileState(attr.size(), attr.lastModifiedTime().toMillis(),
                HexFormat.of().formatHex(digest.digest()));
    }

    /** 计算磁盘文件 SHA-256（与快照口径一致），供大文件逆补丁记录/校验使用 */
    public static String sha256File(Path file) throws IOException {
        return computeFileState(file).sha256();
    }

    /** 计算文本 UTF-8 内容的 SHA-256（与文件状态快照口径一致），供工具传递 expectedHash */
    public static String sha256Hex(String content) {
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            byte[] bytes = (content == null ? "" : content).getBytes(StandardCharsets.UTF_8);
            return HexFormat.of().formatHex(digest.digest(bytes));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 不可用", e);
        }
    }

    /** 记录文件当前状态到快照表（读取/写入/编辑成功后调用） */
    private void rememberFileSnapshot(Path root, Path file) {
        try {
            if (file == null || !Files.isRegularFile(file)) {
                return;
            }
            if (fileSnapshots.size() > MAX_FILE_SNAPSHOTS) {
                fileSnapshots.clear();
            }
            fileSnapshots.put(snapshotKey(root, file), computeFileState(file));
        } catch (IOException e) {
            log.debug("记录文件快照失败: {}, {}", file, e.getMessage());
        }
    }

    private void forgetFileSnapshot(Path root, Path file) {
        if (root == null || file == null) {
            return;
        }
        fileSnapshots.remove(snapshotKey(root, file));
    }

    /** 供撤回等外部写入路径刷新快照，避免后续 edit_file 误报“自上次读取后被修改” */
    void rememberFileState(String workspaceRoot, String relativePath) {
        try {
            Path root = Paths.get(workspaceRoot);
            Path file = resolveInWorkspace(root, relativePath);
            if (Files.isRegularFile(file)) {
                rememberFileSnapshot(root, file);
            } else {
                forgetFileSnapshot(root, file);
            }
        } catch (Exception e) {
            log.debug("刷新文件快照失败: {}, {}", relativePath, e.getMessage());
        }
    }

    private FileState captureState(Path file, String relativePath) {
        try {
            return computeFileState(file);
        } catch (IOException e) {
            throw new BusinessException("读取文件状态失败：" + relativePath + "：" + e.getMessage());
        }
    }

    private void verifyExpectedState(FileState actual, String relativePath,
                                     String expectedHash, Long expectedMtime) {
        boolean hashProvided = expectedHash != null && !expectedHash.isBlank();
        if (!hashProvided && expectedMtime == null) {
            return;
        }
        boolean hashMismatch = hashProvided
                && !expectedHash.trim().equalsIgnoreCase(actual.sha256());
        boolean mtimeMismatch = expectedMtime != null && expectedMtime != actual.mtimeMillis();
        if (hashMismatch || mtimeMismatch) {
            throw new BusinessException("文件已被外部修改，已拒绝写入：" + relativePath
                    + "（预期 mtime=" + expectedMtime + "，实际 mtime=" + actual.mtimeMillis()
                    + "，实际 hash=" + actual.sha256()
                    + "）。请重新 read_file 获取最新内容后再编辑");
        }
    }

    private void verifySnapshotMatches(Path root, Path file, String relativePath, FileState actual) {
        FileState snapshot = fileSnapshots.get(snapshotKey(root, file));
        if (snapshot != null && !snapshot.sameAs(actual)) {
            throw new BusinessException("文件已被外部修改，已拒绝写入：" + relativePath
                    + "（上次读取后 mtime/size/hash 发生变化）。请重新 read_file 确认最新内容后再编辑");
        }
    }

    private FileState verifyEditableState(Path root, Path file, String relativePath,
                                          String expectedHash, Long expectedMtime) {
        FileState actual = captureState(file, relativePath);
        verifyExpectedState(actual, relativePath, expectedHash, expectedMtime);
        verifySnapshotMatches(root, file, relativePath, actual);
        return actual;
    }

    private void verifyUnchangedBeforeCommit(Path file, String relativePath, FileState initial) {
        FileState current = captureState(file, relativePath);
        if (!initial.sameAs(current)) {
            throw new BusinessException("写入期间文件被外部修改，已中止写入：" + relativePath
                    + "。请重新 read_file 后再编辑");
        }
    }

    // ==================== 沙箱工具方法 ====================

    /**
     * 把相对路径解析为工作区内的绝对路径，并做越界校验。
     * @param workspaceRoot 工作区根目录（绝对路径）
     * @param relativePath  相对路径（允许 "" 或 "." 表示根目录）
     * @return 规范化后的绝对路径
     * @throws BusinessException 路径逃逸或不存在
     */
    public Path resolveInWorkspace(Path workspaceRoot, String relativePath) {
        if (workspaceRoot == null) {
            throw new BusinessException("工作区未绑定，请先在项目设置中选择文件夹");
        }
        String rel = (relativePath == null || relativePath.isBlank()) ? "." : relativePath;
        Path root = workspaceRoot.toAbsolutePath().normalize();
        Path target = root.resolve(rel).normalize();
        if (!target.startsWith(root)) {
            throw new BusinessException("路径越界，拒绝访问：" + relativePath);
        }
        try {
            Path realRoot = root.toRealPath();
            if (Files.exists(target, LinkOption.NOFOLLOW_LINKS)) {
                // 已存在的文件、目录和符号链接都必须解析真实位置，不能只靠 normalize。
                Path realTarget = target.toRealPath();
                if (!realTarget.startsWith(realRoot)) {
                    throw new BusinessException("路径通过符号链接越界，拒绝访问：" + relativePath);
                }
            } else {
                // 新建目标尚不存在：解析最近的已存在祖先，防止其父目录是指向工作区外的软链接。
                Path ancestor = target.getParent();
                while (ancestor != null && !Files.exists(ancestor, LinkOption.NOFOLLOW_LINKS)) {
                    ancestor = ancestor.getParent();
                }
                if (ancestor == null) {
                    throw new BusinessException("路径不存在且无法确认工作区边界：" + relativePath);
                }
                Path realAncestor = ancestor.toRealPath();
                if (!realAncestor.startsWith(realRoot)) {
                    throw new BusinessException("父目录通过符号链接越界，拒绝访问：" + relativePath);
                }
            }
            // 保留调用方使用的路径形式；上面的 realpath 校验已拒绝所有越界目标。
            return target;
        } catch (IOException e) {
            throw new BusinessException("无法解析工作区真实路径：" + e.getMessage());
        }
    }

    /**
     * 工具落盘目录只读保护：工作区写入/编辑/新建/重命名/删除不得把 toolSpillDir 作为目标。
     * 仅当工作区恰好包含落盘目录（例如把用户主目录当工作区）时才会命中；默认数据目录在工作区外。
     */
    private void assertNotToolSpillWriteTarget(Path target) {
        if (target == null || toolSpillDir == null || toolSpillDir.isBlank()) {
            return;
        }
        Path spillRoot;
        try {
            spillRoot = Path.of(toolSpillDir).toAbsolutePath().normalize();
        } catch (InvalidPathException e) {
            return;
        }
        Path normalized = target.toAbsolutePath().normalize();
        // 双向包含：命中落盘目录本身/内部，或命中其祖先目录（递归删除父目录会连带删除落盘结果）
        if (isSameOrRelatedPath(normalized, spillRoot)) {
            throw new BusinessException("工具落盘结果只读，禁止写入/修改/删除：" + normalized);
        }
        try {
            if (!Files.exists(spillRoot)) {
                return;
            }
            Path realSpill = spillRoot.toRealPath();
            // 对尚不存在的目标也解析最近存在祖先的符号链接，防止通过软链接父目录绕过只读保护
            Path realTarget = realPathBestEffort(normalized);
            if (isSameOrRelatedPath(realTarget, realSpill)) {
                throw new BusinessException("工具落盘结果只读，禁止写入/修改/删除：" + normalized);
            }
        } catch (IOException ignored) {
            // 真实路径无法解析时规范化路径检查已覆盖；不阻断普通工作区写入
        }
    }

    /** 两个路径相同或互为祖先/后代 */
    private static boolean isSameOrRelatedPath(Path a, Path b) {
        return a.startsWith(b) || b.startsWith(a);
    }

    /** 解析目标真实路径；目标不存在时沿最近存在的祖先解析符号链接，再拼回剩余路径 */
    private static Path realPathBestEffort(Path target) {
        Path cursor = target;
        Path suffix = null;
        while (cursor != null && !Files.exists(cursor)) {
            Path name = cursor.getFileName();
            if (name == null) break;
            suffix = suffix == null ? name : name.resolve(suffix);
            cursor = cursor.getParent();
        }
        if (cursor == null) {
            return target;
        }
        try {
            Path real = cursor.toRealPath();
            return suffix == null ? real : real.resolve(suffix);
        } catch (IOException e) {
            return target;
        }
    }

    /** 校验文件是否为可读取的文本类型：二进制黑名单拒绝、已知文本放行、未知按前 8KB NUL 探测 */
    private void assertReadableText(Path file) {
        String name = file.getFileName().toString().toLowerCase();
        int dot = name.lastIndexOf('.');
        String ext = dot >= 0 ? name.substring(dot + 1) : "";
        if (!ext.isEmpty() && BINARY_EXTENSIONS.contains(ext)) {
            throw new BusinessException("不支持读取的文件类型：" + ext);
        }
        if (!ext.isEmpty() && TEXT_EXTENSIONS.contains(ext)) {
            return;
        }
        if (!hasNoNulByte(file)) {
            throw new BusinessException("不支持读取的文件类型：" + (ext.isEmpty() ? "无扩展名二进制" : ext));
        }
    }

    /** 读取文件前 8KB 检查是否含 NUL 字节（0x00）；读不到内容视为二进制并拒绝 */
    private static boolean hasNoNulByte(Path file) {
        byte[] head = new byte[TEXT_PROBE_BYTES];
        int n;
        try (var in = Files.newInputStream(file)) {
            n = in.read(head);
        } catch (IOException e) {
            return false;
        }
        if (n <= 0) {
            return true;
        }
        for (int i = 0; i < n; i++) {
            if (head[i] == 0) {
                return false;
            }
        }
        return true;
    }

    // ==================== 核心操作 ====================

    /** 列出工作区目录内容（非递归） */
    public List<FileNode> listDir(String workspaceRoot, String relativePath) {
        return listDir(workspaceRoot, relativePath, false);
    }

    /**
     * 列出目录内容；{@code compact} 为 true 时按 IDE 习惯合并「单链目录」：
     * 目录下只有一个子目录时一路合并，名称变成「一级包.二级包」，路径指向最深的那个目录。
     */
    public List<FileNode> listDir(String workspaceRoot, String relativePath, boolean compact) {
        Path root = Paths.get(workspaceRoot);
        Path dir = resolveInWorkspace(root, relativePath);
        if (!Files.isDirectory(dir)) {
            throw new BusinessException("不是文件夹：" + relativePath);
        }
        List<FileNode> nodes = new ArrayList<>();
        try (Stream<Path> stream = Files.list(dir)) {
            Iterator<Path> it = stream.iterator();
            while (it.hasNext()) {
                Path p = it.next();
                try {
                    // 目录项也可能是指向工作区外的软链接，属性读取前同样校验真实路径。
                    resolveInWorkspace(root, root.relativize(p).toString());
                    BasicFileAttributes attr = Files.readAttributes(p, BasicFileAttributes.class);
                    // 与搜索/索引共用同一份忽略规则：版本库/依赖/构建产物不在资源管理器里展示
                    if (attr.isDirectory() && WorkspaceIgnoreRules.isIgnoredDirectoryName(p.getFileName().toString())) continue;
                    FileNode node = new FileNode(
                            p.getFileName().toString(),
                            attr.isDirectory(),
                            attr.isDirectory() ? -1L : attr.size(),
                            attr.lastModifiedTime().toMillis(),
                            // 相对于工作区的路径，方便前端再次请求
                            root.relativize(p).toString().replace('\\', '/')
                    );
                    nodes.add(compact && attr.isDirectory() ? compactDir(root, node) : node);
                } catch (IOException | BusinessException e) {
                    // 单个文件读属性失败或真实路径越界时跳过，不影响整个列表
                    log.debug("跳过无法安全读取属性的文件: {}", p);
                }
            }
        } catch (IOException e) {
            throw new BusinessException("读取目录失败：" + e.getMessage());
        }
        // 目录排前面，再按名称排序
        nodes.sort(Comparator.comparing(FileNode::isDirectory).reversed()
                .thenComparing(FileNode::name, String.CASE_INSENSITIVE_ORDER));
        return nodes;
    }

    private static final int MAX_COMPACT_DEPTH = 12;

    /** 目录下唯一的子目录（跳过被忽略的目录）；子项多于一个或不是目录时返回 null */
    private Path singleChildDir(Path root, Path dir) {
        Path only = null;
        try (Stream<Path> stream = Files.list(dir)) {
            Iterator<Path> it = stream.iterator();
            while (it.hasNext()) {
                Path child = it.next();
                if (WorkspaceIgnoreRules.isIgnoredDirectoryName(child.getFileName().toString())) continue;
                if (only != null) return null;
                only = child;
            }
        } catch (IOException e) {
            return null;
        }
        if (only == null || !Files.isDirectory(only)) return null;
        try {
            // 子目录同样不能是越界软链接
            resolveInWorkspace(root, root.relativize(only).toString());
        } catch (BusinessException e) {
            return null;
        }
        return only;
    }

    private FileNode compactDir(Path root, FileNode node) {
        StringBuilder label = new StringBuilder(node.name());
        FileNode current = node;
        for (int depth = 0; depth < MAX_COMPACT_DEPTH; depth++) {
            Path next = singleChildDir(root, root.resolve(current.relativePath()));
            if (next == null) break;
            String relative = root.relativize(next).toString().replace('\\', '/');
            long modified;
            try {
                modified = Files.getLastModifiedTime(next).toMillis();
            } catch (IOException e) {
                modified = current.modifiedTime();
            }
            label.append('.').append(next.getFileName().toString());
            current = new FileNode(next.getFileName().toString(), true, -1L, modified, relative);
        }
        if (current == node) return node;
        return new FileNode(label.toString(), true, -1L, current.modifiedTime(), current.relativePath());
    }

    /** 读取工作区文件内容（文本，带大小上限） */
    public String readFile(String workspaceRoot, String relativePath) {
        Path root = Paths.get(workspaceRoot);
        Path file = resolveInWorkspace(root, relativePath);
        if (!Files.exists(file) || Files.isDirectory(file)) {
            throw new BusinessException("文件不存在：" + relativePath);
        }
        assertReadableText(file);
        String text = readWholeText(file);
        rememberFileSnapshot(root, file);
        return text;
    }

    /**
     * 按行区间读取文件；传入 offset/limit 时无论文件大小都只返回请求的行区间（带行号），
     * 模型可以精确查看指定行而不必把整文件塞回上下文。
     *
     * @param offsetLine 起始行（1-based，含）；null 或 &lt;=0 表示从第一行开始
     * @param limitLines 最多读取行数；null 或 &lt;=0 表示读到文件末尾
     * @return 带行号的文本（形如 {@code 42| 代码}）
     */
    public String readFile(String workspaceRoot, String relativePath, Integer offsetLine, Integer limitLines) {
        boolean hasOffset = offsetLine != null && offsetLine > 0;
        boolean hasLimit = limitLines != null && limitLines > 0;
        if (!hasOffset && !hasLimit) {
            return readFile(workspaceRoot, relativePath);
        }
        Path root = Paths.get(workspaceRoot);
        Path file = resolveInWorkspace(root, relativePath);
        if (!Files.exists(file) || Files.isDirectory(file)) {
            throw new BusinessException("文件不存在：" + relativePath);
        }
        assertReadableText(file);
        String text = readRangeText(file, offsetLine, limitLines);
        rememberFileSnapshot(root, file);
        return text;
    }

    /**
     * 只读回读工具落盘结果（严格白名单）。
     *
     * <p>仅允许 {@code spillDir} 内真实存在的 {@code tool-*.txt} 普通文件，支持 offset/limit 分段读取；
     * 路径越界、符号链接跳出、非工具结果文件名一律拒绝。本方法不记录工作区快照，
     * 工作区写入/编辑/删除链路也会拒绝把落盘目录当作可写目标。</p>
     */
    public String readToolSpillFile(String spillDir, String rawPath, Integer offsetLine, Integer limitLines) {
        if (spillDir == null || spillDir.isBlank()) {
            throw new BusinessException("工具结果目录未配置：" + rawPath);
        }
        Path normalizedRoot;
        try {
            normalizedRoot = Path.of(spillDir).toAbsolutePath().normalize();
        } catch (InvalidPathException e) {
            throw new BusinessException("工具结果目录不合法：" + spillDir);
        }
        if (!Files.isDirectory(normalizedRoot)) {
            throw new BusinessException("工具结果文件不存在：" + rawPath);
        }
        Path realRoot;
        try {
            realRoot = normalizedRoot.toRealPath();
        } catch (IOException e) {
            throw new BusinessException("无法解析工具结果目录：" + e.getMessage());
        }
        Path file = resolveInToolSpill(normalizedRoot, realRoot, rawPath);
        assertReadableText(file);
        boolean hasOffset = offsetLine != null && offsetLine > 0;
        boolean hasLimit = limitLines != null && limitLines > 0;
        return (hasOffset || hasLimit)
                ? readRangeText(file, offsetLine, limitLines)
                : readWholeText(file);
    }

    /** 整文件读取（文本，受 maxReadBytes 上限约束） */
    private String readWholeText(Path file) {
        try {
            long size = Files.size(file);
            if (size > maxReadBytes) {
                // 超限：只读前 maxReadBytes 字节并提示
                byte[] bytes = new byte[maxReadBytes];
                String text;
                try (var in = Files.newInputStream(file)) {
                    int read = in.read(bytes);
                    text = new String(bytes, 0, read, StandardCharsets.UTF_8);
                }
                return text + "\n\n[文件过大，已截断到 " + maxReadBytes + " 字节，完整内容请直接在编辑器查看]";
            }
            return Files.readString(file, StandardCharsets.UTF_8);
        } catch (IOException e) {
            throw new BusinessException("读取文件失败：" + e.getMessage());
        }
    }

    /** 按行区间读取（受 maxReadBytes 预算约束），返回带行号文本 */
    private String readRangeText(Path file, Integer offsetLine, Integer limitLines) {
        int start = (offsetLine != null && offsetLine > 0) ? offsetLine : 1;
        int limit = (limitLines != null && limitLines > 0) ? limitLines : Integer.MAX_VALUE;
        StringBuilder sb = new StringBuilder();
        int lineNo = 0;
        int collected = 0;
        boolean truncated = false;
        try (BufferedReader reader = Files.newBufferedReader(file, StandardCharsets.UTF_8)) {
            String line;
            while ((line = reader.readLine()) != null) {
                lineNo++;
                if (lineNo < start) continue;
                if (collected >= limit) break;
                // 和整文件读取共用同一预算，避免一次 range 请求把上下文撑爆
                if (maxReadBytes > 0 && sb.length() >= maxReadBytes) {
                    truncated = true;
                    break;
                }
                sb.append(lineNo).append("| ").append(line).append('\n');
                collected++;
            }
        } catch (IOException e) {
            throw new BusinessException("读取文件失败：" + e.getMessage());
        }
        if (collected == 0) {
            return "（第 " + start + " 行开始没有内容：文件共 " + lineNo + " 行）";
        }
        if (truncated) {
            sb.append("\n[已到本次读取上限，请用 offset 继续读取后续行]");
        }
        return sb.toString();
    }

    /** 工具落盘结果白名单解析：规范化路径位于落盘目录内、文件名 tool-*.txt、真实路径不越界 */
    private Path resolveInToolSpill(Path normalizedRoot, Path realRoot, String rawPath) {
        if (rawPath == null || rawPath.isBlank()) {
            throw new BusinessException("工具结果路径不能为空");
        }
        try {
            Path raw = Path.of(rawPath);
            Path target = raw.isAbsolute() ? raw.normalize() : normalizedRoot.resolve(raw).normalize();
            if (!target.startsWith(normalizedRoot)) {
                throw new BusinessException("路径越界，拒绝访问工具落盘目录之外的路径：" + rawPath);
            }
            // 落盘结果只写在落盘目录根下：拒绝通过子目录扩大白名单范围
            if (!normalizedRoot.equals(target.getParent())) {
                throw new BusinessException("只允许读取工具落盘目录根下的结果文件：" + rawPath);
            }
            String name = target.getFileName() == null ? "" : target.getFileName().toString();
            if (!name.startsWith("tool-") || !name.endsWith(".txt")) {
                throw new BusinessException("只允许读取工具落盘结果（tool-*.txt）：" + rawPath);
            }
            if (!Files.isRegularFile(target, LinkOption.NOFOLLOW_LINKS)) {
                throw new BusinessException("工具结果文件不存在：" + rawPath);
            }
            Path realTarget = target.toRealPath();
            if (!realTarget.startsWith(realRoot) || !realRoot.equals(realTarget.getParent())) {
                throw new BusinessException("路径通过符号链接越过工具落盘目录，拒绝访问：" + rawPath);
            }
            return realTarget;
        } catch (InvalidPathException e) {
            throw new BusinessException("工具结果路径不合法：" + rawPath);
        } catch (IOException e) {
            throw new BusinessException("读取工具结果失败：" + e.getMessage());
        }
    }

    /** 写入/创建文件（覆盖）；返回旧内容 blob hash（新建/熔断/未启用 blob 时为 null） */
    public String writeFile(String workspaceRoot, String relativePath, String content) {
        return writeFileInternal(workspaceRoot, relativePath, content, false).oldBlobHash();
    }

    /** 供 write_file 工具使用：延后完成 WAL，待 PendingFileChange 落库后调用 {@link #completeWal} */
    public WriteOutcome writeFileTracked(String workspaceRoot, String relativePath, String content) {
        return writeFileInternal(workspaceRoot, relativePath, content, true);
    }

    private WriteOutcome writeFileInternal(String workspaceRoot, String relativePath, String content,
                                           boolean deferWal) {
        if (content == null) content = "";
        if (content.getBytes(StandardCharsets.UTF_8).length > maxWriteBytes) {
            throw new BusinessException("文件内容超过 " + maxWriteBytes + " 字节限制");
        }
        Path root = Paths.get(workspaceRoot);
        Path file = resolveInWorkspace(root, relativePath);
        assertNotToolSpillWriteTarget(file);
        boolean existed = Files.isRegularFile(file);
        String oldHash = null;
        String oldBlobHash = null;
        if (existed) {
            try {
                oldHash = sha256File(file);
            } catch (IOException e) {
                throw new BusinessException("读取文件状态失败：" + e.getMessage());
            }
            oldBlobHash = storeOldBlob(root, file);
        }
        String newHash = sha256Hex(content);
        Path walBackup = blobStore == null && existed ? file : null;
        FileWriteWalEntry walEntry = walBegin(root, file, walRelative(root, file),
                existed ? "modify" : "create", "write_file", walBackup,
                oldHash, newHash, null, oldBlobHash);
        try {
            // 自动创建父目录
            Path parent = file.getParent();
            if (parent != null && !Files.exists(parent)) {
                Files.createDirectories(parent);
            }
            Files.writeString(file, content, StandardCharsets.UTF_8,
                    StandardOpenOption.CREATE, StandardOpenOption.TRUNCATE_EXISTING, StandardOpenOption.WRITE);
            rememberFileSnapshot(root, file);
            if (!deferWal) {
                walComplete(root, walEntry);
            }
            log.info("工作区写入文件: {}", relativePath);
            return new WriteOutcome(oldBlobHash, walEntry == null ? null : walEntry.getId());
        } catch (IOException e) {
            walAbort(root, walEntry);
            throw new BusinessException("写入文件失败：" + e.getMessage());
        }
    }

    /**
     * 编辑链路专用读取：返回完整内容，绝不截断。
     *
     * <p>对外 {@link #readFile} 会在超过读上限时截断并追加提示，用于上下文预算；
     * 但编辑必须基于完整内容，否则会把截断后的字符串写回文件。超过写上限时
     * 显式拒绝，而不是静默损坏文件。</p>
     */
    public String readFileForEdit(String workspaceRoot, String relativePath) {
        Path root = Paths.get(workspaceRoot);
        Path file = resolveInWorkspace(root, relativePath);
        if (!Files.exists(file) || Files.isDirectory(file)) {
            throw new BusinessException("文件不存在：" + relativePath);
        }
        assertReadableText(file);
        try {
            long size = Files.size(file);
            if (size > maxWriteBytes) {
                throw new BusinessException("文件超过编辑上限 " + maxWriteBytes + " 字节（当前 " + size
                        + " 字节），edit_file 不支持整文件替换；请改用 run_command 或先拆分文件");
            }
            return Files.readString(file, StandardCharsets.UTF_8);
        } catch (IOException e) {
            throw new BusinessException("读取文件失败：" + e.getMessage());
        }
    }

    /**
     * 精确编辑：要求 oldText 在文件中唯一匹配（或显式 replaceAll=true），
     * 流式扫描与写入，不整文件载入内存，支持大文件局部修改。
     */
    public String editFile(String workspaceRoot, String relativePath, String oldText, String newText) {
        editFile(workspaceRoot, relativePath, oldText, newText, false);
        return "替换成功";
    }

    /**
     * 一次编辑的结果：匹配到多少处、实际替换了多少处；同时带前后 hash、逆补丁步骤（仅旧路径兼容）、
     * 旧内容 blob hash 与熔断原因。
     */
    public record EditOutcome(int occurrences, int replaced, String oldHash, String newHash,
                              FileInversePatch.Step inverseStep, String oldBlobHash,
                              String revertUnsupportedReason, String walEntryId) {
        public EditOutcome(int occurrences, int replaced) {
            this(occurrences, replaced, null, null, null, null, null, null);
        }
    }

    /** write_file 落盘结果：旧内容 blob hash + 待审查记录落库后再完成的 WAL id */
    public record WriteOutcome(String oldBlobHash, String walEntryId) {
    }

    private record MatchScan(int occurrences, List<Integer> lines) {}

    /** 多处匹配提示里最多展示的行号数量 */
    private static final int MAX_MATCH_LINE_HINTS = 5;

    /**
     * 精确编辑，可选替换全部匹配。
     *
     * <p>第一遍流式统计匹配次数与行号，第二遍流式写入临时文件后原子替换原文件，
     * 内存占用只与 oldText 长度和固定缓冲区有关，不随文件大小增长。</p>
     *
     * @param replaceAll true 替换所有匹配；false 要求唯一匹配，多处匹配时拒绝并提示扩大 oldText 或显式 replaceAll
     */
    public EditOutcome editFile(String workspaceRoot, String relativePath, String oldText,
                                String newText, boolean replaceAll) {
        return editFile(workspaceRoot, relativePath, oldText, newText, replaceAll, null, null);
    }

    /**
     * 精确编辑（带外部修改校验）：编辑前后校验 mtime + size + SHA-256，
     * 发现与最近读取快照或调用方预期不一致时拒绝写入。
     */
    public EditOutcome editFile(String workspaceRoot, String relativePath, String oldText,
                                String newText, boolean replaceAll,
                                String expectedHash, Long expectedMtime) {
        return editFileInternal(workspaceRoot, relativePath, oldText, newText, replaceAll,
                expectedHash, expectedMtime, false);
    }

    /** 供 edit_file 工具使用：延后完成 WAL，待 PendingFileChange 落库后调用 {@link #completeWal} */
    public EditOutcome editFileDeferred(String workspaceRoot, String relativePath, String oldText,
                                        String newText, boolean replaceAll,
                                        String expectedHash, Long expectedMtime) {
        return editFileInternal(workspaceRoot, relativePath, oldText, newText, replaceAll,
                expectedHash, expectedMtime, true);
    }

    private EditOutcome editFileInternal(String workspaceRoot, String relativePath, String oldText,
                                         String newText, boolean replaceAll,
                                         String expectedHash, Long expectedMtime, boolean deferWal) {
        if (oldText == null || oldText.isEmpty()) {
            throw new BusinessException("待替换的原文不能为空");
        }
        Path root = Paths.get(workspaceRoot);
        Path file = resolveInWorkspace(root, relativePath);
        assertNotToolSpillWriteTarget(file);
        if (!Files.exists(file) || Files.isDirectory(file)) {
            throw new BusinessException("文件不存在：" + relativePath);
        }
        assertReadableText(file);
        long size;
        try {
            size = Files.size(file);
        } catch (IOException e) {
            throw new BusinessException("读取文件失败：" + e.getMessage());
        }
        long limit = maxEditBytes > 0 ? maxEditBytes : Long.MAX_VALUE;
        if (size > limit) {
            throw new BusinessException("文件超过编辑上限 " + limit + " 字节（当前 " + size
                    + " 字节），请先拆分文件或仅修改必要部分");
        }
        // 编辑前冲突检测：读取快照 / expectedHash / expectedMtime 任一不匹配都拒绝写入
        FileState initialState = verifyEditableState(root, file, relativePath, expectedHash, expectedMtime);

        String effectiveOldText = oldText;
        String effectiveNewText = newText == null ? "" : newText;
        MatchScan scan;
        try {
            scan = scanMatches(file, effectiveOldText);
            if (scan.occurrences() == 0) {
                String[] adapted = adaptLineEndings(file, effectiveOldText, effectiveNewText);
                if (adapted != null) {
                    MatchScan retry = scanMatches(file, adapted[0]);
                    if (retry.occurrences() > 0) {
                        scan = retry;
                        effectiveOldText = adapted[0];
                        effectiveNewText = adapted[1];
                    }
                }
            }
        } catch (IOException e) {
            throw new BusinessException("读取文件失败：" + e.getMessage());
        }
        if (scan.occurrences() == 0) {
            throw new BusinessException("文件中找不到指定的原文片段，无法替换：" + relativePath
                    + "（请先用 read_file 查看实际内容，注意缩进与换行需完全一致）");
        }
        if (scan.occurrences() > 1 && !replaceAll) {
            throw new BusinessException("在 " + relativePath + " 中找到 " + scan.occurrences()
                    + " 处相同原文（第 " + formatMatchLines(scan.lines(), scan.occurrences()) + " 行），"
                    + "已拒绝写入：请扩大 oldText 范围使其唯一，或设置 replaceAll=true 全部替换");
        }

        String replacement = effectiveNewText;
        StagedWrite staged;
        try {
            staged = stageStreamingReplace(root, file, relativePath, effectiveOldText, replacement, replaceAll);
        } catch (IOException e) {
            throw new BusinessException("生成编辑结果失败：" + e.getMessage());
        }
        String oldHash = initialState.sha256();
        String newHash;
        try {
            newHash = sha256File(staged.temp());
        } catch (IOException e) {
            cleanupTemps(List.of(staged.temp()));
            throw new BusinessException("计算编辑结果校验和失败：" + e.getMessage());
        }
        // 写入顺序：先写旧内容 blob 并 fsync，再写 WAL（携带 oldBlobHash），最后原子替换文件
        String oldBlobHash;
        try {
            verifyUnchangedBeforeCommit(file, relativePath, initialState);
            oldBlobHash = storeOldBlob(root, file);
        } catch (RuntimeException e) {
            cleanupTemps(List.of(staged.temp()));
            throw e;
        } catch (Exception e) {
            cleanupTemps(List.of(staged.temp()));
            throw new BusinessException("写入前校验失败：" + e.getMessage());
        }
        String unsupportedReason = blobStore != null && oldBlobHash == null
                ? unsupportedReasonFor(file) : null;
        Path walBackup = blobStore == null ? file : null;
        FileWriteWalEntry walEntry = walBegin(root, staged.target(), walRelative(root, staged.target()),
                "modify", "edit_file", walBackup, oldHash, newHash, null, oldBlobHash);
        try {
            // 写入窗口再校验一次：扫描/生成临时文件期间若被外部改动则中止，原文件保持完整
            verifyUnchangedBeforeCommit(file, relativePath, initialState);
            commit(staged.temp(), staged.target());
        } catch (Exception e) {
            walAbort(root, walEntry);
            try {
                Files.deleteIfExists(staged.temp());
            } catch (IOException ignored) {
                // 临时文件清理失败不影响主错误
            }
            if (e instanceof BusinessException businessException) {
                throw businessException;
            }
            throw new BusinessException("替换写入失败：" + e.getMessage());
        }
        rememberFileSnapshot(root, staged.target());
        if (!deferWal) {
            walComplete(root, walEntry);
        }
        int replacedCount = replaceAll ? scan.occurrences() : 1;
        FileInversePatch.Step step = new FileInversePatch.Step(oldHash, newHash,
                staged.inverseOperations());
        return new EditOutcome(scan.occurrences(), replacedCount, oldHash, newHash, step,
                oldBlobHash, unsupportedReason, walEntry == null ? null : walEntry.getId());
    }

    private static String formatMatchLines(List<Integer> lines, int occurrences) {
        List<Integer> unique = new ArrayList<>();
        for (Integer line : lines) {
            if (line != null && !unique.contains(line)) {
                unique.add(line);
            }
        }
        String joined = unique.stream().map(String::valueOf).reduce((a, b) -> a + "、" + b).orElse("?");
        return occurrences > lines.size() ? joined + " 等" : joined;
    }

    /** 流式扫描文件匹配次数与首次若干匹配所在行号（1 起始），不整文件读入 */
    private MatchScan scanMatches(Path file, String pattern) throws IOException {
        int occurrences = 0;
        List<Integer> lines = new ArrayList<>();
        int overlap = pattern.length() - 1;
        String carry = "";
        long linesBefore = 0;
        try (java.io.Reader reader = Files.newBufferedReader(file, StandardCharsets.UTF_8)) {
            char[] buffer = new char[8192];
            while (true) {
                int read = reader.read(buffer);
                boolean eof = read < 0;
                if (eof && carry.isEmpty()) {
                    break;
                }
                String data = eof ? carry : carry + new String(buffer, 0, Math.max(read, 0));
                int from = 0;
                int idx;
                while ((idx = data.indexOf(pattern, from)) >= 0) {
                    occurrences++;
                    if (lines.size() < MAX_MATCH_LINE_HINTS) {
                        long line = linesBefore + countNewlines(data, 0, idx) + 1;
                        lines.add((int) Math.min(Integer.MAX_VALUE, line));
                    }
                    from = idx + pattern.length();
                }
                if (eof) {
                    break;
                }
                int drop = Math.max(0, data.length() - overlap);
                linesBefore += countNewlines(data, 0, drop);
                carry = data.substring(drop);
            }
        }
        return new MatchScan(occurrences, lines);
    }

    private enum LineEnding { CRLF, LF, NONE }

    /** 探测文件换行风格；混合换行或无换行返回 NONE，不做自动适配以免改变原有风格 */
    private static LineEnding detectLineEnding(Path file) throws IOException {
        boolean crlf = false;
        boolean lf = false;
        boolean prevCr = false;
        try (java.io.Reader reader = Files.newBufferedReader(file, StandardCharsets.UTF_8)) {
            char[] buffer = new char[8192];
            int read;
            while ((read = reader.read(buffer)) >= 0) {
                for (int i = 0; i < read; i++) {
                    char c = buffer[i];
                    if (c == '\n') {
                        if (prevCr) {
                            crlf = true;
                        } else {
                            lf = true;
                        }
                        if (crlf && lf) {
                            return LineEnding.NONE;
                        }
                    }
                    prevCr = c == '\r';
                }
            }
        }
        if (crlf) {
            return LineEnding.CRLF;
        }
        return lf ? LineEnding.LF : LineEnding.NONE;
    }

    /**
     * 文件换行风格与入参不一致时（入参 LF 改 CRLF 文件，或反过来），在原样匹配 0 处后适配
     * oldText/newText 再重扫；替换内容沿用文件原有换行风格，不污染 git diff。
     */
    private static String[] adaptLineEndings(Path file, String oldText, String newText) throws IOException {
        LineEnding ending = detectLineEnding(file);
        if (ending == LineEnding.CRLF && oldText.indexOf('\n') >= 0 && oldText.indexOf('\r') < 0) {
            return new String[]{toCrlf(oldText), toCrlf(newText)};
        }
        if (ending == LineEnding.LF && oldText.indexOf("\r\n") >= 0) {
            return new String[]{toLf(oldText), toLf(newText)};
        }
        return null;
    }

    /** 把单独的 LF 转成 CRLF；已有的 CRLF 保持不变，不产生 \r\r\n */
    private static String toCrlf(String text) {
        if (text == null || text.indexOf('\n') < 0) {
            return text;
        }
        StringBuilder sb = new StringBuilder(text.length() + 16);
        for (int i = 0; i < text.length(); i++) {
            char c = text.charAt(i);
            if (c == '\n' && (i == 0 || text.charAt(i - 1) != '\r')) {
                sb.append("\r\n");
            } else {
                sb.append(c);
            }
        }
        return sb.toString();
    }

    private static String toLf(String text) {
        return text == null ? null : text.replace("\r\n", "\n");
    }

    private static long countNewlines(CharSequence data, int from, int to) {
        long count = 0;
        for (int i = from; i < to; i++) {
            if (data.charAt(i) == '\n') {
                count++;
            }
        }
        return count;
    }

    /** 流式生成替换后的临时文件：内存占用固定，不把整文件读入字符串 */
    private StagedWrite stageStreamingReplace(Path root, Path file, String relativePath,
                                              String oldText, String replacement,
                                              boolean replaceAll) throws IOException {
        Path target = resolveInWorkspace(root, relativePath);
        Path parent = target.getParent();
        if (parent != null) {
            Files.createDirectories(parent);
        }
        Path temp = Files.createTempFile(parent, ".agentkey-edit-", ".tmp");
        try {
            int overlap = oldText.length() - 1;
            String carry = "";
            long replaced = 0;
            long writtenChars = 0;
            List<FileInversePatch.Operation> inverseOperations = new ArrayList<>();
            try (java.io.Reader reader = Files.newBufferedReader(file, StandardCharsets.UTF_8);
                 java.io.Writer writer = Files.newBufferedWriter(temp, StandardCharsets.UTF_8,
                         StandardOpenOption.TRUNCATE_EXISTING, StandardOpenOption.WRITE)) {
                char[] buffer = new char[8192];
                while (true) {
                    int read = reader.read(buffer);
                    boolean eof = read < 0;
                    if (eof && carry.isEmpty()) {
                        break;
                    }
                    String data = eof ? carry : carry + new String(buffer, 0, Math.max(read, 0));
                    int cursor = 0;
                    int from = 0;
                    int idx;
                    while ((idx = data.indexOf(oldText, from)) >= 0) {
                        boolean doReplace = replaceAll || replaced == 0;
                        if (doReplace) {
                            writer.write(data, cursor, idx - cursor);
                            writtenChars += idx - cursor;
                            writer.write(replacement);
                            // 逆补丁坐标：本次写入的新文本在输出文件中的起始字符位置
                            inverseOperations.add(new FileInversePatch.Operation(
                                    writtenChars, replacement.length(), oldText));
                            writtenChars += replacement.length();
                            cursor = idx + oldText.length();
                            replaced++;
                        }
                        from = idx + oldText.length();
                        if (!replaceAll && replaced > 0) {
                            break;
                        }
                    }
                    int keepTail = eof ? 0 : overlap;
                    int emitEnd = Math.max(cursor, data.length() - keepTail);
                    if (emitEnd > cursor) {
                        writer.write(data, cursor, emitEnd - cursor);
                        writtenChars += emitEnd - cursor;
                    }
                    if (eof) {
                        break;
                    }
                    carry = data.substring(emitEnd);
                }
            }
            return new StagedWrite(relativePath, temp, target, inverseOperations);
        } catch (IOException e) {
            try {
                Files.deleteIfExists(temp);
            } catch (IOException ignored) {
                // 忽略临时文件清理失败
            }
            throw e;
        } catch (RuntimeException e) {
            try {
                Files.deleteIfExists(temp);
            } catch (IOException ignored) {
                // 忽略临时文件清理失败
            }
            throw e;
        }
    }

    /** 批量编辑的单条指令；同一文件可多条，按数组顺序依次应用；expectedHash/expectedMtime 可选 */
    public record BatchEdit(String relativePath, String oldText, String newText, boolean replaceAll,
                            String expectedHash, Long expectedMtime) {
        public BatchEdit(String relativePath, String oldText, String newText, boolean replaceAll) {
            this(relativePath, oldText, newText, replaceAll, null, null);
        }
    }

    /** 单个文件在批量编辑中的结果；带前后 hash、旧内容 blob hash、熔断原因与旧逆补丁步骤 */
    public record FileEditOutcome(String relativePath, int occurrences, int replaced,
                                  String oldHash, String newHash,
                                  List<FileInversePatch.Step> inverseSteps,
                                  String oldBlobHash, String revertUnsupportedReason,
                                  String walEntryId) {
        public FileEditOutcome(String relativePath, int occurrences, int replaced) {
            this(relativePath, occurrences, replaced, null, null, List.of(), null, null, null);
        }
    }

    /** 单次批量编辑的条数与文件数上限，按影响面控制，避免一次改动过多难以审查 */
    private static final int MAX_BATCH_EDITS = 40;
    private static final int MAX_BATCH_FILES = 12;

    /** 路径已解析、基础字段已校验的编辑指令 */
    private record ResolvedEdit(String relativePath, String oldText, String newText, boolean replaceAll,
                                String expectedHash, Long expectedMtime) {}

    /** 暂存待提交的临时文件；原文件在 commit 之前完全不被触碰 */
    private record StagedWrite(String relativePath, Path temp, Path target,
                               List<FileInversePatch.Operation> inverseOperations) {
        private StagedWrite(String relativePath, Path temp, Path target) {
            this(relativePath, temp, target, List.of());
        }
    }

    /**
     * 一次修改多个文件（批量变更集）：逐文件流式校验并生成临时文件，提交前统一核对文件状态，
     * 再逐个原子 rename 提交；提交中途失败时用备份恢复已提交文件并清理全部临时文件。
     *
     * <p>任一条原文缺失/多处匹配/外部修改/提交失败都会使整批不生效（原文件保持原样或全部回滚），
     * 不把整文件载入内存。</p>
     */
    public List<FileEditOutcome> editFiles(String workspaceRoot, List<BatchEdit> edits) {
        return editFilesInternal(workspaceRoot, edits, false);
    }

    /** 供 edit_files 工具使用：延后完成批量 WAL，待各文件 PendingFileChange 落库后再逐条完成 */
    public List<FileEditOutcome> editFilesDeferred(String workspaceRoot, List<BatchEdit> edits) {
        return editFilesInternal(workspaceRoot, edits, true);
    }

    private List<FileEditOutcome> editFilesInternal(String workspaceRoot, List<BatchEdit> edits,
                                                    boolean deferWal) {
        if (edits == null || edits.isEmpty()) {
            throw new BusinessException("编辑列表不能为空");
        }
        if (edits.size() > MAX_BATCH_EDITS) {
            throw new BusinessException("单次最多修改 " + MAX_BATCH_EDITS + " 处（当前 " + edits.size() + " 处）");
        }
        Path root = Paths.get(workspaceRoot);
        Map<String, List<ResolvedEdit>> editsByFile = new LinkedHashMap<>();
        for (BatchEdit edit : edits) {
            if (edit.relativePath() == null || edit.relativePath().isBlank()) {
                throw new BusinessException("文件路径不能为空");
            }
            if (edit.oldText() == null || edit.oldText().isEmpty()) {
                throw new BusinessException("待替换的原文不能为空（" + edit.relativePath() + "）");
            }
            Path file = resolveInWorkspace(root, edit.relativePath());
            assertNotToolSpillWriteTarget(file);
            String rel = root.relativize(file).toString().replace('\\', '/');
            editsByFile.computeIfAbsent(rel, k -> new ArrayList<>()).add(new ResolvedEdit(
                    rel, edit.oldText(), edit.newText(), edit.replaceAll(),
                    edit.expectedHash(), edit.expectedMtime()));
        }
        if (editsByFile.size() > MAX_BATCH_FILES) {
            throw new BusinessException("单次最多修改 " + MAX_BATCH_FILES + " 个文件（当前 "
                    + editsByFile.size() + " 个）");
        }

        long limit = maxEditBytes > 0 ? maxEditBytes : Long.MAX_VALUE;
        Map<String, Path> targets = new LinkedHashMap<>();
        Map<String, FileState> initialStates = new LinkedHashMap<>();
        for (Map.Entry<String, List<ResolvedEdit>> entry : editsByFile.entrySet()) {
            String rel = entry.getKey();
            Path file = resolveInWorkspace(root, rel);
            if (!Files.exists(file) || Files.isDirectory(file)) {
                throw new BusinessException("文件不存在：" + rel);
            }
            assertReadableText(file);
            long size;
            try {
                size = Files.size(file);
            } catch (IOException e) {
                throw new BusinessException("读取文件失败：" + rel + "：" + e.getMessage());
            }
            if (size > limit) {
                throw new BusinessException("文件超过编辑上限 " + limit + " 字节（当前 " + size
                        + " 字节），请先拆分文件或仅修改必要部分");
            }
            FileState state = captureState(file, rel);
            for (ResolvedEdit edit : entry.getValue()) {
                verifyExpectedState(state, rel, edit.expectedHash(), edit.expectedMtime());
            }
            verifySnapshotMatches(root, file, rel, state);
            targets.put(rel, file);
            initialStates.put(rel, state);
        }

        // 逐文件流式生成结果：同一文件多条编辑通过临时文件链依次应用，全部校验通过前不触碰原文件
        Map<String, StagedWrite> finalStaged = new LinkedHashMap<>();
        Map<String, int[]> counts = new LinkedHashMap<>();
        Map<String, List<FileInversePatch.Step>> inverseStepsByFile = new LinkedHashMap<>();
        Map<String, String> finalHashes = new LinkedHashMap<>();
        List<Path> createdTemps = new ArrayList<>();
        try {
            for (Map.Entry<String, List<ResolvedEdit>> entry : editsByFile.entrySet()) {
                String rel = entry.getKey();
                Path original = targets.get(rel);
                Path source = original;
                Path sourceTemp = null;
                int occurrencesSum = 0;
                int replacedSum = 0;
                String previousHash = initialStates.get(rel).sha256();
                List<FileInversePatch.Step> steps = new ArrayList<>();
                for (ResolvedEdit edit : entry.getValue()) {
                    String effectiveOldText = edit.oldText();
                    String effectiveNewText = edit.newText() == null ? "" : edit.newText();
                    MatchScan scan;
                    try {
                        scan = scanMatches(source, effectiveOldText);
                        if (scan.occurrences() == 0) {
                            String[] adapted = adaptLineEndings(source, effectiveOldText, effectiveNewText);
                            if (adapted != null) {
                                MatchScan retry = scanMatches(source, adapted[0]);
                                if (retry.occurrences() > 0) {
                                    scan = retry;
                                    effectiveOldText = adapted[0];
                                    effectiveNewText = adapted[1];
                                }
                            }
                        }
                    } catch (IOException e) {
                        throw new BusinessException("读取文件失败：" + rel + "：" + e.getMessage());
                    }
                    if (scan.occurrences() == 0) {
                        throw new BusinessException("在 " + rel + " 中找不到原文，批量编辑未生效："
                                + preview(edit.oldText()));
                    }
                    if (scan.occurrences() > 1 && !edit.replaceAll()) {
                        throw new BusinessException("在 " + rel + " 中找到 " + scan.occurrences()
                                + " 处相同原文（第 " + formatMatchLines(scan.lines(), scan.occurrences())
                                + " 行），请扩大 oldText 范围使其唯一，或设置 replaceAll=true；批量编辑未生效");
                    }
                    occurrencesSum += scan.occurrences();
                    replacedSum += edit.replaceAll() ? scan.occurrences() : 1;
                    String replacement = effectiveNewText;
                    StagedWrite next;
                    try {
                        next = stageStreamingReplace(root, source, rel, effectiveOldText, replacement, edit.replaceAll());
                    } catch (IOException e) {
                        throw new BusinessException("生成编辑结果失败：" + rel + "：" + e.getMessage());
                    }
                    createdTemps.add(next.temp());
                    String nextHash = sha256File(next.temp());
                    steps.add(new FileInversePatch.Step(previousHash, nextHash, next.inverseOperations()));
                    previousHash = nextHash;
                    if (sourceTemp != null) {
                        try {
                            Files.deleteIfExists(sourceTemp);
                        } catch (IOException cleanupError) {
                            log.debug("临时文件清理失败 {}: {}", sourceTemp, cleanupError.getMessage());
                        }
                    }
                    source = next.temp();
                    sourceTemp = next.temp();
                }
                finalStaged.put(rel, new StagedWrite(rel, source, original));
                counts.put(rel, new int[]{occurrencesSum, replacedSum});
                inverseStepsByFile.put(rel, steps);
                finalHashes.put(rel, previousHash);
            }
        } catch (Exception e) {
            cleanupTemps(createdTemps);
            if (e instanceof BusinessException businessException) {
                throw businessException;
            }
            throw new BusinessException("批量编辑生成结果失败：" + e.getMessage());
        }

        // 提交前统一校验：任一文件在扫描/生成临时文件期间被外部修改，整批中止
        List<String> modifiedRels = new ArrayList<>();
        for (String rel : editsByFile.keySet()) {
            FileState current;
            try {
                current = computeFileState(targets.get(rel));
            } catch (IOException e) {
                cleanupTemps(createdTemps);
                throw new BusinessException("读取文件状态失败：" + rel + "：" + e.getMessage());
            }
            if (!initialStates.get(rel).sameAs(current)) {
                modifiedRels.add(rel);
            }
        }
        if (!modifiedRels.isEmpty()) {
            cleanupTemps(createdTemps);
            throw new BusinessException("写入前检测到文件被外部修改，批量编辑已中止（未写入任何文件）："
                    + String.join("、", modifiedRels) + "。请重新 read_file 确认后再编辑");
        }

        // 备份原文件，提交中途失败时逐个恢复；写前日志先落盘，全部写入完成后再标记
        Map<String, Path> backups = new LinkedHashMap<>();
        List<Path> backupTemps = new ArrayList<>();
        List<String> committed = new ArrayList<>();
        Map<String, FileWriteWalEntry> walEntries = new LinkedHashMap<>();
        Map<String, String> oldBlobHashes = new LinkedHashMap<>();
        Map<String, String> unsupportedByFile = new LinkedHashMap<>();
        String changeSetId = UUID.randomUUID().toString();
        try {
            // 1) 先把所有旧内容写入 blob 并 fsync；2) 再写 WAL 并携带 oldBlobHash；3) 最后提交文件
            if (blobStore != null) {
                for (String rel : finalStaged.keySet()) {
                    Path target = targets.get(rel);
                    String hash = storeOldBlob(root, target);
                    oldBlobHashes.put(rel, hash);
                    if (hash == null) {
                        String reason = unsupportedReasonFor(target);
                        if (reason != null) {
                            unsupportedByFile.put(rel, reason);
                        }
                    }
                }
            }
            for (Map.Entry<String, StagedWrite> stagedEntry : finalStaged.entrySet()) {
                String rel = stagedEntry.getKey();
                String oldBlobHash = oldBlobHashes.get(rel);
                Path walBackup = blobStore == null || oldBlobHash == null ? targets.get(rel) : null;
                FileWriteWalEntry wal = walBegin(root, targets.get(rel), rel, "modify", "edit_files",
                        walBackup, initialStates.get(rel).sha256(), finalHashes.get(rel),
                        changeSetId, oldBlobHash);
                if (wal != null) {
                    walEntries.put(rel, wal);
                }
            }
            for (String rel : finalStaged.keySet()) {
                if (oldBlobHashes.get(rel) != null) {
                    // 旧内容已在 blob 中，无需再复制一份临时备份；失败回滚直接从 blob 恢复
                    continue;
                }
                Path target = targets.get(rel);
                Path backup = Files.createTempFile(target.getParent(), ".agentkey-backup-", ".tmp");
                Files.copy(target, backup, StandardCopyOption.REPLACE_EXISTING);
                backups.put(rel, backup);
                backupTemps.add(backup);
            }
            for (Map.Entry<String, StagedWrite> entry : finalStaged.entrySet()) {
                String rel = entry.getKey();
                verifyUnchangedBeforeCommit(targets.get(rel), rel, initialStates.get(rel));
                commit(entry.getValue().temp(), entry.getValue().target());
                committed.add(rel);
            }
        } catch (Exception e) {
            for (String rel : committed) {
                try {
                    Path backup = backups.get(rel);
                    Path target = targets.get(rel);
                    if (backup != null && Files.exists(backup)) {
                        Files.copy(backup, target, StandardCopyOption.REPLACE_EXISTING);
                    } else if (oldBlobHashes.get(rel) != null) {
                        Path restored = blobStore.stageRestore(root, oldBlobHashes.get(rel), target);
                        commit(restored, target);
                    } else {
                        log.error("批量编辑恢复失败，缺少旧内容备份，请人工检查 {}", rel);
                        continue;
                    }
                    long mtime = initialStates.get(rel).mtimeMillis();
                    try {
                        Files.setLastModifiedTime(target, FileTime.fromMillis(mtime));
                    } catch (IOException ignored) {
                        // 恢复 mtime 失败不影响内容完整性
                    }
                } catch (Exception rollbackError) {
                    log.error("批量编辑恢复失败，请人工检查 {}: {}", rel, rollbackError.getMessage());
                }
            }
            for (FileWriteWalEntry wal : walEntries.values()) {
                walAbort(root, wal);
            }
            cleanupTemps(createdTemps);
            cleanupTemps(backupTemps);
            if (e instanceof BusinessException businessException) {
                throw businessException;
            }
            throw new BusinessException("批量编辑失败，已恢复已提交的文件：" + e.getMessage());
        }
        cleanupTemps(createdTemps);
        cleanupTemps(backupTemps);
        for (String rel : finalStaged.keySet()) {
            rememberFileSnapshot(root, targets.get(rel));
        }
        if (!deferWal) {
            for (FileWriteWalEntry wal : walEntries.values()) {
                walComplete(root, wal);
            }
        }

        List<FileEditOutcome> outcomes = new ArrayList<>();
        for (Map.Entry<String, int[]> entry : counts.entrySet()) {
            String rel = entry.getKey();
            FileWriteWalEntry wal = walEntries.get(rel);
            outcomes.add(new FileEditOutcome(rel, entry.getValue()[0], entry.getValue()[1],
                    initialStates.get(rel).sha256(), finalHashes.get(rel),
                    inverseStepsByFile.getOrDefault(rel, List.of()),
                    oldBlobHashes.get(rel), unsupportedByFile.get(rel),
                    wal == null ? null : wal.getId()));
        }
        return outcomes;
    }

    private void cleanupTemps(List<Path> temps) {
        for (Path temp : temps) {
            try {
                Files.deleteIfExists(temp);
            } catch (IOException cleanupError) {
                log.warn("临时文件清理失败 {}: {}", temp, cleanupError.getMessage());
            }
        }
    }

    /**
     * 按逆补丁步骤把 {@code source} 流式还原为临时文件（停在 target 同目录，调用方负责原子提交）。
     *
     * <p>每一步都校验「输出 hash 与当前文件一致、还原后 hash 与输入 hash 一致」，
     * 任一步不符立即失败并清理中间临时文件，原文件不被触碰。</p>
     */
    public Path stageInversePatch(Path source, Path target, List<FileInversePatch.Step> steps) {
        if (steps == null || steps.isEmpty()) {
            throw new BusinessException("逆补丁为空，无法撤回");
        }
        Path parent = target.getParent();
        Path current = source;
        Path currentTemp = null;
        try {
            if (parent != null) {
                Files.createDirectories(parent);
            }
            for (FileInversePatch.Step step : steps) {
                String currentHash = sha256File(current);
                if (step.outputHash() != null && !step.outputHash().isBlank()
                        && !step.outputHash().equalsIgnoreCase(currentHash)) {
                    throw new BusinessException("逆补丁校验失败：当前文件内容与编辑后 hash 不一致");
                }
                Path temp = Files.createTempFile(parent, ".agentkey-inv-", ".tmp");
                try {
                    applyInverseOperations(current, temp, step.operations());
                    String restoredHash = sha256File(temp);
                    if (step.inputHash() != null && !step.inputHash().isBlank()
                            && !step.inputHash().equalsIgnoreCase(restoredHash)) {
                        throw new BusinessException("逆补丁还原校验失败：还原后内容与编辑前 hash 不一致");
                    }
                } catch (Exception e) {
                    try {
                        Files.deleteIfExists(temp);
                    } catch (IOException ignored) {
                        // 忽略清理失败
                    }
                    throw e;
                }
                if (currentTemp != null) {
                    try {
                        Files.deleteIfExists(currentTemp);
                    } catch (IOException cleanupError) {
                        log.debug("逆补丁中间临时文件清理失败 {}: {}", currentTemp, cleanupError.getMessage());
                    }
                }
                current = temp;
                currentTemp = temp;
            }
            return currentTemp;
        } catch (IOException e) {
            cleanupTemps(currentTemp == null ? List.of() : List.of(currentTemp));
            throw new BusinessException("应用逆补丁失败：" + e.getMessage());
        } catch (RuntimeException e) {
            cleanupTemps(currentTemp == null ? List.of() : List.of(currentTemp));
            throw e;
        }
    }

    private static void applyInverseOperations(Path source, Path temp,
                                               List<FileInversePatch.Operation> operations) throws IOException {
        List<FileInversePatch.Operation> sorted = new ArrayList<>(
                operations == null ? List.of() : operations);
        sorted.sort(Comparator.comparingLong(FileInversePatch.Operation::offset));
        try (java.io.Reader reader = Files.newBufferedReader(source, StandardCharsets.UTF_8);
             java.io.Writer writer = Files.newBufferedWriter(temp, StandardCharsets.UTF_8,
                     StandardOpenOption.TRUNCATE_EXISTING, StandardOpenOption.WRITE)) {
            long position = 0;
            for (FileInversePatch.Operation op : sorted) {
                if (op.offset() < position || op.offset() < 0 || op.deleteLength() < 0) {
                    throw new IOException("逆补丁操作区间非法");
                }
                copyChars(reader, writer, op.offset() - position);
                skipChars(reader, op.deleteLength());
                writer.write(op.replacement());
                position = op.offset() + op.deleteLength();
            }
            char[] buffer = new char[8192];
            int read;
            while ((read = reader.read(buffer)) >= 0) {
                if (read > 0) {
                    writer.write(buffer, 0, read);
                }
            }
        }
    }

    private static void copyChars(java.io.Reader reader, java.io.Writer writer, long count)
            throws IOException {
        char[] buffer = new char[8192];
        long remaining = count;
        while (remaining > 0) {
            int want = (int) Math.min(buffer.length, remaining);
            int read = reader.read(buffer, 0, want);
            if (read < 0) {
                throw new IOException("逆补丁偏移量超出文件长度");
            }
            writer.write(buffer, 0, read);
            remaining -= read;
        }
    }

    private static void skipChars(java.io.Reader reader, long count) throws IOException {
        char[] buffer = new char[8192];
        long remaining = count;
        while (remaining > 0) {
            int want = (int) Math.min(buffer.length, remaining);
            int read = reader.read(buffer, 0, want);
            if (read < 0) {
                throw new IOException("逆补丁删除区间超出文件长度");
            }
            remaining -= read;
        }
    }

    /** 单文件原子写：先写同目录临时文件，再 rename 覆盖，避免写一半留下损坏文件 */
    public void writeFileAtomically(String workspaceRoot, String relativePath, String content) {
        StagedWrite write = stageWrite(workspaceRoot, relativePath, content);
        Path root = Paths.get(workspaceRoot);
        boolean existed = Files.isRegularFile(write.target());
        String oldHash = null;
        if (existed) {
            try {
                oldHash = sha256File(write.target());
            } catch (IOException e) {
                cleanupTemps(List.of(write.temp()));
                throw new BusinessException("读取文件状态失败：" + e.getMessage());
            }
        }
        String oldBlobHash = null;
        try {
            if (existed) {
                oldBlobHash = storeOldBlob(root, write.target());
            }
        } catch (Exception e) {
            cleanupTemps(List.of(write.temp()));
            throw e;
        }
        String newHash = sha256Hex(content == null ? "" : content);
        Path walBackup = blobStore == null && existed ? write.target() : null;
        FileWriteWalEntry walEntry;
        try {
            walEntry = walBegin(root, write.target(), walRelative(root, write.target()),
                    existed ? "modify" : "create", "write_file_atomically", walBackup,
                    oldHash, newHash, null, oldBlobHash);
        } catch (Exception e) {
            cleanupTemps(List.of(write.temp()));
            throw e;
        }
        try {
            commit(write.temp(), write.target());
        } catch (IOException e) {
            walAbort(root, walEntry);
            try {
                Files.deleteIfExists(write.temp());
            } catch (IOException cleanupError) {
                log.warn("临时文件清理失败 {}: {}", write.temp(), cleanupError.getMessage());
            }
            throw new BusinessException("写入文件失败：" + e.getMessage());
        }
        rememberFileState(workspaceRoot, relativePath);
        walComplete(root, walEntry);
    }

    /** 把新内容写到目标同目录的临时文件；失败时原文件不受影响 */
    private StagedWrite stageWrite(String workspaceRoot, String relativePath, String content) {
        String text = content == null ? "" : content;
        if (text.getBytes(StandardCharsets.UTF_8).length > maxWriteBytes) {
            throw new BusinessException("文件内容超过 " + maxWriteBytes + " 字节限制：" + relativePath);
        }
        Path root = Paths.get(workspaceRoot);
        Path target = resolveInWorkspace(root, relativePath);
        assertNotToolSpillWriteTarget(target);
        try {
            Path parent = target.getParent();
            if (parent != null) Files.createDirectories(parent);
            Path temp = Files.createTempFile(parent, ".agentkey-edit-", ".tmp");
            Files.writeString(temp, text, StandardCharsets.UTF_8,
                    StandardOpenOption.TRUNCATE_EXISTING, StandardOpenOption.WRITE);
            return new StagedWrite(relativePath, temp, target);
        } catch (IOException e) {
            throw new BusinessException("写入临时文件失败：" + e.getMessage());
        }
    }

    /** 同一目录内 rename 提交；包可见，便于测试模拟磁盘失败 */
    void commit(Path temp, Path target) throws IOException {
        try {
            Files.move(temp, target, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
        } catch (AtomicMoveNotSupportedException e) {
            // 跨文件系统（EXDEV）等情况退化为普通替换；原文件在 move 前依然完整
            Files.move(temp, target, StandardCopyOption.REPLACE_EXISTING);
        }
    }

    private static String preview(String text) {
        String oneLine = text.replace('\n', ' ').replace('\r', ' ');
        return oneLine.length() > 60 ? oneLine.substring(0, 60) + "…" : oneLine;
    }

    /**
     * 新建空文件或空目录；同名目标已存在则拒绝，避免覆盖用户已有内容。
     */
    public void createEntry(String workspaceRoot, String relativePath, boolean directory) {
        if (relativePath == null || relativePath.isBlank()) {
            throw new BusinessException("新建路径不能为空");
        }
        Path root = Paths.get(workspaceRoot);
        Path target = resolveInWorkspace(root, relativePath);
        assertNotToolSpillWriteTarget(target);
        try {
            if (Files.exists(target)) {
                throw new BusinessException("已存在同名文件或文件夹：" + relativePath);
            }
            Path parent = target.getParent();
            if (parent != null) Files.createDirectories(parent);
            if (directory) {
                Files.createDirectory(target);
            } else {
                Files.writeString(target, "", StandardCharsets.UTF_8, StandardOpenOption.CREATE_NEW);
                rememberFileSnapshot(root, target);
            }
            log.info("工作区新建{}: {}", directory ? "目录" : "文件", relativePath);
        } catch (IOException e) {
            throw new BusinessException("新建失败：" + e.getMessage());
        }
    }

    /**
     * 重命名/移动工作区内的文件或目录；目标已存在则拒绝。
     */
    public void renameEntry(String workspaceRoot, String from, String to) {
        if (from == null || from.isBlank() || to == null || to.isBlank()) {
            throw new BusinessException("重命名路径不能为空");
        }
        Path root = Paths.get(workspaceRoot);
        Path src = resolveInWorkspace(root, from);
        Path dst = resolveInWorkspace(root, to);
        assertNotToolSpillWriteTarget(src);
        assertNotToolSpillWriteTarget(dst);
        if (!Files.exists(src)) {
            throw new BusinessException("原路径不存在：" + from);
        }
        if (Files.exists(dst)) {
            throw new BusinessException("目标路径已存在：" + to);
        }
        try {
            Path parent = dst.getParent();
            if (parent != null) Files.createDirectories(parent);
            Files.move(src, dst);
            forgetFileSnapshot(root, src);
            if (Files.isRegularFile(dst)) {
                rememberFileSnapshot(root, dst);
            }
            log.info("工作区重命名: {} -> {}", from, to);
        } catch (IOException e) {
            throw new BusinessException("重命名失败：" + e.getMessage());
        }
    }

    /**
     * 删除工作区内的文件或目录（目录递归删除）；工作区根目录不允许删除。
     */
    public void deleteEntry(String workspaceRoot, String relativePath) {
        if (relativePath == null || relativePath.isBlank() || relativePath.equals(".")) {
            throw new BusinessException("不能删除工作区根目录");
        }
        Path root = Paths.get(workspaceRoot);
        Path target = resolveInWorkspace(root, relativePath);
        assertNotToolSpillWriteTarget(target);
        if (!Files.exists(target)) {
            throw new BusinessException("路径不存在：" + relativePath);
        }
        FileWriteWalEntry walEntry = null;
        if (Files.isRegularFile(target)) {
            String oldHash;
            try {
                oldHash = sha256File(target);
            } catch (IOException e) {
                throw new BusinessException("读取文件状态失败：" + e.getMessage());
            }
            String oldBlobHash = storeOldBlob(root, target);
            Path walBackup = blobStore == null ? target : null;
            walEntry = walBegin(root, target, walRelative(root, target), "delete", "delete_entry",
                    walBackup, oldHash, null, null, oldBlobHash);
        }
        try {
            if (Files.isDirectory(target)) {
                try (Stream<Path> walk = Files.walk(target)) {
                    walk.sorted(Comparator.reverseOrder()).forEach(p -> {
                        try {
                            Files.delete(p);
                        } catch (IOException e) {
                            throw new BusinessException("删除失败：" + e.getMessage());
                        }
                    });
                }
            } else {
                Files.delete(target);
            }
            forgetFileSnapshot(root, target);
            walComplete(root, walEntry);
            log.info("工作区删除: {}", relativePath);
        } catch (IOException e) {
            walAbort(root, walEntry);
            throw new BusinessException("删除失败：" + e.getMessage());
        }
    }

    /**
     * 按文件名 / 相对路径模糊搜索工作区内的文件，供前端 @ 引用选择器使用。
     * 只返回文件（不返回目录），跳过依赖与构建产物目录；空关键字返回空列表。
     */
    public List<FileNode> findFilesByName(String workspaceRoot, String query, int limit) {
        String q = query == null ? "" : query.trim().toLowerCase();
        if (q.isEmpty()) return List.of();
        Path root = Paths.get(workspaceRoot);
        List<FileNode> nodes = new ArrayList<>();
        int scanned = 0;
        boolean truncated = false;
        String lastScanned = null;
        long deadline = searchDeadlineNanos();
        try (Stream<Path> walk = Files.walk(root, effectiveScanDepth())) {
            Iterator<Path> it = walk.iterator();
            while (it.hasNext() && nodes.size() < limit) {
                if (maxScanFiles > 0 && scanned >= maxScanFiles) {
                    truncated = true;
                    break;
                }
                if (nanoClock.getAsLong() >= deadline) {
                    truncated = true;
                    break;
                }
                Path p = it.next();
                if (Files.isDirectory(p) || isUnderSkippedDir(root, p)) continue;
                String fileName = p.getFileName().toString();
                if (WorkspaceIgnoreRules.isIgnoredFileName(fileName)) continue;
                scanned++;
                lastScanned = root.relativize(p).toString().replace('\\', '/');
                String rel = lastScanned;
                if (!rel.toLowerCase().contains(q)) continue;
                try {
                    if (Files.isSymbolicLink(p)) {
                        resolveInWorkspace(root, rel);
                    }
                    BasicFileAttributes attr = Files.readAttributes(p, BasicFileAttributes.class);
                    nodes.add(new FileNode(fileName, false, attr.size(),
                            attr.lastModifiedTime().toMillis(), rel));
                } catch (IOException | BusinessException e) {
                    log.debug("跳过无法安全读取属性的文件: {}", p);
                }
            }
        } catch (IOException e) {
            throw new BusinessException("搜索文件失败：" + e.getMessage());
        }
        if (truncated) {
            log.warn("按文件名检索达到扫描/时间预算，结果可能不完整: root={}, query={}, scanned={}, limit={}, results={}, last={}",
                    workspaceRoot, q, scanned, maxScanFiles, nodes.size(), lastScanned);
        }
        // 文件名命中优先，其次浅层路径优先，最后按路径字典序，保证结果稳定可预期
        nodes.sort(Comparator
                .comparingInt((FileNode n) -> n.name().toLowerCase().contains(q) ? 0 : 1)
                .thenComparingInt(n -> n.relativePath().length())
                .thenComparing(FileNode::relativePath, String.CASE_INSENSITIVE_ORDER));
        return nodes;
    }

    /** 按 glob 查找文件的结果：文件列表、实际扫描文件数、是否达到扫描预算与停止原因 */
    public record FindFilesOutcome(List<FileNode> files, int scannedFiles, boolean truncated, String stopReason) {
        public FindFilesOutcome(List<FileNode> files, int scannedFiles, boolean truncated) {
            this(files, scannedFiles, truncated, null);
        }
    }

    /**
     * 按 glob 查找文件。
     *
     * <p>表达式含路径分隔符（如 {@code **}{@code /*Service.java}）时匹配工作区相对路径，
     * 否则只匹配文件名（如 {@code *.java}）。与搜索共用忽略目录、深度上限与扫描预算。</p>
     *
     * @param subPath 可选，限定在工作区的某个子目录内；为空表示整个工作区
     * @param limit   最多返回多少个文件，内部上限 200
     */
    public FindFilesOutcome findFilesByGlob(String workspaceRoot, String pattern, String subPath, int limit) {
        if (pattern == null || pattern.isBlank()) {
            throw new BusinessException("glob 表达式不能为空");
        }
        if (pattern.length() > 300) {
            throw new BusinessException("glob 表达式过长（上限 300 字符）");
        }
        Path root = Paths.get(workspaceRoot);
        Path base = resolveInWorkspace(root, subPath == null ? "" : subPath);
        if (!Files.isDirectory(base)) {
            throw new BusinessException("不是文件夹：" + subPath);
        }
        PathMatcher matcher;
        try {
            matcher = FileSystems.getDefault().getPathMatcher("glob:" + pattern);
        } catch (IllegalArgumentException e) {
            throw new BusinessException("glob 表达式无效：" + pattern);
        }
        boolean matchPath = pattern.indexOf('/') >= 0 || pattern.indexOf('\\') >= 0;
        int maxResults = Math.max(1, Math.min(limit, 200));
        List<FileNode> files = new ArrayList<>();
        int scanned = 0;
        boolean truncated = false;
        String stopReason = null;
        String lastScanned = null;
        long deadline = searchDeadlineNanos();
        try (Stream<Path> walk = Files.walk(base, effectiveScanDepth())) {
            Iterator<Path> it = walk.iterator();
            while (it.hasNext() && files.size() < maxResults) {
                if (maxScanFiles > 0 && scanned >= maxScanFiles) {
                    truncated = true;
                    stopReason = scanFileLimitReason();
                    break;
                }
                if (nanoClock.getAsLong() >= deadline) {
                    truncated = true;
                    stopReason = searchTimeLimitReason();
                    break;
                }
                Path p = it.next();
                if (Files.isDirectory(p) || isUnderSkippedDir(root, p)) continue;
                String fileName = p.getFileName().toString();
                if (WorkspaceIgnoreRules.isIgnoredFileName(fileName)) continue;
                scanned++;
                String rel = root.relativize(p).toString().replace('\\', '/');
                lastScanned = rel;
                boolean matched = matchPath ? matcher.matches(Paths.get(rel))
                        : matcher.matches(p.getFileName());
                if (!matched) continue;
                try {
                    if (Files.isSymbolicLink(p)) {
                        resolveInWorkspace(root, rel);
                    }
                    BasicFileAttributes attr = Files.readAttributes(p, BasicFileAttributes.class);
                    files.add(new FileNode(fileName, false, attr.size(),
                            attr.lastModifiedTime().toMillis(), rel));
                } catch (IOException | BusinessException e) {
                    log.debug("跳过无法安全读取属性的文件: {}", p);
                }
            }
        } catch (IOException e) {
            throw new BusinessException("查找文件失败：" + e.getMessage());
        }
        if (truncated) {
            log.warn("按 glob 查找文件达到预算，结果可能不完整: root={}, pattern={}, scanned={}, limit={}, results={}, reason={}, last={}",
                    workspaceRoot, pattern, scanned, maxScanFiles, files.size(), stopReason, lastScanned);
        }
        files.sort(Comparator.comparingInt((FileNode n) -> n.relativePath().length())
                .thenComparing(FileNode::relativePath, String.CASE_INSENSITIVE_ORDER));
        return new FindFilesOutcome(files, scanned, truncated, stopReason);
    }

    /** 判断文件是否位于被跳过的目录下（与索引/引用共用统一忽略规则） */
    private boolean isUnderSkippedDir(Path root, Path file) {
        return WorkspaceIgnoreRules.isUnderIgnoredDirectory(root, file);
    }

    /** 单次遍历时间预算（毫秒）；供引用扫描等复用同一配置，<=0 表示不限制 */
    public long searchTimeBudgetMillis() {
        return maxSearchMillis;
    }

    /** 供引用扫描等复用同一时间预算时钟；返回当前 tick（纳秒） */
    public long clockNanos() {
        return nanoClock.getAsLong();
    }

    private long searchDeadlineNanos() {
        return maxSearchMillis > 0 ? nanoClock.getAsLong() + maxSearchMillis * 1_000_000L : Long.MAX_VALUE;
    }

    private String scanFileLimitReason() {
        return "达到扫描文件上限（workspace.max-scan-files=" + maxScanFiles + "）";
    }

    private String searchTimeLimitReason() {
        return "达到搜索时间预算（workspace.max-search-millis=" + maxSearchMillis + "ms）";
    }

    /** 测试注入可控时钟，稳定验证时间预算 */
    void setNanoClock(java.util.function.LongSupplier clock) {
        this.nanoClock = clock;
    }

    /**
     * 在工作区中搜索文件内容（grep）。
     * @param pattern   搜索文本（子串匹配，不是正则，避免注入）
     * @param glob      可选的文件过滤 glob，如 "*.java"；为空则搜所有文本文件
     */
    public List<SearchHit> searchInFiles(String workspaceRoot, String pattern, String glob) {
        return searchInFiles(workspaceRoot, pattern, glob, false);
    }

    /**
     * 在工作区中搜索文件内容，可选正则模式。
     *
     * @param regex true 时 pattern 按正则解析（逐行 find）；false 时按子串匹配
     */
    public List<SearchHit> searchInFiles(String workspaceRoot, String pattern, String glob, boolean regex) {
        return searchFiles(workspaceRoot, pattern, glob, regex).hits();
    }

    /** 一次检索的结果：命中、实际扫描的文本文件数、是否因预算或深度提前停止、停止原因 */
    public record SearchOutcome(List<SearchHit> hits, int scannedFiles, boolean truncated, String stopReason) {
        public SearchOutcome(List<SearchHit> hits, int scannedFiles, boolean truncated) {
            this(hits, scannedFiles, truncated, null);
        }
    }

    /**
     * 带扫描预算的内容检索。
     *
     * <p>目录深度只是安全上限（默认 64 层），真正的遍历边界是
     * {@code workspace.max-scan-files}。深度过小会让深层源码静默漏检，
     * 预算用尽时通过 {@link SearchOutcome#truncated()} 明确告知，
     * 避免把「没扫到」误报成「不存在」。</p>
     */
    public SearchOutcome searchFiles(String workspaceRoot, String pattern, String glob, boolean regex) {
        if (pattern == null || pattern.isBlank()) {
            throw new BusinessException("搜索内容不能为空");
        }
        if (pattern.length() > 500) {
            throw new BusinessException("搜索内容过长（当前 " + pattern.length()
                    + " 字符，上限 500 字符）。请拆成多个较短的 pattern 分多次搜索，"
                    + "或直接用 read_file 读取目标文件；注意：regex=false 时 | 只是普通字符、不会按 OR 匹配，"
                    + "需要 OR 请设置 regex=true 并缩短表达式。");
        }
        Pattern compiled = null;
        if (regex) {
            try {
                compiled = Pattern.compile(pattern);
            } catch (PatternSyntaxException e) {
                throw new BusinessException("正则表达式无效：" + e.getDescription());
            }
        }
        Path root = Paths.get(workspaceRoot);
        List<SearchHit> hits = new ArrayList<>();
        PathMatcher matcher = glob == null || glob.isBlank() ? null
                : FileSystems.getDefault().getPathMatcher("glob:" + glob);
        int scanned = 0;
        boolean truncated = false;
        String stopReason = null;
        String lastScanned = null;
        long deadline = searchDeadlineNanos();

        try (Stream<Path> walk = Files.walk(root, effectiveScanDepth())) {
            Iterator<Path> it = walk.iterator();
            while (it.hasNext() && hits.size() < maxSearchResults) {
                if (maxScanFiles > 0 && scanned >= maxScanFiles) {
                    truncated = true;
                    stopReason = scanFileLimitReason();
                    break;
                }
                if (nanoClock.getAsLong() >= deadline) {
                    truncated = true;
                    stopReason = searchTimeLimitReason();
                    break;
                }
                Path p = it.next();
                if (Files.isDirectory(p)) continue;
                // 与 @ 引用选择器口径一致：依赖/构建产物目录里的内容不算「工作区源码」，
                // 而且放开遍历深度后不跳过会把 node_modules 之类的噪音全搜出来
                if (isUnderSkippedDir(root, p)) continue;
                String fileName = p.getFileName().toString();
                if (WorkspaceIgnoreRules.isIgnoredFileName(fileName)) continue;
                if (matcher != null && !matcher.matches(p.getFileName())) continue;
                String rel;
                try {
                    rel = root.relativize(p).toString().replace('\\', '/');
                    // 只有文件本身是软链接时才需要 realpath 边界校验（目录软链接不会被 Files.walk 跟随），
                    // 避免每个普通文件都做两次 realpath 系统调用。
                    if (Files.isSymbolicLink(p)) {
                        resolveInWorkspace(root, rel);
                    }
                } catch (BusinessException e) {
                    continue;
                }
                if (!isLikelyText(fileName, p)) continue;
                scanned++;
                lastScanned = rel;
                try (BufferedReader reader = Files.newBufferedReader(p, StandardCharsets.UTF_8)) {
                    String line;
                    int lineNo = 0;
                    while ((line = reader.readLine()) != null && hits.size() < maxSearchResults) {
                        lineNo++;
                        if ((lineNo & 255) == 0 && nanoClock.getAsLong() >= deadline) {
                            truncated = true;
                            stopReason = searchTimeLimitReason();
                            break;
                        }
                        boolean matched = compiled != null
                                ? compiled.matcher(line).find()
                                : line.contains(pattern);
                        if (matched) {
                            hits.add(new SearchHit(rel, lineNo, line.trim()));
                        }
                    }
                } catch (IOException | OutOfMemoryError e) {
                    // 读不了的文件跳过
                }
                if (stopReason != null) {
                    break;
                }
            }
        } catch (IOException e) {
            throw new BusinessException("搜索失败：" + e.getMessage());
        }
        if (truncated) {
            log.warn("内容检索达到预算，结果可能不完整: root={}, pattern={}, scanned={}, limit={}, hits={}, depthLimit={}, reason={}, last={}",
                    workspaceRoot, pattern, scanned, maxScanFiles, hits.size(), maxListDepth, stopReason, lastScanned);
        }
        return new SearchOutcome(hits, scanned, truncated, stopReason);
    }

    /** 深度配置为 0 时视为不设上限；正常项目默认 64 层已足够 */
    private int effectiveScanDepth() {
        return maxListDepth > 0 ? maxListDepth : Integer.MAX_VALUE;
    }

    /** 单次遍历的目录深度上限；调用方据此解释「没有结果」，避免把深度截断误读成「不存在」 */
    public int listDepthLimit() {
        return maxListDepth;
    }

    /** 单次检索的扫描文件预算；0 表示不限制 */
    public int scanFileLimit() {
        return maxScanFiles;
    }

    /** 判断是否为文本文件：二进制黑名单拒绝、已知文本放行、其余按前 8KB 是否含 NUL 探测 */
    private boolean isLikelyText(String fileName, Path p) {
        String name = fileName.toLowerCase(Locale.ROOT);
        int dot = name.lastIndexOf('.');
        if (dot >= 0) {
            String ext = name.substring(dot + 1);
            if (!ext.isEmpty()) {
                if (BINARY_EXTENSIONS.contains(ext)) return false;
                // 已知文本扩展名不再额外打开一次做 NUL 探测；非法编码由逐行读取时捕获
                if (TEXT_EXTENSIONS.contains(ext)) return true;
            }
        }
        return hasNoNulByte(p);
    }

    // ==================== 返回结构 ====================

    public record FileNode(String name, boolean isDirectory, long size, long modifiedTime, String relativePath) {}

    public record SearchHit(String file, int line, String content) {}
}
