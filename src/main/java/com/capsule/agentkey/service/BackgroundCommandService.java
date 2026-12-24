package com.capsule.agentkey.service;

import com.capsule.agentkey.exception.BusinessException;
import com.capsule.agentkey.service.sandbox.ProcessSandbox;
import jakarta.annotation.PreDestroy;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * M2：后台命令管理。
 *
 * <p>用于启动开发服务器、watch、交互式命令等长驻进程：持续读取 stdout+stderr 到有界环形缓冲，
 * 支持按逻辑偏移增量读取、写入 stdin、查询状态与探测端口；stop / 过期回收 / 应用关闭时
 * 终止整棵进程树（Windows 同时关闭 Job Object 句柄）并释放端口占用，避免残留僵尸进程。</p>
 *
 * <p>安全边界复用 {@link CommandService}：启用开关、命令白名单 / Shell 策略、工作区目录校验。</p>
 */
@Service
@Slf4j
public class BackgroundCommandService {

    private static final Pattern PORT_PATTERN = Pattern.compile(
            "(?i)(?:https?://(?:localhost|127\\.0\\.0\\.1|0\\.0\\.0\\.0|\\[::1?\\]|\\[::\\]):(\\d{1,5})"
                    + "|(?:localhost|127\\.0\\.0\\.1):(\\d{1,5})"
                    + "|(?:listening|listen|port|端口|server\\s+(?:started|running))[^0-9]{0,20}(\\d{2,5}))");

    private static final int MAX_INPUT_CHARS = 4000;
    private static final long FINISHED_RETENTION_MS = 10 * 60 * 1000L;

    private final CommandService commandService;
    private final Map<String, Task> tasks = new ConcurrentHashMap<>();
    private final AtomicInteger sequence = new AtomicInteger();

    @Value("${workspace.background.max-per-workspace:8}")
    private int maxPerWorkspace = 8;

    @Value("${workspace.background.max-total:16}")
    private int maxTotal = 16;

    @Value("${workspace.background.max-buffer-chars:65536}")
    private int maxBufferChars = 65536;

    @Value("${workspace.background.max-lifetime-seconds:1800}")
    private long maxLifetimeSeconds = 1800;

    @Value("${workspace.background.stop-timeout-ms:3000}")
    private long stopTimeoutMs = 3000;

    @Value("${workspace.background.max-log-chars:8000}")
    private int maxLogChars = 8000;

    public BackgroundCommandService(CommandService commandService) {
        this.commandService = commandService;
    }

    /** 面向工具层的任务快照 */
    public record TaskView(String taskId, String command, String cwd, String state, boolean running,
                           Integer exitCode, long pid, long startedAt, long durationMs,
                           List<Integer> ports, long nextOffset, long totalChars) {
    }

    /** 增量日志读取结果 */
    public record LogResult(TaskView task, String output, boolean lostEarlier,
                            boolean trimmed, long nextOffset) {
    }

    public void validateStart(String workspaceRoot, String command, String cwd) {
        commandService.validate(workspaceRoot, command, cwd);
    }

    public TaskView start(String workspaceRoot, String command, String cwd) {
        String workspaceKey = workspaceKey(workspaceRoot);
        reapExpired();
        enforceLimits(workspaceKey);
        CommandService.BackgroundProcess started =
                commandService.startBackground(workspaceRoot, command, cwd);
        String id = "bg-" + sequence.incrementAndGet();
        Task task = new Task(id, workspaceKey, command, cwd == null ? "" : cwd,
                started.process(), started.sandboxHandle(), maxBufferChars);
        tasks.put(id, task);
        startReader(task);
        started.process().onExit().whenComplete((p, err) -> onProcessExit(task, p, err));
        log.info("后台任务已创建: id={}, workspace={}, command={}, pid={}",
                id, workspaceKey,
                com.capsule.agentkey.util.SensitiveDataRedactor.redact(command),
                started.process().pid());
        return view(task);
    }

    public TaskView status(String taskId, String workspaceRoot) {
        reapExpired();
        return view(requireTask(taskId, workspaceRoot));
    }

    public List<TaskView> list(String workspaceRoot) {
        reapExpired();
        String workspaceKey = workspaceKey(workspaceRoot);
        List<Task> matched = new ArrayList<>();
        for (Task task : tasks.values()) {
            if (task.workspaceKey.equals(workspaceKey)) {
                matched.add(task);
            }
        }
        matched.sort(Comparator.comparingLong((Task t) -> t.startedAt));
        return matched.stream().map(this::view).toList();
    }

    public LogResult logs(String taskId, String workspaceRoot, Long offset, Integer maxChars) {
        reapExpired();
        Task task = requireTask(taskId, workspaceRoot);
        awaitReaderIfExited(task);
        int limit = maxChars == null || maxChars <= 0
                ? maxLogChars : Math.max(200, Math.min(maxChars, maxLogChars));
        OutputBuffer.Snapshot snapshot = task.buffer.read(offset, limit);
        // P1-3：后台命令输出与同步命令输出一样，在返回边界脱敏凭据并保留路径
        return new LogResult(view(task),
                com.capsule.agentkey.util.SensitiveDataRedactor.redactSecrets(snapshot.text()),
                snapshot.lostEarlier(), snapshot.trimmed(), snapshot.nextOffset());
    }

    public TaskView input(String taskId, String workspaceRoot, String text) {
        reapExpired();
        Task task = requireTask(taskId, workspaceRoot);
        if (!task.process.isAlive()) {
            throw new BusinessException("后台任务已结束（taskId=" + taskId + "），不能再写入输入");
        }
        String value = text == null ? "" : text;
        if (value.length() > MAX_INPUT_CHARS) {
            throw new BusinessException("输入过长（最多 " + MAX_INPUT_CHARS + " 字符）");
        }
        if (!value.endsWith("\n")) {
            value = value + "\n";
        }
        try {
            synchronized (task.stdin) {
                task.stdin.write(value.getBytes(StandardCharsets.UTF_8));
                task.stdin.flush();
            }
        } catch (IOException e) {
            throw new BusinessException("写入后台命令输入失败：" + e.getMessage());
        }
        return view(task);
    }

    public TaskView stop(String taskId, String workspaceRoot) {
        reapExpired();
        Task task = requireTask(taskId, workspaceRoot);
        stopInternal(task);
        return view(task);
    }

    /** 应用关闭 / 测试清理：终止全部后台任务，不遗留子进程与端口占用 */
    @PreDestroy
    public void shutdown() {
        for (Task task : new ArrayList<>(tasks.values())) {
            try {
                stopInternal(task);
            } catch (Exception e) {
                log.debug("关闭后台任务失败: id={}, error={}", task.id, e.getMessage());
            }
        }
    }

    private void startReader(Task task) {
        Thread reader = new Thread(() -> {
            try (InputStream in = task.process.getInputStream()) {
                InputStreamReader stream = new InputStreamReader(in, StandardCharsets.UTF_8);
                char[] buf = new char[2048];
                int n;
                while ((n = stream.read(buf)) != -1) {
                    if (n > 0) {
                        task.buffer.append(new String(buf, 0, n));
                    }
                }
            } catch (IOException e) {
                log.debug("读取后台任务输出结束: id={}, error={}", task.id, e.getMessage());
            } finally {
                task.readerDone.countDown();
            }
        }, "bg-reader-" + task.id);
        reader.setDaemon(true);
        reader.start();
    }

    private void onProcessExit(Task task, Process process, Throwable error) {
        int code = -1;
        try {
            code = process.exitValue();
        } catch (Exception ignored) {
            // 进程异常结束拿不到退出码
        }
        task.exitCode = code;
        if (!"STOPPED".equals(task.state)) {
            task.state = "EXITED";
        }
        task.finishedAt = System.currentTimeMillis();
        closeHandleOnce(task);
        log.info("后台任务结束: id={}, state={}, exitCode={}", task.id, task.state, code);
        if (error != null) {
            log.debug("后台任务等待进程退出异常: id={}, error={}", task.id, error.getMessage());
        }
    }

    private void stopInternal(Task task) {
        if (!task.process.isAlive()) {
            task.exitCode = exitCodeOr(task, -1);
            if (!"STOPPED".equals(task.state)) {
                task.state = "EXITED";
                task.finishedAt = task.finishedAt > 0 ? task.finishedAt : System.currentTimeMillis();
            }
            closeHandleOnce(task);
            awaitReaderIfExited(task);
            return;
        }
        task.state = "STOPPED";
        killTree(task.process);
        closeHandleOnce(task);
        try {
            if (!task.process.waitFor(stopTimeoutMs, TimeUnit.MILLISECONDS)) {
                killTree(task.process);
                task.process.waitFor(Math.max(500, stopTimeoutMs / 2), TimeUnit.MILLISECONDS);
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
        task.exitCode = exitCodeOr(task, -1);
        task.finishedAt = System.currentTimeMillis();
        awaitReaderIfExited(task);
        log.info("后台任务已停止: id={}, pid={}, exitCode={}",
                task.id, task.pid, task.exitCode);
    }

    private static int exitCodeOr(Task task, int fallback) {
        try {
            return task.process.exitValue();
        } catch (Exception e) {
            return task.exitCode != null ? task.exitCode : fallback;
        }
    }

    private void killTree(Process process) {
        try {
            process.descendants().forEach(ProcessHandle::destroyForcibly);
        } catch (Exception e) {
            log.debug("终止后台子进程失败: {}", e.getMessage());
        }
        process.destroyForcibly();
    }

    private void closeHandleOnce(Task task) {
        if (task.handleClosed.compareAndSet(false, true)) {
            try {
                task.sandboxHandle.close();
            } catch (Exception e) {
                log.debug("关闭后台任务沙箱句柄失败: id={}, error={}", task.id, e.getMessage());
            }
        }
    }

    private void awaitReaderIfExited(Task task) {
        if (task.process.isAlive()) {
            return;
        }
        try {
            task.readerDone.await(300, TimeUnit.MILLISECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    /** 过期自动回收：长驻任务超过上限自动停止；已结束任务保留一段时间日志后清理 */
    private void reapExpired() {
        long now = System.currentTimeMillis();
        long lifetimeMs = Math.max(60, maxLifetimeSeconds) * 1000L;
        for (Task task : new ArrayList<>(tasks.values())) {
            if (task.process.isAlive()) {
                if (now - task.startedAt > lifetimeMs) {
                    log.warn("后台任务超过最长存活时间，自动停止: id={}, command={}", task.id,
                            com.capsule.agentkey.util.SensitiveDataRedactor.redact(task.command));
                    stopInternal(task);
                }
                continue;
            }
            if (task.finishedAt > 0 && now - task.finishedAt > FINISHED_RETENTION_MS) {
                tasks.remove(task.id);
            }
        }
    }

    private void enforceLimits(String workspaceKey) {
        pruneOldestFinishedIfNeeded(workspaceKey, maxPerWorkspace);
        pruneOldestFinishedGlobalIfNeeded();
        long workspaceCount = tasks.values().stream()
                .filter(t -> t.workspaceKey.equals(workspaceKey)).count();
        if (workspaceCount >= Math.max(1, maxPerWorkspace)) {
            throw new BusinessException("当前工作区后台任务已达上限（" + maxPerWorkspace
                    + " 个），请先停止不需要的后台任务（action=stop）");
        }
        if (tasks.size() >= Math.max(1, maxTotal)) {
            throw new BusinessException("后台任务总数已达上限（" + maxTotal
                    + " 个），请先停止不需要的后台任务（action=stop）");
        }
    }

    private void pruneOldestFinishedIfNeeded(String workspaceKey, int limit) {
        List<Task> finished = tasks.values().stream()
                .filter(t -> t.workspaceKey.equals(workspaceKey) && !t.process.isAlive())
                .sorted(Comparator.comparingLong(t -> t.startedAt))
                .toList();
        long active = tasks.values().stream()
                .filter(t -> t.workspaceKey.equals(workspaceKey) && t.process.isAlive()).count();
        long total = finished.size() + active;
        int remove = (int) Math.max(0, total - Math.max(1, limit) + 1);
        for (int i = 0; i < Math.min(remove, finished.size()); i++) {
            Task task = finished.get(i);
            tasks.remove(task.id);
            closeHandleOnce(task);
        }
    }

    private void pruneOldestFinishedGlobalIfNeeded() {
        long active = tasks.values().stream().filter(t -> t.process.isAlive()).count();
        int remove = (int) Math.max(0, active - Math.max(1, maxTotal) + 1);
        if (remove <= 0) {
            return;
        }
        List<Task> finished = tasks.values().stream()
                .filter(t -> !t.process.isAlive())
                .sorted(Comparator.comparingLong(t -> t.startedAt))
                .toList();
        for (Task task : finished) {
            if (remove <= 0) {
                break;
            }
            if (tasks.remove(task.id) != null) {
                closeHandleOnce(task);
                remove--;
            }
        }
    }

    private Task requireTask(String taskId, String workspaceRoot) {
        String id = taskId == null ? "" : taskId.trim();
        if (id.isEmpty()) {
            throw new BusinessException("缺少 taskId（可用 action=list 查看当前工作区的后台任务）");
        }
        Task task = tasks.get(id);
        if (task == null || !task.workspaceKey.equals(workspaceKey(workspaceRoot))) {
            throw new BusinessException("后台任务不存在或不属于当前工作区：" + id);
        }
        return task;
    }

    private TaskView view(Task task) {
        boolean running = task.process.isAlive();
        String state = running ? "RUNNING"
                : (task.state == null || "RUNNING".equals(task.state) ? "EXITED" : task.state);
        Integer exitCode = running ? null : (task.exitCode != null ? task.exitCode
                : exitCodeOr(task, -1));
        long duration = (running || task.finishedAt <= 0)
                ? Math.max(0, System.currentTimeMillis() - task.startedAt)
                : Math.max(0, task.finishedAt - task.startedAt);
        String tail = task.buffer.read(Math.max(0L, task.buffer.totalChars() - 8192), 8192).text();
        return new TaskView(task.id, task.command, task.cwd, state, running, exitCode,
                task.pid, task.startedAt, duration, extractPorts(tail),
                task.buffer.totalChars(), task.buffer.totalChars());
    }

    static List<Integer> extractPorts(String text) {
        if (text == null || text.isBlank()) {
            return List.of();
        }
        LinkedHashSet<Integer> ports = new LinkedHashSet<>();
        Matcher matcher = PORT_PATTERN.matcher(text);
        while (matcher.find() && ports.size() < 5) {
            for (int group = 1; group <= 3; group++) {
                String raw = matcher.group(group);
                if (raw != null && !raw.isBlank()) {
                    try {
                        int port = Integer.parseInt(raw);
                        if (port >= 1 && port <= 65535) {
                            ports.add(port);
                        }
                    } catch (NumberFormatException ignored) {
                        // 非端口数字忽略
                    }
                }
            }
        }
        return List.copyOf(ports);
    }

    private static String workspaceKey(String workspaceRoot) {
        if (workspaceRoot == null || workspaceRoot.isBlank()) {
            return "";
        }
        return Path.of(workspaceRoot).toAbsolutePath().normalize().toString();
    }

    private static final class Task {
        final String id;
        final String workspaceKey;
        final String command;
        final String cwd;
        final Process process;
        final OutputStream stdin;
        final ProcessSandbox.Handle sandboxHandle;
        final OutputBuffer buffer;
        final long startedAt = System.currentTimeMillis();
        final long pid;
        final CountDownLatch readerDone = new CountDownLatch(1);
        final AtomicBoolean handleClosed = new AtomicBoolean(false);
        volatile String state = "RUNNING";
        volatile Integer exitCode;
        volatile long finishedAt;

        Task(String id, String workspaceKey, String command, String cwd,
             Process process, ProcessSandbox.Handle sandboxHandle, int maxBufferChars) {
            this.id = id;
            this.workspaceKey = workspaceKey;
            this.command = command;
            this.cwd = cwd;
            this.process = process;
            this.stdin = process.getOutputStream();
            this.sandboxHandle = sandboxHandle == null ? ProcessSandbox.Handle.NOOP : sandboxHandle;
            this.buffer = new OutputBuffer(maxBufferChars);
            this.pid = process.pid();
        }
    }

    /**
     * 有界输出缓冲：逻辑偏移单调递增，裁剪头部时同步推进 baseOffset，
     * 支持按上次 nextOffset 做增量读取并显式告知丢失的早期输出。
     */
    static final class OutputBuffer {
        record Snapshot(String text, boolean lostEarlier, boolean trimmed, long nextOffset) {
        }

        private final int capacity;
        private final StringBuilder data = new StringBuilder();
        private long baseOffset;
        private long totalChars;

        OutputBuffer(int capacity) {
            this.capacity = Math.max(1024, capacity);
        }

        synchronized void append(String chunk) {
            if (chunk == null || chunk.isEmpty()) {
                return;
            }
            data.append(chunk);
            totalChars += chunk.length();
            int overflow = data.length() - capacity;
            if (overflow > 0) {
                data.delete(0, overflow);
                baseOffset += overflow;
            }
        }

        synchronized long totalChars() {
            return totalChars;
        }

        synchronized Snapshot read(Long offset, int limit) {
            int max = Math.max(1, limit);
            long requested;
            if (offset == null) {
                requested = Math.max(baseOffset, totalChars - max);
            } else {
                requested = Math.max(0, offset);
            }
            boolean lostEarlier = requested < baseOffset;
            long effectiveStart = Math.max(requested, baseOffset);
            if (effectiveStart > totalChars) {
                effectiveStart = totalChars;
            }
            int startIndex = (int) Math.min(data.length(), Math.max(0, effectiveStart - baseOffset));
            String slice = data.substring(startIndex);
            boolean trimmed = false;
            if (slice.length() > max) {
                slice = slice.substring(slice.length() - max);
                trimmed = true;
            }
            return new Snapshot(slice, lostEarlier, trimmed, totalChars);
        }
    }
}
