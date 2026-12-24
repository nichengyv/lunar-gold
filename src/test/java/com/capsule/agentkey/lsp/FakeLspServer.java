package com.capsule.agentkey.lsp;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.NullNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 离线测试用最小 LSP 服务器（真实子进程，stdio Content-Length 帧）。
 *
 * <p>用于覆盖：initialize 握手、documentSymbol/definition/references、publishDiagnostics、
 * 反向请求应答（workspace/configuration 与未知方法）、超时（挂起）、崩溃恢复、多工作区隔离、
 * LRU 淘汰。通过命令行参数切换行为，不依赖 Node/网络。</p>
 */
public final class FakeLspServer {

    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final Pattern TOP_DECL = Pattern.compile(
            "^(?:export\\s+)?(?:default\\s+)?(?:async\\s+)?(?:public\\s+|private\\s+|protected\\s+|static\\s+)*"
                    + "(class|interface|function|def)\\s+([A-Za-z_$][A-Za-z0-9_$]*)");
    private static final Pattern VAR_DECL = Pattern.compile(
            "^(?:export\\s+)?(?:const|let|var)\\s+([A-Za-z_$][A-Za-z0-9_$]*)\\s*=");
    private static final Pattern METHOD_LINE = Pattern.compile(
            "^\\s+(?:(?:public|private|protected|static|async)\\s+)*(?:def\\s+|function\\s+)?"
                    + "([A-Za-z_$][A-Za-z0-9_$]*)\\s*\\(");
    private static final Pattern WORD = Pattern.compile("[A-Za-z_$][A-Za-z0-9_$]*");

    private static final class Options {
        String pidFile;
        String instance = "";
        boolean reverseRequest;
        long delayMs;
        long diagnosticsDelayMs;
        boolean noDiagnostics;
        boolean failInit;
        boolean emptyReferences;
        String crashOn;
        String crashOnce;
        String hangOnce;
        String marker;
        long initDelayMs;
        boolean progress;
    }

    private final Options options;
    private final Map<String, String> documents = new LinkedHashMap<>();
    private final String pid;
    private InputStream in;
    private OutputStream out;

    private FakeLspServer(Options options) {
        this.options = options;
        this.pid = String.valueOf(ProcessHandle.current().pid());
    }

    public static void main(String[] args) throws Exception {
        Options options = parseOptions(args);
        FakeLspServer server = new FakeLspServer(options);
        if (options.pidFile != null) {
            Files.writeString(Path.of(options.pidFile), server.pid + "\n", StandardCharsets.UTF_8,
                    StandardOpenOption.CREATE, StandardOpenOption.APPEND);
        }
        server.run();
    }

    private void run() throws Exception {
        this.in = System.in;
        this.out = System.out;
        while (true) {
            JsonNode message = readMessage();
            if (message == null) {
                return;
            }
            boolean hasMethod = message.hasNonNull("method");
            boolean hasId = message.has("id") && !message.get("id").isNull();
            if (hasMethod && hasId) {
                handleRequest(message.get("id"), message.get("method").asText(), message.path("params"));
            } else if (hasMethod) {
                handleNotification(message.get("method").asText(), message.path("params"));
            }
        }
    }

    private void handleRequest(JsonNode id, String method, JsonNode params) throws Exception {
        if (method.equals(options.crashOn)) {
            System.exit(1);
        }
        if (method.equals(options.crashOnce) && markOnce()) {
            System.exit(1);
        }
        if (method.equals(options.hangOnce) && markOnce()) {
            return;
        }
        if ((method.startsWith("textDocument/documentSymbol")
                || method.startsWith("textDocument/definition")
                || method.startsWith("textDocument/references")) && options.delayMs > 0) {
            Thread.sleep(options.delayMs);
        }
        switch (method) {
            case "initialize" -> handleInitialize(id);
            case "shutdown" -> respond(id, NullNode.getInstance());
            case "textDocument/documentSymbol" -> respond(id, documentSymbols(uriOf(params)));
            case "textDocument/definition" -> respond(id, definition(params));
            case "textDocument/references" -> respond(id, references(params));
            default -> respondError(id, -32601, "Method not found: " + method);
        }
    }

    private void handleNotification(String method, JsonNode params) throws Exception {
        switch (method) {
            case "initialized" -> {
                // no-op
            }
            case "textDocument/didOpen" -> {
                JsonNode doc = params.path("textDocument");
                String uri = doc.path("uri").asText();
                documents.put(uri, doc.path("text").asText(""));
                publishDiagnostics(uri, documents.get(uri));
            }
            case "textDocument/didChange" -> {
                String uri = params.path("textDocument").path("uri").asText();
                JsonNode changes = params.path("contentChanges");
                if (changes.isArray() && !changes.isEmpty()) {
                    documents.put(uri, changes.get(changes.size() - 1).path("text").asText(""));
                    publishDiagnostics(uri, documents.get(uri));
                }
            }
            case "textDocument/didClose" -> {
                String uri = params.path("textDocument").path("uri").asText();
                documents.remove(uri);
            }
            case "exit" -> System.exit(0);
            default -> {
                // 忽略其他通知
            }
        }
    }

    private void handleInitialize(JsonNode id) throws Exception {
        if (options.initDelayMs > 0) {
            Thread.sleep(options.initDelayMs);
        }
        ObjectNode result = MAPPER.createObjectNode();
        ObjectNode capabilities = result.putObject("capabilities");
        capabilities.put("textDocumentSync", 1);
        capabilities.put("documentSymbolProvider", true);
        capabilities.put("definitionProvider", true);
        capabilities.put("referencesProvider", true);
        ObjectNode serverInfo = result.putObject("serverInfo");
        serverInfo.put("name", "fake-lsp" + (options.instance.isBlank() ? "" : "-" + options.instance));
        serverInfo.put("version", "pid-" + pid);
        if (options.reverseRequest) {
            ObjectNode experimental = ((ObjectNode) result.get("capabilities")).putObject("experimental");
            JsonNode configResponse = sendReverseAndAwait(9001, "workspace/configuration",
                    MAPPER.createObjectNode().set("items",
                            MAPPER.createArrayNode().add(MAPPER.createObjectNode().put("section", "typescript"))));
            experimental.set("configResponse", configResponse);
            JsonNode unknownResponse = sendReverseAndAwait(9002, "fake/unknownMethod",
                    MAPPER.createObjectNode());
            experimental.set("unknownResponse", unknownResponse);
        }
        if (options.failInit) {
            respondError(id, -32603, "fake initialize failure");
            return;
        }
        if (options.progress) {
            sendProgress("Indexing", 42);
        }
        respond(id, result);
    }

    private void sendProgress(String title, int percentage) throws IOException {
        ObjectNode notification = MAPPER.createObjectNode();
        notification.put("jsonrpc", "2.0");
        notification.put("method", "$/progress");
        ObjectNode params = notification.putObject("params");
        params.put("token", "fake-index");
        ObjectNode value = params.putObject("value");
        value.put("kind", "report");
        value.put("title", title);
        value.put("percentage", percentage);
        write(notification);
    }

    /** 服务端反向请求：发送后等待客户端响应（期间忽略通知） */
    private JsonNode sendReverseAndAwait(int requestId, String method, JsonNode params) throws IOException {
        ObjectNode request = MAPPER.createObjectNode();
        request.put("jsonrpc", "2.0");
        request.put("id", requestId);
        request.put("method", method);
        request.set("params", params == null ? MAPPER.createObjectNode() : params);
        write(request);
        while (true) {
            JsonNode message = readMessage();
            if (message == null) {
                return NullNode.getInstance();
            }
            if (message.has("id") && message.get("id").asInt(-1) == requestId) {
                return message;
            }
        }
    }

    private String uriOf(JsonNode params) {
        return params.path("textDocument").path("uri").asText();
    }

    private JsonNode documentSymbols(String uri) {
        ArrayNode symbols = MAPPER.createArrayNode();
        String text = documents.getOrDefault(uri, "");
        String[] lines = text.split("\n", -1);
        for (int i = 0; i < lines.length; i++) {
            String line = lines[i];
            Matcher matcher = TOP_DECL.matcher(line);
            if (matcher.find()) {
                String keyword = matcher.group(1);
                String name = matcher.group(2);
                int kind = switch (keyword) {
                    case "class" -> 5;
                    case "interface" -> 11;
                    default -> 12;
                };
                ObjectNode symbol = symbolNode(name, kind, i, line, matcher.start(2));
                if ("class".equals(keyword)) {
                    for (int j = i + 1; j < lines.length; j++) {
                        if (!lines[j].isBlank() && !Character.isWhitespace(lines[j].charAt(0))) {
                            break;
                        }
                        Matcher method = METHOD_LINE.matcher(lines[j]);
                        if (method.find()) {
                            String memberName = method.group(1);
                            if (!"if".equals(memberName) && !"for".equals(memberName)
                                    && !"while".equals(memberName) && !"return".equals(memberName)) {
                                ArrayNode children = (ArrayNode) symbol.get("children");
                                children.add(symbolNode(memberName, 6, j, lines[j], method.start(1)));
                            }
                        }
                    }
                }
                symbols.add(symbol);
                continue;
            }
            Matcher var = VAR_DECL.matcher(line);
            if (var.find()) {
                symbols.add(symbolNode(var.group(1), 13, i, line, var.start(1)));
            }
        }
        return symbols;
    }

    private ObjectNode symbolNode(String name, int kind, int line, String text, int character) {
        ObjectNode node = MAPPER.createObjectNode();
        node.put("name", name);
        node.put("kind", kind);
        ObjectNode range = node.putObject("range");
        ObjectNode start = range.putObject("start");
        start.put("line", line);
        start.put("character", Math.max(0, character));
        ObjectNode end = range.putObject("end");
        end.put("line", line);
        end.put("character", text.length());
        node.set("selectionRange", range.deepCopy());
        node.putArray("children");
        return node;
    }

    private JsonNode definition(JsonNode params) {
        String uri = uriOf(params);
        String word = wordAt(uri, params.path("position"));
        if (word == null) {
            return NullNode.getInstance();
        }
        Map<String, String> all = workspaceDocuments();
        for (Map.Entry<String, String> entry : all.entrySet()) {
            String[] lines = entry.getValue().split("\n", -1);
            for (int i = 0; i < lines.length; i++) {
                if (isDeclarationLine(lines[i], word)) {
                    int character = lines[i].indexOf(word);
                    return location(entry.getKey(), i, character, word.length());
                }
            }
        }
        return NullNode.getInstance();
    }

    private JsonNode references(JsonNode params) {
        ArrayNode result = MAPPER.createArrayNode();
        if (options.emptyReferences) {
            return result;
        }
        String uri = uriOf(params);
        String word = wordAt(uri, params.path("position"));
        if (word == null) {
            return result;
        }
        Pattern pattern = Pattern.compile("(?<![A-Za-z0-9_$])" + Pattern.quote(word) + "(?![A-Za-z0-9_$])");
        for (Map.Entry<String, String> entry : workspaceDocuments().entrySet()) {
            String[] lines = entry.getValue().split("\n", -1);
            for (int i = 0; i < lines.length; i++) {
                Matcher matcher = pattern.matcher(lines[i]);
                while (matcher.find()) {
                    result.add(location(entry.getKey(), i, matcher.start(), word.length()));
                }
            }
        }
        return result;
    }

    /** 已打开文档优先，其余扫描工作区源码文件（模拟真实语言服务器的跨文件索引） */
    private Map<String, String> workspaceDocuments() {
        Map<String, String> all = new LinkedHashMap<>(documents);
        Path root = Path.of("").toAbsolutePath().normalize();
        try (var stream = Files.walk(root, 8)) {
            stream.filter(Files::isRegularFile).forEach(file -> {
                String relative = root.relativize(file).toString().replace('\\', '/');
                if (relative.startsWith(".git/") || relative.contains("/node_modules/")
                        || relative.startsWith("target/") || relative.startsWith("build/")) {
                    return;
                }
                String lower = file.getFileName().toString().toLowerCase();
                boolean source = lower.endsWith(".ts") || lower.endsWith(".tsx")
                        || lower.endsWith(".js") || lower.endsWith(".jsx")
                        || lower.endsWith(".py") || lower.endsWith(".java")
                        || lower.endsWith(".go") || lower.endsWith(".rs");
                if (!source) {
                    return;
                }
                String uri = file.toUri().toString();
                if (all.containsKey(uri)) {
                    return;
                }
                try {
                    all.put(uri, Files.readString(file, StandardCharsets.UTF_8));
                } catch (IOException ignored) {
                    // 读取失败则跳过
                }
            });
        } catch (IOException ignored) {
            // 目录扫描失败则仅使用已打开文档
        }
        return all;
    }

    private ObjectNode location(String uri, int line, int character, int length) {
        ObjectNode location = MAPPER.createObjectNode();
        location.put("uri", uri);
        ObjectNode range = location.putObject("range");
        ObjectNode start = range.putObject("start");
        start.put("line", line);
        start.put("character", Math.max(0, character));
        ObjectNode end = range.putObject("end");
        end.put("line", line);
        end.put("character", Math.max(0, character) + length);
        return location;
    }

    private String wordAt(String uri, JsonNode position) {
        String text = documents.get(uri);
        if (text == null) {
            return null;
        }
        String[] lines = text.split("\n", -1);
        int line = position.path("line").asInt(-1);
        int character = position.path("character").asInt(-1);
        if (line < 0 || line >= lines.length) {
            return null;
        }
        String lineText = lines[line];
        if (lineText.isEmpty()) {
            return null;
        }
        int pos = Math.max(0, Math.min(character, lineText.length() - 1));
        Matcher matcher = WORD.matcher(lineText);
        while (matcher.find()) {
            if (pos >= matcher.start() && pos <= matcher.end()) {
                return matcher.group();
            }
        }
        return null;
    }

    private boolean isDeclarationLine(String line, String word) {
        String trimmed = line.trim();
        if (TOP_DECL.matcher(trimmed).find()) {
            Matcher matcher = TOP_DECL.matcher(trimmed);
            if (matcher.find() && word.equals(matcher.group(2))) {
                return true;
            }
        }
        Matcher var = VAR_DECL.matcher(trimmed);
        if (var.find() && word.equals(var.group(1))) {
            return true;
        }
        // 方法声明：缩进行里 word(...) 出现在行首（排除调用表达式）
        return Pattern.compile("^\\s+(?:(?:public|private|protected|static|async)\\s+)*(?:def\\s+|function\\s+)?"
                + Pattern.quote(word) + "\\s*\\(").matcher(line).find()
                && !line.trim().startsWith("return")
                && !line.trim().startsWith(word + "(");
    }

    private void publishDiagnostics(String uri, String text) throws Exception {
        if (options.noDiagnostics) {
            return;
        }
        if (options.diagnosticsDelayMs > 0) {
            Thread.sleep(options.diagnosticsDelayMs);
        }
        ArrayNode diagnostics = MAPPER.createArrayNode();
        String[] lines = text.split("\n", -1);
        for (int i = 0; i < lines.length; i++) {
            int index = lines[i].indexOf("ERROR_TOKEN");
            if (index >= 0) {
                ObjectNode diagnostic = diagnostics.addObject();
                ObjectNode range = diagnostic.putObject("range");
                ObjectNode start = range.putObject("start");
                start.put("line", i);
                start.put("character", index);
                ObjectNode end = range.putObject("end");
                end.put("line", i);
                end.put("character", index + "ERROR_TOKEN".length());
                diagnostic.put("severity", 1);
                diagnostic.put("message", "fake diagnostic: ERROR_TOKEN found");
                diagnostic.put("source", "fake-lsp");
            }
        }
        ObjectNode notification = MAPPER.createObjectNode();
        notification.put("jsonrpc", "2.0");
        notification.put("method", "textDocument/publishDiagnostics");
        ObjectNode params = notification.putObject("params");
        params.put("uri", uri);
        params.set("diagnostics", diagnostics);
        write(notification);
    }

    private boolean markOnce() throws IOException {
        if (options.marker == null) {
            return true;
        }
        Path marker = Path.of(options.marker);
        if (Files.exists(marker)) {
            return false;
        }
        Files.createDirectories(marker.toAbsolutePath().getParent());
        Files.writeString(marker, "1");
        return true;
    }

    private void respond(JsonNode id, JsonNode result) throws IOException {
        ObjectNode message = MAPPER.createObjectNode();
        message.put("jsonrpc", "2.0");
        message.set("id", id);
        message.set("result", result == null ? NullNode.getInstance() : result);
        write(message);
    }

    private void respondError(JsonNode id, int code, String text) throws IOException {
        ObjectNode message = MAPPER.createObjectNode();
        message.put("jsonrpc", "2.0");
        message.set("id", id);
        ObjectNode error = message.putObject("error");
        error.put("code", code);
        error.put("message", text);
        write(message);
    }

    private void write(JsonNode message) throws IOException {
        byte[] body = MAPPER.writeValueAsBytes(message);
        synchronized (out) {
            out.write(("Content-Length: " + body.length + "\r\n\r\n").getBytes(StandardCharsets.US_ASCII));
            out.write(body);
            out.flush();
        }
    }

    private JsonNode readMessage() throws IOException {
        int contentLength = -1;
        while (true) {
            String line = readAsciiLine();
            if (line == null) {
                return null;
            }
            if (line.isEmpty()) {
                break;
            }
            int colon = line.indexOf(':');
            if (colon > 0 && "Content-Length".equalsIgnoreCase(line.substring(0, colon).trim())) {
                contentLength = Integer.parseInt(line.substring(colon + 1).trim());
            }
        }
        if (contentLength < 0) {
            return null;
        }
        byte[] body = in.readNBytes(contentLength);
        if (body.length < contentLength) {
            return null;
        }
        return MAPPER.readTree(body);
    }

    private String readAsciiLine() throws IOException {
        ByteArrayOutputStream buffer = new ByteArrayOutputStream();
        int b;
        while ((b = in.read()) != -1) {
            if (b == '\n') {
                break;
            }
            if (b != '\r') {
                buffer.write(b);
            }
        }
        if (b == -1 && buffer.size() == 0) {
            return null;
        }
        return buffer.toString(StandardCharsets.US_ASCII);
    }

    private static Options parseOptions(String[] args) {
        Options options = new Options();
        for (int i = 0; i < args.length; i++) {
            String arg = args[i];
            switch (arg) {
                case "--pid-file" -> options.pidFile = next(args, ++i);
                case "--instance" -> options.instance = next(args, ++i);
                case "--reverse-request" -> options.reverseRequest = true;
                case "--delay-ms" -> options.delayMs = Long.parseLong(next(args, ++i));
                case "--diagnostics-delay-ms" -> options.diagnosticsDelayMs = Long.parseLong(next(args, ++i));
                case "--no-diagnostics" -> options.noDiagnostics = true;
                case "--fail-init" -> options.failInit = true;
                case "--empty-references" -> options.emptyReferences = true;
                case "--crash-on" -> options.crashOn = next(args, ++i);
                case "--crash-once" -> options.crashOnce = next(args, ++i);
                case "--hang-once" -> options.hangOnce = next(args, ++i);
                case "--marker" -> options.marker = next(args, ++i);
                case "--init-delay-ms" -> options.initDelayMs = Long.parseLong(next(args, ++i));
                case "--progress" -> options.progress = true;
                default -> {
                    // 忽略未知参数
                }
            }
        }
        return options;
    }

    private static String next(String[] args, int index) {
        return index < args.length ? args[index] : null;
    }
}
