package com.capsule.agentkey.service.onboarding;

import com.capsule.agentkey.service.selfknowledge.SelfFactClaim;
import com.capsule.agentkey.service.selfknowledge.extraction.SelfFactExtractor;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.stereotype.Service;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.FileVisitResult;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.SimpleFileVisitor;
import java.nio.file.attribute.BasicFileAttributes;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.stream.Stream;

/**
 * M6-01：陌生仓库体检。
 *
 * <p>只做静态扫描和确定性规则，不执行构建命令。结论分三类：
 * 代码确认、文档/清单确认、需要命令验证。无法确认时进入 unknowns。
 */
@Service
public class RepositoryOnboardingService {

    private static final ObjectMapper MAPPER = new ObjectMapper();

    private final SelfFactExtractor selfFactExtractor;

    public RepositoryOnboardingService(SelfFactExtractor selfFactExtractor) {
        this.selfFactExtractor = selfFactExtractor;
    }

    public RepositoryHealthReport analyze(Path repositoryRoot) {
        Path root = repositoryRoot.toAbsolutePath().normalize();
        Set<String> techStacks = new LinkedHashSet<>();
        Set<String> entryPoints = new LinkedHashSet<>();
        Set<String> buildCommands = new LinkedHashSet<>();
        Set<String> testCommands = new LinkedHashSet<>();
        Set<String> runCommands = new LinkedHashSet<>();
        Set<String> envHints = new LinkedHashSet<>();
        List<OnboardingEvidence> evidence = new ArrayList<>();
        List<String> unknowns = new ArrayList<>();

        if (!Files.isDirectory(root)) {
            return new RepositoryHealthReport(
                    root.toString(), List.of(), List.of(), List.of(), List.of(), List.of(),
                    List.of(), "unknown", List.of(), List.of(), List.of("仓库路径不存在或不是目录"), Instant.now()
            );
        }

        try {
            Files.walkFileTree(root, Set.of(), 3, new SimpleFileVisitor<>() {
                @Override
                public FileVisitResult preVisitDirectory(Path dir, BasicFileAttributes attrs) {
                    if (dir.equals(root)) {
                        return FileVisitResult.CONTINUE;
                    }
                    // 与搜索/索引共用统一忽略规则，不把 node_modules/.venv 里的清单当项目清单
                    if (com.capsule.agentkey.service.WorkspaceIgnoreRules
                            .isHiddenOrIgnoredDirectoryName(dir.getFileName().toString())) {
                        return FileVisitResult.SKIP_SUBTREE;
                    }
                    return FileVisitResult.CONTINUE;
                }

                @Override
                public FileVisitResult visitFile(Path file, BasicFileAttributes attrs) {
                    if (!attrs.isRegularFile()) {
                        return FileVisitResult.CONTINUE;
                    }
                    String relative = root.relativize(file).toString().replace('\\', '/');
                    String name = file.getFileName().toString().toLowerCase(Locale.ROOT);
                    try {
                        if (name.equals("pom.xml")) {
                            inspectMaven(file, relative, techStacks, buildCommands, testCommands, runCommands, entryPoints, evidence);
                        } else if (name.equals("build.gradle") || name.equals("build.gradle.kts")) {
                            inspectGradle(relative, techStacks, buildCommands, testCommands, runCommands, evidence);
                        } else if (name.equals("package.json")) {
                            inspectPackageJson(file, relative, techStacks, buildCommands, testCommands, runCommands, entryPoints, evidence);
                        } else if (name.equals("requirements.txt") || name.equals("pyproject.toml")) {
                            techStacks.add("Python");
                            evidence.add(codeEvidence(relative, "static"));
                        } else if (name.equals("go.mod")) {
                            techStacks.add("Go");
                            evidence.add(codeEvidence(relative, "static"));
                        } else if (name.equals("cargo.toml")) {
                            techStacks.add("Rust");
                            evidence.add(codeEvidence(relative, "static"));
                        } else if (name.endsWith(".sln") || name.endsWith(".csproj")) {
                            techStacks.add(".NET");
                            evidence.add(codeEvidence(relative, "static"));
                        } else if (name.equals(".env.example") || name.equals("application.yml") || name.equals("application.yaml")
                                || name.equals("application.properties") || name.equals("docker-compose.yml") || name.equals("docker-compose.yaml")) {
                            envHints.add(relative);
                            evidence.add(codeEvidence(relative, "static"));
                        }
                    } catch (IOException ex) {
                        unknowns.add("解析清单失败: " + relative);
                    }
                    return FileVisitResult.CONTINUE;
                }

                @Override
                public FileVisitResult visitFileFailed(Path file, IOException exc) {
                    return FileVisitResult.CONTINUE;
                }
            });
        } catch (IOException ex) {
            throw new UncheckedIOException("扫描仓库失败: " + root, ex);
        }

        detectJavaEntryPoints(root, entryPoints, evidence);

        String gitStatus;
        if (Files.isDirectory(root.resolve(".git"))) {
            gitStatus = "git repository detected; run `git status --short --branch` to verify";
            evidence.add(new OnboardingEvidence("repo", ".git", null, "static", 0.9));
        } else {
            gitStatus = "no .git directory detected";
            unknowns.add("未检测到 .git，无法确认版本控制状态");
        }

        List<SelfFactClaim> codeFacts = selfFactExtractor.extract(root).claims();

        if (techStacks.isEmpty()) {
            unknowns.add("未识别到主流技术栈清单，需要人工检查");
        }
        if (runCommands.isEmpty()) {
            unknowns.add("未推断出启动命令，需要人工确认");
        }

        return new RepositoryHealthReport(
                root.toString(),
                List.copyOf(techStacks),
                List.copyOf(entryPoints),
                List.copyOf(buildCommands),
                List.copyOf(testCommands),
                List.copyOf(runCommands),
                List.copyOf(envHints),
                gitStatus,
                codeFacts,
                List.copyOf(evidence),
                List.copyOf(unknowns),
                Instant.now()
        );
    }

    private void inspectMaven(Path file, String relative, Set<String> techStacks, Set<String> buildCommands,
                              Set<String> testCommands, Set<String> runCommands, Set<String> entryPoints,
                              List<OnboardingEvidence> evidence) throws IOException {
        String content = Files.readString(file, StandardCharsets.UTF_8);
        techStacks.add("Java");
        techStacks.add("Maven");
        buildCommands.add("mvn -DskipTests package");
        testCommands.add("mvn test");
        if (content.contains("spring-boot")) {
            techStacks.add("Spring Boot");
            runCommands.add("mvn spring-boot:run");
        }
        evidence.add(codeEvidence(relative, "static"));
    }

    private void inspectGradle(String relative, Set<String> techStacks, Set<String> buildCommands,
                               Set<String> testCommands, Set<String> runCommands, List<OnboardingEvidence> evidence) {
        techStacks.add("Java");
        techStacks.add("Gradle");
        buildCommands.add("./gradlew build");
        testCommands.add("./gradlew test");
        runCommands.add("./gradlew bootRun");
        evidence.add(codeEvidence(relative, "static"));
    }

    private void inspectPackageJson(Path file, String relative, Set<String> techStacks, Set<String> buildCommands,
                                    Set<String> testCommands, Set<String> runCommands, Set<String> entryPoints,
                                    List<OnboardingEvidence> evidence) throws IOException {
        techStacks.add("Node.js");
        try {
            JsonNode root = MAPPER.readTree(file.toFile());
            JsonNode scripts = root.path("scripts");
            addScriptCommand(scripts, "build", buildCommands, relative);
            addScriptCommand(scripts, "test", testCommands, relative);
            addScriptCommand(scripts, "dev", runCommands, relative);
            addScriptCommand(scripts, "start", runCommands, relative);
            String main = root.path("main").asText(null);
            if (main != null && !main.isBlank()) {
                entryPoints.add(relative + "#main=" + main);
            }
        } catch (Exception ignored) {
            // package.json 无法解析时仍保留 Node.js 技术栈，命令进入未知项
        }
        evidence.add(codeEvidence(relative, "static"));
    }

    private void addScriptCommand(JsonNode scripts, String scriptName, Set<String> commands, String relative) {
        JsonNode value = scripts.path(scriptName);
        if (!value.isMissingNode()) {
            commands.add("npm run " + scriptName + "  # " + relative);
        }
    }

    private void detectJavaEntryPoints(Path root, Set<String> entryPoints, List<OnboardingEvidence> evidence) {
        Path javaRoot = root.resolve("src/main/java");
        if (!Files.isDirectory(javaRoot)) {
            return;
        }
        try (Stream<Path> files = Files.walk(javaRoot)) {
            files.filter(Files::isRegularFile)
                    .filter(file -> file.getFileName().toString().endsWith(".java"))
                    .filter(file -> !com.capsule.agentkey.service.WorkspaceIgnoreRules
                            .isUnderHiddenOrIgnoredDirectory(javaRoot, file))
                    .forEach(file -> {
                        try {
                            String content = Files.readString(file, StandardCharsets.UTF_8);
                            if (content.contains("@SpringBootApplication") || content.contains("public static void main")) {
                                String relative = root.relativize(file).toString().replace('\\', '/');
                                entryPoints.add(relative);
                                evidence.add(codeEvidence(relative, "static"));
                            }
                        } catch (IOException ignored) {
                            // 忽略无法读取的 Java 文件
                        }
                    });
        } catch (IOException ignored) {
            // Java 入口扫描失败不影响整体体检
        }
    }

    private static OnboardingEvidence codeEvidence(String relativePath, String verification) {
        return new OnboardingEvidence("file", relativePath, null, verification, 0.9);
    }
}
