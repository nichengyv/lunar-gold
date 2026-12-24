package com.capsule.agentkey.verify;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.stream.Stream;

/**
 * M2：项目执行环境探测（只读，不执行任何项目内脚本）。
 *
 * <p>探测结果只用于生成白名单内的固定验证命令：
 * <ul>
 *   <li>Python 优先项目虚拟环境解释器（.venv / venv / env），其次 uv / poetry 锁文件，最后系统 python；</li>
 *   <li>Node 按锁文件选择 npm / pnpm / yarn；</li>
 *   <li>识别 mvnw / gradlew 等构建包装器，但自动验证不会执行工作区脚本，只在失败提示中说明。</li>
 * </ul>
 */
public record ProjectEnvironment(
        String pythonCommand,
        String pythonSource,
        String nodePackageManager,
        String nodePackageManagerSource,
        List<String> buildWrappers) {

    private static final List<String> VENV_DIRS = List.of(".venv", "venv", "env");

    public static ProjectEnvironment detect(Path root) {
        return detect(root, isWindows());
    }

    static ProjectEnvironment detect(Path root, boolean windows) {
        if (root == null || !Files.isDirectory(root)) {
            return new ProjectEnvironment("python", "系统 PATH", "npm", "默认", List.of());
        }
        PythonChoice python = detectPython(root, windows);
        NodeManagerChoice node = detectNodeManager(root);
        return new ProjectEnvironment(python.command(), python.source(),
                node.manager(), node.source(), detectWrappers(root));
    }

    /** 面向模型与错误提示的一行环境摘要 */
    public String describe() {
        StringBuilder sb = new StringBuilder();
        sb.append("Python=").append(pythonCommand).append("（").append(pythonSource).append("）");
        sb.append("；Node 包管理器=").append(nodePackageManager)
                .append("（").append(nodePackageManagerSource).append("）");
        if (!buildWrappers.isEmpty()) {
            sb.append("；构建包装器=").append(String.join("、", buildWrappers))
                    .append("（自动验证不执行工作区脚本，仅使用系统白名单程序）");
        }
        return sb.toString();
    }

    public static String describe(Path root) {
        return detect(root).describe();
    }

    private record PythonChoice(String command, String source) {
    }

    private record NodeManagerChoice(String manager, String source) {
    }

    private static PythonChoice detectPython(Path root, boolean windows) {
        for (String dir : VENV_DIRS) {
            Path script = windows
                    ? root.resolve(dir).resolve("Scripts").resolve("python.exe")
                    : root.resolve(dir).resolve("bin").resolve("python");
            if (Files.isRegularFile(script)) {
                String relative = windows
                        ? dir + "\\Scripts\\python.exe"
                        : dir + "/bin/python";
                return new PythonChoice(relative, "项目虚拟环境 " + dir);
            }
        }
        if (Files.isRegularFile(root.resolve("uv.lock"))) {
            return new PythonChoice("uv run python", "uv.lock");
        }
        if (Files.isRegularFile(root.resolve("poetry.lock")) && pyprojectUsesPoetry(root)) {
            return new PythonChoice("poetry run python", "poetry.lock");
        }
        return new PythonChoice("python", "系统 PATH");
    }

    private static boolean pyprojectUsesPoetry(Path root) {
        Path file = root.resolve("pyproject.toml");
        if (!Files.isRegularFile(file)) {
            return false;
        }
        try (var in = Files.newInputStream(file)) {
            String head = new String(in.readNBytes(16 * 1024), StandardCharsets.UTF_8);
            return head.toLowerCase(Locale.ROOT).contains("[tool.poetry]");
        } catch (Exception e) {
            return false;
        }
    }

    private static NodeManagerChoice detectNodeManager(Path root) {
        if (Files.isRegularFile(root.resolve("pnpm-lock.yaml"))) {
            return new NodeManagerChoice("pnpm", "pnpm-lock.yaml");
        }
        if (Files.isRegularFile(root.resolve("yarn.lock"))) {
            return new NodeManagerChoice("yarn", "yarn.lock");
        }
        if (Files.isRegularFile(root.resolve("package-lock.json"))) {
            return new NodeManagerChoice("npm", "package-lock.json");
        }
        if (Files.isRegularFile(root.resolve("npm-shrinkwrap.json"))) {
            return new NodeManagerChoice("npm", "npm-shrinkwrap.json");
        }
        return new NodeManagerChoice("npm", "默认");
    }

    private static List<String> detectWrappers(Path root) {
        List<String> wrappers = new ArrayList<>();
        for (String name : List.of("mvnw.cmd", "mvnw", "gradlew.bat", "gradlew")) {
            if (Files.isRegularFile(root.resolve(name))) {
                wrappers.add(name);
            }
        }
        return List.copyOf(wrappers);
    }

    private static boolean isWindows() {
        return System.getProperty("os.name", "").toLowerCase(Locale.ROOT).contains("win");
    }
}
