package com.capsule.agentkey.verify;

import com.capsule.agentkey.config.AgentVerifyProperties;
import com.capsule.agentkey.service.CommandService;
import com.capsule.agentkey.service.WorkspaceFileService;
import com.capsule.agentkey.service.sandbox.ProcessSandbox;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.lang.reflect.Field;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * M2 真实夹具验证：没有 .lunargold/verify.json 的 Python / Node / Java 项目，
 * 通过项目环境探测选择真实命令并得到准确完成状态（含 Python unittest 0 测试保护）。
 *
 * <p>本机缺少对应工具链时按环境跳过，不伪造通过。</p>
 */
class RealFixtureVerifyIntegrationTest {

    @TempDir
    Path tempRoot;

    private static CommandService commandService;

    @BeforeAll
    static void initCommandService() throws Exception {
        commandService = new CommandService(new WorkspaceFileService(), ProcessSandbox.NONE);
        setField(commandService, "enabled", true);
        setField(commandService, "defaultTimeoutSeconds", 60);
        setField(commandService, "maxTimeoutSeconds", 300);
        setField(commandService, "maxOutputBytes", 8192);
        setField(commandService, "allowedRaw",
                "npm,npx,node,pnpm,yarn,poetry,uv,git,mvn,mvnw,java,javac,gradle,gradlew,"
                        + "python,python3,pip,pip3,pytest,go,dotnet,cargo,make,cmake,tsc,vite");
    }

    @Test
    void node项目无验证配置时自动多步验证通过() throws Exception {
        Assumptions.assumeTrue(available("node", "--version"), "需要 node");
        Assumptions.assumeTrue(availableShell("npm", "--version"), "需要 npm");
        Path root = tempRoot.resolve("node-app");
        Files.createDirectories(root);
        Files.writeString(root.resolve("index.js"), """
                function add(a, b) { return a + b; }
                module.exports = { add };
                console.log('index loaded');
                """);
        Files.writeString(root.resolve("demo.test.js"), """
                const test = require('node:test');
                const assert = require('node:assert');
                const { add } = require('./index.js');
                test('add works', () => assert.equal(add(1, 2), 3));
                """);
        Files.writeString(root.resolve("package.json"), """
                {"name":"demo","private":true,"scripts":{
                  "typecheck":"node --check index.js",
                  "test":"node --test"
                }}
                """);

        VerifyResult result = verify(root);

        assertEquals(VerifyResult.Status.PASSED, result.status(), result.formatForPrompt());
        assertEquals(2, result.commands().size(), result.message());
        assertEquals("npm run typecheck", result.commands().get(0).command());
        assertEquals("npm run test", result.commands().get(1).command());
        assertTrue(result.message().contains("自动探测自 package.json"), result.message());
    }

    @Test
    void python项目无验证配置时自动unittest验证通过() throws Exception {
        Assumptions.assumeTrue(available("python", "--version"), "需要 python");
        Path root = tempRoot.resolve("python-app");
        Files.createDirectories(root.resolve("tests"));
        Files.writeString(root.resolve("tests").resolve("__init__.py"), "");
        Files.writeString(root.resolve("calc.py"), """
                def add(a, b):
                    return a + b
                """);
        Files.writeString(root.resolve("tests").resolve("test_calc.py"), """
                import unittest
                from calc import add

                class CalcTest(unittest.TestCase):
                    def test_add(self):
                        self.assertEqual(add(1, 2), 3)
                """);

        VerifyResult result = verify(root);

        assertEquals(VerifyResult.Status.PASSED, result.status(), result.formatForPrompt());
        assertEquals(1, result.commands().size());
        assertEquals("python -m unittest discover -v", result.commands().get(0).command());
        assertTrue(result.message().contains("自动探测自 tests/"), result.message());
    }

    @Test
    void python项目存在真实虚拟环境时优先用项目解释器执行() throws Exception {
        Assumptions.assumeTrue(available("python", "--version"), "需要 python");
        Path root = tempRoot.resolve("python-venv-app");
        Files.createDirectories(root);
        Process venv = new ProcessBuilder("python", "-m", "venv", "--without-pip",
                root.resolve(".venv").toString()).redirectErrorStream(true).start();
        venv.getInputStream().readAllBytes();
        Assumptions.assumeTrue(venv.waitFor(90, TimeUnit.SECONDS) && venv.exitValue() == 0,
                "无法创建 Python 虚拟环境");
        Files.createDirectories(root.resolve("tests"));
        Files.writeString(root.resolve("tests").resolve("__init__.py"), "");
        Files.writeString(root.resolve("calc.py"), "def add(a, b):\n    return a + b\n");
        Files.writeString(root.resolve("tests").resolve("test_calc.py"), """
                import unittest
                from calc import add

                class CalcTest(unittest.TestCase):
                    def test_add(self):
                        self.assertEqual(add(2, 3), 5)
                """);

        VerifyResult result = verify(root);

        assertEquals(VerifyResult.Status.PASSED, result.status(), result.formatForPrompt());
        String command = result.commands().get(0).command();
        assertTrue(command.startsWith(".venv"), "应使用项目虚拟环境解释器：" + command);
        assertTrue(command.endsWith("-m unittest discover -v"), command);
        assertTrue(result.message().contains("自动探测自 tests/"), result.message());
    }

    @Test
    void python项目unittest发现0个测试时真实输出被判失败() throws Exception {
        Assumptions.assumeTrue(available("python", "--version"), "需要 python");
        Path root = tempRoot.resolve("python-empty-tests");
        Files.createDirectories(root.resolve("tests"));
        Files.writeString(root.resolve("tests").resolve("__init__.py"), "");
        Files.writeString(root.resolve("app.py"), "value = 1\n");
        Files.writeString(root.resolve("tests").resolve("test_empty.py"), """
                # 有意不定义任何 TestCase：unittest discover 会输出 Ran 0 tests；
                # Python 3.12+ 此时退出码为 5（NO_TESTS_RUN），旧版本为 0
                VALUE = 1
                """);

        VerifyResult result = verify(root);

        assertEquals(VerifyResult.Status.FAILED, result.status(),
                "0 tests 不能被当成验证通过：" + result.formatForPrompt());
        VerifyResult.CommandOutcome outcome = result.commands().get(0);
        assertTrue(outcome.exitCode() == 0 || outcome.exitCode() == 5,
                "真实 unittest 进程退出码应为 0（旧版）或 5（Python 3.12+ NO_TESTS_RUN），实际 " + outcome.exitCode());
        assertTrue(outcome.failed());
        assertTrue(outcome.issue().contains("0 tests"), outcome.issue());
        assertTrue(result.message().contains("未发现任何测试"), result.message());
        assertFalse(result.failureFingerprint().isBlank());
        String prompt = result.formatForPrompt();
        assertTrue(prompt.contains("不算验证通过"), prompt);
    }

    @Test
    void java项目无验证配置时自动maven编译通过() throws Exception {
        Assumptions.assumeTrue(availableShell("mvn", "-version"), "需要 mvn");
        Path root = tempRoot.resolve("java-app");
        Path src = root.resolve("src/main/java/demo");
        Files.createDirectories(src);
        Files.writeString(src.resolve("App.java"), """
                package demo;

                public class App {
                    public static void main(String[] args) {
                        System.out.println("ok");
                    }
                }
                """);
        Files.writeString(root.resolve("pom.xml"), """
                <project xmlns="http://maven.apache.org/POM/4.0.0">
                  <modelVersion>4.0.0</modelVersion>
                  <groupId>demo</groupId>
                  <artifactId>demo</artifactId>
                  <version>1.0</version>
                  <properties>
                    <maven.compiler.source>17</maven.compiler.source>
                    <maven.compiler.target>17</maven.compiler.target>
                    <project.build.sourceEncoding>UTF-8</project.build.sourceEncoding>
                  </properties>
                  <build>
                    <plugins>
                      <plugin>
                        <groupId>org.apache.maven.plugins</groupId>
                        <artifactId>maven-compiler-plugin</artifactId>
                        <version>3.15.0</version>
                      </plugin>
                    </plugins>
                  </build>
                </project>
                """);

        VerifyResult result = verify(root);

        assertEquals(VerifyResult.Status.PASSED, result.status(), result.formatForPrompt());
        assertEquals("mvn -B -q -DskipTests compile", result.commands().get(0).command());
        assertTrue(result.message().contains("自动探测自 pom.xml"), result.message());
        assertTrue(Files.isDirectory(root.resolve("target/classes/demo")),
                "应真实编译出 target/classes/demo");
    }

    private static VerifyResult verify(Path root) {
        VerifyService service = new VerifyService(new AgentVerifyProperties(), commandService);
        return service.verify(root, 1, new AtomicBoolean(false));
    }

    private static boolean available(String... command) {
        try {
            Process process = new ProcessBuilder(command).redirectErrorStream(true).start();
            process.getInputStream().readAllBytes();
            return process.waitFor(5, TimeUnit.SECONDS) && process.exitValue() == 0;
        } catch (Exception e) {
            return false;
        }
    }

    private static boolean availableShell(String command, String... args) {
        try {
            String full = command + (args.length == 0 ? "" : " " + String.join(" ", args));
            String[] cmd = System.getProperty("os.name", "").toLowerCase().contains("win")
                    ? new String[]{"cmd", "/c", full}
                    : new String[]{"/bin/sh", "-c", full};
            Process process = new ProcessBuilder(cmd).redirectErrorStream(true).start();
            process.getInputStream().readAllBytes();
            return process.waitFor(15, TimeUnit.SECONDS) && process.exitValue() == 0;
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
