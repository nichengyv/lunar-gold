package com.capsule.agentkey.service.codegraph;

import com.capsule.agentkey.exception.BusinessException;
import com.capsule.agentkey.lsp.LspSemanticService;
import com.capsule.agentkey.lsp.LspSemanticService.DefinitionOutcome;
import com.capsule.agentkey.lsp.LspSemanticService.LspLocation;
import com.capsule.agentkey.lsp.LspSemanticService.ReferencesOutcome;
import com.capsule.agentkey.service.WorkspaceFileService;
import com.capsule.agentkey.service.WorkspaceIgnoreRules;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.FileVisitResult;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.SimpleFileVisitor;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.TreeMap;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * A1-05：符号引用查找。
 *
 * <p>优先使用本地 LSP 的 {@code textDocument/references}（常驻连接、按工作区与
 * 语言服务器复用）；LSP 未安装、调用失败或返回空结果时显式降级到 Java 语法树
 * 精确匹配 + 其他语言按词边界文本近似，并在结果里说明降级原因，不静默漏报。</p>
 */
@Service
@Slf4j
public class CodeReferenceService {

    public static final String ENGINE_LSP = "lsp";
    public static final String ENGINE_FALLBACK = "fallback";

    private static final String FALLBACK_DESC = "内置扫描（Java 语法树 / 词边界近似）";
    private static final int LSP_CANDIDATE_SCAN_CAP = 200;
    private static final int DEFAULT_SCAN_FILES = 20000;
    private static final int MAX_OCCURRENCES_PER_FILE = 40;
    private static final int MAX_SYMBOL_LENGTH = 100;
    private static final int MAX_SNIPPET_LENGTH = 200;
    private static final Pattern SYMBOL_PATTERN = Pattern.compile("[A-Za-z_$][A-Za-z0-9_$]*");
    /** 声明关键字仅用于给 LSP 候选位置排序，命中后以 references/definition 的真实结果为准 */
    private static final Pattern DECLARATION_HINT = Pattern.compile(
            "(?i)\\b(class|interface|enum|record|struct|trait|type|function|func|fn|def|const|let|var|val|fun)\\b");

    /** 依赖、构建产物与版本库目录统一由 WorkspaceIgnoreRules 提供 */

    /** 只扫源码类文本；文档与 JSON 里的同名内容噪声大于收益 */
    private static final Set<String> SOURCE_EXTENSIONS = Set.of(
            "java", "kt", "kts", "scala", "groovy", "py", "js", "jsx", "ts", "tsx", "vue",
            "go", "rs", "c", "h", "cpp", "hpp", "cc", "cs", "php", "rb", "swift", "m", "mm",
            "sh", "ps1", "sql", "proto", "gradle");

    private final WorkspaceFileService workspaceFileService;
    private final LspSemanticService lspSemanticService;

    public CodeReferenceService(WorkspaceFileService workspaceFileService) {
        this(workspaceFileService, null);
    }

    @Autowired
    public CodeReferenceService(WorkspaceFileService workspaceFileService,
                                LspSemanticService lspSemanticService) {
        this.workspaceFileService = workspaceFileService;
        this.lspSemanticService = lspSemanticService;
    }

    /** 一处命中：行号、是否声明、类型说明与所在行内容 */
    public record Occurrence(int line, boolean declaration, String detail, String snippet) {
    }

    /** 单文件的命中；{@code approximate=true} 表示文本近似（非 Java 或解析失败） */
    public record FileRefs(String path, boolean approximate, List<Occurrence> occurrences) {
    }

    /**
     * 一次引用查询的结果。
     *
     * @param engine   lsp / fallback
     * @param serverId 实际使用的语言服务器（LSP 时）
     * @param note     降级或结果说明；无说明为 null
     */
    public record ReferenceResult(String symbol, List<FileRefs> files, int declarations, int references,
                                  int scannedFiles, boolean truncated, String engine, String serverId,
                                  String note) {

        /** 兼容旧调用方：默认视为内置扫描结果 */
        public ReferenceResult(String symbol, List<FileRefs> files, int declarations, int references,
                               int scannedFiles, boolean truncated) {
            this(symbol, files, declarations, references, scannedFiles, truncated, ENGINE_FALLBACK, null, null);
        }

        public int total() {
            return declarations + references;
        }

        public boolean fromLsp() {
            return ENGINE_LSP.equals(engine);
        }
    }

    private record LspAttempt(ReferenceResult result, String serverId, String note) {
    }

    private record Candidate(Path file, String relative, int line, int column,
                             boolean declarationLike, String serverId) {
    }

    /**
     * 查找符号在工作区内的声明与引用。
     *
     * @param symbol  单个标识符（类名、方法名、字段名等）
     * @param subPath 可选，限定在某个工作区子目录内
     * @param limit   最多返回多少处；&lt;=0 时默认 100，上限 500
     */
    public ReferenceResult findReferences(String workspaceRoot, String symbol, String subPath, int limit) {
        String name = requireSymbol(symbol);
        int maxResults = limit <= 0 ? 100 : Math.min(limit, 500);

        Path root;
        try {
            root = Path.of(workspaceRoot).toAbsolutePath().normalize();
        } catch (Exception e) {
            throw new BusinessException("工作区路径无效：" + workspaceRoot);
        }
        if (!Files.isDirectory(root)) {
            throw new BusinessException("工作区不可读：" + workspaceRoot);
        }
        Path base = root;
        if (subPath != null && !subPath.isBlank()) {
            base = workspaceFileService.resolveInWorkspace(root, subPath);
            if (!Files.isDirectory(base)) {
                throw new BusinessException("目录不存在：" + subPath);
            }
        }

        String lspNote = null;
        if (lspSemanticService != null && lspSemanticService.enabled()) {
            LspAttempt attempt = tryLspReferences(root, base, name, maxResults);
            if (attempt.result() != null) {
                return attempt.result();
            }
            lspNote = attempt.note();
        }
        ReferenceResult fallback = scanFallback(root, base, name, maxResults);
        if (lspNote == null) {
            return fallback;
        }
        return new ReferenceResult(fallback.symbol(), fallback.files(), fallback.declarations(),
                fallback.references(), fallback.scannedFiles(), fallback.truncated(),
                ENGINE_FALLBACK, null, lspNote);
    }

    /* ================= LSP 路径 ================= */

    private LspAttempt tryLspReferences(Path root, Path base, String name, int maxResults) {
        int maxDepth = workspaceFileService.listDepthLimit() > 0
                ? workspaceFileService.listDepthLimit() : Integer.MAX_VALUE;
        int scanBudget = workspaceFileService.scanFileLimit() > 0
                ? workspaceFileService.scanFileLimit() : DEFAULT_SCAN_FILES;
        Pattern prefilter = Pattern.compile("(?<![\\w$])" + Pattern.quote(name) + "(?![\\w$])");

        List<Candidate> candidates = new ArrayList<>();
        Map<String, Optional<com.capsule.agentkey.lsp.LspServerDetector.ResolvedServer>> resolvedByExt =
                new HashMap<>();
        int[] scanned = {0};
        boolean[] rawMatch = {false};
        long budgetMillis = workspaceFileService.searchTimeBudgetMillis();
        long deadline = budgetMillis > 0
                ? workspaceFileService.clockNanos() + budgetMillis * 1_000_000L : Long.MAX_VALUE;
        try {
            Files.walkFileTree(base, Set.of(), maxDepth, new SimpleFileVisitor<>() {
                @Override
                public FileVisitResult preVisitDirectory(Path dir, BasicFileAttributes attrs) {
                    if (dir.equals(base)) {
                        return FileVisitResult.CONTINUE;
                    }
                    String dirName = dir.getFileName().toString();
                    if (WorkspaceIgnoreRules.isHiddenOrIgnoredDirectoryName(dirName)) {
                        return FileVisitResult.SKIP_SUBTREE;
                    }
                    return FileVisitResult.CONTINUE;
                }

                @Override
                public FileVisitResult visitFile(Path file, BasicFileAttributes attrs) {
                    if (scanned[0] >= scanBudget || candidates.size() >= LSP_CANDIDATE_SCAN_CAP) {
                        return FileVisitResult.TERMINATE;
                    }
                    if (workspaceFileService.clockNanos() >= deadline) {
                        return FileVisitResult.TERMINATE;
                    }
                    if (!attrs.isRegularFile() || !isSourceFile(file)) {
                        return FileVisitResult.CONTINUE;
                    }
                    String relative = root.relativize(file).toString().replace('\\', '/');
                    if (Files.isSymbolicLink(file)) {
                        try {
                            workspaceFileService.resolveInWorkspace(root, relative);
                        } catch (BusinessException e) {
                            return FileVisitResult.CONTINUE;
                        }
                    }
                    scanned[0]++;
                    String ext = LspServerCatalogExtension.extensionOf(file.getFileName().toString());
                    Optional<com.capsule.agentkey.lsp.LspServerDetector.ResolvedServer> resolved =
                            resolvedByExt.computeIfAbsent(ext, k -> lspSemanticService.resolve(root, file));
                    // 逐行流式读取，不整文件载入；长文件也不会撑爆内存
                    try (java.io.BufferedReader reader = Files.newBufferedReader(file, StandardCharsets.UTF_8)) {
                        String line;
                        int lineNo = 0;
                        while ((line = reader.readLine()) != null) {
                            lineNo++;
                            if ((lineNo & 255) == 0 && workspaceFileService.clockNanos() >= deadline) {
                                return FileVisitResult.TERMINATE;
                            }
                            Matcher matcher = prefilter.matcher(line);
                            if (!matcher.find()) {
                                continue;
                            }
                            rawMatch[0] = true;
                            if (resolved.isEmpty()) {
                                continue;
                            }
                            boolean declarationLike = DECLARATION_HINT.matcher(line).find();
                            candidates.add(new Candidate(file, relative, lineNo, matcher.start() + 1,
                                    declarationLike, resolved.get().spec().id()));
                            if (candidates.size() >= LSP_CANDIDATE_SCAN_CAP) {
                                return FileVisitResult.TERMINATE;
                            }
                        }
                    } catch (IOException | OutOfMemoryError e) {
                        return FileVisitResult.CONTINUE;
                    }
                    return FileVisitResult.CONTINUE;
                }
            });
        } catch (IOException e) {
            log.debug("LSP 候选扫描失败: {}", e.getMessage());
        }

        if (!rawMatch[0]) {
            // 整个工作区都没有出现该符号：直接走降级路径给出一致的“没有找到”
            return new LspAttempt(null, null, null);
        }
        if (candidates.isEmpty()) {
            return new LspAttempt(null, null, "未检测到可用语言服务，已降级为" + FALLBACK_DESC);
        }

        candidates.sort(Comparator
                .comparing((Candidate c) -> !c.declarationLike())
                .thenComparing(Candidate::relative)
                .thenComparingInt(Candidate::line)
                .thenComparingInt(Candidate::column));
        int candidateLimit = lspSemanticService.referenceCandidateLimit();
        List<Candidate> limitedCandidates = candidates.size() > candidateLimit
                ? candidates.subList(0, candidateLimit) : candidates;

        long queryDeadline = System.currentTimeMillis() + lspSemanticService.referenceTimeoutMs();
        Set<String> failedServers = new HashSet<>();
        boolean anyOkEmpty = false;
        String lastError = null;
        String lastServerId = null;
        for (Candidate candidate : limitedCandidates) {
            if (failedServers.contains(candidate.serverId())) {
                continue;
            }
            long remaining = queryDeadline - System.currentTimeMillis();
            if (remaining <= 100) {
                lastError = "查询超时";
                break;
            }
            ReferencesOutcome references = lspSemanticService.referencesAt(root, candidate.file(),
                    candidate.line(), candidate.column(), true, remaining);
            if (!references.ok()) {
                failedServers.add(candidate.serverId());
                lastError = references.error();
                continue;
            }
            lastServerId = references.serverId();
            if (references.locations().isEmpty()) {
                anyOkEmpty = true;
                continue;
            }
            long defRemaining = Math.max(200, queryDeadline - System.currentTimeMillis());
            DefinitionOutcome definition = lspSemanticService.definitionAt(root, candidate.file(),
                    candidate.line(), candidate.column(), defRemaining);
            Set<String> declarationKeys = new LinkedHashSet<>();
            if (definition.ok()) {
                for (LspLocation location : definition.locations()) {
                    if (location.declaration()) {
                        declarationKeys.add(location.path() + ":" + location.line() + ":" + location.column());
                    }
                }
            }
            ReferenceResult built = buildLspResult(root, base, name, references.locations(),
                    declarationKeys, candidate, references.serverId(), maxResults, scanned[0]);
            if (built != null) {
                return new LspAttempt(built, references.serverId(), null);
            }
            // 只命中子目录外的位置：视为本次候选在限定范围为空，继续尝试
            anyOkEmpty = true;
        }

        if (anyOkEmpty) {
            return new LspAttempt(null, lastServerId,
                    "语言服务（" + lastServerId + "）未返回引用，已降级为" + FALLBACK_DESC);
        }
        if (lastError != null) {
            return new LspAttempt(null, lastServerId,
                    "语言服务调用失败（" + shorten(lastError) + "），已降级为" + FALLBACK_DESC);
        }
        return new LspAttempt(null, lastServerId, "语言服务未返回结果，已降级为" + FALLBACK_DESC);
    }

    private ReferenceResult buildLspResult(Path root, Path base, String name, List<LspLocation> locations,
                                           Set<String> declarationKeys, Candidate candidate, String serverId,
                                           int maxResults, int scannedFiles) {
        String baseRel = root.relativize(base).toString().replace('\\', '/');
        boolean restrict = !baseRel.isEmpty() && !".".equals(baseRel);
        List<LspLocation> unique = new ArrayList<>();
        Set<String> seen = new LinkedHashSet<>();
        for (LspLocation location : locations) {
            if (restrict && !(location.path().equals(baseRel) || location.path().startsWith(baseRel + "/"))) {
                continue;
            }
            String key = location.path() + ":" + location.line() + ":" + location.column();
            if (seen.add(key)) {
                unique.add(location);
            }
        }
        if (unique.isEmpty()) {
            return null;
        }
        boolean truncated = false;
        if (unique.size() > maxResults) {
            unique = new ArrayList<>(unique.subList(0, maxResults));
            truncated = true;
        }
        boolean definitionKnown = !declarationKeys.isEmpty();
        Map<String, List<Occurrence>> byPath = new TreeMap<>();
        Map<Path, List<String>> linesCache = new HashMap<>();
        int declarations = 0;
        int references = 0;
        for (LspLocation location : unique) {
            String key = location.path() + ":" + location.line() + ":" + location.column();
            boolean declaration = declarationKeys.contains(key);
            if (!declaration && !definitionKnown && location.path().equals(candidate.relative())
                    && location.line() == candidate.line()) {
                declaration = true;
            }
            if (declaration) {
                declarations++;
            } else {
                references++;
            }
            List<String> lines = linesCache.computeIfAbsent(root.resolve(location.path()), this::readLines);
            String snippet = snippet(lines, location.line());
            byPath.computeIfAbsent(location.path(), k -> new ArrayList<>())
                    .add(new Occurrence(location.line(), declaration, declaration ? "声明" : "引用", snippet));
        }
        List<FileRefs> files = new ArrayList<>();
        for (Map.Entry<String, List<Occurrence>> entry : byPath.entrySet()) {
            List<Occurrence> occurrences = new ArrayList<>(entry.getValue());
            occurrences.sort(Comparator.comparingInt(Occurrence::line));
            files.add(new FileRefs(entry.getKey(), false, List.copyOf(occurrences)));
        }
        String note = truncated ? "LSP 结果已按 limit 截断" : null;
        return new ReferenceResult(name, List.copyOf(files), declarations, references, scannedFiles,
                truncated, ENGINE_LSP, serverId, note);
    }

    private List<String> readLines(Path file) {
        try {
            return Files.readAllLines(file, StandardCharsets.UTF_8);
        } catch (IOException | OutOfMemoryError e) {
            return List.of();
        }
    }

    private static String shorten(String text) {
        if (text == null) {
            return "";
        }
        return text.length() > 120 ? text.substring(0, 120) + "…" : text;
    }

    /** 仅用于从文件名取扩展名，避免引入额外依赖 */
    private static final class LspServerCatalogExtension {
        private static String extensionOf(String fileName) {
            int dot = fileName.lastIndexOf('.');
            return dot <= 0 ? "" : fileName.substring(dot).toLowerCase(Locale.ROOT);
        }
    }

    /* ================= 内置降级扫描 ================= */

    private ReferenceResult scanFallback(Path root, Path base, String name, int maxResults) {
        int maxDepth = workspaceFileService.listDepthLimit() > 0
                ? workspaceFileService.listDepthLimit() : Integer.MAX_VALUE;
        int scanBudget = workspaceFileService.scanFileLimit() > 0
                ? workspaceFileService.scanFileLimit() : DEFAULT_SCAN_FILES;
        Pattern prefilter = Pattern.compile("(?<![\\w$])" + Pattern.quote(name) + "(?![\\w$])");

        List<FileRefs> files = new ArrayList<>();
        int[] scanned = {0};
        int[] occurrencesTotal = {0};
        int[] declarations = {0};
        int[] references = {0};
        boolean[] truncated = {false};
        String[] lastScanned = {null};
        long budgetMillis = workspaceFileService.searchTimeBudgetMillis();
        long deadline = budgetMillis > 0
                ? workspaceFileService.clockNanos() + budgetMillis * 1_000_000L : Long.MAX_VALUE;

        try {
            Files.walkFileTree(base, Set.of(), maxDepth, new SimpleFileVisitor<>() {
                @Override
                public FileVisitResult preVisitDirectory(Path dir, BasicFileAttributes attrs) {
                    if (dir.equals(base)) {
                        return FileVisitResult.CONTINUE;
                    }
                    String dirName = dir.getFileName().toString();
                    if (WorkspaceIgnoreRules.isHiddenOrIgnoredDirectoryName(dirName)) {
                        return FileVisitResult.SKIP_SUBTREE;
                    }
                    return FileVisitResult.CONTINUE;
                }

                @Override
                public FileVisitResult visitFile(Path file, BasicFileAttributes attrs) {
                    if (occurrencesTotal[0] >= maxResults) {
                        truncated[0] = true;
                        return FileVisitResult.TERMINATE;
                    }
                    if (scanned[0] >= scanBudget) {
                        truncated[0] = true;
                        return FileVisitResult.TERMINATE;
                    }
                    if (workspaceFileService.clockNanos() >= deadline) {
                        truncated[0] = true;
                        return FileVisitResult.TERMINATE;
                    }
                    if (!attrs.isRegularFile() || !isSourceFile(file)) {
                        return FileVisitResult.CONTINUE;
                    }
                    String relative = root.relativize(file).toString().replace('\\', '/');
                    if (Files.isSymbolicLink(file)) {
                        try {
                            // 软链接必须在读取前做边界校验，与 search_files 口径一致
                            workspaceFileService.resolveInWorkspace(root, relative);
                        } catch (BusinessException e) {
                            return FileVisitResult.CONTINUE;
                        }
                    }
                    List<String> lines;
                    try {
                        lines = Files.readAllLines(file, StandardCharsets.UTF_8);
                    } catch (IOException | OutOfMemoryError e) {
                        return FileVisitResult.CONTINUE;
                    }
                    scanned[0]++;
                    lastScanned[0] = relative;
                    if (lines.stream().noneMatch(line -> prefilter.matcher(line).find())) {
                        return FileVisitResult.CONTINUE;
                    }

                    boolean approximate = true;
                    List<Occurrence> occurrences = List.of();
                    if (relative.toLowerCase(Locale.ROOT).endsWith(".java")) {
                        List<JavaReferenceAnalyzer.Occurrence> javaHits =
                                JavaReferenceAnalyzer.find(String.join("\n", lines), name);
                        if (!javaHits.isEmpty()) {
                            approximate = false;
                            occurrences = javaHits.stream()
                                    .map(hit -> new Occurrence(hit.line(), hit.declaration(),
                                            hit.detail(), snippet(lines, hit.line())))
                                    .toList();
                        }
                    }
                    if (occurrences.isEmpty()) {
                        occurrences = textOccurrences(lines, prefilter);
                    }
                    if (occurrences.isEmpty()) {
                        // 只出现在注释/字符串里：Java 语法树已排除，不再报噪音
                        return FileVisitResult.CONTINUE;
                    }
                    if (occurrences.size() > MAX_OCCURRENCES_PER_FILE) {
                        occurrences = occurrences.subList(0, MAX_OCCURRENCES_PER_FILE);
                        truncated[0] = true;
                    }
                    if (occurrencesTotal[0] + occurrences.size() > maxResults) {
                        occurrences = occurrences.subList(0, maxResults - occurrencesTotal[0]);
                        truncated[0] = true;
                    }
                    for (Occurrence occurrence : occurrences) {
                        if (occurrence.declaration()) {
                            declarations[0]++;
                        } else {
                            references[0]++;
                        }
                    }
                    occurrencesTotal[0] += occurrences.size();
                    files.add(new FileRefs(relative, approximate, List.copyOf(occurrences)));
                    return FileVisitResult.CONTINUE;
                }
            });
        } catch (IOException e) {
            throw new BusinessException("引用查找失败：" + e.getMessage());
        }

        if (truncated[0]) {
            log.warn("引用查找结果被截断: root={}, symbol={}, scanned={}, scanBudget={}, results={}, limit={}, last={}",
                    root, name, scanned[0], scanBudget, occurrencesTotal[0], maxResults, lastScanned[0]);
        }
        files.sort(Comparator.comparing(FileRefs::path));
        return new ReferenceResult(name, List.copyOf(files), declarations[0], references[0],
                scanned[0], truncated[0]);
    }

    private static String requireSymbol(String symbol) {
        if (symbol == null || symbol.isBlank()) {
            throw new BusinessException("符号名不能为空");
        }
        String name = symbol.trim();
        if (!SYMBOL_PATTERN.matcher(name).matches() || name.length() > MAX_SYMBOL_LENGTH) {
            throw new BusinessException("符号名必须是单个标识符（字母/数字/下划线/$），"
                    + "如需查 'Foo.bar' 请只传 'bar'：" + name);
        }
        return name;
    }

    private boolean isSourceFile(Path file) {
        String rawName = file.getFileName().toString();
        if (WorkspaceIgnoreRules.isIgnoredFileName(rawName)) {
            return false;
        }
        String fileName = rawName.toLowerCase(Locale.ROOT);
        int dot = fileName.lastIndexOf('.');
        if (dot <= 0) {
            return false;
        }
        return SOURCE_EXTENSIONS.contains(fileName.substring(dot + 1));
    }

    private static List<Occurrence> textOccurrences(List<String> lines, Pattern prefilter) {
        List<Occurrence> occurrences = new ArrayList<>();
        for (int i = 0; i < lines.size(); i++) {
            Matcher matcher = prefilter.matcher(lines.get(i));
            if (matcher.find()) {
                occurrences.add(new Occurrence(i + 1, false, "引用", snippet(lines, i + 1)));
            }
        }
        return occurrences;
    }

    private static String snippet(List<String> lines, int line) {
        if (line < 1 || line > lines.size()) {
            return "";
        }
        String text = lines.get(line - 1).trim();
        return text.length() > MAX_SNIPPET_LENGTH ? text.substring(0, MAX_SNIPPET_LENGTH) + "…" : text;
    }
}
