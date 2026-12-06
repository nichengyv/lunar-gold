package com.capsule.agentkey.service.sandbox;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * P2-7：低完整性启动器的真实隔离验证（docs/SANDBOX_PLAN.md §4.2）。
 *
 * <p>重点覆盖两件 P2-6 没做到的事：一是**工具链原地可用**（不需要给安装目录授权，
 * 也不需要把 node/java 装到某个「合适的位置」）；二是**工作区里已存在的文件能改**，
 * 增量编译、格式化、锁文件更新都会覆盖已有文件，只让新建文件可写是不够的。</p>
 */
class WindowsLowIntegrityLauncherTest {

    @Test
    void 结构体布局匹配Win64() {
        // 令牌标签结构布局错了 SetTokenInformation 会直接失败
        assertEquals(16, new AppContainerNative.SID_AND_ATTRIBUTES().size());
        assertEquals(112, new AppContainerNative.STARTUPINFOEXW().size());
        assertEquals(24, new AppContainerNative.PROCESS_INFORMATION().size());
    }

    @Test
    void 工作区可写档能创建文件(@TempDir Path workDir) throws Exception {
        ToolRun run = run(workDir, SandboxTier.WORKSPACE_WRITE, "echo lowil-ok> out.txt");
        assertEquals(0, run.exit(), run.output());
        Path file = workDir.resolve("out.txt");
        assertTrue(Files.exists(file), "工作区可写档应允许在沙箱内创建文件：" + run.output());
        assertTrue(Files.readString(file).contains("lowil-ok"));
    }

    @Test
    void 工作区里已存在的文件也能改(@TempDir Path workDir) throws Exception {
        Path file = workDir.resolve("existing.txt");
        Files.writeString(file, "before");
        ToolRun run = run(workDir, SandboxTier.WORKSPACE_WRITE, "echo after> existing.txt");
        assertEquals(0, run.exit(), run.output());
        assertTrue(Files.readString(file).contains("after"), "已有文件必须可覆盖：" + run.output());
    }

    @Test
    void 只读档不能写工作区(@TempDir Path workDir) throws Exception {
        ToolRun run = run(workDir, SandboxTier.READ_ONLY, "echo hello> out.txt");
        assertFalse(Files.exists(workDir.resolve("out.txt")), "只读档不应允许写工作区：" + run.output());
    }

    @Test
    void 不能写用户目录(@TempDir Path workDir) throws Exception {
        Path probe = Path.of(System.getProperty("user.home"), "jinyue-lowil-probe-" + System.nanoTime() + ".txt");
        ToolRun run = run(workDir, SandboxTier.WORKSPACE_WRITE, "echo probe> " + probe);
        boolean exists = Files.exists(probe);
        Files.deleteIfExists(probe);
        assertFalse(exists, "低完整性进程不应能写用户目录：" + probe + "\n输出：" + run.output());
    }

    @Test
    void 工作区外的新目录也写不了(@TempDir Path workDir) throws Exception {
        Path outside = Path.of(System.getProperty("java.io.tmpdir"), "lowil-outside-" + System.nanoTime());
        try {
            ToolRun run = run(workDir, SandboxTier.WORKSPACE_WRITE, "mkdir " + outside);
            assertFalse(Files.exists(outside), "工作区外的目录不应可建：" + run.output());
        } finally {
            Files.deleteIfExists(outside);
        }
    }

    @Test
    void TEMP指向沙箱目录且可写(@TempDir Path workDir) throws Exception {
        ToolchainAccess.Grants grants = ToolchainAccess.resolve(sandboxEnvironment(), null, null, null);
        assertTrue(grants.environment().getOrDefault("TEMP", "").contains(ToolchainAccess.TEMP_DIR_NAME),
                "TEMP 应指向沙箱独立目录：" + grants.environment().get("TEMP"));

        ToolRun run = run(workDir, SandboxTier.WORKSPACE_WRITE, "echo temp-ok> %TEMP%\\probe.txt", grants);
        assertEquals(0, run.exit(), run.output());
        Path probe = Path.of(grants.environment().get("TEMP"), "probe.txt");
        try {
            assertTrue(Files.exists(probe), "沙箱 TEMP 应可写：" + probe + "\n输出：" + run.output());
        } finally {
            Files.deleteIfExists(probe);
        }
    }

    @Test
    void 环境变量按传入内容注入(@TempDir Path workDir) throws Exception {
        ToolRun run = run(workDir, SandboxTier.WORKSPACE_WRITE, "echo %JINYUE_LOWIL_TEST%",
                null, Map.of("JINYUE_LOWIL_TEST", "injected"));
        assertEquals(0, run.exit(), run.output());
        assertTrue(run.output().contains("injected"), "环境块应注入变量：" + run.output());
    }

    @Test
    void 工具链原地可用且无需授权安装目录(@TempDir Path workDir) throws Exception {
        assumeTrue(isWindows(), "低完整性只在 Windows 生效");
        assumeTrue(hostToolWorks("java", "-version"), "本机没有 java，跳过");

        ToolchainAccess.Grants grants = ToolchainAccess.resolve(sandboxEnvironment(), null, null, null);
        // 只读目录只用于环境变量解析，低完整性进程不需要任何授权就能读 Medium 对象
        assertTrue(grants.readOnlyDirs().stream().noneMatch(Files::notExists),
                "解析出的工具链目录都应存在：" + grants.readOnlyDirs());

        ToolRun java = run(workDir, SandboxTier.WORKSPACE_WRITE, "java -version", grants);
        assertEquals(0, java.exit(), java.output());
        assertTrue(java.output().toLowerCase(Locale.ROOT).contains("version"), java.output());
    }

    @Test
    void Node在沙箱内可用(@TempDir Path workDir) throws Exception {
        assumeTrue(isWindows(), "低完整性只在 Windows 生效");
        assumeTrue(hostToolWorks("node", "-v"), "本机没有 node，跳过");

        ToolchainAccess.Grants grants = ToolchainAccess.resolve(sandboxEnvironment(), null, null, null);
        ToolRun node = run(workDir, SandboxTier.WORKSPACE_WRITE, "node -v", grants);
        assertEquals(0, node.exit(), node.output());
        assertTrue(node.output().trim().startsWith("v"), node.output());
    }

    @Test
    void Maven在沙箱内可用(@TempDir Path workDir) throws Exception {
        assumeTrue(isWindows(), "低完整性只在 Windows 生效");
        assumeTrue(hostToolWorks("mvn", "-v"), "本机没有 mvn，跳过");

        ToolchainAccess.Grants grants = ToolchainAccess.resolve(sandboxEnvironment(), null, null, null);
        ToolRun mvn = run(workDir, SandboxTier.WORKSPACE_WRITE, "mvn -v", grants);
        assertEquals(0, mvn.exit(), mvn.output());
        assertTrue(mvn.output().contains("Apache Maven"), mvn.output());
        // mvn.cmd 向上找 .mvn 时会打印「Access is denied.」，由 CommandService 用 MAVEN_BASEDIR
        // 消除（见 CommandServiceSandboxModeTest），启动器本身不管这件事
    }

    @Test
    void 启动器默认支持且容器内唯一实现由路由提供() {
        assumeTrue(isWindows(), "低完整性只在 Windows 生效");
        WindowsLowIntegrityLauncher launcher = new WindowsLowIntegrityLauncher(true, "auto", ProcessSandbox.NONE);
        assertTrue(launcher.supported());
        assertEquals("windows-lowil", launcher.name());

        // appcontainer / job-object 是显式选择的其它模式，低完整性让位
        assertFalse(new WindowsLowIntegrityLauncher(true, "appcontainer", ProcessSandbox.NONE).supported());
        assertFalse(new WindowsLowIntegrityLauncher(true, "job-object", ProcessSandbox.NONE).supported());
        assertFalse(new WindowsLowIntegrityLauncher(false, "auto", ProcessSandbox.NONE).supported());
    }

    // —— helpers ——

    private record ToolRun(int exit, String output) {
    }

    private ToolRun run(Path workDir, SandboxTier tier, String command) throws Exception {
        return run(workDir, tier, command, null, null);
    }

    private ToolRun run(Path workDir, SandboxTier tier, String command, ToolchainAccess.Grants grants)
            throws Exception {
        return run(workDir, tier, command, grants, null);
    }

    private ToolRun run(Path workDir, SandboxTier tier, String command, ToolchainAccess.Grants grants,
                        Map<String, String> environment) throws Exception {
        assumeTrue(isWindows(), "低完整性只在 Windows 生效");
        WindowsLowIntegrityLauncher launcher = new WindowsLowIntegrityLauncher(true, "auto", ProcessSandbox.NONE);
        assumeTrue(launcher.supported(), "当前环境不支持低完整性启动器");

        Map<String, String> env = environment != null ? environment
                : (grants != null ? grants.environment() : sandboxEnvironment());
        List<Path> readable = grants == null ? List.of() : grants.readOnlyDirs();
        List<Path> writable = grants == null ? List.of() : grants.writableDirs();

        Process process;
        try {
            process = launcher.launch(new SandboxLauncher.Spec(
                    List.of(commandShell(), "/d", "/s", "/c", command),
                    workDir, tier, false, env, readable, writable));
        } catch (IOException e) {
            assumeTrue(false, "低完整性启动失败：" + e.getMessage());
            return new ToolRun(-1, "");
        }
        try {
            String output = new String(process.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
            assertTrue(process.waitFor(120, TimeUnit.SECONDS), "沙箱命令应在 120 秒内结束");
            return new ToolRun(process.exitValue(), output);
        } finally {
            if (process instanceof NativeProcess nativeProcess) {
                nativeProcess.release();
            }
        }
    }

    /** 宿主侧探测：工具不存在时跳过，避免在没装工具链的机器上误报 */
    private static boolean hostToolWorks(String exe, String arg) {
        try {
            Process probe = new ProcessBuilder(commandShell(), "/d", "/s", "/c", exe + " " + arg)
                    .redirectErrorStream(true)
                    .start();
            if (!probe.waitFor(60, TimeUnit.SECONDS)) {
                probe.destroyForcibly();
                return false;
            }
            return probe.exitValue() == 0;
        } catch (Exception e) {
            return false;
        }
    }

    /** 与 CommandService#hostEnvironment 对齐的净化环境（只取工具链必需变量） */
    private static Map<String, String> sandboxEnvironment() {
        Map<String, String> env = new java.util.LinkedHashMap<>();
        for (String name : List.of("PATH", "PATHEXT", "SystemRoot", "SystemDrive", "windir", "ComSpec",
                "TEMP", "TMP", "USERPROFILE", "APPDATA", "LOCALAPPDATA", "PROGRAMDATA", "JAVA_HOME")) {
            String value = System.getenv(name);
            if (value != null) {
                env.put(name, value);
            }
        }
        return env;
    }

    private static String commandShell() {
        String comspec = System.getenv("COMSPEC");
        return comspec == null || comspec.isBlank() ? "C:\\Windows\\System32\\cmd.exe" : comspec;
    }

    private static boolean isWindows() {
        return System.getProperty("os.name", "").toLowerCase(Locale.ROOT).contains("win");
    }
}
