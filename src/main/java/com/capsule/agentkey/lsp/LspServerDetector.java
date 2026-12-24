package com.capsule.agentkey.lsp;

import com.capsule.agentkey.lsp.LspServerCatalog.LspServerSpec;
import com.capsule.agentkey.lsp.LspSettingsStore.ServerOverride;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.TimeUnit;

/**
 * 语言服务器探测与解析。
 *
 * <p>解析优先级：用户自定义命令 → 应用数据目录已安装 → 项目本地标准依赖目录
 * （仅目录内已知包，不读取仓库命令配置）→ PATH 与常见目录。全程不执行仓库
 * 指定的程序，也不在探测阶段启动语言服务器。</p>
 */
@Component
@Slf4j
public class LspServerDetector {

    public enum Status { INSTALLED, DETECTED, MISSING, DISABLED, ERROR }

    /** 设置页展示用的探测结果 */
    public record Detection(LspServerSpec spec, Status status, String source, String path,
                            String version, String error, List<String> command) {
    }

    /** 真正用于启动连接的解析结果 */
    public record ResolvedServer(LspServerSpec spec, List<String> command, String source,
                                 String path, String version) {
    }

    /**
     * Node 运行环境。
     *
     * @param available  是否可用
     * @param node       node 可执行文件
     * @param npmCli     npm-cli.js（优先，便于直接 node 启动，跨平台不受 .cmd 限制）
     * @param npmCommand PATH 上的 npm 可执行文件（没有 npmCli 时的兜底）
     * @param source     configured / bundled / path
     * @param version    node 版本（尽力获取）
     */
    public record NodeRuntime(boolean available, Path node, Path npmCli, Path npmCommand,
                              String source, String version, String error) {
    }

    private final LspProperties properties;
    private final LspSettingsStore settingsStore;

    private volatile NodeRuntime cachedNode;
    private volatile long cachedNodeAt;

    public LspServerDetector(LspProperties properties, LspSettingsStore settingsStore) {
        this.properties = properties;
        this.settingsStore = settingsStore;
    }

    /* ================= 扩展名与目录匹配 ================= */

    /** 找到覆盖该扩展名的目录项（考虑用户覆盖的扩展名与启停状态） */
    public Optional<LspServerSpec> specForExtension(String extension) {
        String ext = LspServerCatalog.normalizeExtension(extension);
        if (ext == null) {
            return Optional.empty();
        }
        // 先看用户显式覆盖的扩展名（允许把内置服务器复用到其他后缀）
        for (LspServerSpec spec : LspServerCatalog.all()) {
            ServerOverride override = settingsStore.getOverride(spec.id());
            if (!override.enabledOrDefault()) {
                continue;
            }
            if (!override.extensionsOrEmpty().isEmpty() && override.extensionsOrEmpty().contains(ext)) {
                return Optional.of(spec);
            }
        }
        for (LspServerSpec spec : LspServerCatalog.all()) {
            if (!settingsStore.isEnabled(spec.id())) {
                continue;
            }
            if (spec.extensions().contains(ext)) {
                return Optional.of(spec);
            }
        }
        return Optional.empty();
    }

    /** 当前是否有任意启用目录项声明支持该扩展名（不做可执行文件探测） */
    public boolean isKnownExtension(String extension) {
        return specForExtension(extension).isPresent();
    }

    /** 运行环境检查命令是否存在 */
    public boolean runtimeAvailable(LspServerSpec spec) {
        String check = spec.runtimeCheck();
        if (check == null || check.isBlank()) {
            return true;
        }
        if ("node".equalsIgnoreCase(check)) {
            return nodeRuntime().available();
        }
        return findExecutable(check, List.of()).isPresent();
    }

    /* ================= 探测（设置页 / 解析共用） ================= */

    public Detection detect(LspServerSpec spec) {
        return detectInternal(spec, null);
    }

    /**
     * 解析该工作区下用于启动服务器的命令；不可用（停用/未安装/探测失败）返回空。
     */
    public Optional<ResolvedServer> resolve(Path workspaceRoot, LspServerSpec spec) {
        Detection detection = detectInternal(spec, workspaceRoot);
        if (detection.status() == Status.INSTALLED || detection.status() == Status.DETECTED) {
            return Optional.of(new ResolvedServer(spec, detection.command(), detection.source(),
                    detection.path(), detection.version()));
        }
        return Optional.empty();
    }

    public Optional<ResolvedServer> resolveForFile(Path workspaceRoot, Path file) {
        if (file == null || file.getFileName() == null) {
            return Optional.empty();
        }
        String ext = LspServerCatalog.extensionOf(file.getFileName().toString());
        return specForExtension(ext).flatMap(spec -> resolve(workspaceRoot, spec));
    }

    private Detection detectInternal(LspServerSpec spec, Path workspaceRoot) {
        ServerOverride override = settingsStore.getOverride(spec.id());
        if (!override.enabledOrDefault()) {
            return new Detection(spec, Status.DISABLED, "disabled", null, null, null, List.of());
        }
        List<String> args = settingsStore.effectiveArgs(spec, override);

        // 1) 用户自定义命令显式覆盖
        String customCommand = override.commandOrEmpty();
        if (!customCommand.isEmpty()) {
            Optional<Path> resolved = resolveCommandPath(customCommand);
            if (resolved.isEmpty()) {
                return new Detection(spec, Status.ERROR, "custom", null, null,
                        "自定义命令不存在或不可执行：" + customCommand, List.of());
            }
            Path command = resolved.get();
            List<String> launch = new ArrayList<>(wrapCommand(command));
            launch.addAll(args);
            return new Detection(spec, Status.DETECTED, "custom", command.toString(), null, null,
                    List.copyOf(launch));
        }

        // 2) 应用数据目录已安装（仅 npm 类）
        if (spec.installSupported()) {
            Path script = settingsStore.installDir(spec.id()).resolve("node_modules").resolve(spec.scriptPath());
            if (Files.isRegularFile(script)) {
                NodeRuntime node = nodeRuntime();
                if (!node.available()) {
                    return new Detection(spec, Status.ERROR, "installed", script.toString(), null,
                            node.error() == null ? "未找到 Node 运行时" : node.error(), List.of());
                }
                List<String> launch = new ArrayList<>();
                launch.add(node.node().toString());
                launch.add(script.toAbsolutePath().normalize().toString());
                launch.addAll(args);
                String version = settingsStore.installedMetadata(spec.id())
                        .map(LspSettingsStore.InstalledMetadata::version)
                        .orElse(spec.version());
                return new Detection(spec, Status.INSTALLED, "installed",
                        script.toAbsolutePath().normalize().toString(), version, null, List.copyOf(launch));
            }
        }

        // 3) 项目本地标准依赖目录（仅工作区查询时检测）
        if (workspaceRoot != null) {
            Optional<Launch> local = resolveProjectLocal(workspaceRoot, spec, args);
            if (local.isPresent()) {
                Launch launch = local.get();
                return new Detection(spec, Status.DETECTED, "project", launch.path(), null, null,
                        launch.command());
            }
        }

        // 4) PATH 与常见目录
        List<String> searchDirs = expandSearchDirs(spec.extraSearchDirs());
        for (String binaryName : spec.binaryNames()) {
            Optional<Path> found = findExecutable(binaryName, searchDirs);
            if (found.isPresent()) {
                Path path = found.get();
                List<String> launch = new ArrayList<>(wrapCommand(path));
                launch.addAll(args);
                return new Detection(spec, Status.DETECTED, "detected", path.toString(), null, null,
                        List.copyOf(launch));
            }
        }

        return new Detection(spec, Status.MISSING, "missing", null, null, null, List.of());
    }

    private Optional<Launch> resolveProjectLocal(Path workspaceRoot, LspServerSpec spec, List<String> args) {
        Path root = workspaceRoot.toAbsolutePath().normalize();
        Path nodeModules = root.resolve("node_modules");
        if (!Files.isDirectory(nodeModules)) {
            return Optional.empty();
        }
        if (spec.installSupported()) {
            Path script = nodeModules.resolve(spec.scriptPath());
            if (!Files.isRegularFile(script)) {
                return Optional.empty();
            }
            NodeRuntime node = nodeRuntime();
            if (!node.available()) {
                return Optional.empty();
            }
            List<String> launch = new ArrayList<>();
            launch.add(node.node().toString());
            launch.add(script.toAbsolutePath().normalize().toString());
            launch.addAll(args);
            return Optional.of(new Launch(List.copyOf(launch), script.toAbsolutePath().normalize().toString()));
        }
        for (String binaryName : spec.binaryNames()) {
            Optional<Path> found = findExecutable(binaryName, List.of(nodeModules.resolve(".bin").toString()));
            if (found.isPresent()) {
                Path path = found.get();
                List<String> launch = new ArrayList<>();
                launch.addAll(wrapCommand(path));
                launch.addAll(args);
                return Optional.of(new Launch(List.copyOf(launch), path.toString()));
            }
        }
        return Optional.empty();
    }

    private record Launch(List<String> command, String path) {
    }

    /** 解析用户输入的命令路径：绝对/相对路径直接检查，裸名走 PATH */
    public Optional<Path> resolveCommandPath(String command) {
        if (command == null || command.isBlank()) {
            return Optional.empty();
        }
        String raw = command.trim();
        if (raw.contains("/") || raw.contains("\\") || Path.of(raw).isAbsolute()) {
            try {
                Path path = Path.of(raw).toAbsolutePath().normalize();
                return Files.isRegularFile(path) ? Optional.of(path) : Optional.empty();
            } catch (Exception e) {
                return Optional.empty();
            }
        }
        return findExecutable(raw, List.of());
    }

    /** 在 PATH 与额外目录中查找可执行文件；Windows 自动补 .exe/.cmd/.bat */
    public Optional<Path> findExecutable(String name, List<String> extraDirs) {
        if (name == null || name.isBlank()) {
            return Optional.empty();
        }
        List<String> names = new ArrayList<>();
        names.add(name);
        if (isWindows()) {
            String lower = name.toLowerCase(Locale.ROOT);
            if (!lower.endsWith(".exe") && !lower.endsWith(".cmd") && !lower.endsWith(".bat")) {
                names.add(name + ".exe");
                names.add(name + ".cmd");
                names.add(name + ".bat");
            }
        }
        List<String> dirs = new ArrayList<>();
        if (extraDirs != null) {
            dirs.addAll(extraDirs);
        }
        String pathEnv = System.getenv("PATH");
        if (pathEnv != null) {
            for (String part : pathEnv.split(java.io.File.pathSeparator)) {
                if (!part.isBlank()) {
                    dirs.add(part.trim());
                }
            }
        }
        for (String dir : dirs) {
            Path base;
            try {
                base = Path.of(dir);
            } catch (Exception e) {
                continue;
            }
            for (String candidate : names) {
                Path file = base.resolve(candidate);
                if (Files.isRegularFile(file)) {
                    return Optional.of(file.toAbsolutePath().normalize());
                }
            }
        }
        return Optional.empty();
    }

    /** Windows 下 .cmd/.bat 需要经 cmd.exe /c 启动 */
    public static List<String> wrapCommand(Path executable) {
        String lower = executable.getFileName().toString().toLowerCase(Locale.ROOT);
        if (isWindows() && (lower.endsWith(".cmd") || lower.endsWith(".bat"))) {
            return List.of("cmd.exe", "/c", executable.toString());
        }
        return List.of(executable.toString());
    }

    public static boolean isWindows() {
        return System.getProperty("os.name", "").toLowerCase(Locale.ROOT).contains("win");
    }

    /* ================= Node 运行时 ================= */

    public NodeRuntime nodeRuntime() {
        long now = System.currentTimeMillis();
        NodeRuntime cached = cachedNode;
        if (cached != null && now - cachedNodeAt < 10_000) {
            return cached;
        }
        NodeRuntime runtime = detectNodeRuntime();
        cachedNode = runtime;
        cachedNodeAt = now;
        return runtime;
    }

    private NodeRuntime detectNodeRuntime() {
        String configured = properties.getNodeExecutable();
        if (configured != null && !configured.isBlank()) {
            Path node = Path.of(configured.trim()).toAbsolutePath().normalize();
            if (Files.isRegularFile(node)) {
                return buildNodeRuntime(node, "configured");
            }
            return new NodeRuntime(false, null, null, null, "configured", null,
                    "配置的 Node 可执行文件不存在：" + configured);
        }
        Path bundledDir = Path.of("build", "node-runtime").toAbsolutePath().normalize();
        Path bundledNode = bundledDir.resolve(isWindows() ? "node.exe" : "node");
        if (Files.isRegularFile(bundledNode)) {
            return buildNodeRuntime(bundledNode, "bundled");
        }
        Optional<Path> onPath = findExecutable("node", List.of());
        if (onPath.isPresent()) {
            return buildNodeRuntime(onPath.get(), "path");
        }
        return new NodeRuntime(false, null, null, null, "none", null,
                "未找到 Node.js 运行时（内置 build/node-runtime 与系统 PATH 均不可用）");
    }

    private NodeRuntime buildNodeRuntime(Path node, String source) {
        Path runtimeDir = node.getParent();
        Path npmCli = null;
        if (runtimeDir != null) {
            Path candidate = runtimeDir.resolve("node_modules").resolve("npm").resolve("bin").resolve("npm-cli.js");
            if (Files.isRegularFile(candidate)) {
                npmCli = candidate;
            }
        }
        Path npmCommand = findExecutable("npm", runtimeDir == null ? List.of() : List.of(runtimeDir.toString()))
                .orElse(null);
        String version = nodeVersion(node);
        return new NodeRuntime(true, node, npmCli, npmCommand, source, version, null);
    }

    private String nodeVersion(Path node) {
        try {
            Process process = new ProcessBuilder(node.toString(), "--version")
                    .redirectErrorStream(true)
                    .start();
            boolean finished = process.waitFor(3, TimeUnit.SECONDS);
            if (!finished) {
                process.destroyForcibly();
                return null;
            }
            String out = new String(process.getInputStream().readAllBytes(), StandardCharsets.UTF_8).trim();
            return out.isEmpty() ? null : out;
        } catch (Exception e) {
            return null;
        }
    }

    /** 扩展 {home}/{gopath}/{cargo} 等目录模板 */
    public static List<String> expandSearchDirs(List<String> templates) {
        if (templates == null || templates.isEmpty()) {
            return List.of();
        }
        String home = System.getProperty("user.home", ".");
        String goPath = System.getenv("GOPATH");
        if (goPath == null || goPath.isBlank()) {
            goPath = Path.of(home, "go").toString();
        }
        String cargoHome = System.getenv("CARGO_HOME");
        if (cargoHome == null || cargoHome.isBlank()) {
            cargoHome = Path.of(home, ".cargo").toString();
        }
        List<String> result = new ArrayList<>();
        for (String template : templates) {
            if (template == null || template.isBlank()) {
                continue;
            }
            String expanded = template
                    .replace("{home}", home)
                    .replace("{gopath}", goPath)
                    .replace("{cargo}", cargoHome);
            for (String part : expanded.split(java.io.File.pathSeparator)) {
                if (!part.isBlank()) {
                    result.add(part.trim());
                }
            }
        }
        return result;
    }

    /** 供设置页展示：当前生效的扩展名列表 */
    public List<String> effectiveExtensions(LspServerSpec spec) {
        return settingsStore.effectiveExtensions(spec, settingsStore.getOverride(spec.id()));
    }

    /** 供设置页展示：当前生效的启动参数 */
    public List<String> effectiveArgs(LspServerSpec spec) {
        return settingsStore.effectiveArgs(spec, settingsStore.getOverride(spec.id()));
    }

    /** 清理运行环境缓存（设置变更/重新探测后调用） */
    public void invalidate() {
        cachedNode = null;
        cachedNodeAt = 0;
    }

    /** 读取安装目录内指定包的 package.json 版本（仅安装校验用） */
    public Optional<String> readInstalledPackageVersion(String serverId, String packageName) {
        Path packageJson = settingsStore.installDir(serverId)
                .resolve("node_modules").resolve(packageName).resolve("package.json");
        if (!Files.isRegularFile(packageJson)) {
            return Optional.empty();
        }
        try {
            Map<?, ?> parsed = new com.fasterxml.jackson.databind.ObjectMapper()
                    .readValue(Files.readString(packageJson, StandardCharsets.UTF_8), Map.class);
            Object version = parsed.get("version");
            return version == null ? Optional.empty() : Optional.of(version.toString());
        } catch (IOException | RuntimeException e) {
            return Optional.empty();
        }
    }
}
