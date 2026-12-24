package com.capsule.agentkey.lsp;

import com.capsule.agentkey.lsp.LspServerCatalog.LspServerSpec;
import com.capsule.agentkey.lsp.LspServerDetector.ResolvedServer;
import com.fasterxml.jackson.databind.JsonNode;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;

import java.net.URI;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 本地 LSP 语义能力门面：references / definition / documentSymbol / diagnostics。
 *
 * <p>所有方法都不抛异常，失败时以 outcome 对象显式返回错误，由调用方决定降级策略；
 * 常驻连接复用由 {@link LspServerManager} 负责。语言服务器解析来自内置目录 +
 * 自动探测 + 设置页覆盖，不读取仓库内命令配置。</p>
 */
@Service
@Slf4j
public class LspSemanticService {

    private final LspProperties properties;
    private final LspServerDetector detector;
    private final LspServerManager manager;

    /** documentSymbol 短缓存：key=path+mtime+size+server，供 repo_map 反复调用复用 */
    private final Map<String, List<String>> repoMapSymbolCache = new ConcurrentHashMap<>();

    public LspSemanticService(LspProperties properties,
                              LspServerDetector detector, LspServerManager manager) {
        this.properties = properties;
        this.detector = detector;
        this.manager = manager;
    }

    /** 工作区相对路径（POSIX 风格）；工作区外或非 file URI 返回 null */
    public record LspLocation(String path, int line, int column, boolean declaration) {
    }

    public record ReferencesOutcome(boolean ok, String serverId, String error, List<LspLocation> locations) {
        public ReferencesOutcome {
            locations = locations == null ? List.of() : List.copyOf(locations);
        }
    }

    public record DefinitionOutcome(boolean ok, String serverId, String error, List<LspLocation> locations) {
        public DefinitionOutcome {
            locations = locations == null ? List.of() : List.copyOf(locations);
        }
    }

    public record SymbolEntry(String name, int kind, String detail, int line) {
    }

    public record SymbolsOutcome(boolean ok, String serverId, String error, List<SymbolEntry> symbols) {
        public SymbolsOutcome {
            symbols = symbols == null ? List.of() : List.copyOf(symbols);
        }
    }

    /**
     * repo_map 批量符号结果。
     *
     * @param symbolsByPath     从 LSP documentSymbol 成功取得的文件（相对路径 -> 展示符号）
     * @param anyServerAvailable 是否存在至少一个可用的语言服务器
     * @param fallbackOccurred  有服务器可用但调用失败/超时，部分文件回退轻量索引
     * @param error             失败说明（无失败为空）
     */
    public record RepoMapSymbols(Map<String, List<String>> symbolsByPath,
                                 boolean anyServerAvailable, boolean fallbackOccurred, String error) {
        public RepoMapSymbols {
            symbolsByPath = symbolsByPath == null ? Map.of() : Map.copyOf(symbolsByPath);
        }
    }

    public record DiagnosticItem(String path, int line, int column, int severity, String message) {
    }

    public record DiagnosticsOutcome(boolean available, String serverId, String error,
                                     List<DiagnosticItem> items, boolean partial) {
        public DiagnosticsOutcome {
            items = items == null ? List.of() : List.copyOf(items);
        }
    }

    /* ================= 基础解析 ================= */

    public boolean enabled() {
        return properties.isEnabled();
    }

    public Optional<ResolvedServer> resolve(Path workspaceRoot, Path file) {
        if (!properties.isEnabled() || workspaceRoot == null || file == null) {
            return Optional.empty();
        }
        return detector.resolveForFile(workspaceRoot, file);
    }

    /** 该文件当前是否存在可用的语言服务器（只做探测，不启动进程） */
    public boolean hasAvailableServer(Path workspaceRoot, Path file) {
        return resolve(workspaceRoot, file).isPresent();
    }

    /** 扩展名是否被内置目录或用户覆盖扩展名覆盖（用于诊断文件预筛选） */
    public boolean supportsExtension(String extension) {
        return detector.specForExtension(extension).isPresent();
    }

    public int referenceCandidateLimit() {
        return Math.max(1, properties.getReferenceCandidateLimit());
    }

    public long referenceTimeoutMs() {
        return Math.max(1000, properties.getReferenceTimeoutMs());
    }

    public int repoMapMaxFiles() {
        return Math.max(0, properties.getRepoMapMaxFiles());
    }

    public long repoMapTimeoutMs() {
        return Math.max(1000, properties.getRepoMapTimeoutMs());
    }

    /**
     * 获取连接：初始化中最多等待 startupWaitBudgetMs（超时立即降级，后台继续初始化）；
     * 连接正忙时按配置快速降级，不排队等待。
     */
    private LspConnection acquireConnection(Path root, ResolvedServer server, long timeoutMs)
            throws LspException {
        long startupBudget = Math.max(100, properties.getStartupWaitBudgetMs());
        long waitMs = Math.min(Math.max(100, timeoutMs), startupBudget);
        LspConnection connection = manager.acquire(root, server, timeoutMs, waitMs);
        if (properties.isBusyFastDegrade() && connection.isBusy()) {
            throw new LspException("语言服务忙碌（" + server.spec().id() + "），已快速降级");
        }
        return connection;
    }

    /* ================= references / definition ================= */

    public ReferencesOutcome referencesAt(Path workspaceRoot, Path file, int line1, int column1,
                                          boolean includeDeclaration, long timeoutMs) {
        Optional<ResolvedServer> resolved = resolve(workspaceRoot, file);
        if (resolved.isEmpty()) {
            return new ReferencesOutcome(false, null, "未检测到可用的语言服务器", List.of());
        }
        ResolvedServer server = resolved.get();
        LspConnection connection = null;
        try {
            connection = acquireConnection(workspaceRoot, server, timeoutMs);
            JsonNode result = connection.references(file, line1 - 1, column1 - 1,
                    includeDeclaration, timeoutMs);
            Path root = workspaceRoot.toAbsolutePath().normalize();
            List<LspLocation> locations = parseLocations(result, root);
            // 冷启动时语言服务器可能仍在后台加载项目（例如 tsserver 读取 tsconfig），
            // 首次引用查询可能只返回当前文件；短暂重试等待跨文件索引就绪，避免返回不完整结果。
            String queryPath = relativize(root, file.toAbsolutePath().normalize());
            if (queryPath != null && connection.ageMs() < 5000
                    && locations.stream().allMatch(loc -> loc.path().equals(queryPath))) {
                for (int retry = 0; retry < 2 && connection.ageMs() < 6000; retry++) {
                    try {
                        Thread.sleep(700);
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                        break;
                    }
                    List<LspLocation> retried = parseLocations(connection.references(file, line1 - 1,
                            column1 - 1, includeDeclaration, timeoutMs), root);
                    if (!retried.isEmpty() || locations.isEmpty()) {
                        locations = retried;
                    }
                    if (retried.stream().anyMatch(loc -> !loc.path().equals(queryPath))) {
                        break;
                    }
                }
            }
            return new ReferencesOutcome(true, server.spec().id(), null, locations);
        } catch (LspException e) {
            handleRequestFailure(connection, e);
            return new ReferencesOutcome(false, server.spec().id(), e.getMessage(), List.of());
        } catch (Exception e) {
            handleRequestFailure(connection, new LspException(e.getMessage(), e));
            return new ReferencesOutcome(false, server.spec().id(), e.getMessage(), List.of());
        }
    }

    public DefinitionOutcome definitionAt(Path workspaceRoot, Path file, int line1, int column1,
                                          long timeoutMs) {
        Optional<ResolvedServer> resolved = resolve(workspaceRoot, file);
        if (resolved.isEmpty()) {
            return new DefinitionOutcome(false, null, "未检测到可用的语言服务器", List.of());
        }
        ResolvedServer server = resolved.get();
        LspConnection connection = null;
        try {
            connection = acquireConnection(workspaceRoot, server, timeoutMs);
            JsonNode result = connection.definition(file, line1 - 1, column1 - 1, timeoutMs);
            List<LspLocation> locations = parseLocations(result, workspaceRoot.toAbsolutePath().normalize());
            List<LspLocation> marked = locations.stream()
                    .map(loc -> new LspLocation(loc.path(), loc.line(), loc.column(), true))
                    .toList();
            return new DefinitionOutcome(true, server.spec().id(), null, marked);
        } catch (LspException e) {
            handleRequestFailure(connection, e);
            return new DefinitionOutcome(false, server.spec().id(), e.getMessage(), List.of());
        } catch (Exception e) {
            handleRequestFailure(connection, new LspException(e.getMessage(), e));
            return new DefinitionOutcome(false, server.spec().id(), e.getMessage(), List.of());
        }
    }

    /* ================= documentSymbol ================= */

    public SymbolsOutcome documentSymbols(Path workspaceRoot, Path file, long timeoutMs) {
        Optional<ResolvedServer> resolved = resolve(workspaceRoot, file);
        if (resolved.isEmpty()) {
            return new SymbolsOutcome(false, null, "未检测到可用的语言服务器", List.of());
        }
        ResolvedServer server = resolved.get();
        LspConnection connection = null;
        try {
            connection = acquireConnection(workspaceRoot, server, timeoutMs);
            JsonNode result = connection.documentSymbol(file, timeoutMs);
            return new SymbolsOutcome(true, server.spec().id(), null, parseDocumentSymbols(result));
        } catch (LspException e) {
            handleRequestFailure(connection, e);
            return new SymbolsOutcome(false, server.spec().id(), e.getMessage(), List.of());
        } catch (Exception e) {
            handleRequestFailure(connection, new LspException(e.getMessage(), e));
            return new SymbolsOutcome(false, server.spec().id(), e.getMessage(), List.of());
        }
    }

    /**
     * repo_map 专用批量符号查询：优先 documentSymbol，失败/超时回退轻量索引。
     *
     * @param relativePaths 工作区相对路径（POSIX 风格）
     */
    public RepoMapSymbols repoMapSymbols(Path rawRoot, List<String> relativePaths, int maxFiles,
                                         long timeoutMs, int maxSymbolsPerFile) {
        if (!properties.isEnabled() || rawRoot == null || relativePaths == null || relativePaths.isEmpty()) {
            return new RepoMapSymbols(Map.of(), false, false, null);
        }
        Path root = rawRoot.toAbsolutePath().normalize();
        long deadline = System.currentTimeMillis() + Math.max(100, timeoutMs);
        Map<String, List<String>> symbolsByPath = new LinkedHashMap<>();
        Map<String, Optional<ResolvedServer>> serverByExt = new LinkedHashMap<>();
        Set<String> failedServers = new LinkedHashSet<>();
        boolean anyServerAvailable = false;
        boolean fallbackOccurred = false;
        String error = null;
        int lspCalls = 0;
        int maxCalls = Math.max(0, maxFiles);

        for (String relative : relativePaths) {
            if (relative == null || relative.isBlank()) {
                continue;
            }
            String ext = LspServerCatalog.extensionOf(relative);
            Optional<ResolvedServer> resolved = serverByExt.computeIfAbsent(ext, key ->
                    detector.specForExtension(key)
                            .flatMap(spec -> detector.resolve(root, spec)));
            if (resolved.isEmpty()) {
                continue;
            }
            ResolvedServer server = resolved.get();
            anyServerAvailable = true;
            if (failedServers.contains(server.spec().id())) {
                fallbackOccurred = true;
                continue;
            }
            Path file = root.resolve(relative).normalize();
            if (!file.startsWith(root) || !Files.isRegularFile(file)) {
                continue;
            }
            String cacheKey = cacheKey(root, relative, file, server);
            List<String> cached = cacheKey == null ? null : repoMapSymbolCache.get(cacheKey);
            if (cached != null) {
                if (!cached.isEmpty()) {
                    symbolsByPath.put(relative, cached);
                }
                continue;
            }
            if (lspCalls >= maxCalls) {
                // 达到 repo_map 的 LSP 文件预算：其余文件保持轻量索引，不视为失败
                continue;
            }
            long remaining = deadline - System.currentTimeMillis();
            if (remaining <= 50) {
                fallbackOccurred = true;
                error = "语言服务符号查询超时";
                break;
            }
            LspConnection connection = null;
            try {
                connection = acquireConnection(root, server, remaining);
                JsonNode result = connection.documentSymbol(file, remaining);
                lspCalls++;
                List<SymbolEntry> entries = parseDocumentSymbols(result);
                List<String> display = toRepoMapDisplay(entries, maxSymbolsPerFile);
                if (cacheKey != null) {
                    if (repoMapSymbolCache.size() > 1000) {
                        repoMapSymbolCache.clear();
                    }
                    repoMapSymbolCache.put(cacheKey, display);
                }
                if (!display.isEmpty()) {
                    symbolsByPath.put(relative, display);
                }
            } catch (LspException e) {
                lspCalls++;
                fallbackOccurred = true;
                error = e.getMessage();
                failedServers.add(server.spec().id());
                handleRequestFailure(connection, e);
                log.debug("repo_map LSP documentSymbol 失败，回退轻量索引: file={}, error={}",
                        relative, e.getMessage());
            } catch (Exception e) {
                lspCalls++;
                fallbackOccurred = true;
                error = e.getMessage();
                failedServers.add(server.spec().id());
                handleRequestFailure(connection, new LspException(e.getMessage(), e));
            }
        }
        return new RepoMapSymbols(symbolsByPath, anyServerAvailable, fallbackOccurred, error);
    }

    private String cacheKey(Path root, String relative, Path file, ResolvedServer server) {
        try {
            BasicFileAttributes attrs = Files.readAttributes(file, BasicFileAttributes.class);
            return root + "|" + relative + "|" + attrs.lastModifiedTime().toMillis() + "|" + attrs.size()
                    + "|" + server.spec().id() + "|" + String.join(" ", server.command());
        } catch (Exception e) {
            return null;
        }
    }

    /** 把 documentSymbol 结果转成 repo map 的展示符号（类型用原名、可调用加括号） */
    public static List<String> toRepoMapDisplay(List<SymbolEntry> entries, int maxSymbols) {
        int max = Math.max(0, maxSymbols);
        List<String> display = new ArrayList<>();
        Set<String> seen = new LinkedHashSet<>();
        for (SymbolEntry entry : entries) {
            if (display.size() >= max) {
                break;
            }
            String text = displayFor(entry);
            if (text != null && seen.add(text)) {
                display.add(text);
            }
        }
        return display;
    }

    private static String displayFor(SymbolEntry entry) {
        int kind = entry.kind();
        // 跳过文件/模块/命名空间/包等容器型符号，避免地图噪音
        if (kind == 1 || kind == 2 || kind == 3 || kind == 4 || kind == 26) {
            return null;
        }
        return switch (kind) {
            case 6, 9, 12 -> entry.name() + "()";
            default -> entry.name();
        };
    }

    /* ================= diagnostics ================= */

    public DiagnosticsOutcome diagnostics(Path rawRoot, List<Path> files, long timeoutMs) {
        if (!properties.isEnabled() || rawRoot == null || files == null || files.isEmpty()) {
            return new DiagnosticsOutcome(false, null, "语言服务不可用", List.of(), false);
        }
        Path root = rawRoot.toAbsolutePath().normalize();
        // 按语言服务器分组
        Map<String, ResolvedServer> servers = new LinkedHashMap<>();
        Map<String, List<Path>> filesByServer = new LinkedHashMap<>();
        List<String> unresolvedReasons = new ArrayList<>();
        for (Path rawFile : files) {
            if (rawFile == null) {
                continue;
            }
            Path file = rawFile.toAbsolutePath().normalize();
            String ext = LspServerCatalog.extensionOf(file.getFileName() == null ? "" : file.getFileName().toString());
            Optional<LspServerSpec> spec = detector.specForExtension(ext);
            if (spec.isEmpty()) {
                continue;
            }
            Optional<ResolvedServer> resolved = detector.resolve(root, spec.get());
            if (resolved.isEmpty()) {
                unresolvedReasons.add(spec.get().displayName() + " 语言服务器未安装或不可用");
                continue;
            }
            String serverId = resolved.get().spec().id();
            servers.putIfAbsent(serverId, resolved.get());
            filesByServer.computeIfAbsent(serverId, k -> new ArrayList<>()).add(file);
        }
        if (filesByServer.isEmpty()) {
            String error = unresolvedReasons.isEmpty() ? "未检测到可用的语言服务器"
                    : String.join("；", new LinkedHashSet<>(unresolvedReasons));
            return new DiagnosticsOutcome(false, null, error, List.of(), false);
        }

        long deadline = System.currentTimeMillis() + Math.max(200, timeoutMs);
        List<DiagnosticItem> items = new ArrayList<>();
        List<String> succeededServers = new ArrayList<>();
        boolean anyAvailable = false;
        boolean partial = false;
        String lastError = null;
        for (Map.Entry<String, List<Path>> group : filesByServer.entrySet()) {
            ResolvedServer server = servers.get(group.getKey());
            long remaining = Math.max(200, deadline - System.currentTimeMillis());
            LspConnection connection = null;
            try {
                connection = acquireConnection(root, server, remaining);
                LspConnection.DiagnosticsBatch batch = connection.collectDiagnostics(group.getValue(), remaining);
                if (!batch.available()) {
                    partial = partial || anyAvailable || batch.timedOut();
                    lastError = "等待语言服务器诊断超时（" + server.spec().displayName() + "）";
                    continue;
                }
                anyAvailable = true;
                succeededServers.add(server.spec().id());
                for (Map.Entry<Path, List<JsonNode>> entry : batch.diagnosticsByFile().entrySet()) {
                    String relative = relativize(root, entry.getKey());
                    if (relative == null) {
                        continue;
                    }
                    for (JsonNode node : entry.getValue()) {
                        items.add(parseDiagnosticItem(node, relative));
                    }
                }
                if (batch.timedOut()) {
                    partial = true;
                }
            } catch (LspException e) {
                lastError = e.getMessage();
                partial = partial || anyAvailable;
                handleRequestFailure(connection, e);
            } catch (Exception e) {
                lastError = e.getMessage();
                partial = partial || anyAvailable;
                handleRequestFailure(connection, new LspException(e.getMessage(), e));
            }
        }
        return new DiagnosticsOutcome(anyAvailable,
                succeededServers.isEmpty() ? null : String.join(",", succeededServers),
                anyAvailable ? (partial ? "部分文件诊断超时" : null) : (lastError == null ? "语言服务不可用" : lastError),
                items, partial);
    }

    private DiagnosticItem parseDiagnosticItem(JsonNode item, String relativePath) {
        JsonNode start = item.path("range").path("start");
        int line = Math.max(1, start.path("line").asInt(0) + 1);
        int column = Math.max(1, start.path("character").asInt(0) + 1);
        int severity = item.path("severity").asInt(3);
        String message = item.path("message").asText("");
        return new DiagnosticItem(relativePath, line, column, severity, message);
    }

    /* ================= JSON 解析 ================= */

    private List<LspLocation> parseLocations(JsonNode result, Path root) {
        if (result == null || result.isNull() || result.isMissingNode()) {
            return List.of();
        }
        List<LspLocation> locations = new ArrayList<>();
        Set<String> dedupe = new LinkedHashSet<>();
        if (result.isArray()) {
            for (JsonNode item : result) {
                addLocation(locations, dedupe, item, root);
            }
        } else if (result.isObject()) {
            addLocation(locations, dedupe, result, root);
        }
        return locations;
    }

    private void addLocation(List<LspLocation> out, Set<String> dedupe, JsonNode node, Path root) {
        if (node == null || !node.isObject()) {
            return;
        }
        String uri = node.path("uri").asText(null);
        JsonNode range = node.path("range");
        if (uri == null && node.hasNonNull("targetUri")) {
            uri = node.path("targetUri").asText(null);
            range = node.has("targetSelectionRange") ? node.path("targetSelectionRange")
                    : node.path("targetRange");
        }
        if (uri == null) {
            return;
        }
        String relative = relativizeUri(root, uri);
        if (relative == null) {
            return;
        }
        JsonNode start = range.path("start");
        int line = Math.max(1, start.path("line").asInt(0) + 1);
        int column = Math.max(1, start.path("character").asInt(0) + 1);
        if (dedupe.add(relative + ":" + line + ":" + column)) {
            out.add(new LspLocation(relative, line, column, false));
        }
    }

    static List<SymbolEntry> parseDocumentSymbols(JsonNode result) {
        List<SymbolEntry> entries = new ArrayList<>();
        if (result == null || result.isNull() || result.isMissingNode()) {
            return entries;
        }
        collectSymbols(result, entries);
        return entries;
    }

    private static void collectSymbols(JsonNode node, List<SymbolEntry> out) {
        if (node == null) {
            return;
        }
        if (node.isArray()) {
            for (JsonNode child : node) {
                collectSymbols(child, out);
            }
            return;
        }
        if (!node.isObject()) {
            return;
        }
        String name = node.path("name").asText("");
        int kind = node.path("kind").asInt(0);
        String detail = node.path("detail").asText("");
        JsonNode range = node.has("range") ? node.path("range") : node.path("location").path("range");
        int line = Math.max(1, range.path("start").path("line").asInt(0) + 1);
        if (!name.isEmpty() && kind > 0) {
            out.add(new SymbolEntry(name, kind, detail, line));
        }
        JsonNode children = node.path("children");
        if (children.isArray()) {
            collectSymbols(children, out);
        }
    }

    private void handleRequestFailure(LspConnection connection, LspException error) {
        if (connection == null) {
            return;
        }
        String message = error.getMessage() == null ? "" : error.getMessage();
        boolean dead = !connection.isAlive()
                || message.contains("超时")
                || message.contains("已关闭")
                || message.contains("已退出")
                || message.contains("失败");
        if (dead) {
            manager.discard(connection);
        }
    }

    private String relativize(Path root, Path file) {
        try {
            Path normalized = file.toAbsolutePath().normalize();
            if (!normalized.startsWith(root)) {
                return null;
            }
            return root.relativize(normalized).toString().replace('\\', '/');
        } catch (Exception e) {
            return null;
        }
    }

    private String relativizeUri(Path root, String rawUri) {
        try {
            URI uri = URI.create(rawUri);
            if (!"file".equalsIgnoreCase(uri.getScheme())) {
                return null;
            }
            return relativize(root, Path.of(uri).toAbsolutePath().normalize());
        } catch (Exception e) {
            return null;
        }
    }
}
