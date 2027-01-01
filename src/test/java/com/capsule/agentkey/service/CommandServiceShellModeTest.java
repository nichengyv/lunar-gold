package com.capsule.agentkey.service;

import com.capsule.agentkey.exception.BusinessException;
import com.capsule.agentkey.service.sandbox.ProcessSandbox;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.lang.reflect.Field;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Locale;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** P1-2：shell 执行分支 */
class CommandServiceShellModeTest {

    private CommandService svc;
    private Path tempDir;

    @BeforeEach
    void setup() throws Exception {
        tempDir = Files.createTempDirectory("shellmode-");
        tempDir.toFile().deleteOnExit();
        svc = new CommandService(new WorkspaceFileService(), ProcessSandbox.NONE);
        set("enabled", true);
        set("commandMode", "shell");
        set("commandShell", "cmd");
        set("defaultTimeoutSeconds", 10);
        set("maxTimeoutSeconds", 30);
        set("maxOutputBytes", 8192);
        set("dockerMode", "never");
        set("shellAllowRaw", "echo *, ping *, sleep *, python *");
    }

    private void set(String field, Object value) throws Exception {
        Field f = CommandService.class.getDeclaredField(field);
        f.setAccessible(true);
        f.set(svc, value);
    }

    private static boolean windows() {
        return System.getProperty("os.name", "").toLowerCase(Locale.ROOT).contains("win");
    }

    @Test
    void shell模式执行串联命令() {
        String command = windows() ? "echo hello & echo world" : "echo hello; echo world";
        CommandService.CommandResult result = svc.run(tempDir.toString(), command, null, 10, null);
        assertEquals(0, result.exitCode(), result.output());
        assertTrue(result.output().contains("hello"), result.output());
        assertTrue(result.output().contains("world"), result.output());
        assertFalse(result.timedOut());
    }

    @Test
    void 子进程环境保留完整系统PATH() throws Exception {
        set("javaHomeRaw", tempDir.toString());
        String originalPath = System.getenv("PATH");
        CommandService.CommandResult result = svc.run(tempDir.toString(),
                windows() ? "echo %PATH%" : "echo $PATH", null, 10, null);
        assertEquals(0, result.exitCode(), result.output());
        assertTrue(result.output().contains(tempDir.resolve("bin").toString()),
                "JDK bin 应前置进 PATH：" + result.output());
        assertTrue(result.output().contains(originalPath),
                "不能覆盖丢失原系统 PATH（否则 python/node/git 等命令找不到）");
    }

    @Test
    void 子进程注入PythonUTF8环境() {
        String command = windows()
                ? "echo %PYTHONUTF8% %PYTHONIOENCODING%"
                : "echo $PYTHONUTF8 $PYTHONIOENCODING";
        CommandService.CommandResult result = svc.run(tempDir.toString(), command, null, 10, null);
        assertEquals(0, result.exitCode(), result.output());
        assertTrue(result.output().contains("1"), "应注入 PYTHONUTF8=1：" + result.output());
        assertTrue(result.output().toLowerCase(Locale.ROOT).contains("utf-8"),
                "应注入 PYTHONIOENCODING=utf-8：" + result.output());
    }

    @Test
    void 引号内分号在shell模式下不被误判() {
        assertDoesNotThrow(() -> svc.validate(tempDir.toString(), "echo \"a;b\"", null));
    }

    @Test
    void 内联python通过策略预检() {
        // restricted 模式会以 eval 参数拒绝；shell 模式交给策略与审批
        assertDoesNotThrow(() -> svc.validate(tempDir.toString(), "python -c \"print('hi')\"", null));
    }

    @Test
    void 内置拒绝列表仍然优先() {
        BusinessException ex = assertThrows(BusinessException.class,
                () -> svc.validate(tempDir.toString(), "git push --force origin main", null));
        assertTrue(ex.getMessage().contains("git push --force"), ex.getMessage());
    }

    @Test
    void 未命中允许列表时通过预检进入审批() {
        assertDoesNotThrow(() -> svc.validate(tempDir.toString(), "npm test", null));
    }

    @Test
    void 用户拒绝规则在预检阶段硬拒绝() throws Exception {
        set("shellDenyRaw", "npm publish");
        BusinessException ex = assertThrows(BusinessException.class,
                () -> svc.validate(tempDir.toString(), "npm publish --tag next", null));
        assertTrue(ex.getMessage().contains("npm publish"), ex.getMessage());
    }

    @Test
    void 允许列表内命令仍正常执行() {
        CommandService.CommandResult result = svc.run(tempDir.toString(),
                windows() ? "echo hello" : "echo hello", null, 10, null);
        assertEquals(0, result.exitCode(), result.output());
        assertTrue(result.output().contains("hello"), result.output());
    }

    @Test
    void 输出超限时截断() throws Exception {
        set("maxOutputBytes", 10);
        CommandService.CommandResult result = svc.run(tempDir.toString(),
                "echo 12345678901234567890", null, 10, null);
        assertTrue(result.truncated());
        assertTrue(result.output().length() <= 10, result.output());
    }

    @Test
    void 超时终止shell命令() {
        String command = windows() ? "ping -n 5 127.0.0.1" : "sleep 3";
        CommandService.CommandResult result = svc.run(tempDir.toString(), command, null, 1, null);
        assertTrue(result.timedOut());
        assertNotEquals(0, result.exitCode());
    }

    @Test
    void restricted模式不受shell开关影响() throws Exception {
        set("commandMode", "restricted");
        BusinessException ex = assertThrows(BusinessException.class,
                () -> svc.validate(tempDir.toString(), "npm test; npm run build", null));
        assertTrue(ex.getMessage().contains("拆成多次"), ex.getMessage());
    }
}
