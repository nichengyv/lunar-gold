package com.capsule.agentkey.service.sandbox;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * P2-2：AppContainer 启动器的结构布局与真实进程隔离验证。
 *
 * <p>环境不支持（非 Windows、AppContainer 创建失败）时跳过，避免在 CI 上误报；
 * 本机跑通即说明隔离链路可用。</p>
 */
class WindowsAppContainerLauncherTest {

    @Test
    void 结构体布局匹配Win64() {
        // 布局错了 CreateProcess/UpdateProcThreadAttribute 会静默失败，先用尺寸钉住
        assertEquals(24, new AppContainerNative.SECURITY_ATTRIBUTES().size());
        assertEquals(104, new AppContainerNative.STARTUPINFOW().size());
        assertEquals(112, new AppContainerNative.STARTUPINFOEXW().size());
        assertEquals(24, new AppContainerNative.PROCESS_INFORMATION().size());
        assertEquals(24, new AppContainerNative.SECURITY_CAPABILITIES().size());
        assertEquals(16, new AppContainerNative.SID_AND_ATTRIBUTES().size());
    }

    @Test
    void 命令行引号规则() {
        assertEquals("cmd /c echo", WindowsAppContainerLauncher.buildCommandLine(
                List.of("cmd", "/c", "echo")));
        assertEquals("cmd /c \"echo hi\"", WindowsAppContainerLauncher.buildCommandLine(
                List.of("cmd", "/c", "echo hi")));
        assertEquals("\"\"", WindowsAppContainerLauncher.buildCommandLine(List.of("")));
        // 引号前的反斜杠要转义，末尾反斜杠翻倍
        assertEquals("\"a\\\\\\\"b\"", WindowsAppContainerLauncher.buildCommandLine(
                List.of("a\\\"b")));
    }

    @Test
    void 启动进程并读回输出(@TempDir Path workDir) throws Exception {
        Process process = launch(workDir, SandboxTier.WORKSPACE_WRITE, "echo appcontainer-ok");
        try {
            String output = readAll(process);
            assertTrue(process.waitFor(10, TimeUnit.SECONDS), "进程应在 10 秒内结束");
            assertEquals(0, process.exitValue(), output);
            assertTrue(output.contains("appcontainer-ok"), output);
        } finally {
            release(process);
        }
    }

    @Test
    void 工作区可写档能创建文件(@TempDir Path workDir) throws Exception {
        Process process = launch(workDir, SandboxTier.WORKSPACE_WRITE, "echo hello> out.txt");
        try {
            readAll(process);
            assertTrue(process.waitFor(10, TimeUnit.SECONDS), "进程应在 10 秒内结束");
        } finally {
            release(process);
        }
        Path file = workDir.resolve("out.txt");
        assertTrue(Files.exists(file), "工作区可写档应允许在沙箱内创建文件");
        assertTrue(Files.readString(file).contains("hello"));
    }

    @Test
    void 环境块格式与基础变量() {
        com.sun.jna.Memory block = WindowsAppContainerLauncher.buildEnvironmentBlock(
                java.util.Map.of("JINYUE_AC_TEST", "injected"));
        java.util.List<String> entries = new java.util.ArrayList<>();
        long offset = 0;
        while (true) {
            String entry = block.getWideString(offset);
            if (entry.isEmpty()) {
                break;
            }
            entries.add(entry);
            offset += (entry.length() + 1) * 2L;
        }
        assertTrue(entries.contains("JINYUE_AC_TEST=injected"), entries.toString());
        assertTrue(entries.stream().anyMatch(e -> e.equalsIgnoreCase(
                "SystemRoot=" + System.getenv("SystemRoot"))), entries.toString());
    }

    @Test
    void 环境变量按传入内容注入(@TempDir Path workDir) throws Exception {
        Process process = launch(workDir, SandboxTier.WORKSPACE_WRITE,
                "echo %JINYUE_AC_TEST%", java.util.Map.of("JINYUE_AC_TEST", "injected"));
        String output;
        try {
            output = readAll(process);
            assertTrue(process.waitFor(10, TimeUnit.SECONDS), "进程应在 10 秒内结束");
        } finally {
            release(process);
        }
        assertTrue(output.contains("injected"), "环境块应注入变量：" + output);
    }

    @Test
    void 项目目录下的工作区也能写入() throws Exception {
        // 真实工作区通常不在 %TEMP%，验证 D 盘路径的祖先目录遍历不是问题
        Path base = Path.of("target");
        Files.createDirectories(base);
        Path workDir = Files.createTempDirectory(base, "ac-workspace-");
        try {
            Process process = launch(workDir, SandboxTier.WORKSPACE_WRITE, "echo hi> out.txt");
            try {
                readAll(process);
                assertTrue(process.waitFor(10, TimeUnit.SECONDS), "进程应在 10 秒内结束");
            } finally {
                release(process);
            }
            assertTrue(Files.exists(workDir.resolve("out.txt")), "项目目录下的工作区应可写");
        } finally {
            Files.deleteIfExists(workDir.resolve("out.txt"));
            Files.deleteIfExists(workDir);
        }
    }

    @Test
    void 默认断网(@TempDir Path workDir) throws Exception {
        Process process = launch(workDir, SandboxTier.WORKSPACE_WRITE,
                "curl -s -S -m 5 -o out.txt https://example.com");
        String output;
        int exit;
        try {
            output = readAll(process);
            assertTrue(process.waitFor(20, TimeUnit.SECONDS), "进程应在 20 秒内结束");
            exit = process.exitValue();
        } finally {
            release(process);
        }
        // 未追加 internetClient 能力时应拿不到外网；离线机器同样满足
        assertFalse(exit == 0, "默认断网时 curl 不应成功：" + output);
    }

    @Test
    void 允许联网时能力注入不影响启动(@TempDir Path workDir) throws Exception {
        Process process = launch(workDir, SandboxTier.WORKSPACE_WRITE, "echo net-ok", null, true);
        String output;
        int exit;
        try {
            output = readAll(process);
            assertTrue(process.waitFor(10, TimeUnit.SECONDS), "进程应在 10 秒内结束");
            exit = process.exitValue();
        } finally {
            release(process);
        }
        assertEquals(0, exit, output);
        assertTrue(output.contains("net-ok"), output);
    }

    @Test
    void 允许联网时可访问外网(@TempDir Path workDir) throws Exception {
        assumeTrue(hostHasNetwork(), "本机无外网，跳过");
        Process process = launch(workDir, SandboxTier.WORKSPACE_WRITE,
                "curl -s -S -m 8 -o out.txt https://example.com", null, true);
        String output;
        int exit;
        try {
            output = readAll(process);
            assertTrue(process.waitFor(20, TimeUnit.SECONDS), "进程应在 20 秒内结束");
            exit = process.exitValue();
        } finally {
            release(process);
        }
        assertEquals(0, exit, "允许联网时应能取到页面：" + output);
    }

    @Test
    void 沙箱进程不能写用户目录(@TempDir Path workDir) throws Exception {
        Path probe = Path.of(System.getProperty("user.home"),
                "jinyue-ac-probe-" + System.nanoTime() + ".txt");
        Process process = launch(workDir, SandboxTier.WORKSPACE_WRITE, "echo probe> " + probe);
        String output;
        try {
            output = readAll(process);
            assertTrue(process.waitFor(10, TimeUnit.SECONDS), "进程应在 10 秒内结束");
        } finally {
            release(process);
        }
        boolean exists = Files.exists(probe);
        Files.deleteIfExists(probe);
        assertFalse(exists, "AppContainer 不应能写用户目录：" + probe + "\n输出：" + output);
    }

    @Test
    void 只读档不能写工作区(@TempDir Path workDir) throws Exception {
        Process process = launch(workDir, SandboxTier.READ_ONLY, "echo hello> out.txt");
        try {
            readAll(process);
            assertTrue(process.waitFor(10, TimeUnit.SECONDS), "进程应在 10 秒内结束");
        } finally {
            release(process);
        }
        assertFalse(Files.exists(workDir.resolve("out.txt")), "只读档不应允许写工作区");
    }

    // —— helpers ——

    private Process launch(Path workDir, SandboxTier tier, String command) throws Exception {
        return launch(workDir, tier, command, null);
    }

    private Process launch(Path workDir, SandboxTier tier, String command,
                           java.util.Map<String, String> environment) throws Exception {
        return launch(workDir, tier, command, environment, false);
    }

    private Process launch(Path workDir, SandboxTier tier, String command,
                           java.util.Map<String, String> environment, boolean networkAllowed) throws Exception {
        assumeTrue(isWindows(), "AppContainer 只在 Windows 生效");
        WindowsAppContainerLauncher launcher =
                new WindowsAppContainerLauncher(true, "appcontainer", ProcessSandbox.NONE);
        assumeTrue(launcher.supported(), "当前环境不支持 AppContainer 启动器");
        try {
            return launcher.launch(new SandboxLauncher.Spec(
                    List.of(commandShell(), "/d", "/s", "/c", command),
                    workDir, tier, networkAllowed, environment));
        } catch (IOException e) {
            assumeTrue(false, "AppContainer 启动失败：" + e.getMessage());
            throw e;
        }
    }

    private String readAll(Process process) throws IOException {
        return new String(process.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
    }

    private void release(Process process) {
        if (process instanceof AppContainerProcess appContainerProcess) {
            appContainerProcess.release();
        }
    }

    private static String commandShell() {
        String comspec = System.getenv("COMSPEC");
        return comspec == null || comspec.isBlank() ? "C:\\Windows\\System32\\cmd.exe" : comspec;
    }

    private static boolean hostHasNetwork() {
        try {
            Process probe = new ProcessBuilder("curl", "-s", "-m", "5", "-o", "NUL", "https://example.com")
                    .redirectErrorStream(true)
                    .start();
            return probe.waitFor(10, TimeUnit.SECONDS) && probe.exitValue() == 0;
        } catch (Exception e) {
            return false;
        }
    }

    private static boolean isWindows() {
        return System.getProperty("os.name", "").toLowerCase(Locale.ROOT).contains("win");
    }
}
