package com.capsule.agentkey.service;

import com.capsule.agentkey.exception.BusinessException;
import com.capsule.agentkey.service.BackgroundCommandService.LogResult;
import com.capsule.agentkey.service.BackgroundCommandService.TaskView;
import com.capsule.agentkey.service.sandbox.ProcessSandbox;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.lang.reflect.Field;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * M2：后台命令管理真实进程测试（Node 开发服务器夹具）。
 * 覆盖启动、增量日志、交互输入、端口探测、停止清理整棵进程树与端口释放、工作区隔离、应用关闭回收。
 */
class BackgroundCommandServiceTest {

    @TempDir
    Path workspace;

    @TempDir
    Path otherWorkspace;

    private CommandService commandService;
    private BackgroundCommandService service;

    @BeforeEach
    void setUp() throws Exception {
        Assumptions.assumeTrue(nodeAvailable(), "需要可用的 node 运行时来验证真实后台进程");
        Files.writeString(workspace.resolve("child.js"), """
                setInterval(() => {}, 1000);
                """);
        Files.writeString(workspace.resolve("server.js"), """
                const http = require('http');
                const { spawn } = require('child_process');
                const server = http.createServer((req, res) => res.end('ok'));
                server.listen(0, '127.0.0.1', () => {
                  const port = server.address().port;
                  console.log('Local: http://127.0.0.1:' + port);
                  const child = spawn(process.execPath, ['child.js'], { stdio: 'ignore' });
                  console.log('CHILD_PID=' + child.pid);
                  let count = 0;
                  setInterval(() => console.log('tick ' + (++count)), 100);
                });
                process.stdin.setEncoding('utf8');
                process.stdin.on('data', (data) => process.stdout.write('ECHO:' + data.trim() + '\\n'));
                """);
        Files.writeString(workspace.resolve("quick.js"), """
                console.log('quick-start');
                console.log('quick-done');
                """);

        WorkspaceFileService fileService = new WorkspaceFileService();
        commandService = new CommandService(fileService, ProcessSandbox.NONE);
        setField(commandService, "enabled", true);
        setField(commandService, "allowedRaw", "node,npm,npx,python,git");
        service = new BackgroundCommandService(commandService);
    }

    @AfterEach
    void tearDown() {
        if (service != null) {
            service.shutdown();
        }
    }

    @Test
    void startsReadsIncrementalLogsAcceptsInputAndStopsWithProcessTreeAndPortCleanup() throws Exception {
        TaskView started = service.start(workspace.toString(), "node server.js", null);
        assertTrue(started.running());
        assertEquals("RUNNING", started.state());
        assertTrue(started.pid() > 0);

        String allOutput = awaitOutput(started.taskId(), "CHILD_PID=", 8000);
        assertTrue(allOutput.contains("Local: http://127.0.0.1:"), allOutput);
        int port = extractInt(allOutput, "Local: http://127.0.0.1:(\\d+)");
        long childPid = extractInt(allOutput, "CHILD_PID=(\\d+)");
        assertTrue(canConnect(port), "后台服务应已监听端口 " + port);

        LogResult snapshot = service.logs(started.taskId(), workspace.toString(), null, null);
        assertTrue(snapshot.task().ports().contains(port),
                "应从输出探测到端口 " + port + "，实际 " + snapshot.task().ports());
        long offset = snapshot.nextOffset();

        // 增量读取：从上次 nextOffset 开始，只返回新输出，不应重复之前的 Local/CHILD_PID
        LogResult incremental = null;
        for (int i = 0; i < 30; i++) {
            incremental = service.logs(started.taskId(), workspace.toString(), offset, null);
            if (!incremental.output().isBlank()) {
                break;
            }
            Thread.sleep(100);
        }
        assertNotNull(incremental);
        assertFalse(incremental.output().isBlank(), "增量读取应拿到新输出");
        assertFalse(incremental.output().contains("CHILD_PID="), "增量输出不应重复早期内容");
        assertTrue(incremental.nextOffset() > offset);

        // 交互输入：写入 stdin 后进程回显
        service.input(started.taskId(), workspace.toString(), "hello");
        String echoed = awaitOutput(started.taskId(), "ECHO:hello", 4000);
        assertTrue(echoed.contains("ECHO:hello"), echoed);

        assertTrue(ProcessHandle.of(started.pid()).map(ProcessHandle::isAlive).orElse(false));
        assertTrue(ProcessHandle.of(childPid).map(ProcessHandle::isAlive).orElse(false),
                "子进程应在停止前存活");

        // 停止：整棵进程树退出、端口释放、日志仍可读
        TaskView stopped = service.stop(started.taskId(), workspace.toString());
        assertFalse(stopped.running());
        assertEquals("STOPPED", stopped.state());
        assertNotNull(stopped.exitCode());
        awaitDead(started.pid(), 3000);
        awaitDead(childPid, 3000);
        awaitPortReleased(port, 3000);
        assertFalse(canConnect(port), "停止后端口应释放");

        LogResult afterStop = service.logs(started.taskId(), workspace.toString(), null, null);
        assertTrue(afterStop.output().contains("ECHO:hello"), "停止后仍应能读取已缓冲日志");
        assertEquals("STOPPED", service.stop(started.taskId(), workspace.toString()).state(),
                "重复 stop 应幂等");
    }

    @Test
    void isolatesTasksByWorkspaceAndReportsNaturalExit() throws Exception {
        TaskView started = service.start(workspace.toString(), "node quick.js", null);

        TaskView exited = awaitNotRunning(started.taskId(), 5000);
        assertEquals("EXITED", exited.state());
        assertEquals(0, exited.exitCode());
        assertEquals(1, service.list(workspace.toString()).size());
        assertTrue(service.list(otherWorkspace.toString()).isEmpty(),
                "其他工作区不应看到当前工作区任务");
        BusinessException cross = assertThrows(BusinessException.class,
                () -> service.status(started.taskId(), otherWorkspace.toString()));
        assertTrue(cross.getMessage().contains("不存在"), cross.getMessage());
        assertThrows(BusinessException.class,
                () -> service.logs(started.taskId(), otherWorkspace.toString(), 0L, 100));
        assertThrows(BusinessException.class,
                () -> service.stop(started.taskId(), otherWorkspace.toString()));

        LogResult logs = service.logs(started.taskId(), workspace.toString(), null, null);
        assertTrue(logs.output().contains("quick-done"), "自然退出后应读到完整输出：" + logs.output());
        assertThrows(BusinessException.class,
                () -> service.input(started.taskId(), workspace.toString(), "late"),
                "已结束任务不能再写入输入");
    }

    @Test
    void shutdownTerminatesAllRunningTasksWithoutZombies() throws Exception {
        TaskView started = service.start(workspace.toString(), "node server.js", null);
        String output = awaitOutput(started.taskId(), "CHILD_PID=", 8000);
        long childPid = extractInt(output, "CHILD_PID=(\\d+)");
        int port = (int) extractInt(output, "Local: http://127.0.0.1:(\\d+)");

        service.shutdown();

        awaitDead(started.pid(), 3000);
        awaitDead(childPid, 3000);
        awaitPortReleased(port, 3000);
        assertFalse(service.status(started.taskId(), workspace.toString()).running());
    }

    @Test
    void outputBufferKeepsBoundedTailAndTracksLogicalOffsets() {
        BackgroundCommandService.OutputBuffer buffer = new BackgroundCommandService.OutputBuffer(2048);
        buffer.append("x".repeat(1500));
        buffer.append("y".repeat(1500));

        assertEquals(3000, buffer.totalChars());
        BackgroundCommandService.OutputBuffer.Snapshot early = buffer.read(0L, 800);
        assertTrue(early.lostEarlier(), "超出缓冲的早期偏移应标记丢失");
        assertTrue(early.trimmed());
        assertEquals(800, early.text().length());
        assertEquals(3000, early.nextOffset());

        BackgroundCommandService.OutputBuffer.Snapshot recent = buffer.read(2000L, 2000);
        assertFalse(recent.lostEarlier());
        assertFalse(recent.trimmed());
        assertEquals("y".repeat(1000), recent.text());
        assertEquals(3000, recent.nextOffset());

        BackgroundCommandService.OutputBuffer.Snapshot empty = buffer.read(3000L, 800);
        assertTrue(empty.text().isEmpty());
        assertEquals(3000, empty.nextOffset());
    }

    @Test
    void extractsLocalPortsFromCommonDevServerOutput() {
        List<Integer> ports = BackgroundCommandService.extractPorts(
                "VITE v6\n  Local: http://localhost:5173/\n  Network: http://localhost:5173/\n"
                        + "Server started, listening on port 8080\n");
        assertTrue(ports.contains(5173), ports.toString());
        assertTrue(ports.contains(8080), ports.toString());
        assertEquals(2, ports.size(), "重复端口不应重复上报：" + ports);
    }

    private String awaitOutput(String taskId, String needle, long timeoutMs) throws Exception {
        long deadline = System.currentTimeMillis() + timeoutMs;
        String latest = "";
        while (System.currentTimeMillis() < deadline) {
            latest = service.logs(taskId, workspace.toString(), null, null).output();
            if (latest.contains(needle)) {
                return latest;
            }
            Thread.sleep(100);
        }
        throw new AssertionError("等待输出超时：" + needle + "，当前输出：" + latest);
    }

    private TaskView awaitNotRunning(String taskId, long timeoutMs) throws Exception {
        long deadline = System.currentTimeMillis() + timeoutMs;
        TaskView view = null;
        while (System.currentTimeMillis() < deadline) {
            view = service.status(taskId, workspace.toString());
            if (!view.running()) {
                return view;
            }
            Thread.sleep(100);
        }
        throw new AssertionError("等待进程退出超时：" + view);
    }

    private static void awaitDead(long pid, long timeoutMs) throws Exception {
        long deadline = System.currentTimeMillis() + timeoutMs;
        while (System.currentTimeMillis() < deadline) {
            if (ProcessHandle.of(pid).map(h -> !h.isAlive()).orElse(true)) {
                return;
            }
            Thread.sleep(100);
        }
        throw new AssertionError("进程仍未退出（疑似残留）：pid=" + pid);
    }

    private static void awaitPortReleased(int port, long timeoutMs) throws Exception {
        long deadline = System.currentTimeMillis() + timeoutMs;
        while (System.currentTimeMillis() < deadline) {
            if (!canConnect(port)) {
                return;
            }
            Thread.sleep(100);
        }
        throw new AssertionError("端口仍被占用：" + port);
    }

    private static boolean canConnect(int port) {
        try (Socket socket = new Socket()) {
            socket.connect(new InetSocketAddress("127.0.0.1", port), 300);
            return true;
        } catch (IOException e) {
            return false;
        }
    }

    private static int extractInt(String text, String regex) {
        Matcher matcher = Pattern.compile(regex).matcher(text);
        assertTrue(matcher.find(), "输出中找不到 " + regex + "：" + text);
        return Integer.parseInt(matcher.group(1));
    }

    private static boolean nodeAvailable() {
        try {
            Process process = new ProcessBuilder("node", "--version")
                    .redirectErrorStream(true).start();
            return process.waitFor(3, TimeUnit.SECONDS) && process.exitValue() == 0;
        } catch (Exception e) {
            return false;
        }
    }

    private static void setField(Object target, String name, Object value) throws Exception {
        Field field = target.getClass().getDeclaredField(name);
        field.setAccessible(true);
        field.set(target, value);
    }
}
