package com.capsule.agentkey.service;

import com.capsule.agentkey.exception.BusinessException;
import com.capsule.agentkey.service.sandbox.ProcessSandbox;
import com.capsule.agentkey.service.sandbox.SandboxLauncher;
import com.capsule.agentkey.service.sandbox.SandboxSettings;
import com.capsule.agentkey.service.sandbox.SandboxTier;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.lang.reflect.Field;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Locale;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/** P2-3：CommandService 按档位分派 AppContainer，失败回退宿主进程（docs/SANDBOX_PLAN.md） */
class CommandServiceSandboxModeTest {

    private CommandService svc;
    private Path tempDir;
    private RecordingLauncher launcher;

    @BeforeEach
    void setup() throws Exception {
        tempDir = Files.createTempDirectory("sandboxmode-");
        tempDir.toFile().deleteOnExit();
        svc = new CommandService(new WorkspaceFileService(), ProcessSandbox.NONE);
        launcher = new RecordingLauncher();
        set("enabled", true);
        set("commandMode", "shell");
        set("commandShell", "cmd");
        set("defaultTimeoutSeconds", 10);
        set("maxTimeoutSeconds", 30);
        set("maxOutputBytes", 8192);
        set("dockerMode", "never");
        set("shellAllowRaw", "echo *");
        set("sandboxLauncher", launcher);
        set("sandboxSettings", new SandboxSettings("workspace-write", false, "auto"));
    }

    @Test
    void 沙箱可用时走启动器() throws Exception {
        launcher.result = hostProcess("echo from-launcher");

        CommandService.CommandResult result = svc.run(tempDir.toString(), "echo hi", null, 10, null);

        assertEquals(0, result.exitCode(), result.output());
        assertTrue(result.output().contains("from-launcher"), result.output());
        assertNotNull(launcher.lastSpec, "非 full 档应交给启动器");
        assertEquals(SandboxTier.WORKSPACE_WRITE, launcher.lastSpec.tier());
        assertFalse(launcher.lastSpec.networkAllowed());
        assertEquals("echo hi", launcher.lastSpec.argv().get(launcher.lastSpec.argv().size() - 1));
        assertNotNull(launcher.lastSpec.environment(), "应传净化后的环境，不能继承父进程变量");
    }

    @Test
    void 启动器失败时回退宿主并标注() throws Exception {
        launcher.fail = true;

        CommandService.CommandResult result = svc.run(tempDir.toString(), "echo fallback", null, 10, null);

        assertEquals(0, result.exitCode(), result.output());
        assertTrue(result.output().contains("fallback"), result.output());
        assertTrue(result.output().contains("沙箱未生效"), result.output());
    }

    @Test
    void 沙箱失败时不在允许列表内的命令不再放行() {
        launcher.fail = true;
        String command = windows() ? "whoami" : "true";

        BusinessException ex = assertThrows(BusinessException.class,
                () -> svc.run(tempDir.toString(), command, null, 10, null));

        assertTrue(ex.getMessage().contains("沙箱启动失败"), ex.getMessage());
    }

    @Test
    void 网络开关透传给启动器() throws Exception {
        setSandboxSettings(new SandboxSettings("workspace-write", true, "auto"));
        launcher.result = hostProcess("echo net");

        CommandService.CommandResult result = svc.run(tempDir.toString(), "echo net", null, 10, null);

        assertEquals(0, result.exitCode(), result.output());
        assertNotNull(launcher.lastSpec);
        assertTrue(launcher.lastSpec.networkAllowed(), "sandbox.network=true 应透传给启动器");
    }

    @Test
    void full档不走沙箱() {
        setSandboxSettings(new SandboxSettings("full", false, "auto"));

        CommandService.CommandResult result = svc.run(tempDir.toString(), "echo plain", null, 10, null);

        assertEquals(0, result.exitCode(), result.output());
        assertNull(launcher.lastSpec, "full 档应走宿主进程");
    }

    @Test
    void 沙箱生效时放宽允许列表() throws Exception {
        String command = windows() ? "whoami" : "true";
        // 允许列表只有 "echo *"；启动器不可用时不能放宽
        launcher.supported = false;
        BusinessException ex = assertThrows(BusinessException.class,
                () -> svc.run(tempDir.toString(), command, null, 10, null));
        assertTrue(ex.getMessage().contains("允许列表"), ex.getMessage());

        launcher.supported = true;
        launcher.result = hostProcess(command);
        CommandService.CommandResult result = svc.run(tempDir.toString(), command, null, 10, null);

        assertEquals(0, result.exitCode(), result.output());
        assertNotNull(launcher.lastSpec, "沙箱生效时应允许列表外的命令");
    }

    @Test
    void 真实AppContainer端到端() throws Exception {
        assumeTrue(windows(), "仅在 Windows 验证真实隔离");
        com.capsule.agentkey.service.sandbox.WindowsAppContainerLauncher real =
                new com.capsule.agentkey.service.sandbox.WindowsAppContainerLauncher(
                        true, "appcontainer", ProcessSandbox.NONE);
        assumeTrue(real.supported(), "当前环境不支持 AppContainer");
        set("sandboxLauncher", real);
        setSandboxSettings(new SandboxSettings("workspace-write", false, "auto"));

        CommandService.CommandResult result = svc.run(tempDir.toString(), "echo real-sandbox", null, 10, null);

        assumeTrue(!result.output().contains("沙箱未生效"),
                "当前环境 AppContainer 不可用，跳过：" + result.output());
        assertEquals(0, result.exitCode(), result.output());
        assertTrue(result.output().contains("real-sandbox"), result.output());
    }

    @Test
    void 真实低完整性端到端() throws Exception {
        assumeTrue(windows(), "仅在 Windows 验证真实隔离");
        com.capsule.agentkey.service.sandbox.WindowsLowIntegrityLauncher real =
                new com.capsule.agentkey.service.sandbox.WindowsLowIntegrityLauncher(
                        true, "auto", ProcessSandbox.NONE);
        assumeTrue(real.supported(), "当前环境不支持低完整性启动器");
        set("sandboxLauncher", real);
        setSandboxSettings(new SandboxSettings("workspace-write", false, "auto"));

        CommandService.CommandResult result = svc.run(tempDir.toString(), "echo real-lowil", null, 10, null);

        assertEquals(0, result.exitCode(), result.output());
        assertTrue(result.output().contains("real-lowil"), result.output());
        assertFalse(result.output().contains("沙箱未生效"), result.output());
    }

    @Test
    void 沙箱内mvn不再打印Access_is_denied() throws Exception {
        assumeTrue(windows(), "仅在 Windows 验证真实隔离");
        assumeTrue(hostToolWorks("mvn", "-v"), "本机没有 mvn，跳过");
        com.capsule.agentkey.service.sandbox.WindowsLowIntegrityLauncher real =
                new com.capsule.agentkey.service.sandbox.WindowsLowIntegrityLauncher(
                        true, "auto", ProcessSandbox.NONE);
        assumeTrue(real.supported(), "当前环境不支持低完整性启动器");
        set("sandboxLauncher", real);
        setSandboxSettings(new SandboxSettings("workspace-write", false, "auto"));

        CommandService.CommandResult result = svc.run(tempDir.toString(), "mvn -v", null, 120, null);

        assertEquals(0, result.exitCode(), result.output());
        assertTrue(result.output().contains("Apache Maven"), result.output());
        // 低完整性下工作区是 Low，mvn.cmd 的 cd .. 向上找 .mvn 会被拒；CommandService 用
        // MAVEN_BASEDIR 提前告诉它，这行噪音不应再出现
        assertFalse(result.output().toLowerCase(Locale.ROOT).contains("access is denied"), result.output());
    }

    @Test
    void 启动器不支持时保持允许列表() {
        launcher.supported = false;

        BusinessException ex = assertThrows(BusinessException.class,
                () -> svc.run(tempDir.toString(), windows() ? "whoami" : "true", null, 10, null));

        assertTrue(ex.getMessage().contains("允许列表"), ex.getMessage());
        assertNull(launcher.lastSpec);
    }

    @Test
    void 项目级sandbox_json可覆盖全局network() throws Exception {
        // 全局 network=false（setup 里设的），项目级 network=true 应覆盖
        Path cfg = tempDir.resolve(".lunargold");
        Files.createDirectories(cfg);
        Files.writeString(cfg.resolve("sandbox.json"), "{\"network\":true}");

        launcher.result = hostProcess("echo net-on");
        CommandService.CommandResult result = svc.run(tempDir.toString(), "echo hi", null, 10, null);

        assertEquals(0, result.exitCode(), result.output());
        assertNotNull(launcher.lastSpec);
        assertTrue(launcher.lastSpec.networkAllowed(), "项目级 network=true 应覆盖全局 false");
    }

    @Test
    void 无项目配置时回退全局network() throws Exception {
        // 不写 sandbox.json，应用全局 network=false
        launcher.result = hostProcess("echo net-off");
        CommandService.CommandResult result = svc.run(tempDir.toString(), "echo hi", null, 10, null);

        assertEquals(0, result.exitCode(), result.output());
        assertNotNull(launcher.lastSpec);
        assertFalse(launcher.lastSpec.networkAllowed(), "无项目配置时回退全局 false");
    }

    // —— helpers ——

    private void setSandboxSettings(SandboxSettings settings) {
        try {
            set("sandboxSettings", settings);
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    private void set(String field, Object value) throws Exception {
        Field f = CommandService.class.getDeclaredField(field);
        f.setAccessible(true);
        f.set(svc, value);
    }

    private Process hostProcess(String command) throws IOException {
        List<String> argv = windows()
                ? List.of(System.getenv("COMSPEC") == null ? "cmd.exe" : System.getenv("COMSPEC"),
                "/d", "/s", "/c", command)
                : List.of("/bin/sh", "-c", command);
        ProcessBuilder pb = new ProcessBuilder(argv);
        pb.directory(tempDir.toFile());
        pb.redirectErrorStream(true);
        return pb.start();
    }

    private static boolean windows() {
        return System.getProperty("os.name", "").toLowerCase(Locale.ROOT).contains("win");
    }

    /** 宿主侧探测：工具不存在时跳过，避免在没装工具链的机器上误报 */
    private static boolean hostToolWorks(String exe, String arg) {
        try {
            List<String> argv = windows()
                    ? List.of(System.getenv("COMSPEC") == null ? "cmd.exe" : System.getenv("COMSPEC"),
                    "/d", "/s", "/c", exe + " " + arg)
                    : List.of("/bin/sh", "-c", exe + " " + arg);
            Process probe = new ProcessBuilder(argv).redirectErrorStream(true).start();
            if (!probe.waitFor(60, java.util.concurrent.TimeUnit.SECONDS)) {
                probe.destroyForcibly();
                return false;
            }
            return probe.exitValue() == 0;
        } catch (Exception e) {
            return false;
        }
    }

    /** 记录调用参数的假启动器 */
    private static final class RecordingLauncher implements SandboxLauncher {

        private boolean supported = true;
        private boolean fail;
        private Process result;
        private Spec lastSpec;

        @Override
        public boolean supported() {
            return supported;
        }

        @Override
        public String name() {
            return "recording";
        }

        @Override
        public Process launch(Spec spec) throws IOException {
            lastSpec = spec;
            if (fail) {
                throw new IOException("模拟启动失败");
            }
            if (result == null) {
                throw new IOException("测试未设置结果进程");
            }
            return result;
        }
    }
}
