package com.capsule.agentkey.service;

import com.capsule.agentkey.exception.BusinessException;
import com.capsule.agentkey.service.sandbox.ProcessSandbox;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.lang.reflect.Field;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.junit.jupiter.api.Assertions.assertThrows;

/**
 * 批次 B：CommandService 安全加固回归测试。
 * 四个新校验：解释器 eval 拦截 / 禁止相对脚本 / git 危险子命令 / 系统敏感路径。
 */
class CommandServiceTest {

    private CommandService svc;
    private Path tempDir;

    @BeforeEach
    void setup() throws Exception {
        tempDir = Files.createTempDirectory("cmdtest-");
        tempDir.toFile().deleteOnExit();

        // WorkspaceFileService 只有 @Value 字段，默认构造器就能用
        WorkspaceFileService ws = new WorkspaceFileService();
        svc = new CommandService(ws, ProcessSandbox.NONE);

        // 反射把 @Value 字段设好（Spring 外 new 的话字段都是默认值）
        Field f = CommandService.class.getDeclaredField("enabled");
        f.setAccessible(true);
        f.set(svc, true);

        f = CommandService.class.getDeclaredField("allowedRaw");
        f.setAccessible(true);
        f.set(svc, "npm,npx,node,pnpm,yarn,git,mvn,java,python,python3,go,dotnet,cargo,make,cmake,tsc,vite");
    }

    // ======== 校验 3：工作区外绝对路径 ========

    @Test
    void 工作区外的Unix绝对路径参数必须拒绝() {
        // 回归：javac -d /tmp/x 这类参数此前会被放行，在 Windows 上等于写到 C:\tmp
        BusinessException ex = assertThrows(BusinessException.class,
                () -> svc.run(tempDir.toString(), "npm install --prefix /tmp/outside", null,
                        null, new AtomicBoolean()));
        org.junit.jupiter.api.Assertions.assertTrue(ex.getMessage().contains("工作区外的绝对路径"),
                () -> "拒绝信息应指明是工作区外路径且给出相对路径建议，实际：" + ex.getMessage());
    }

    @Test
    void 上跳路径参数必须拒绝() {
        // 与 /tmp 同类的逃逸：-d ../../outside 相对当前工作目录上跳，最终落在工作区外
        BusinessException ex = assertThrows(BusinessException.class,
                () -> svc.run(tempDir.toString(), "npm install --prefix ../../outside", null,
                        null, new AtomicBoolean()));
        org.junit.jupiter.api.Assertions.assertTrue(ex.getMessage().contains("上跳路径"),
                () -> "拒绝信息应指明是上跳路径，实际：" + ex.getMessage());
    }

    @Test
    void 命令工作目录不能越界也不能通过软链接逃逸() throws Exception {
        assertThrows(BusinessException.class,
                () -> svc.validate(tempDir.toString(), "npm test", "../outside"),
                "cwd 通过 .. 跳出工作区必须拒绝");

        Path outside = Files.createTempDirectory("cmd-outside-dir-");
        Path link = tempDir.resolve("outside-link");
        try {
            Files.createSymbolicLink(link, outside);
        } catch (java.io.IOException | UnsupportedOperationException e) {
            org.junit.jupiter.api.Assumptions.assumeTrue(false, "当前系统不允许创建软链接");
        }
        assertThrows(BusinessException.class,
                () -> svc.validate(tempDir.toString(), "npm test", "outside-link"),
                "cwd 通过符号链接指向工作区外必须拒绝");
    }

    // ======== 校验 0：元字符只在引号外生效 ========

    @Test
    void 引号内的分号不再被误判为命令串联() {
        // 回归：python -c "import sys; print(...)" / git commit -m "fix; typo" 曾被当成串联直接拒绝
        org.junit.jupiter.api.Assertions.assertDoesNotThrow(
                () -> svc.validate(tempDir.toString(), "npm run test -- --grep \"a;b\"", null));
    }

    @Test
    void 分号串联多条命令时给出拆分建议() {
        BusinessException ex = assertThrows(BusinessException.class,
                () -> svc.validate(tempDir.toString(), "npm test; npm run build", null));
        org.junit.jupiter.api.Assertions.assertTrue(
                ex.getMessage().contains("拆成多次 run_command"),
                () -> "拒绝信息应指导模型拆成多次调用，实际：" + ex.getMessage());
    }

    @Test
    void 引号内的分号不会绕过eval参数拦截() {
        BusinessException ex = assertThrows(BusinessException.class,
                () -> svc.validate(tempDir.toString(), "python -c \"import sys; print(sys.version)\"", null));
        org.junit.jupiter.api.Assertions.assertTrue(ex.getMessage().contains("eval 参数"),
                () -> "python -c 仍必须拦截，实际：" + ex.getMessage());
    }

    // ======== 校验 1：解释器 eval 参数 ========

    @Test
    void node_eveal参数直接拒绝() {
        assertThrows(BusinessException.class,
                () -> svc.run(tempDir.toString(), "node -e \"require('child_process').execSync('whoami')\"",
                        null, null, new AtomicBoolean()),
                "eval 参数应被拒绝");
    }

    @Test
    void python_eveal参数直接拒绝() {
        assertThrows(BusinessException.class,
                () -> svc.run(tempDir.toString(), "python3 -c \"import os; os.system('whoami')\"",
                        null, null, new AtomicBoolean()));
    }

    @Test
    void ruby_eveal参数直接拒绝() {
        assertThrows(BusinessException.class,
                () -> svc.run(tempDir.toString(), "ruby -e 'system(\"whoami\")'",
                        null, null, new AtomicBoolean()));
    }

    // ======== 校验 2：禁止相对脚本 ========

    @Test
    void 执行工作区相对脚本直接拒绝() {
        // 即使程序本身在白名单里（假设 allowed 里有 bash），相对路径也拒绝
        // 这里 node 执行 ./script.js 绕过不了白名单对 node -e 的拦截
        assertThrows(BusinessException.class,
                () -> svc.run(tempDir.toString(), "./evil.py",
                        null, null, new AtomicBoolean()));
    }

    // ======== 校验 3：git 危险子命令 ========

    @Test
    void git_push_force拒绝() {
        assertThrows(BusinessException.class,
                () -> svc.run(tempDir.toString(), "git push --force origin main",
                        null, null, new AtomicBoolean()));
    }

    @Test
    void git_push_force_with_lease拒绝() {
        assertThrows(BusinessException.class,
                () -> svc.run(tempDir.toString(), "git push --force-with-lease origin main",
                        null, null, new AtomicBoolean()));
    }

    @Test
    void git_reset_hard拒绝() {
        assertThrows(BusinessException.class,
                () -> svc.run(tempDir.toString(), "git reset --hard HEAD~1",
                        null, null, new AtomicBoolean()));
    }

    @Test
    void git_checkout_force拒绝() {
        assertThrows(BusinessException.class,
                () -> svc.run(tempDir.toString(), "git checkout -f main",
                        null, null, new AtomicBoolean()));
    }

    @Test
    void git_clean拒绝() {
        assertThrows(BusinessException.class,
                () -> svc.run(tempDir.toString(), "git clean -fd",
                        null, null, new AtomicBoolean()));
    }

    @Test
    void git_revert拒绝() {
        assertThrows(BusinessException.class,
                () -> svc.run(tempDir.toString(), "git revert HEAD",
                        null, null, new AtomicBoolean()));
    }

    @Test
    void git_am拒绝() {
        assertThrows(BusinessException.class,
                () -> svc.run(tempDir.toString(), "git am patch.mbox",
                        null, null, new AtomicBoolean()));
    }

    // ======== 校验 4：系统敏感路径 ========

    @Test
    void 非允许工具带Windows盘符拒绝() {
        // python 带 C:\ 路径
        assertThrows(BusinessException.class,
                () -> svc.run(tempDir.toString(), "python C:\\Windows\\System32\\notepad.exe",
                        null, null, new AtomicBoolean()));
    }

    @Test
    void 非允许工具带etc路径拒绝() {
        assertThrows(BusinessException.class,
                () -> svc.run(tempDir.toString(), "python /etc/passwd",
                        null, null, new AtomicBoolean()));
    }

    // ======== 合法命令不应被误伤 ========

    @Test
    void 合法git_status不被拦截() {
        // 找不到 git 程序所以会抛"找不到可执行程序"，但不会抛我们的安全异常
        try {
            svc.run(tempDir.toString(), "git status", null, null, new AtomicBoolean());
        } catch (BusinessException e) {
            // 预期的找不到 git 程序（测试环境可能没装 git）
            // 但不应该是 eval / git 危险 / 敏感路径 / 相对脚本 相关的错误
            String msg = e.getMessage();
            assert !msg.contains("eval")
                    && !msg.contains("不允许执行工作区内的相对脚本")
                    && !msg.contains("git") && !msg.contains("不在允许范围内")
                    && !msg.contains("系统敏感路径")
                    : "合法 git status 被安全校验误伤: " + msg;
        }
    }

    @Test
    void 合法git_push不带force不被拦截() {
        try {
            svc.run(tempDir.toString(), "git push origin main", null, null, new AtomicBoolean());
        } catch (BusinessException e) {
            String msg = e.getMessage();
            assert !msg.contains("不在允许范围内")
                    : "合法 git push 不带 --force 被误伤: " + msg;
        }
    }

    @Test
    void 合法python执行本地脚本不被eval拦截() {
        try {
            svc.run(tempDir.toString(), "python main.py", null, null, new AtomicBoolean());
        } catch (BusinessException e) {
            String msg = e.getMessage();
            assert !msg.contains("eval")
                    : "合法 python main.py 被 eval 校验误伤: " + msg;
        }
    }

    @Test
    void 子进程环境只保留白名单变量() throws Exception {
        ProcessBuilder pb = new ProcessBuilder("unused");
        pb.environment().put("JWT_SECRET", "must-not-leak");
        pb.environment().put("DB_PASSWORD", "must-not-leak");
        pb.environment().put("PR01_TEST_PATH", "must-not-leak");
        pb.environment().put("TMPDIR", tempDir.toString());

        java.lang.reflect.Method method = CommandService.class.getDeclaredMethod(
                "sanitizeEnvironment", ProcessBuilder.class);
        method.setAccessible(true);
        method.invoke(svc, pb);

        assert !pb.environment().containsKey("JWT_SECRET");
        assert !pb.environment().containsKey("DB_PASSWORD");
        assert !pb.environment().containsKey("PR01_TEST_PATH");
        assert tempDir.toString().equals(pb.environment().get("TMPDIR"));
    }
}
