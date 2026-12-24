package com.capsule.agentkey.verify;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;

/**
 * R7c L5：没有显式 `.lunargold/verify.json` 时，按工作区构建文件自动探测验证命令。
 *
 * <p>M2 泛化：支持项目环境探测（Python 虚拟环境解释器 / uv / poetry，Node 锁文件选择
 * npm/pnpm/yarn），npm 项目支持多步验证（typecheck/build → test），Python 支持
 * pytest 配置与要求文件中的 pytest 依赖识别。
 *
 * <p>约束：
 * <ul>
 *   <li>只产出白名单内的固定命令，命令文本不含任何工作区内容，杜绝注入；</li>
 *   <li>只探测工作区根目录，不递归、不读脚本内容，避免把恶意文件当验证命令；</li>
 *   <li>按固定优先级收集全部可识别构建文件，最多 {@value #MAX_COMMANDS} 条，保证验证耗时有界；</li>
 *   <li>同一命令文本只执行一次（例如 build.gradle.kts 与 build.gradle 并存）；</li>
 *   <li>不使用 {@code ./mvnw} 这类工作区相对脚本（CommandService 明确禁止执行工作区内脚本）；
 *       仅允许已经探测确认存在的项目虚拟环境 Python 解释器。</li>
 * </ul>
 */
final class VerifyCommandDetector {

    /** 单次自动验证最多执行的命令数；覆盖常见「后端 + 前端」同仓库结构 */
    static final int MAX_COMMANDS = 3;

    /** package.json 中允许自动执行的固定脚本名（不会读取并执行任意脚本名） */
    private static final List<String> NPM_TEST_SCRIPTS = List.of("typecheck", "build", "test");

    /** 探测结果：来源文件 + 单条待执行命令 */
    record Detected(String source, VerifyConfig.VerifyCommand command) {
    }

    private VerifyCommandDetector() {
    }

    /**
     * 探测验证命令；没有可识别的构建文件时返回空列表。
     *
     * @param root           工作区根目录（已规范化）
     * @param timeoutSeconds 自动探测命令的超时秒数
     */
    static List<Detected> detect(Path root, int timeoutSeconds) {
        return detect(root, timeoutSeconds, isWindows());
    }

    static List<Detected> detect(Path root, int timeoutSeconds, boolean windows) {
        if (root == null || !Files.isDirectory(root)) {
            return List.of();
        }
        Integer timeout = timeoutSeconds > 0 ? timeoutSeconds : null;
        Map<String, Detected> detected = new LinkedHashMap<>();
        ProjectEnvironment env = root == null ? null : ProjectEnvironment.detect(root, windows);

        addIfPresent(detected, root, "pom.xml", "mvn-compile",
                "mvn -B -q -DskipTests compile", timeout);
        addIfPresent(detected, root, "build.gradle.kts", "gradle-compileJava",
                "gradle -q compileJava", timeout);
        addIfPresent(detected, root, "build.gradle", "gradle-compileJava",
                "gradle -q compileJava", timeout);
        for (Detected npm : detectNpm(root, timeout, env.nodePackageManager())) {
            detected.putIfAbsent(npm.command().command(), npm);
        }
        addIfPresent(detected, root, "go.mod", "go-build", "go build ./...", timeout);
        addIfPresent(detected, root, "Cargo.toml", "cargo-check", "cargo check --quiet", timeout);
        addIfPresent(detected, root, "tsconfig.json", "tsc-typecheck", "tsc --noEmit", timeout);
        detectPython(root, timeout, env.pythonCommand()).ifPresent(python ->
                detected.putIfAbsent(python.command().command(), python));

        return detected.values().stream().limit(MAX_COMMANDS).toList();
    }

    private static void addIfPresent(Map<String, Detected> detected, Path root, String file,
                                     String name, String command, Integer timeout) {
        if (Files.isRegularFile(root.resolve(file))) {
            Detected value = command(file, name, command, timeout);
            detected.putIfAbsent(value.command().command(), value);
        }
    }

    /**
     * package.json：只有声明了固定脚本名（typecheck/build/test）才探测。
     * M2 多步验证：静态检查（typecheck，缺失时用 build）→ 测试（test），按顺序组成两步。
     * 解析失败按「无 package.json」处理，不影响后续规则。
     */
    private static List<Detected> detectNpm(Path root, Integer timeout, String packageManager) {
        Path file = root.resolve("package.json");
        if (!Files.isRegularFile(file)) {
            return List.of();
        }
        JsonNode scripts;
        try {
            JsonNode json = new ObjectMapper().readTree(file.toFile());
            scripts = json == null ? null : json.get("scripts");
        } catch (Exception e) {
            return List.of();
        }
        if (scripts == null || !scripts.isObject()) {
            return List.of();
        }
        boolean hasTypecheck = hasScript(scripts, "typecheck");
        boolean hasBuild = hasScript(scripts, "build");
        boolean hasTest = hasScript(scripts, "test");
        List<String> steps = new ArrayList<>();
        if (hasTypecheck) {
            steps.add("typecheck");
        } else if (hasBuild) {
            steps.add("build");
        }
        if (hasTest) {
            steps.add("test");
        }
        if (steps.isEmpty()) {
            return List.of();
        }
        String pm = packageManager == null || packageManager.isBlank() ? "npm" : packageManager;
        List<Detected> result = new ArrayList<>();
        for (String script : steps) {
            result.add(command("package.json", pm + "-" + script, pm + " run " + script, timeout));
        }
        return result;
    }

    private static boolean hasScript(JsonNode scripts, String script) {
        if (!NPM_TEST_SCRIPTS.contains(script)) {
            return false;
        }
        JsonNode value = scripts.get(script);
        return value != null && value.isTextual() && !value.asText().isBlank();
    }

    /**
     * Python 项目：根目录存在 tests/ 目录或 test_*.py / *_test.py 时探测测试命令。
     * 有 pytest 配置标记（pytest.ini、conftest.py、pyproject.toml / setup.cfg 中的 pytest 配置，
     * 或 requirements*.txt 中的 pytest 依赖）优先 pytest，否则使用标准库 unittest。
     * 解释器取项目环境探测结果（项目 venv → uv/poetry → 系统 python）。
     */
    private static Optional<Detected> detectPython(Path root, Integer timeout, String pythonCommand) {
        String testSource = pythonTestSource(root);
        if (testSource == null) {
            return Optional.empty();
        }
        String prefix = pythonCommand == null || pythonCommand.isBlank() ? "python" : pythonCommand;
        if (hasPytestMarker(root)) {
            return Optional.of(command("pytest", "python-pytest",
                    prefix + " -m pytest -q", timeout));
        }
        return Optional.of(command(testSource, "python-unittest",
                prefix + " -m unittest discover -v", timeout));
    }

    private static String pythonTestSource(Path root) {
        if (Files.isDirectory(root.resolve("tests"))) {
            return "tests/";
        }
        try (var entries = Files.list(root)) {
            return entries
                    .filter(Files::isRegularFile)
                    .map(p -> p.getFileName().toString())
                    .filter(name -> name.endsWith(".py")
                            && (name.startsWith("test_") || name.endsWith("_test.py")))
                    .sorted()
                    .findFirst()
                    .orElse(null);
        } catch (Exception e) {
            return null;
        }
    }

    private static boolean hasPytestMarker(Path root) {
        if (Files.isRegularFile(root.resolve("pytest.ini"))
                || Files.isRegularFile(root.resolve("conftest.py"))
                || Files.isRegularFile(root.resolve("tests").resolve("conftest.py"))) {
            return true;
        }
        for (String configFile : List.of("pyproject.toml", "setup.cfg", "Pipfile")) {
            if (fileContainsPytest(root.resolve(configFile))) {
                return true;
            }
        }
        // 依赖声明：requirements*.txt 中出现 pytest 时优先 pytest
        try (var entries = Files.list(root)) {
            List<Path> requirements = entries
                    .filter(Files::isRegularFile)
                    .filter(p -> {
                        String name = p.getFileName().toString().toLowerCase(Locale.ROOT);
                        return (name.startsWith("requirements") && name.endsWith(".txt"))
                                || name.endsWith("-requirements.txt");
                    })
                    .sorted()
                    .limit(5)
                    .toList();
            for (Path file : requirements) {
                if (fileContainsPytest(file)) {
                    return true;
                }
            }
        } catch (Exception ignored) {
            // 列表读取失败按无 pytest 依赖处理
        }
        return false;
    }

    private static boolean fileContainsPytest(Path file) {
        if (!Files.isRegularFile(file)) {
            return false;
        }
        try (var in = Files.newInputStream(file)) {
            String head = new String(in.readNBytes(16 * 1024), java.nio.charset.StandardCharsets.UTF_8);
            return head.toLowerCase(Locale.ROOT).contains("pytest");
        } catch (Exception ignored) {
            // 读取失败按无 pytest 标记处理
            return false;
        }
    }

    private static Detected command(String source, String name, String command, Integer timeout) {
        return new Detected(source,
                new VerifyConfig.VerifyCommand(name, command, "", timeout, Boolean.TRUE));
    }

    private static boolean isWindows() {
        return System.getProperty("os.name", "").toLowerCase(Locale.ROOT).contains("win");
    }
}
