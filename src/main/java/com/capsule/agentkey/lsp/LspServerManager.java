package com.capsule.agentkey.lsp;

import jakarta.annotation.PreDestroy;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.DisposableBean;
import org.springframework.stereotype.Service;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

/**
 * 语言服务器常驻连接池。
 *
 * <p>按（工作区根目录 + 服务器 id + 启动命令）复用同一连接，避免每次工具调用
 * 重复冷启动；不同工作区互相隔离，不同语言服务器各自独立；超过连接上限时按
 * LRU 关闭最久未使用的连接。进程崩溃/初始化失败/请求超时后移除连接，下一次
 * 调用自动重新启动。</p>
 */
@Service
@Slf4j
public class LspServerManager implements DisposableBean {

    private record ConnectionKey(String workspaceRoot, String serverId, String commandFingerprint) {
    }

    private final LspProperties properties;
    private volatile LspMemoryProbe memoryProbe = LspMemoryProbe.SYSTEM;
    private final Object lock = new Object();
    /** accessOrder=true：get 即视为使用，用于 LRU 淘汰 */
    private final LinkedHashMap<ConnectionKey, LspConnection> connections =
            new LinkedHashMap<>(16, 0.75f, true);
    private final Map<ConnectionKey, CompletableFuture<LspConnection>> pending = new LinkedHashMap<>();
    private final Map<String, String> lastErrors = new ConcurrentHashMap<>();
    private volatile boolean destroyed;

    public LspServerManager(LspProperties properties) {
        this.properties = properties;
    }

    /**
     * 获取或启动连接（兼容旧调用：等待完整初始化）。
     *
     * @param timeoutMs 启动握手超时（毫秒）；等待他人在建的连接时额外放宽 1s
     */
    public LspConnection acquire(Path workspaceRoot, LspServerDetector.ResolvedServer server,
                                 long timeoutMs) throws LspException {
        return acquire(workspaceRoot, server, timeoutMs, Math.max(1000, timeoutMs) + 1000);
    }

    /**
     * 获取或启动连接，但最多只等待 {@code readyWaitMs} 让初始化完成。
     *
     * <p>初始化在后台线程进行：超时后调用方立即降级（抛「正在初始化」），后台继续完成，
     * 后续请求可直接复用已建好的连接；这样大仓库冷启动不会阻塞对话与检索。</p>
     *
     * @param timeoutMs   后台初始化的握手超时（毫秒）
     * @param readyWaitMs 本次调用最多等待就绪的时间（毫秒）
     */
    public LspConnection acquire(Path workspaceRoot, LspServerDetector.ResolvedServer server,
                                 long timeoutMs, long readyWaitMs) throws LspException {
        Path root = workspaceRoot.toAbsolutePath().normalize();
        ConnectionKey key = new ConnectionKey(root.toString(), server.spec().id(),
                String.join("\u0000", server.command()));

        while (true) {
            List<LspConnection> toClose = new ArrayList<>();
            CompletableFuture<LspConnection> future = null;
            boolean creator = false;
            LspConnection reusable = null;
            synchronized (lock) {
                if (destroyed) {
                    throw new LspException("语言服务管理器已关闭");
                }
                LspConnection existing = connections.get(key);
                if (existing != null) {
                    if (existing.isAlive()) {
                        reusable = existing;
                    } else {
                        connections.remove(key);
                        toClose.add(existing);
                    }
                }
                if (reusable == null) {
                    future = pending.get(key);
                    if (future == null) {
                        future = new CompletableFuture<>();
                        pending.put(key, future);
                        creator = true;
                        int max = Math.max(1, properties.getMaxConnections());
                        while (connections.size() >= max) {
                            Iterator<Map.Entry<ConnectionKey, LspConnection>> iterator = connections.entrySet().iterator();
                            if (!iterator.hasNext()) {
                                break;
                            }
                            Map.Entry<ConnectionKey, LspConnection> eldest = iterator.next();
                            iterator.remove();
                            toClose.add(eldest.getValue());
                        }
                    }
                }
            }
            closeQuietly(toClose);

            if (reusable != null) {
                long memoryLimitMb = properties.getMemoryLimitMb();
                long rssBytes = memoryLimitMb > 0 ? sampleResidentBytes(reusable) : -1;
                if (rssBytes > memoryLimitMb * 1024L * 1024L) {
                    synchronized (lock) {
                        connections.remove(key, reusable);
                    }
                    closeQuietly(List.of(reusable));
                    lastErrors.put(server.spec().id(), "语言服务器内存超过阈值，已重启连接");
                    log.warn("语言服务器内存超过阈值，重启连接: server={}, workspace={}, limitMb={}, rssBytes={}",
                            server.spec().id(), root, memoryLimitMb, rssBytes);
                    continue;
                }
                return reusable;
            }

            if (creator) {
                final CompletableFuture<LspConnection> startFuture = future;
                Thread starter = new Thread(
                        () -> startConnection(key, root, server, startFuture, timeoutMs),
                        "lsp-start-" + server.spec().id());
                starter.setDaemon(true);
                starter.start();
            }

            try {
                return future.get(Math.max(100, readyWaitMs), TimeUnit.MILLISECONDS);
            } catch (TimeoutException e) {
                throw new LspException("语言服务正在初始化（" + server.spec().id() + "），已快速降级");
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new LspException("等待语言服务器启动被中断");
            } catch (ExecutionException e) {
                Throwable cause = e.getCause();
                if (cause instanceof LspException lspException) {
                    throw lspException;
                }
                throw new LspException("语言服务器启动失败: "
                        + (cause == null ? e.getMessage() : cause.getMessage()), cause);
            }
        }
    }

    /** 采样语言服务器常驻内存；受采样间隔节流，未知时返回 -1 */
    private long sampleResidentBytes(LspConnection connection) {
        long now = System.currentTimeMillis();
        long interval = Math.max(1000, properties.getMemorySampleIntervalMs());
        if (connection.lastMemorySampleAt() > 0
                && now - connection.lastMemorySampleAt() < interval) {
            return connection.lastMemoryBytes();
        }
        try {
            var sampled = memoryProbe.residentBytes(connection.pid());
            if (sampled.isPresent()) {
                long bytes = sampled.getAsLong();
                connection.updateMemorySample(now, bytes);
                return bytes;
            }
        } catch (Exception e) {
            log.debug("语言服务器内存采样失败: {}", e.getMessage());
        }
        return -1;
    }

    /** 测试替换内存采样探针 */
    void setMemoryProbe(LspMemoryProbe memoryProbe) {
        this.memoryProbe = memoryProbe == null ? LspMemoryProbe.SYSTEM : memoryProbe;
    }

    private void startConnection(ConnectionKey key, Path root, LspServerDetector.ResolvedServer server,
                                 CompletableFuture<LspConnection> future, long timeoutMs) {
        try {
            LspConnection connection = LspConnection.start(server.spec().id(), server.command(), root,
                    server.spec(), Math.max(1000, timeoutMs));
            boolean closeNow;
            synchronized (lock) {
                pending.remove(key);
                closeNow = destroyed;
                if (!closeNow) {
                    connections.put(key, connection);
                }
            }
            if (closeNow) {
                closeQuietly(List.of(connection));
                future.completeExceptionally(new LspException("语言服务管理器已关闭"));
                return;
            }
            lastErrors.remove(server.spec().id());
            future.complete(connection);
            log.info("语言服务器已启动: server={}, workspace={}, command={}",
                    server.spec().id(), root, connection.commandLine());
        } catch (Throwable e) {
            synchronized (lock) {
                pending.remove(key);
            }
            LspException failure = e instanceof LspException lspException
                    ? lspException
                    : new LspException("启动语言服务器失败: " + e.getMessage(), e);
            lastErrors.put(server.spec().id(), failure.getMessage());
            future.completeExceptionally(failure);
            log.warn("语言服务器启动失败: server={}, workspace={}, error={}",
                    server.spec().id(), root, failure.getMessage());
        }
    }

    /** 丢弃指定连接（请求超时/异常后调用，下次调用会重新启动） */
    public void discard(LspConnection connection) {
        if (connection == null) {
            return;
        }
        boolean removed = false;
        synchronized (lock) {
            Iterator<Map.Entry<ConnectionKey, LspConnection>> iterator = connections.entrySet().iterator();
            while (iterator.hasNext()) {
                Map.Entry<ConnectionKey, LspConnection> entry = iterator.next();
                if (entry.getValue() == connection) {
                    iterator.remove();
                    removed = true;
                }
            }
        }
        if (removed) {
            connection.close();
        }
    }

    /** 关闭某个语言服务器的全部连接（停用、卸载、覆盖配置变更时调用） */
    public void closeServer(String serverId) {
        List<LspConnection> toClose = new ArrayList<>();
        synchronized (lock) {
            Iterator<Map.Entry<ConnectionKey, LspConnection>> iterator = connections.entrySet().iterator();
            while (iterator.hasNext()) {
                Map.Entry<ConnectionKey, LspConnection> entry = iterator.next();
                if (entry.getKey().serverId().equals(serverId)) {
                    iterator.remove();
                    toClose.add(entry.getValue());
                }
            }
        }
        closeQuietly(toClose);
        lastErrors.remove(serverId);
    }

    public String lastError(String serverId) {
        return lastErrors.get(serverId);
    }

    public void clearErrors() {
        lastErrors.clear();
    }

    public int activeConnectionCount() {
        synchronized (lock) {
            return connections.size();
        }
    }

    /**
     * 语言服务器运行时状态（best-effort）：READY / BUSY / INITIALIZING / ERROR；
     * 尚未启动过返回 null。
     */
    public String runtimeState(String serverId) {
        boolean initializing = false;
        List<LspConnection> snapshot = new ArrayList<>();
        synchronized (lock) {
            for (Map.Entry<ConnectionKey, LspConnection> entry : connections.entrySet()) {
                if (entry.getKey().serverId().equals(serverId)) {
                    snapshot.add(entry.getValue());
                }
            }
            for (ConnectionKey key : pending.keySet()) {
                if (key.serverId().equals(serverId)) {
                    initializing = true;
                    break;
                }
            }
        }
        for (LspConnection connection : snapshot) {
            if (connection.isAlive()) {
                return connection.isBusy() ? "BUSY" : "READY";
            }
        }
        if (initializing) {
            return "INITIALIZING";
        }
        return lastErrors.containsKey(serverId) ? "ERROR" : null;
    }

    /** 语言服务器上报的进度文本（best-effort，$/progress）；无则返回 null */
    public String runtimeProgress(String serverId) {
        List<LspConnection> snapshot;
        synchronized (lock) {
            snapshot = new ArrayList<>();
            for (Map.Entry<ConnectionKey, LspConnection> entry : connections.entrySet()) {
                if (entry.getKey().serverId().equals(serverId)) {
                    snapshot.add(entry.getValue());
                }
            }
        }
        for (LspConnection connection : snapshot) {
            String progress = connection.progressText();
            if (progress != null) {
                return progress;
            }
        }
        return null;
    }

    void closeQuietly(List<LspConnection> list) {
        for (LspConnection connection : list) {
            try {
                connection.close();
            } catch (Exception e) {
                log.debug("关闭语言服务器连接失败: {}", e.getMessage());
            }
        }
    }

    @PreDestroy
    @Override
    public void destroy() {
        destroyed = true;
        // 等后台启动线程收尾：其拿到连接后会看到 destroyed 并立刻关闭，避免遗留进程占用工作区
        long deadline = System.currentTimeMillis() + 4000;
        while (System.currentTimeMillis() < deadline) {
            boolean hasPending;
            synchronized (lock) {
                hasPending = !pending.isEmpty();
            }
            if (!hasPending) {
                break;
            }
            try {
                TimeUnit.MILLISECONDS.sleep(50);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                break;
            }
        }
        List<LspConnection> all;
        synchronized (lock) {
            all = new ArrayList<>(connections.values());
            connections.clear();
            pending.clear();
        }
        closeQuietly(all);
    }
}
