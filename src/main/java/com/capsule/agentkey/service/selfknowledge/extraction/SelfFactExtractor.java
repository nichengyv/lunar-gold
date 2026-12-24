package com.capsule.agentkey.service.selfknowledge.extraction;

import com.capsule.agentkey.service.selfknowledge.SelfFactClaim;
import org.springframework.stereotype.Service;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.FileVisitResult;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.SimpleFileVisitor;
import java.nio.file.attribute.BasicFileAttributes;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * M5-05：从仓库源码自动抽取自我事实，并按文件哈希做增量失效。
 *
 * <p>v1 只扫描文本源码文件，按文件内容 SHA-256 缓存抽取结果；文件未变时直接复用，
 * 文件变化时只重建该文件的事实，避免全量重扫。
 */
@Service
public class SelfFactExtractor {

    /** 统一忽略规则之外的自我事实专属排除（仓内评测夹具目录） */
    private static final Set<String> EXTRA_SKIPPED_DIRS = Set.of("eval");

    private static final Set<String> SCANNED_EXTENSIONS = Set.of(
            "java", "kt", "kts", "scala", "groovy", "js", "jsx", "ts", "tsx", "vue",
            "html", "css", "scss", "sh", "ps1", "sql", "gradle", "properties", "yaml", "yml",
            "json", "xml", "toml", "ini", "conf", "cfg", "md", "markdown");

    private final List<FileFactExtractor> extractors;
    private final Map<String, CachedFileFacts> cache = new HashMap<>();

    public record ExtractionResult(List<SelfFactClaim> claims, int scannedFiles, int reusedFiles) {
    }

    private record CachedFileFacts(String hash, List<SelfFactClaim> claims) {
    }

    public SelfFactExtractor() {
        this(List.of(new JavaComponentExtractor(), new KeywordFactExtractor(), new DocumentFactExtractor()));
    }

    public SelfFactExtractor(List<FileFactExtractor> extractors) {
        this.extractors = List.copyOf(extractors);
    }

    /** 抽取仓库事实；文件哈希未变时复用缓存，变化时只重建对应文件。 */
    public synchronized ExtractionResult extract(Path repositoryRoot) {
        if (repositoryRoot == null || !Files.isDirectory(repositoryRoot)) {
            return new ExtractionResult(List.of(), 0, 0);
        }
        Path root = repositoryRoot.toAbsolutePath().normalize();
        List<SelfFactClaim> claims = new ArrayList<>();
        Map<String, CachedFileFacts> nextCache = new HashMap<>();
        int[] scanned = {0};
        int[] reused = {0};

        try {
            Files.walkFileTree(root, new SimpleFileVisitor<>() {
                @Override
                public FileVisitResult preVisitDirectory(Path dir, BasicFileAttributes attrs) {
                    if (dir.equals(root)) {
                        return FileVisitResult.CONTINUE;
                    }
                    String name = dir.getFileName().toString();
                    if (com.capsule.agentkey.service.WorkspaceIgnoreRules.isHiddenOrIgnoredDirectoryName(name)
                            || EXTRA_SKIPPED_DIRS.contains(name.toLowerCase(Locale.ROOT))) {
                        return FileVisitResult.SKIP_SUBTREE;
                    }
                    return FileVisitResult.CONTINUE;
                }

                @Override
                public FileVisitResult visitFile(Path file, BasicFileAttributes attrs) {
                    if (!attrs.isRegularFile() || !isScanned(file.getFileName().toString())) {
                        return FileVisitResult.CONTINUE;
                    }
                    String relative = root.relativize(file).toString().replace('\\', '/');
                    if (relative.startsWith("src/test/") || relative.contains("/selfknowledge/extraction/")) {
                        return FileVisitResult.CONTINUE;
                    }
                    try {
                        byte[] bytes = Files.readAllBytes(file);
                        String hash = sha256(bytes);
                        CachedFileFacts cached = cache.get(relative);
                        if (cached != null && cached.hash().equals(hash)) {
                            claims.addAll(cached.claims());
                            nextCache.put(relative, cached);
                            reused[0]++;
                            return FileVisitResult.CONTINUE;
                        }
                        String content = new String(bytes, StandardCharsets.UTF_8);
                        List<SelfFactClaim> fileClaims = new ArrayList<>();
                        for (FileFactExtractor extractor : extractors) {
                            if (extractor.supports(relative)) {
                                fileClaims.addAll(extractor.extract(relative, content, hash));
                            }
                        }
                        nextCache.put(relative, new CachedFileFacts(hash, List.copyOf(fileClaims)));
                        claims.addAll(fileClaims);
                        scanned[0]++;
                    } catch (IOException e) {
                        throw new UncheckedIOException("failed to read source file: " + relative, e);
                    }
                    return FileVisitResult.CONTINUE;
                }

                @Override
                public FileVisitResult visitFileFailed(Path file, IOException exc) {
                    return FileVisitResult.CONTINUE;
                }
            });
        } catch (IOException e) {
            throw new UncheckedIOException("failed to scan repository: " + root, e);
        }

        cache.clear();
        cache.putAll(nextCache);
        claims.sort(Comparator.comparing(SelfFactClaim::id));
        return new ExtractionResult(List.copyOf(claims), scanned[0], reused[0]);
    }

    public synchronized void clearCache() {
        cache.clear();
    }

    private static boolean isScanned(String fileName) {
        if (com.capsule.agentkey.service.WorkspaceIgnoreRules.isIgnoredFileName(fileName)) {
            return false;
        }
        int dot = fileName.lastIndexOf('.');
        if (dot < 0 || dot == fileName.length() - 1) {
            return false;
        }
        String extension = fileName.substring(dot + 1).toLowerCase(Locale.ROOT);
        return SCANNED_EXTENSIONS.contains(extension);
    }

    private static String sha256(byte[] bytes) {
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            return HexFormat.of().formatHex(digest.digest(bytes));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 unavailable", e);
        }
    }
}
