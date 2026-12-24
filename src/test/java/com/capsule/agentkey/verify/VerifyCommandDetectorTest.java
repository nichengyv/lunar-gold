package com.capsule.agentkey.verify;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * R7c L5：无 verify.json 时的构建文件探测规则。
 */
class VerifyCommandDetectorTest {

    @TempDir
    Path workspace;

    @Test
    void 空工作区不探测任何命令() {
        assertTrue(VerifyCommandDetector.detect(workspace, 300).isEmpty());
    }

    @Test
    void maven项目优先探测且不执行工作区脚本() throws Exception {
        Files.writeString(workspace.resolve("pom.xml"), "<project/>");

        List<VerifyCommandDetector.Detected> detected = VerifyCommandDetector.detect(workspace, 300);

        assertEquals(1, detected.size());
        assertEquals("pom.xml", detected.get(0).source());
        assertEquals("mvn -B -q -DskipTests compile", detected.get(0).command().command());
        assertFalse(detected.get(0).command().command().startsWith("./"),
                "CommandService 禁止执行工作区相对脚本");
        assertTrue(detected.get(0).command().isRequired());
    }

    @Test
    void gradle与go与cargo与tsc按各自构建文件探测() throws Exception {
        Files.writeString(workspace.resolve("build.gradle.kts"), "");
        assertEquals("gradle -q compileJava",
                VerifyCommandDetector.detect(workspace, 300).get(0).command().command());

        Files.delete(workspace.resolve("build.gradle.kts"));
        Files.writeString(workspace.resolve("go.mod"), "module demo");
        assertEquals("go build ./...",
                VerifyCommandDetector.detect(workspace, 300).get(0).command().command());

        Files.delete(workspace.resolve("go.mod"));
        Files.writeString(workspace.resolve("Cargo.toml"), "[package]");
        assertEquals("cargo check --quiet",
                VerifyCommandDetector.detect(workspace, 300).get(0).command().command());

        Files.delete(workspace.resolve("Cargo.toml"));
        Files.writeString(workspace.resolve("tsconfig.json"), "{}");
        assertEquals("tsc --noEmit",
                VerifyCommandDetector.detect(workspace, 300).get(0).command().command());
    }

    @Test
    void npm脚本按typecheck_build_test优先级选择() throws Exception {
        Files.writeString(workspace.resolve("package.json"), """
                {"scripts":{"test":"vitest run","build":"vite build","typecheck":"vue-tsc --noEmit"}}
                """);
        assertEquals("npm run typecheck",
                VerifyCommandDetector.detect(workspace, 300).get(0).command().command());

        Files.writeString(workspace.resolve("package.json"),
                "{\"scripts\":{\"test\":\"vitest run\",\"build\":\"vite build\"}}");
        assertEquals("npm run build",
                VerifyCommandDetector.detect(workspace, 300).get(0).command().command());

        Files.writeString(workspace.resolve("package.json"), "{\"scripts\":{}}");
        assertTrue(VerifyCommandDetector.detect(workspace, 300).isEmpty());
    }

    @Test
    void packageJson损坏时继续尝试后续规则() throws Exception {
        Files.writeString(workspace.resolve("package.json"), "{ not-json");
        Files.writeString(workspace.resolve("go.mod"), "module demo");

        assertEquals("go build ./...",
                VerifyCommandDetector.detect(workspace, 300).get(0).command().command());
    }

    @Test
    void 探测命令带上自动探测超时() throws Exception {
        Files.writeString(workspace.resolve("pom.xml"), "<project/>");

        assertEquals(300, VerifyCommandDetector.detect(workspace, 300)
                .get(0).command().timeoutSeconds());
        assertTrue(VerifyCommandDetector.detect(workspace, 0).get(0)
                .command().timeoutSeconds() == null, "非法超时应交给服务端默认值");
    }

    @Test
    void 后端与前端同仓库时全部探测且按固定顺序执行() throws Exception {
        Files.writeString(workspace.resolve("pom.xml"), "<project/>");
        Files.writeString(workspace.resolve("package.json"),
                "{\"scripts\":{\"build\":\"vite build\"}}");

        List<VerifyCommandDetector.Detected> detected = VerifyCommandDetector.detect(workspace, 300);

        assertEquals(2, detected.size());
        assertEquals("pom.xml", detected.get(0).source());
        assertEquals("mvn -B -q -DskipTests compile", detected.get(0).command().command());
        assertEquals("package.json", detected.get(1).source());
        assertEquals("npm run build", detected.get(1).command().command());
        assertTrue(detected.stream().allMatch(d -> d.command().isRequired()));
    }

    @Test
    void 探测命令数量受上限约束() throws Exception {
        Files.writeString(workspace.resolve("pom.xml"), "<project/>");
        Files.writeString(workspace.resolve("package.json"),
                "{\"scripts\":{\"build\":\"vite build\"}}");
        Files.writeString(workspace.resolve("go.mod"), "module demo");
        Files.writeString(workspace.resolve("Cargo.toml"), "[package]");
        Files.writeString(workspace.resolve("tsconfig.json"), "{}");

        List<VerifyCommandDetector.Detected> detected = VerifyCommandDetector.detect(workspace, 300);

        assertEquals(VerifyCommandDetector.MAX_COMMANDS, detected.size());
        assertEquals(List.of("pom.xml", "package.json", "go.mod"),
                detected.stream().map(VerifyCommandDetector.Detected::source).toList());
    }

    @Test
    void python_unittest项目探测标准库测试命令() throws Exception {
        Files.createDirectory(workspace.resolve("tests"));
        Files.writeString(workspace.resolve("tests/test_demo.py"), "import unittest\n");

        List<VerifyCommandDetector.Detected> detected = VerifyCommandDetector.detect(workspace, 300);

        assertEquals(1, detected.size());
        assertEquals("tests/", detected.get(0).source());
        assertEquals("python -m unittest discover -v", detected.get(0).command().command());
        assertEquals("python-unittest", detected.get(0).command().name());
        assertTrue(detected.get(0).command().isRequired());
    }

    @Test
    void python根目录test文件也能探测unittest() throws Exception {
        Files.writeString(workspace.resolve("test_pricing.py"), "import unittest\n");

        List<VerifyCommandDetector.Detected> detected = VerifyCommandDetector.detect(workspace, 300);

        assertEquals(1, detected.size());
        assertEquals("test_pricing.py", detected.get(0).source());
        assertEquals("python -m unittest discover -v", detected.get(0).command().command());
    }

    @Test
    void python_pytest标记优先探测pytest() throws Exception {
        Files.createDirectory(workspace.resolve("tests"));
        Files.writeString(workspace.resolve("pytest.ini"), "[pytest]\n");
        assertEquals("python -m pytest -q",
                VerifyCommandDetector.detect(workspace, 300).get(0).command().command());

        Files.delete(workspace.resolve("pytest.ini"));
        Files.writeString(workspace.resolve("pyproject.toml"), "[tool.pytest.ini_options]\ntestpaths = [\"tests\"]\n");
        assertEquals("python -m pytest -q",
                VerifyCommandDetector.detect(workspace, 300).get(0).command().command());

        Files.delete(workspace.resolve("pyproject.toml"));
        Files.writeString(workspace.resolve("tests/conftest.py"), "");
        assertEquals("python -m pytest -q",
                VerifyCommandDetector.detect(workspace, 300).get(0).command().command());
    }

    @Test
    void 只有python业务文件没有测试时不探测() throws Exception {
        Files.writeString(workspace.resolve("app.py"), "print('ok')\n");

        assertTrue(VerifyCommandDetector.detect(workspace, 300).isEmpty());
    }

    @Test
    void gradle两种文件名只执行一次相同命令() throws Exception {
        Files.writeString(workspace.resolve("build.gradle.kts"), "");
        Files.writeString(workspace.resolve("build.gradle"), "");

        List<VerifyCommandDetector.Detected> detected = VerifyCommandDetector.detect(workspace, 300);

        assertEquals(1, detected.size());
        assertEquals("build.gradle.kts", detected.get(0).source());
    }

    // ======== M2：项目环境探测与验证命令泛化 ========

    @Test
    void Python虚拟环境优先使用项目解释器() throws Exception {
        Files.createDirectory(workspace.resolve("tests"));
        Files.writeString(workspace.resolve("tests/test_demo.py"), "import unittest\n");
        Files.createDirectories(workspace.resolve(".venv").resolve("Scripts"));
        Files.writeString(workspace.resolve(".venv").resolve("Scripts").resolve("python.exe"), "");
        Files.createDirectories(workspace.resolve(".venv").resolve("bin"));
        Files.writeString(workspace.resolve(".venv").resolve("bin").resolve("python"), "");

        List<VerifyCommandDetector.Detected> windows = VerifyCommandDetector.detect(workspace, 300, true);
        assertEquals(".venv\\Scripts\\python.exe -m unittest discover -v",
                windows.get(0).command().command());
        assertEquals("项目虚拟环境 .venv", ProjectEnvironment.detect(workspace, true).pythonSource());

        List<VerifyCommandDetector.Detected> posix = VerifyCommandDetector.detect(workspace, 300, false);
        assertEquals(".venv/bin/python -m unittest discover -v",
                posix.get(0).command().command());
    }

    @Test
    void Python虚拟环境按venv到env优先级选择() throws Exception {
        Files.createDirectory(workspace.resolve("tests"));
        Files.createDirectories(workspace.resolve("venv").resolve("Scripts"));
        Files.writeString(workspace.resolve("venv").resolve("Scripts").resolve("python.exe"), "");
        Files.createDirectories(workspace.resolve("env").resolve("Scripts"));
        Files.writeString(workspace.resolve("env").resolve("Scripts").resolve("python.exe"), "");

        List<VerifyCommandDetector.Detected> detected = VerifyCommandDetector.detect(workspace, 300, true);
        assertTrue(detected.get(0).command().command().startsWith("venv\\Scripts\\python.exe "));
        assertTrue(ProjectEnvironment.detect(workspace, true).pythonSource().contains("venv"));

        Files.createDirectories(workspace.resolve(".venv").resolve("Scripts"));
        Files.writeString(workspace.resolve(".venv").resolve("Scripts").resolve("python.exe"), "");
        assertTrue(VerifyCommandDetector.detect(workspace, 300, true).get(0)
                .command().command().startsWith(".venv\\Scripts\\python.exe "));
    }

    @Test
    void Python无虚拟环境时按uv与poetry锁文件选择解释器() throws Exception {
        Files.createDirectory(workspace.resolve("tests"));
        Files.writeString(workspace.resolve("uv.lock"), "version = 1\n");
        assertEquals("uv run python -m unittest discover -v",
                VerifyCommandDetector.detect(workspace, 300, true).get(0).command().command());
        assertEquals("uv.lock", ProjectEnvironment.detect(workspace, true).pythonSource());

        Files.delete(workspace.resolve("uv.lock"));
        Files.writeString(workspace.resolve("poetry.lock"), "");
        Files.writeString(workspace.resolve("pyproject.toml"), "[tool.poetry]\nname = \"demo\"\n");
        assertEquals("poetry run python -m unittest discover -v",
                VerifyCommandDetector.detect(workspace, 300, true).get(0).command().command());

        // 有工具但没有 poetry 配置时退回系统 python
        Files.writeString(workspace.resolve("pyproject.toml"), "[project]\nname = \"demo\"\n");
        assertEquals("python -m unittest discover -v",
                VerifyCommandDetector.detect(workspace, 300, true).get(0).command().command());
    }

    @Test
    void Node按锁文件选择包管理器() throws Exception {
        Files.writeString(workspace.resolve("package.json"),
                "{\"scripts\":{\"typecheck\":\"tsc --noEmit\"}}");

        Files.writeString(workspace.resolve("pnpm-lock.yaml"), "lockfileVersion: 9\n");
        assertEquals("pnpm run typecheck",
                VerifyCommandDetector.detect(workspace, 300).get(0).command().command());
        assertEquals("pnpm", ProjectEnvironment.detect(workspace).nodePackageManager());

        Files.delete(workspace.resolve("pnpm-lock.yaml"));
        Files.writeString(workspace.resolve("yarn.lock"), "");
        assertEquals("yarn run typecheck",
                VerifyCommandDetector.detect(workspace, 300).get(0).command().command());

        Files.delete(workspace.resolve("yarn.lock"));
        Files.writeString(workspace.resolve("package-lock.json"), "{}");
        assertEquals("npm run typecheck",
                VerifyCommandDetector.detect(workspace, 300).get(0).command().command());
    }

    @Test
    void npm项目多步验证先静态检查再测试() throws Exception {
        Files.writeString(workspace.resolve("package.json"), """
                {"scripts":{
                  "typecheck":"vue-tsc --noEmit",
                  "build":"vite build",
                  "test":"vitest run",
                  "deploy":"malicious-script"
                }}
                """);

        List<VerifyCommandDetector.Detected> detected = VerifyCommandDetector.detect(workspace, 300);

        assertEquals(2, detected.size());
        assertEquals(List.of("npm run typecheck", "npm run test"),
                detected.stream().map(d -> d.command().command()).toList());
        assertEquals(List.of("npm-typecheck", "npm-test"),
                detected.stream().map(d -> d.command().name()).toList());
        assertFalse(detected.stream().anyMatch(d -> d.command().command().contains("deploy")),
                "不允许自动执行固定名单之外的脚本");
    }

    @Test
    void npm项目没有typecheck时用build再测试() throws Exception {
        Files.writeString(workspace.resolve("package.json"),
                "{\"scripts\":{\"build\":\"vite build\",\"test\":\"vitest run\"}}");

        List<VerifyCommandDetector.Detected> detected = VerifyCommandDetector.detect(workspace, 300);

        assertEquals(List.of("npm run build", "npm run test"),
                detected.stream().map(d -> d.command().command()).toList());
    }

    @Test
    void requirements依赖中声明pytest时优先pytest() throws Exception {
        Files.createDirectory(workspace.resolve("tests"));
        Files.writeString(workspace.resolve("requirements-dev.txt"), "pytest>=8.0\npytest-asyncio\n");

        assertEquals("python -m pytest -q",
                VerifyCommandDetector.detect(workspace, 300).get(0).command().command());
        assertEquals("python-pytest",
                VerifyCommandDetector.detect(workspace, 300).get(0).command().name());
    }

    @Test
    void 构建包装器被识别但不自动执行工作区脚本() throws Exception {
        Files.writeString(workspace.resolve("pom.xml"), "<project/>");
        Files.writeString(workspace.resolve("mvnw.cmd"), "@echo off\n");

        List<VerifyCommandDetector.Detected> detected = VerifyCommandDetector.detect(workspace, 300);

        assertEquals("mvn -B -q -DskipTests compile", detected.get(0).command().command());
        assertTrue(ProjectEnvironment.detect(workspace).buildWrappers().contains("mvnw.cmd"));
        assertTrue(ProjectEnvironment.describe(workspace).contains("构建包装器=mvnw.cmd"));
    }
}
