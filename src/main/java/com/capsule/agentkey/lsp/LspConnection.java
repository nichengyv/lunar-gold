package com.capsule.agentkey.lsp;

import com.capsule.agentkey.lsp.LspServerCatalog.LspServerSpec;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.NullNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import lombok.extern.slf4j.Slf4j;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * 一个常驻语言服务器连接（按工作区 + 服务器配置隔离）。
 *
 * <p>负责进程生命周期、initialize/initialized 握手、文档同步（didOpen/didChange）、
 * documentSymbol/definition/references 请求与 publishDiagnostics 等待。服务端发起的
 * 反向请求（workspace/configuration、client/registerCapability 等）会被应答，未知方法
 * 返回 MethodNotFound。超时/进程退出由调用方捕获并降级或重建。</p>
 */
@Slf4j
public class LspConnection implements AutoCloseable {

    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final long MAX_DOCUMENT_BYTES = 2 * 1024 * 1024;
    private static final int STDERR_LINES = 20;

    private final String serverId;
    private final Path workspaceRoot;
    private final List<String> command;
    private final LspServerSpec spec;
    private final Process process;
    private volatile long lastMemorySampleAt;
    private volatile long lastMemoryBytes;
    private volatile JsonRpcConnection rpc;
    private volatile Thread stderrThread;
    private final Deque<String> stderrTail = new ArrayDeque<>();
    private final Object stderrLock = new Object();
    private final AtomicBoolean closed = new AtomicBoolean(false);
    private final Object docLock = new Object();
    private final Map<String, DocState> documents = new LinkedHashMap<>();
    private final Map<String, List<JsonNode>> latestDiagnostics = new ConcurrentHashMap<>();
    private final Map<String, CompletableFuture<List<JsonNode>>> diagnosticWaiters = new ConcurrentHashMap<>();
    private final long createdAt = System.currentTimeMillis();
    private volatile JsonNode initializeResult = NullNode.getInstance();
    /** 在途语义请求数：>0 表示忙碌，供调用方快速降级与状态展示 */
    private final java.util.concurrent.atomic.AtomicInteger inFlight = new java.util.concurrent.atomic.AtomicInteger();
    /** 语言服务器主动上报的 $/progress 信息（best-effort） */
    private volatile String progressTitle;
    private volatile String progressMessage;
    private volatile Integer progressPercentage;

    private record DocState(String uri, int version, String text) {
    }

    /** 一次诊断采集结果：available=false 表示没有收到任何 publishDiagnostics（超时/崩溃） */
    public record DiagnosticsBatch(boolean available, Map<Path, List<JsonNode>> diagnosticsByFile,
                                   boolean timedOut) {
        public DiagnosticsBatch {
            diagnosticsByFile = diagnosticsByFile == null ? Map.of() : Map.copyOf(diagnosticsByFile);
        }
    }

    private LspConnection(String serverId, Path workspaceRoot, List<String> command,
                          LspServerSpec spec, Process process) {
        this.serverId = serverId;
        this.workspaceRoot = workspaceRoot;
        this.command = List.copyOf(command);
        this.spec = spec;
        this.process = process;
    }

    /**
     * 启动语言服务器并完成 initialize 握手。
     */
    public static LspConnection start(String serverId, List<String> command, Path workspaceRoot,
                                      LspServerSpec spec, long initializeTimeoutMs) throws LspException {
        if (command == null || command.isEmpty()) {
            throw new LspException("语言服务器启动命令为空");
        }
        Path root = workspaceRoot.toAbsolutePath().normalize();
        Process process;
        try {
            process = new ProcessBuilder(command)
                    .directory(root.toFile())
                    .redirectErrorStream(false)
                    .start();
        } catch (IOException e) {
            throw new LspException("无法启动语言服务器(" + serverId + "): " + e.getMessage(), e);
        }

        LspConnection connection = new LspConnection(serverId, root, command, spec, process);
        connection.stderrThread = drainStderr(process.getErrorStream(),
                connection.stderrTail, connection.stderrLock, serverId);
        JsonRpcConnection rpc = new JsonRpcConnection(
                process.getInputStream(), process.getOutputStream(),
                serverId + "@" + root.getFileName(),
                connection::handleReverseRequest,
                connection::handleNotification);
        connection.rpc = rpc;
        rpc.start();
        process.onExit().thenRun(() -> {
            int exit = -1;
            try {
                exit = process.exitValue();
            } catch (Exception ignored) {
                // 进程尚未完全退出时忽略
            }
            rpc.markClosed(new LspException("语言服务器进程已退出(" + serverId + ", exit=" + exit + ")"));
            connection.failWaiters(new LspException("语言服务器进程已退出(" + serverId + ")"));
        });
        try {
            connection.initialize(initializeTimeoutMs);
            return connection;
        } catch (LspException e) {
            String tail = connection.stderrTailText();
            connection.close();
            if (!tail.isBlank()) {
                throw new LspException(e.getMessage() + "；stderr: " + tail, e);
            }
            throw e;
        }
    }

    private void initialize(long timeoutMs) throws LspException {
        ObjectNode params = MAPPER.createObjectNode();
        params.put("processId", ProcessHandle.current().pid());
        ObjectNode clientInfo = params.putObject("clientInfo");
        clientInfo.put("name", "lunar-gold");
        clientInfo.put("version", "1.0");
        String rootUri = workspaceRoot.toUri().toString();
        params.put("rootUri", rootUri);
        params.put("rootPath", workspaceRoot.toString());
        ArrayNode folders = params.putArray("workspaceFolders");
        ObjectNode folder = folders.addObject();
        folder.put("uri", rootUri);
        folder.put("name", workspaceRoot.getFileName() == null ? "workspace" : workspaceRoot.getFileName().toString());
        ObjectNode capabilities = params.putObject("capabilities");
        ObjectNode workspace = capabilities.putObject("workspace");
        workspace.put("configuration", true);
        workspace.putObject("workspaceFolders").put("supported", true);
        workspace.put("applyEdit", false);
        ObjectNode textDocument = capabilities.putObject("textDocument");
        textDocument.putObject("synchronization").put("dynamicRegistration", false);
        textDocument.putObject("publishDiagnostics").put("relatedInformation", false);
        textDocument.putObject("documentSymbol").put("hierarchicalDocumentSymbolSupport", true);
        textDocument.putObject("definition").put("linkSupport", false);
        textDocument.putObject("references");
        textDocument.putObject("diagnostic").put("dynamicRegistration", false);

        JsonNode result = rpc.request("initialize", params, timeoutMs);
        this.initializeResult = result == null ? NullNode.getInstance() : result;
        ObjectNode initialized = MAPPER.createObjectNode();
        rpc.notify("initialized", initialized);
    }

    private JsonNode handleReverseRequest(String method, JsonNode params) throws LspException {
        return switch (method) {
            case "workspace/configuration" -> {
                JsonNode items = params.path("items");
                ArrayNode results = MAPPER.createArrayNode();
                if (items.isArray()) {
                    for (int i = 0; i < items.size(); i++) {
                        results.addObject();
                    }
                }
                yield results;
            }
            case "client/registerCapability", "client/unregisterCapability",
                 "window/workDoneProgress/create", "window/showMessageRequest",
                 "window/showDocument" -> {
                if ("window/showDocument".equals(method)) {
                    ObjectNode node = MAPPER.createObjectNode();
                    node.put("success", false);
                    yield node;
                }
                yield NullNode.getInstance();
            }
            case "workspace/applyEdit" -> {
                ObjectNode node = MAPPER.createObjectNode();
                node.put("applied", false);
                yield node;
            }
            default -> throw new LspException(-32601, "Method not found: " + method);
        };
    }

    private void handleNotification(String method, JsonNode params) {
        if ("$/progress".equals(method)) {
            handleProgress(params);
            return;
        }
        if (!"textDocument/publishDiagnostics".equals(method)) {
            return;
        }
        String uri = params.path("uri").asText("");
        if (uri.isEmpty()) {
            return;
        }
        String key = keyFromUri(uri);
        List<JsonNode> items = new ArrayList<>();
        JsonNode diagnostics = params.path("diagnostics");
        if (diagnostics.isArray()) {
            diagnostics.forEach(items::add);
        }
        latestDiagnostics.put(key, List.copyOf(items));
        CompletableFuture<List<JsonNode>> waiter = diagnosticWaiters.remove(key);
        if (waiter != null) {
            waiter.complete(List.copyOf(items));
        }
    }

    private void handleProgress(JsonNode params) {
        JsonNode value = params.path("value");
        String kind = value.path("kind").asText("");
        if ("end".equals(kind)) {
            progressTitle = null;
            progressMessage = null;
            progressPercentage = null;
            return;
        }
        if (value.hasNonNull("title")) {
            progressTitle = value.path("title").asText();
        }
        if (value.hasNonNull("message")) {
            progressMessage = value.path("message").asText();
        }
        if (value.has("percentage") && !value.path("percentage").isNull()) {
            progressPercentage = value.path("percentage").asInt();
        }
    }

    /* ================= 语义请求 ================= */

    public JsonNode documentSymbol(Path file, long timeoutMs) throws LspException {
        inFlight.incrementAndGet();
        try {
            String uri = ensureOpen(file);
            ObjectNode params = MAPPER.createObjectNode();
            params.putObject("textDocument").put("uri", uri);
            return rpc.request("textDocument/documentSymbol", params, timeoutMs);
        } finally {
            inFlight.decrementAndGet();
        }
    }

    public JsonNode definition(Path file, int line0, int character0, long timeoutMs) throws LspException {
        inFlight.incrementAndGet();
        try {
            String uri = ensureOpen(file);
            ObjectNode params = MAPPER.createObjectNode();
            params.putObject("textDocument").put("uri", uri);
            ObjectNode position = params.putObject("position");
            position.put("line", Math.max(0, line0));
            position.put("character", Math.max(0, character0));
            return rpc.request("textDocument/definition", params, timeoutMs);
        } finally {
            inFlight.decrementAndGet();
        }
    }

    public JsonNode references(Path file, int line0, int character0, boolean includeDeclaration,
                               long timeoutMs) throws LspException {
        inFlight.incrementAndGet();
        try {
            String uri = ensureOpen(file);
            ObjectNode params = MAPPER.createObjectNode();
            params.putObject("textDocument").put("uri", uri);
            ObjectNode position = params.putObject("position");
            position.put("line", Math.max(0, line0));
            position.put("character", Math.max(0, character0));
            params.putObject("context").put("includeDeclaration", includeDeclaration);
            return rpc.request("textDocument/references", params, timeoutMs);
        } finally {
            inFlight.decrementAndGet();
        }
    }

    /**
     * 采集这批文件的诊断：打开/更新文档后等待 publishDiagnostics。
     * 文件内容未变且已有缓存诊断时直接复用，避免服务端不回发导致等待超时。
     */
    public DiagnosticsBatch collectDiagnostics(List<Path> files, long timeoutMs) throws LspException {
        inFlight.incrementAndGet();
        try {
            return collectDiagnosticsInternal(files, timeoutMs);
        } finally {
            inFlight.decrementAndGet();
        }
    }

    private DiagnosticsBatch collectDiagnosticsInternal(List<Path> files, long timeoutMs) throws LspException {
        long deadline = System.currentTimeMillis() + Math.max(100, timeoutMs);
        Map<String, Path> keyToFile = new LinkedHashMap<>();
        Map<Path, List<JsonNode>> collected = new LinkedHashMap<>();
        Map<String, CompletableFuture<List<JsonNode>>> waiters = new LinkedHashMap<>();
        boolean reusingCache = false;

        for (Path raw : files) {
            Path file = raw.toAbsolutePath().normalize();
            if (!Files.isRegularFile(file)) {
                continue;
            }
            String uri = file.toUri().toString();
            String key = keyOf(file);
            keyToFile.put(key, file);
            String text;
            try {
                if (Files.size(file) > MAX_DOCUMENT_BYTES) {
                    continue;
                }
                text = Files.readString(file, StandardCharsets.UTF_8);
            } catch (IOException e) {
                continue;
            }
            boolean cacheHit;
            synchronized (docLock) {
                DocState state = documents.get(key);
                cacheHit = state != null && state.text.equals(text) && latestDiagnostics.containsKey(key);
                if (cacheHit) {
                    collected.put(file, latestDiagnostics.get(key));
                } else {
                    CompletableFuture<List<JsonNode>> waiter = new CompletableFuture<>();
                    diagnosticWaiters.put(key, waiter);
                    waiters.put(key, waiter);
                    try {
                        if (state == null) {
                            didOpen(file, uri, key, text);
                        } else if (!state.text.equals(text)) {
                            didChange(key, uri, state.version + 1, text);
                        } else {
                            // 内容未变但没有缓存诊断：关闭后重新打开强制服务端重发
                            didClose(key, uri);
                            didOpen(file, uri, key, text);
                        }
                    } catch (LspException e) {
                        diagnosticWaiters.remove(key);
                        waiters.remove(key);
                        throw e;
                    }
                }
            }
            if (cacheHit) {
                reusingCache = true;
            }
        }

        boolean timedOut = false;
        for (Map.Entry<String, CompletableFuture<List<JsonNode>>> entry : waiters.entrySet()) {
            long remaining = deadline - System.currentTimeMillis();
            try {
                if (remaining <= 0) {
                    timedOut = true;
                    continue;
                }
                List<JsonNode> items = entry.getValue().get(remaining, TimeUnit.MILLISECONDS);
                Path file = keyToFile.get(entry.getKey());
                if (file != null) {
                    collected.put(file, items);
                }
            } catch (TimeoutException e) {
                timedOut = true;
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                timedOut = true;
                break;
            } catch (ExecutionException e) {
                timedOut = true;
            } finally {
                diagnosticWaiters.remove(entry.getKey());
            }
        }

        // collected 同时包含缓存命中与按时收到 publishDiagnostics（含空数组=无错误）的文件；
        // 全部超时且无缓存时为空，表示不可用而不是“没有错误”
        boolean available = reusingCache || !collected.isEmpty();
        return new DiagnosticsBatch(available, collected, timedOut);
    }

    private String ensureOpen(Path rawFile) throws LspException {
        Path file = rawFile.toAbsolutePath().normalize();
        String uri = file.toUri().toString();
        String key = keyOf(file);
        String text;
        try {
            if (Files.size(file) > MAX_DOCUMENT_BYTES) {
                throw new LspException("文件过大，跳过语言服务请求：" + file.getFileName());
            }
            text = Files.readString(file, StandardCharsets.UTF_8);
        } catch (IOException e) {
            throw new LspException("读取文件失败(" + file.getFileName() + "): " + e.getMessage(), e);
        }
        synchronized (docLock) {
            DocState state = documents.get(key);
            if (state == null) {
                didOpen(file, uri, key, text);
            } else if (!state.text.equals(text)) {
                didChange(key, uri, state.version + 1, text);
            } else {
                return uri;
            }
        }
        return uri;
    }

    private void didOpen(Path file, String uri, String key, String text) throws LspException {
        ObjectNode params = MAPPER.createObjectNode();
        ObjectNode textDocument = params.putObject("textDocument");
        textDocument.put("uri", uri);
        textDocument.put("languageId", languageId(file));
        int version = 1;
        textDocument.put("version", version);
        textDocument.put("text", text);
        rpc.notify("textDocument/didOpen", params);
        documents.put(key, new DocState(uri, version, text));
    }

    private void didChange(String key, String uri, int version, String text) throws LspException {
        ObjectNode params = MAPPER.createObjectNode();
        ObjectNode textDocument = params.putObject("textDocument");
        textDocument.put("uri", uri);
        textDocument.put("version", version);
        ArrayNode changes = params.putArray("contentChanges");
        ObjectNode change = changes.addObject();
        change.put("text", text);
        rpc.notify("textDocument/didChange", params);
        documents.put(key, new DocState(uri, version, text));
    }

    private void didClose(String key, String uri) throws LspException {
        ObjectNode params = MAPPER.createObjectNode();
        params.putObject("textDocument").put("uri", uri);
        rpc.notify("textDocument/didClose", params);
        documents.remove(key);
        latestDiagnostics.remove(key);
    }

    /**
     * 文档/诊断的归一化键：把 file URI 解析回本地路径（Windows 下统一大小写与分隔符），
     * 避免服务端回传 URI 的盘符大小写/转义差异导致 publishDiagnostics 匹配不上。
     */
    private static String keyOf(Path raw) {
        String path = raw.toAbsolutePath().normalize().toString();
        return LspServerDetector.isWindows() ? path.toLowerCase(java.util.Locale.ROOT) : path;
    }

    private static String keyFromUri(String rawUri) {
        try {
            java.net.URI uri = java.net.URI.create(rawUri);
            if ("file".equalsIgnoreCase(uri.getScheme())) {
                return keyOf(Path.of(uri));
            }
        } catch (Exception ignored) {
            // 非 file URI 或解析失败时退回原始字符串
        }
        return rawUri;
    }

    private String languageId(Path file) {
        String ext = LspServerCatalog.extensionOf(file.getFileName().toString());
        return spec.languageId(ext);
    }

    /* ================= 生命周期与状态 ================= */

    public boolean isAlive() {
        return !closed.get() && process.isAlive() && !rpc.isClosed();
    }

    /** 是否有语义请求正在等待语言服务器响应 */
    public boolean isBusy() {
        return inFlight.get() > 0;
    }

    /** 语言服务器上报的进度文本（best-effort）；无进度信息时返回 null */
    public String progressText() {
        String title = progressTitle;
        String message = progressMessage;
        Integer percentage = progressPercentage;
        if (title == null && message == null && percentage == null) {
            return null;
        }
        StringBuilder sb = new StringBuilder();
        if (title != null && !title.isBlank()) {
            sb.append(title);
        }
        if (message != null && !message.isBlank()) {
            if (!sb.isEmpty()) sb.append(" · ");
            sb.append(message);
        }
        if (percentage != null) {
            if (!sb.isEmpty()) sb.append(" ");
            sb.append(percentage).append('%');
        }
        return sb.toString();
    }

    public String serverId() {
        return serverId;
    }

    public Path workspaceRoot() {
        return workspaceRoot;
    }

    public List<String> command() {
        return command;
    }

    public JsonNode initializeResult() {
        return initializeResult;
    }

    public String commandLine() {
        return String.join(" ", command);
    }

    /** 连接建立距今的毫秒数（用于识别冷启动阶段的服务端索引竞态） */
    public long ageMs() {
        return System.currentTimeMillis() - createdAt;
    }

    public long pid() {
        return process.pid();
    }

    long lastMemorySampleAt() {
        return lastMemorySampleAt;
    }

    long lastMemoryBytes() {
        return lastMemoryBytes;
    }

    void updateMemorySample(long sampledAt, long bytes) {
        this.lastMemorySampleAt = sampledAt;
        this.lastMemoryBytes = bytes;
    }

    public String stderrTailText() {
        synchronized (stderrLock) {
            return String.join("\n", stderrTail);
        }
    }

    private void failWaiters(LspException error) {
        diagnosticWaiters.forEach((uri, waiter) -> waiter.completeExceptionally(error));
        diagnosticWaiters.clear();
    }

    @Override
    public void close() {
        if (!closed.compareAndSet(false, true)) {
            return;
        }
        LspException closedError = new LspException("LSP 连接已关闭(" + serverId + ")");
        failWaiters(closedError);
        try {
            JsonRpcConnection current = rpc;
            if (current != null && !current.isClosed()) {
                try {
                    current.request("shutdown", null, 800);
                } catch (Exception ignored) {
                    // 关闭阶段握手失败无需上报
                }
                try {
                    current.notify("exit", null);
                } catch (Exception ignored) {
                    // 同上
                }
            }
        } finally {
            if (rpc != null) {
                rpc.close();
            }
            process.destroy();
            try {
                if (!process.waitFor(500, TimeUnit.MILLISECONDS)) {
                    process.destroyForcibly();
                }
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                process.destroyForcibly();
            }
            stderrThread.interrupt();
        }
    }

    private static Thread drainStderr(InputStream errorStream, Deque<String> tail, Object lock, String serverId) {
        Thread thread = new Thread(() -> {
            try (var reader = new java.io.BufferedReader(
                    new java.io.InputStreamReader(errorStream, StandardCharsets.UTF_8))) {
                String line;
                while ((line = reader.readLine()) != null) {
                    synchronized (lock) {
                        tail.addLast(line);
                        while (tail.size() > STDERR_LINES) {
                            tail.removeFirst();
                        }
                    }
                }
            } catch (IOException ignored) {
                // 进程结束时流关闭属正常
            }
        }, "lsp-stderr-" + serverId);
        thread.setDaemon(true);
        thread.start();
        return thread;
    }
}
