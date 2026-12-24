package com.capsule.agentkey.service.index;

import com.capsule.agentkey.service.WorkspaceIgnoreRules;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.FileVisitResult;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.SimpleFileVisitor;
import java.nio.file.attribute.BasicFileAttributes;
import java.nio.file.attribute.FileTime;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Iterator;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.LongSupplier;

/**
 * P5-04：工作区代码索引。
 *
 * <p>扫描工作区并抽取文件符号，按工作区维护内存增量缓存：文件大小与修改时间未变
 * 时直接复用上次结果，只重扫新增/变更文件，删除的文件从缓存移除。统计信息
 * （扫描数 / 复用数 / 移除数 / 符号数）用于量化增量收益。</p>
 *
 * <p>不建持久索引：桌面端 {@code code_index} 表保持可选，当前收益主要来自
 * 同一会话内反复构建 repo map 与符号查询时的开销下降。</p>
 */
@Service
@Slf4j
public class CodeIndexService {

    /** 依赖、构建产物与版本库目录统一由 WorkspaceIgnoreRules 提供，不再各自维护列表 */

    /** 值得索引的文本文件；二进制、压缩包和媒体文件直接忽略 */
    private static final Set<String> SCANNED_EXTENSIONS = Set.of(
            "java", "kt", "kts", "scala", "groovy", "py", "js", "jsx", "ts", "tsx", "vue",
            "html", "htm", "css", "scss", "less", "go", "rs", "c", "h", "cpp", "hpp", "cc",
            "cs", "php", "rb", "swift", "m", "mm", "sh", "ps1", "sql", "proto", "gradle",
            "properties", "yaml", "yml", "json", "xml", "md", "markdown", "txt", "toml",
            "ini", "conf", "cfg", "env");

    private static final Set<String> SPECIAL_FILE_NAMES = Set.of(
            "dockerfile", "makefile", "jenkinsfile", "procfile");

    /** 默认只读取 256KB 以内的源码；更大的生成文件只索引路径 */
    private static final long DEFAULT_MAX_READ_BYTES = 256 * 1024;

    /** 单次索引时间预算（毫秒）与缓存内存预算（估计字节数）；超限时提前停止并显式标记降级 */
    @Value("${workspace.index.max-millis:30000}")
    private long defaultMaxMillis = 30_000;

    @Value("${workspace.index.max-memory-bytes:134217728}")
    private long defaultMaxMemoryBytes = 128L * 1024 * 1024;

    private LongSupplier nanoClock = System::nanoTime;

    private final CodeIndexer codeIndexer;

    /** 工作区根路径 -> 文件相对路径 -> 上次索引结果 */
    private final Map<String, Map<String, CachedSymbols>> caches = new ConcurrentHashMap<>();

    /** 同一工作区的扫描串行化，避免并发请求互相覆盖缓存 */
    private final Map<String, ReentrantLock> locks = new ConcurrentHashMap<>();

    public CodeIndexService(CodeIndexer codeIndexer) {
        this.codeIndexer = codeIndexer;
    }

    /** 测试注入可控时钟，稳定验证时间预算降级 */
    void setNanoClock(LongSupplier clock) {
        this.nanoClock = clock;
    }

    /**
     * 扫描参数；repo map 的深度/文件数预算由调用方决定。
     *
     * @param maxMillis      单次扫描时间预算（毫秒）；<=0 使用服务默认值（workspace.index.max-millis）
     * @param maxMemoryBytes 索引缓存内存预算（估计字节数）；<=0 使用服务默认值（workspace.index.max-memory-bytes）
     */
    public record ScanOptions(int maxDepth, int maxFiles, long maxFileBytes,
                              long maxMillis, long maxMemoryBytes) {

        public ScanOptions(int maxDepth, int maxFiles, long maxFileBytes) {
            this(maxDepth, maxFiles, maxFileBytes, 0, 0);
        }

        public static ScanOptions defaults() {
            return new ScanOptions(8, 500, DEFAULT_MAX_READ_BYTES, 0, 0);
        }

        public static ScanOptions of(int maxDepth, int maxFiles) {
            return new ScanOptions(maxDepth, maxFiles, DEFAULT_MAX_READ_BYTES, 0, 0);
        }
    }

    /** 带符号的文件索引项，path 为相对工作区根目录的 POSIX 风格路径 */
    public record IndexedFile(String path, List<CodeSymbol> symbols) {}

    /**
     * 一次扫描的统计。
     *
     * @param scannedFiles 本次重新读取并解析的文件数
     * @param reusedFiles  命中缓存直接复用的文件数
     * @param removedFiles 已从工作区删除、本次清理出缓存的文件数
     * @param symbolCount  本次索引包含的符号总数
     */
    public record IndexStats(int scannedFiles, int reusedFiles, int removedFiles, int symbolCount) {}

    /**
     * 一次工作区快照；文件按路径排序，保证输出确定。
     *
     * @param stopReason 因预算提前停止时的可读原因；正常完成为 null
     */
    public record WorkspaceIndex(List<IndexedFile> files, IndexStats stats, boolean limited, String stopReason) {

        public WorkspaceIndex(List<IndexedFile> files, IndexStats stats, boolean limited) {
            this(files, stats, limited, null);
        }

        public static WorkspaceIndex empty() {
            return new WorkspaceIndex(List.of(), new IndexStats(0, 0, 0, 0), false, null);
        }

        public boolean memoryDegraded() {
            return stopReason != null && stopReason.startsWith("内存预算");
        }

        public boolean timeDegraded() {
            return stopReason != null && stopReason.startsWith("时间预算");
        }
    }

    /** 符号查询命中项 */
    public record SymbolMatch(String path, CodeSymbol symbol) {}

    /**
     * 构建（或增量更新）工作区快照。
     *
     * @param workspaceRoot 工作区绝对路径；为空或不可读时返回空快照
     */
    public WorkspaceIndex snapshot(String workspaceRoot, ScanOptions options) {
        return snapshot(workspaceRoot, options, null);
    }

    /**
     * 只索引某个子目录的快照，深度从子目录起算。
     *
     * <p>用于 repo map 聚焦：深层目录（如 {@code src/main/java/com/x/module}）在
     * 全量扫描的深度上限之外，但从子目录起算就能被看到。增量缓存仍按工作区相对路径
     * 保存；子树扫描不清理子目录之外的缓存，避免把全量快照的结果误删。</p>
     *
     * @param subPath 工作区相对子目录；空表示整个工作区
     */
    public WorkspaceIndex snapshot(String workspaceRoot, ScanOptions options, String subPath) {
        if (workspaceRoot == null || workspaceRoot.isBlank()) {
            return WorkspaceIndex.empty();
        }
        Path root;
        try {
            root = Path.of(workspaceRoot).toAbsolutePath().normalize();
        } catch (Exception e) {
            log.warn("代码索引路径无效: {}", e.getMessage());
            return WorkspaceIndex.empty();
        }
        if (!Files.isDirectory(root)) {
            return WorkspaceIndex.empty();
        }
        Path realRoot;
        try {
            realRoot = root.toRealPath();
        } catch (IOException e) {
            return WorkspaceIndex.empty();
        }
        Path base = root;
        String normalizedSubPath = normalizeSubPath(subPath);
        if (normalizedSubPath != null) {
            Path candidate = root.resolve(normalizedSubPath).normalize();
            if (!candidate.startsWith(root) || !Files.isDirectory(candidate)) {
                return WorkspaceIndex.empty();
            }
            try {
                // P1-3：repo_map 子目录同样要防符号链接逃逸，解析真实路径必须仍在工作区内
                if (!candidate.toRealPath().startsWith(realRoot)) {
                    return WorkspaceIndex.empty();
                }
            } catch (IOException e) {
                return WorkspaceIndex.empty();
            }
            base = candidate;
        }
        boolean subtreeOnly = !base.equals(root);
        final Path scanBase = base;

        ScanOptions effective = options == null ? ScanOptions.defaults() : options;
        int maxDepth = Math.max(1, effective.maxDepth());
        int maxFiles = Math.max(1, effective.maxFiles());
        long maxFileBytes = Math.max(0, effective.maxFileBytes());
        long maxMillis = effective.maxMillis() > 0 ? effective.maxMillis() : defaultMaxMillis;
        long maxMemoryBytes = effective.maxMemoryBytes() > 0 ? effective.maxMemoryBytes() : defaultMaxMemoryBytes;
        long deadline = maxMillis > 0 ? nanoClock.getAsLong() + maxMillis * 1_000_000L : Long.MAX_VALUE;

        String key = root.toString();
        ReentrantLock lock = locks.computeIfAbsent(key, k -> new ReentrantLock());
        lock.lock();
        try {
            Map<String, CachedSymbols> cache = caches.computeIfAbsent(key, k -> new HashMap<>());
            List<IndexedFile> files = new ArrayList<>();
            Set<String> seen = new HashSet<>();
            boolean[] limited = {false};
            int[] scanned = {0};
            int[] reused = {0};
            String[] stopReason = {null};
            long[] cacheBytes = {cache.values().stream().mapToLong(CachedSymbols::estimatedBytes).sum()};

            Files.walkFileTree(scanBase, Set.of(), maxDepth, new SimpleFileVisitor<>() {
                @Override
                public FileVisitResult preVisitDirectory(Path dir, BasicFileAttributes attrs) {
                    if (dir.equals(scanBase)) {
                        return FileVisitResult.CONTINUE;
                    }
                    String name = dir.getFileName().toString();
                    if (WorkspaceIgnoreRules.isHiddenOrIgnoredDirectoryName(name)) {
                        return FileVisitResult.SKIP_SUBTREE;
                    }
                    return FileVisitResult.CONTINUE;
                }

                @Override
                public FileVisitResult visitFile(Path file, BasicFileAttributes attrs) {
                    if (!attrs.isRegularFile()) {
                        return FileVisitResult.CONTINUE;
                    }
                    String name = file.getFileName().toString();
                    if (name.startsWith(".") || !isScannedFile(name)) {
                        return FileVisitResult.CONTINUE;
                    }
                    if (files.size() >= maxFiles) {
                        limited[0] = true;
                        stopReason[0] = "文件数预算（maxFiles=" + maxFiles + "）";
                        return FileVisitResult.TERMINATE;
                    }
                    if (nanoClock.getAsLong() >= deadline) {
                        limited[0] = true;
                        stopReason[0] = "时间预算（" + maxMillis + "ms）";
                        return FileVisitResult.TERMINATE;
                    }
                    String relative = root.relativize(file).toString().replace('\\', '/');
                    long size = attrs.size();
                    FileTime modified = attrs.lastModifiedTime();
                    CachedSymbols cached = cache.get(relative);
                    boolean cacheHit = cached != null && cached.matches(size, modified, maxFileBytes);
                    List<CodeSymbol> symbols;
                    long estimatedBytes;
                    if (cacheHit) {
                        symbols = cached.symbols();
                        estimatedBytes = cached.estimatedBytes();
                    } else {
                        symbols = extractSymbols(file, name, size, maxFileBytes);
                        estimatedBytes = estimateBytes(relative, symbols);
                    }
                    long previousBytes = cached == null ? 0 : cached.estimatedBytes();
                    if (cacheBytes[0] - previousBytes + estimatedBytes > maxMemoryBytes) {
                        limited[0] = true;
                        stopReason[0] = "内存预算（" + maxMemoryBytes + " 字节）";
                        return FileVisitResult.TERMINATE;
                    }
                    if (cacheHit) {
                        reused[0]++;
                    } else {
                        cache.put(relative, new CachedSymbols(size, modified, maxFileBytes, symbols, estimatedBytes));
                        scanned[0]++;
                    }
                    cacheBytes[0] = cacheBytes[0] - previousBytes + estimatedBytes;
                    seen.add(relative);
                    files.add(new IndexedFile(relative, symbols));
                    return FileVisitResult.CONTINUE;
                }

                @Override
                public FileVisitResult visitFileFailed(Path file, IOException exc) {
                    // 权限不足或文件被占用不能中断整次索引
                    return FileVisitResult.CONTINUE;
                }
            });

            int removed = (subtreeOnly || limited[0]) ? 0 : purgeMissing(cache, seen);
            files.sort(Comparator.comparing(IndexedFile::path));
            int symbolCount = files.stream().mapToInt(file -> file.symbols().size()).sum();
            return new WorkspaceIndex(
                    List.copyOf(files),
                    new IndexStats(scanned[0], reused[0], removed, symbolCount),
                    limited[0],
                    stopReason[0]);
        } catch (Exception e) {
            log.warn("代码索引扫描失败: {}", e.getMessage());
            return WorkspaceIndex.empty();
        } finally {
            lock.unlock();
        }
    }

    /**
     * 按符号名做大小写不敏感的子串查询，供后续检索类工具复用。
     *
     * @param limit 最大命中数；小于 1 时返回空列表
     */
    public List<SymbolMatch> findSymbols(String workspaceRoot, String query, int limit) {
        if (query == null || query.isBlank() || limit < 1) {
            return List.of();
        }
        String needle = query.trim().toLowerCase(Locale.ROOT);
        return snapshot(workspaceRoot, ScanOptions.defaults()).files().stream()
                .flatMap(file -> file.symbols().stream()
                        .map(symbol -> new SymbolMatch(file.path(), symbol)))
                .filter(match -> match.symbol().name().toLowerCase(Locale.ROOT).contains(needle))
                .limit(limit)
                .toList();
    }

    private List<CodeSymbol> extractSymbols(Path file, String name, long size, long maxFileBytes) {
        if (!codeIndexer.supports(extension(name)) || size > maxFileBytes) {
            return List.of();
        }
        try {
            String content = Files.readString(file, StandardCharsets.UTF_8);
            return List.copyOf(codeIndexer.index(name, content));
        } catch (Exception e) {
            return List.of();
        }
    }

    /** 子目录参数归一化：去空白与首尾斜杠；空串表示整个工作区 */
    private static String normalizeSubPath(String subPath) {
        if (subPath == null || subPath.isBlank()) {
            return null;
        }
        String normalized = subPath.trim().replace('\\', '/');
        while (normalized.startsWith("./")) {
            normalized = normalized.substring(2);
        }
        while (normalized.startsWith("/")) {
            normalized = normalized.substring(1);
        }
        while (normalized.endsWith("/")) {
            normalized = normalized.substring(0, normalized.length() - 1);
        }
        return normalized.isEmpty() || ".".equals(normalized) ? null : normalized;
    }

    private static int purgeMissing(Map<String, CachedSymbols> cache, Set<String> seen) {
        int removed = 0;
        Iterator<String> iterator = cache.keySet().iterator();
        while (iterator.hasNext()) {
            if (!seen.contains(iterator.next())) {
                iterator.remove();
                removed++;
            }
        }
        return removed;
    }

    private static boolean isScannedFile(String name) {
        if (WorkspaceIgnoreRules.isIgnoredFileName(name)) {
            return false;
        }
        String ext = extension(name);
        if (!ext.isEmpty() && SCANNED_EXTENSIONS.contains(ext)) {
            return true;
        }
        return SPECIAL_FILE_NAMES.contains(name.toLowerCase(Locale.ROOT));
    }

    /** 粗略估算一个缓存项的常驻内存（字符按 UTF-16、对象头与集合开销按固定值） */
    private static long estimateBytes(String relative, List<CodeSymbol> symbols) {
        long bytes = 192L + relative.length() * 2L;
        for (CodeSymbol symbol : symbols) {
            bytes += 128L;
            if (symbol.kind() != null) {
                bytes += symbol.kind().length() * 2L;
            }
            if (symbol.name() != null) {
                bytes += symbol.name().length() * 2L;
            }
        }
        return bytes;
    }

    private static String extension(String name) {
        int dot = name.lastIndexOf('.');
        return dot < 0 ? "" : name.substring(dot + 1).toLowerCase(Locale.ROOT);
    }

    private record CachedSymbols(long size, FileTime modified, long maxFileBytes,
                                 List<CodeSymbol> symbols, long estimatedBytes) {

        private boolean matches(long size, FileTime modified, long maxFileBytes) {
            return this.size == size
                    && this.maxFileBytes == maxFileBytes
                    && this.modified.equals(modified);
        }
    }
}
