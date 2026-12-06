package com.capsule.agentkey.service.sandbox;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.File;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** P2-6：AppContainer 工具链授权清单解析（docs/SANDBOX_PLAN.md） */
class ToolchainAccessTest {

    @Test
    void 解析安装目录与缓存目录(@TempDir Path root) throws Exception {
        Path javaHome = Files.createDirectories(root.resolve("jdk"));
        Files.createDirectories(javaHome.resolve("bin"));
        Path mavenHome = Files.createDirectories(root.resolve("maven"));
        Files.createFile(Files.createDirectories(mavenHome.resolve("bin")).resolve("mvn.cmd"));
        Path nodeHome = Files.createDirectories(root.resolve("node"));
        Files.createFile(nodeHome.resolve("node.exe"));
        Path userHome = Files.createDirectories(root.resolve("user"));
        Files.createFile(Files.createDirectories(userHome.resolve(".m2")).resolve("settings.xml"));
        Path localAppData = Files.createDirectories(root.resolve("local"));

        Map<String, String> env = new LinkedHashMap<>();
        env.put("PATH", nodeHome + File.pathSeparator + mavenHome.resolve("bin"));
        env.put("USERPROFILE", userHome.toString());
        env.put("LOCALAPPDATA", localAppData.toString());

        ToolchainAccess.Grants grants = ToolchainAccess.resolve(env, javaHome.toString(), null, null);

        assertTrue(grants.readOnlyDirs().contains(normalized(javaHome)), grants.readOnlyDirs().toString());
        assertTrue(grants.readOnlyDirs().contains(normalized(mavenHome)), grants.readOnlyDirs().toString());
        assertTrue(grants.readOnlyDirs().contains(normalized(nodeHome)), grants.readOnlyDirs().toString());
        assertTrue(grants.readOnlyDirs().contains(normalized(userHome.resolve(".m2").resolve("settings.xml"))),
                "Maven 用户配置应只授权文件本身");
        assertFalse(grants.readOnlyDirs().contains(normalized(userHome.resolve(".m2"))),
                "不应把整个 ~/.m2 暴露给沙箱");

        assertTrue(grants.writableDirs().contains(
                normalized(userHome.resolve(".m2").resolve("repository"))), grants.writableDirs().toString());
        assertTrue(grants.writableDirs().contains(
                normalized(localAppData.resolve("npm-cache"))), grants.writableDirs().toString());

        Map<String, String> resolved = grants.environment();
        assertEquals(javaHome.toString(), resolved.get("JAVA_HOME"));
        assertEquals(mavenHome.toString(), resolved.get("MAVEN_HOME"), "MAVEN_HOME 应由 mvn.cmd 位置反推");
        assertTrue(resolved.get("PATH").startsWith(javaHome.resolve("bin") + File.pathSeparator),
                "java 的 bin 应前置到 PATH：" + resolved.get("PATH"));
        assertTrue(Path.of(resolved.get("TEMP")).getFileName().toString()
                .equals(ToolchainAccess.TEMP_DIR_NAME), resolved.get("TEMP"));
        assertEquals(resolved.get("TEMP"), resolved.get("TMP"));
    }

    @Test
    void 目录缺失时跳过而不是报错(@TempDir Path root) {
        ToolchainAccess.Grants grants = ToolchainAccess.resolve(
                Map.of("PATH", "", "USERPROFILE", root.resolve("nobody").toString()),
                root.resolve("no-jdk").toString(), null, null);

        assertTrue(grants.readOnlyDirs().isEmpty(), grants.readOnlyDirs().toString());
        // 系统临时目录始终存在，沙箱 TEMP 可写
        assertTrue(grants.writableDirs().stream()
                .anyMatch(p -> p.getFileName().toString().equals(ToolchainAccess.TEMP_DIR_NAME)));
        assertNull(grants.environment().get("JAVA_HOME"));
    }

    @Test
    void 按PATH顺序查找可执行文件(@TempDir Path root) throws Exception {
        Path first = Files.createDirectories(root.resolve("a"));
        Path second = Files.createDirectories(root.resolve("b"));
        Files.createFile(first.resolve("tool.exe"));
        Files.createFile(second.resolve("tool.exe"));

        Path found = ToolchainAccess.findOnPath(
                first + File.pathSeparator + second, "tool.exe");

        assertEquals(normalized(first.resolve("tool.exe")), found);
        assertNull(ToolchainAccess.findOnPath(first.toString(), "missing.exe"));
        assertNull(ToolchainAccess.findOnPath("", "tool.exe"));
    }

    @Test
    void 额外目录参与查找(@TempDir Path root) throws Exception {
        Path extra = Files.createDirectories(root.resolve("extra"));
        Files.createFile(extra.resolve("node.exe"));

        ToolchainAccess.Grants grants = ToolchainAccess.resolve(
                Map.of("PATH", ""), null, null, extra.toString());

        assertEquals(List.of(normalized(extra)), grants.readOnlyDirs());
    }

    private static Path normalized(Path path) {
        return path.toAbsolutePath().normalize();
    }
}
