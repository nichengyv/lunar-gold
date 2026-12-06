package com.capsule.agentkey.service.sandbox;

import lombok.extern.slf4j.Slf4j;

import java.io.File;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * P2-6：让 AppContainer 内的命令能用上宿主工具链（docs/SANDBOX_PLAN.md §4.2）。
 *
 * <p>AppContainer 的访问检查是「用户 ACL ∩ 包 SID」。JDK / Maven / Node 通常装在
 * 用户目录或独立盘符，只授权了用户 SID，包 SID 读不到，于是 {@code mvn}/{@code java}/
 * {@code node} 在沙箱里直接起不来。这里按「安装目录只读 + 缓存目录可写 + 独立 TEMP」
 * 解析出需要授权的目录，交给启动器用 icacls 授权。</p>
 *
 * <p>只做授权清单，不碰进程启动；解析失败（变量缺失、目录不存在）时跳过对应项，
 * 由命令本身暴露错误，不阻断沙箱启动。</p>
 */
@Slf4j
public final class ToolchainAccess {

    /** 沙箱专用临时目录名：挂在系统临时目录下，单独授权，避免污染用户 %TEMP% 根 */
    static final String TEMP_DIR_NAME = "jinyue-sandbox-temp";

    private ToolchainAccess() {
    }

    /**
     * @param readOnlyDirs 只读授权目录（安装目录、settings.xml 等）
     * @param writableDirs 可写授权目录（Maven 仓库、npm 缓存、沙箱 TEMP）
     * @param environment  覆盖 TEMP/TMP、补齐 JAVA_HOME/MAVEN_HOME/PATH 后的子进程环境
     */
    public record Grants(List<Path> readOnlyDirs, List<Path> writableDirs, Map<String, String> environment) {
    }

    /**
     * 解析工具链授权清单。
     *
     * @param baseEnvironment 已净化的子进程环境（{@code CommandService#hostEnvironment()}）
     * @param javaHomeRaw     {@code workspace.command.java-home}
     * @param mavenHomeRaw    {@code workspace.command.maven-home}
     * @param extraPathRaw    {@code workspace.command.extra-path}
     */
    public static Grants resolve(Map<String, String> baseEnvironment,
                                 String javaHomeRaw, String mavenHomeRaw, String extraPathRaw) {
        Map<String, String> env = new LinkedHashMap<>();
        if (baseEnvironment != null) {
            env.putAll(baseEnvironment);
        }
        Set<Path> readOnly = new LinkedHashSet<>();
        Set<Path> writable = new LinkedHashSet<>();

        // 1. JDK：JAVA_HOME → 配置项；java.exe 需要读 bin 与 lib
        Path javaHome = firstDirectory(javaHomeRaw, env.get("JAVA_HOME"));
        if (javaHome != null) {
            readOnly.add(javaHome);
            env.put("JAVA_HOME", javaHome.toString());
        }

        // 2. Maven：配置项 → MAVEN_HOME → M2_HOME → PATH 里的 mvn.cmd 反推 home
        String discoveryPath = discoveryPath(env.get("PATH"), extraPathRaw);
        Path mavenHome = firstDirectory(mavenHomeRaw, env.get("MAVEN_HOME"), env.get("M2_HOME"));
        if (mavenHome == null) {
            Path mvn = findOnPath(discoveryPath, "mvn.cmd", "mvn");
            if (mvn != null && mvn.getParent() != null) {
                mavenHome = mvn.getParent().getParent();
            }
        }
        if (mavenHome != null) {
            readOnly.add(mavenHome);
            env.put("MAVEN_HOME", mavenHome.toString());
        }

        // 3. Node / npm：node.exe 所在目录即安装目录；npm 全局包目录单独授权只读
        Path node = findOnPath(discoveryPath, "node.exe", "node");
        if (node != null && node.getParent() != null) {
            readOnly.add(node.getParent());
        }
        Path npmGlobal = joinDirectory(env.get("APPDATA"), "npm");
        if (npmGlobal != null) {
            readOnly.add(npmGlobal);
        }

        // 4. Maven 用户配置：只授 settings 文件本身，避免把整个 ~/.m2 暴露给沙箱
        Path userHome = firstDirectory(env.get("USERPROFILE"), env.get("HOME"));
        if (userHome != null) {
            addFileIfExists(readOnly, userHome.resolve(".m2").resolve("settings.xml"));
            addFileIfExists(readOnly, userHome.resolve(".m2").resolve("settings-security.xml"));
        }

        // 5. 可写缓存：Maven 本地仓库与 npm 缓存；不存在时建出来，否则构建第一次写就失败
        if (userHome != null) {
            Path repository = userHome.resolve(".m2").resolve("repository");
            if (ensureDirectory(repository)) {
                writable.add(repository);
            }
        }
        Path localAppData = firstDirectory(env.get("LOCALAPPDATA"));
        if (localAppData != null) {
            Path npmCache = localAppData.resolve("npm-cache");
            if (ensureDirectory(npmCache)) {
                writable.add(npmCache);
            }
        }

        // 6. 沙箱 TEMP：给独立子目录授权，避免给 %TEMP% 根加可继承 ACE 污染整个临时目录
        Path temp = Paths.get(System.getProperty("java.io.tmpdir"), TEMP_DIR_NAME)
                .toAbsolutePath().normalize();
        if (ensureDirectory(temp)) {
            writable.add(temp);
            env.put("TEMP", temp.toString());
            env.put("TMP", temp.toString());
        }

        env.put("PATH", finalPath(env.get("PATH"), javaHome, mavenHome, extraPathRaw));
        return new Grants(List.copyOf(readOnly), List.copyOf(writable), env);
    }

    /** 发现阶段用：PATH + 额外目录，配置的 Maven/Node 不在 PATH 里时也能找到 */
    private static String discoveryPath(String path, String extraPathRaw) {
        String base = path == null ? "" : path;
        if (extraPathRaw == null || extraPathRaw.isBlank()) {
            return base;
        }
        return base.isBlank() ? extraPathRaw : base + File.pathSeparator + extraPathRaw;
    }

    /** 子进程 PATH：把 JAVA_HOME/Maven 的 bin 前置，保证 java、mvn 在沙箱里可直接找到 */
    private static String finalPath(String path, Path javaHome, Path mavenHome, String extraPathRaw) {
        List<String> segments = new ArrayList<>();
        if (javaHome != null) {
            segments.add(javaHome.resolve("bin").toString());
        }
        if (mavenHome != null) {
            segments.add(mavenHome.resolve("bin").toString());
        }
        if (extraPathRaw != null && !extraPathRaw.isBlank()) {
            segments.add(extraPathRaw);
        }
        if (path != null && !path.isBlank()) {
            segments.add(path);
        }
        // 不能留下空段：Windows 会把空 PATH 项当成当前目录，等于允许执行工作区里的同名程序
        return String.join(File.pathSeparator, segments);
    }

    /** 依次尝试候选值，返回第一个存在的目录 */
    private static Path firstDirectory(String... candidates) {
        for (String raw : candidates) {
            Path dir = existingDirectory(raw);
            if (dir != null) {
                return dir;
            }
        }
        return null;
    }

    private static Path existingDirectory(String raw) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        try {
            Path path = Paths.get(raw.trim());
            return Files.isDirectory(path) ? path.toAbsolutePath().normalize() : null;
        } catch (Exception e) {
            return null;
        }
    }

    private static Path joinDirectory(String parent, String child) {
        if (parent == null || parent.isBlank()) {
            return null;
        }
        try {
            Path dir = Paths.get(parent, child);
            return Files.isDirectory(dir) ? dir.toAbsolutePath().normalize() : null;
        } catch (Exception e) {
            return null;
        }
    }

    private static void addFileIfExists(Set<Path> target, Path file) {
        if (Files.isRegularFile(file)) {
            target.add(file.toAbsolutePath().normalize());
        }
    }

    /** 在 PATH 目录里查找可执行文件，返回第一个命中的绝对路径 */
    static Path findOnPath(String path, String... names) {
        if (path == null || path.isBlank()) {
            return null;
        }
        for (String entry : path.split(File.pathSeparator)) {
            if (entry.isBlank()) {
                continue;
            }
            for (String name : names) {
                try {
                    Path candidate = Paths.get(entry.trim(), name);
                    if (Files.isRegularFile(candidate)) {
                        return candidate.toAbsolutePath().normalize();
                    }
                } catch (Exception e) {
                    // 非法 PATH 项直接跳过
                }
            }
        }
        return null;
    }

    /** 缓存目录不存在时创建；建不出来就跳过授权（构建会在输出里报错） */
    private static boolean ensureDirectory(Path dir) {
        try {
            Files.createDirectories(dir);
            return true;
        } catch (IOException e) {
            log.warn("P2-6 沙箱: 无法创建授权目录 {}：{}", dir, e.toString());
            return false;
        }
    }
}
