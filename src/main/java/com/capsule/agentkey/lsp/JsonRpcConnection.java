package com.capsule.agentkey.lsp;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.NullNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import lombok.extern.slf4j.Slf4j;

import java.io.ByteArrayOutputStream;
import java.io.Closeable;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * 基于 stdio 的 JSON-RPC 2.0 连接（LSP 使用的 Content-Length 帧）。
 *
 * <p>请求/响应按 id 关联；同时支持服务端发起的反向请求（由 {@link ReverseRequestHandler}
 * 回复）与通知（交给 {@link NotificationListener}）。进程退出/流关闭时所有等待中的请求
 * 立即失败，调用方据此做超时或崩溃恢复。</p>
 */
@Slf4j
public class JsonRpcConnection implements Closeable {

    @FunctionalInterface
    public interface ReverseRequestHandler {
        /** 返回 result 节点；抛 {@link LspException} 会作为 JSON-RPC 错误回复 */
        JsonNode handle(String method, JsonNode params) throws LspException;
    }

    @FunctionalInterface
    public interface NotificationListener {
        void onNotification(String method, JsonNode params);
    }

    private static final ObjectMapper MAPPER = new ObjectMapper();

    private final InputStream in;
    private final OutputStream out;
    private final ReverseRequestHandler reverseHandler;
    private final NotificationListener notificationListener;
    private final String label;
    private final Map<Integer, CompletableFuture<JsonNode>> pending = new ConcurrentHashMap<>();
    private final AtomicInteger nextId = new AtomicInteger(1);
    private final Object writeLock = new Object();
    private final Thread reader;
    private volatile boolean closed;
    private volatile LspException closeCause;

    public JsonRpcConnection(InputStream in, OutputStream out, String label,
                             ReverseRequestHandler reverseHandler,
                             NotificationListener notificationListener) {
        this.in = in;
        this.out = out;
        this.label = label;
        this.reverseHandler = reverseHandler == null ? (m, p) -> {
            throw new LspException(-32601, "Method not found: " + m);
        } : reverseHandler;
        this.notificationListener = notificationListener == null ? (m, p) -> { } : notificationListener;
        this.reader = new Thread(this::readLoop, "lsp-rpc-" + label);
        this.reader.setDaemon(true);
    }

    public void start() {
        reader.start();
    }

    public boolean isClosed() {
        return closed;
    }

    public LspException closeCause() {
        return closeCause;
    }

    /** 发送请求并等待响应；超时会移除等待项并抛 {@link LspException} */
    public JsonNode request(String method, JsonNode params, long timeoutMs) throws LspException {
        if (closed) {
            throw closedException(method);
        }
        int id = nextId.getAndIncrement();
        CompletableFuture<JsonNode> future = new CompletableFuture<>();
        pending.put(id, future);
        try {
            ObjectNode message = MAPPER.createObjectNode();
            message.put("jsonrpc", "2.0");
            message.put("id", id);
            message.put("method", method);
            if (params == null) {
                message.putNull("params");
            } else {
                message.set("params", params);
            }
            write(message);
        } catch (IOException e) {
            pending.remove(id);
            throw new LspException("发送 LSP 请求失败(" + method + "): " + e.getMessage(), e);
        }
        try {
            JsonNode result = future.get(Math.max(50, timeoutMs), TimeUnit.MILLISECONDS);
            return result == null ? NullNode.getInstance() : result;
        } catch (TimeoutException e) {
            pending.remove(id);
            throw new LspException("LSP 请求超时(" + method + ", " + timeoutMs + "ms)");
        } catch (InterruptedException e) {
            pending.remove(id);
            Thread.currentThread().interrupt();
            throw new LspException("LSP 请求被中断(" + method + ")", e);
        } catch (ExecutionException e) {
            pending.remove(id);
            Throwable cause = e.getCause();
            if (cause instanceof LspException lspException) {
                throw lspException;
            }
            throw new LspException("LSP 请求失败(" + method + "): "
                    + (cause == null ? e.getMessage() : cause.getMessage()), cause);
        }
    }

    /** 发送通知（无响应） */
    public void notify(String method, JsonNode params) throws LspException {
        if (closed) {
            throw closedException(method);
        }
        try {
            ObjectNode message = MAPPER.createObjectNode();
            message.put("jsonrpc", "2.0");
            message.put("method", method);
            if (params != null) {
                message.set("params", params);
            }
            write(message);
        } catch (IOException e) {
            throw new LspException("发送 LSP 通知失败(" + method + "): " + e.getMessage(), e);
        }
    }

    /** 关闭连接并让所有等待中的请求立即失败 */
    public void markClosed(LspException cause) {
        if (closed) {
            return;
        }
        closed = true;
        closeCause = cause;
        LspException failure = cause != null ? cause : new LspException("LSP 连接已关闭");
        pending.forEach((id, future) -> future.completeExceptionally(failure));
        pending.clear();
    }

    @Override
    public void close() {
        markClosed(null);
        try {
            in.close();
        } catch (IOException ignored) {
            // 关闭流失败无需处理，进程销毁由调用方负责
        }
        try {
            out.close();
        } catch (IOException ignored) {
            // 同上
        }
        if (Thread.currentThread() != reader) {
            reader.interrupt();
        }
    }

    private void readLoop() {
        try {
            while (!closed) {
                JsonNode message = readMessage();
                if (message == null) {
                    break;
                }
                dispatch(message);
            }
            markClosed(new LspException("LSP 进程输出流已关闭"));
        } catch (Exception e) {
            if (!closed) {
                log.debug("LSP 连接读取结束({}): {}", label, e.getMessage());
            }
            markClosed(new LspException("LSP 连接异常: " + e.getMessage(), e));
        }
    }

    private void dispatch(JsonNode message) {
        if (!message.isObject()) {
            return;
        }
        boolean hasMethod = message.hasNonNull("method");
        boolean hasId = message.has("id") && !message.get("id").isNull();
        if (hasMethod && hasId) {
            handleReverseRequest(message.get("id"), message.get("method").asText(),
                    message.path("params"));
            return;
        }
        if (hasMethod) {
            try {
                notificationListener.onNotification(message.get("method").asText(), message.path("params"));
            } catch (Exception e) {
                log.debug("处理 LSP 通知失败: {}", e.getMessage());
            }
            return;
        }
        JsonNode idNode = message.get("id");
        if (idNode == null || !idNode.canConvertToInt()) {
            return;
        }
        CompletableFuture<JsonNode> future = pending.remove(idNode.asInt());
        if (future == null) {
            return;
        }
        if (message.has("error") && !message.get("error").isNull()) {
            JsonNode error = message.get("error");
            future.completeExceptionally(new LspException(
                    error.path("code").asInt(-32603),
                    error.path("message").asText("LSP 请求返回错误")));
        } else {
            future.complete(message.has("result") ? message.get("result") : NullNode.getInstance());
        }
    }

    private void handleReverseRequest(JsonNode id, String method, JsonNode params) {
        ObjectNode response = MAPPER.createObjectNode();
        response.put("jsonrpc", "2.0");
        response.set("id", id);
        try {
            JsonNode result = reverseHandler.handle(method, params);
            response.set("result", result == null ? NullNode.getInstance() : result);
        } catch (LspException e) {
            ObjectNode error = response.putObject("error");
            error.put("code", e.code() == 0 ? -32603 : e.code());
            error.put("message", e.getMessage() == null ? "LSP 反向请求处理失败" : e.getMessage());
        } catch (Exception e) {
            ObjectNode error = response.putObject("error");
            error.put("code", -32603);
            error.put("message", "LSP 反向请求处理失败: " + e.getMessage());
        }
        try {
            write(response);
        } catch (IOException e) {
            log.debug("回复 LSP 反向请求失败: {}", e.getMessage());
        }
    }

    private LspException closedException(String method) {
        LspException cause = closeCause;
        return cause != null
                ? new LspException("LSP 连接已关闭(" + method + "): " + cause.getMessage(), cause)
                : new LspException("LSP 连接已关闭(" + method + ")");
    }

    private void write(JsonNode message) throws IOException {
        byte[] body = MAPPER.writeValueAsBytes(message);
        synchronized (writeLock) {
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
                try {
                    contentLength = Integer.parseInt(line.substring(colon + 1).trim());
                } catch (NumberFormatException e) {
                    throw new IOException("非法的 Content-Length: " + line);
                }
            }
        }
        if (contentLength < 0) {
            throw new IOException("缺少 Content-Length 头");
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
}
