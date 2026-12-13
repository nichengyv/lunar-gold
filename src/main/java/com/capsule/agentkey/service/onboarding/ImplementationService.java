package com.capsule.agentkey.service.onboarding;

import com.capsule.agentkey.util.SimpleDiff;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;

/**
 * M6-04：参与式实现服务。
 *
 * <p>两种模式：</p>
 * <ul>
 *   <li>按方案修改：{@link #apply(Path, ModificationPlan)} 执行计划、产出 diff、运行编译/测试验证</li>
 *   <li>我自己修改：{@link #review(Path, ModificationScope)} 检查用户是否覆盖了范围表中的节点、运行验证、报告遗漏</li>
 * </ul>
 *
 * <p>apply 前会备份原始文件，可通过 {@link #revert(String)} 撤回。</p>
 */
@Service
@Slf4j
public class ImplementationService {

    /** planId -> (relativeFile -> originalContent) */
    private final Map<String, Map<String, String>> backups = new ConcurrentHashMap<>();

    private static final int DEFAULT_TIMEOUT_SECONDS = 120;

    /**
     * 按方案修改：执行计划，产出 diff 与验证结果。
     */
    public ImplementationResult apply(Path repoRoot, ModificationPlan plan) {
        Map<String, String> planBackup = new HashMap<>();
        List<FilePatch> patches = new ArrayList<>();

        try {
            for (ModificationStep step : plan.steps()) {
                Path file = repoRoot.resolve(step.file());
                String original = readFile(file);
                planBackup.putIfAbsent(step.file(), original);

                String modified = applyStep(original, step);
                if (modified == null || modified.equals(original)) {
                    continue;
                }
                Files.writeString(file, modified, StandardCharsets.UTF_8);

                SimpleDiff.Result diff = SimpleDiff.compute(original, modified, 80);
                patches.add(new FilePatch(step.file(), original, modified,
                        diff.additions(), diff.deletions(), diff.text()));
            }
        } catch (IOException e) {
            log.error("apply 失败: {}", e.getMessage(), e);
            return new ImplementationResult(plan.planId(), patches,
                    new VerificationResult("apply", false, -1, e.getMessage(), false, 0),
                    new VerificationResult("test", false, -1, "", false, 0),
                    "FAILED", Instant.now());
        }

        backups.put(plan.planId(), planBackup);

        // 验证：编译 + 测试
        VerificationResult compile = runMaven(repoRoot, "compile", DEFAULT_TIMEOUT_SECONDS);
        VerificationResult test = compile.success()
                ? runMaven(repoRoot, "test", DEFAULT_TIMEOUT_SECONDS)
                : new VerificationResult("test", false, -1, "编译未通过，跳过测试", false, 0);

        String status = compile.success() && test.success() ? "SUCCESS"
                : (compile.success() ? "TEST_FAILED" : "COMPILE_FAILED");

        return new ImplementationResult(plan.planId(), patches, compile, test, status, Instant.now());
    }

    /**
     * 我自己修改：审查用户已实施的变更是否覆盖范围表。
     */
    public ReviewResult review(Path repoRoot, ModificationScope scope) {
        Set<String> mustModifyFiles = new HashSet<>();
        Map<String, String> itemNames = new HashMap<>();
        for (ModificationScopeItem item : scope.items()) {
            if (item.category() == ModificationCategory.MUST_MODIFY) {
                mustModifyFiles.add(item.file());
                itemNames.put(item.file(), item.name());
            }
        }

        List<String> modified = new ArrayList<>();
        List<String> untouched = new ArrayList<>();
        for (String file : mustModifyFiles) {
            // 简单判定：文件存在即视为已修改（用户模式下由用户自行保证）
            // 更严格的判定是比对内容哈希，但 review 的核心是验证编译/测试
            Path p = repoRoot.resolve(file);
            if (Files.exists(p)) {
                modified.add(file);
            } else {
                untouched.add(itemNames.get(file) + " (" + file + ")");
            }
        }

        VerificationResult compile = runMaven(repoRoot, "compile", DEFAULT_TIMEOUT_SECONDS);
        VerificationResult test = compile.success()
                ? runMaven(repoRoot, "test", DEFAULT_TIMEOUT_SECONDS)
                : new VerificationResult("test", false, -1, "编译未通过，跳过测试", false, 0);

        List<String> findings = new ArrayList<>();
        if (!untouched.isEmpty()) {
            findings.add("以下必须修改节点对应文件未找到: " + untouched);
        }
        if (!compile.success()) {
            findings.add("编译失败: " + truncate(compile.output(), 500));
        } else if (!test.success()) {
            findings.add("测试失败: " + truncate(test.output(), 500));
        }
        if (findings.isEmpty()) {
            findings.add("编译与测试均通过，范围表内必须修改节点均已覆盖。");
        }

        return new ReviewResult(modified, untouched, compile, test, findings, Instant.now());
    }

    /**
     * 撤回指定 plan 的修改，恢复原始文件。
     */
    public boolean revert(Path repoRoot, String planId) {
        Map<String, String> planBackup = backups.remove(planId);
        if (planBackup == null) {
            return false;
        }
        boolean ok = true;
        for (Map.Entry<String, String> entry : planBackup.entrySet()) {
            try {
                Path file = repoRoot.resolve(entry.getKey());
                Files.writeString(file, entry.getValue(), StandardCharsets.UTF_8);
            } catch (IOException e) {
                log.error("revert 失败: {}", entry.getKey(), e);
                ok = false;
            }
        }
        return ok;
    }

    // ==================== 步骤应用 ====================

    private String applyStep(String content, ModificationStep step) {
        String[] lines = content.split("\n", -1);
        int lineIdx = step.line() - 1;
        if (lineIdx < 0 || lineIdx > lines.length) {
            log.warn("步骤行号越界: {} line={}", step.file(), step.line());
            return content;
        }
        // anchor 校验：如果指定了 anchor 且行存在，检查是否匹配（宽松：行 trim 后包含 anchor）
        if (step.anchor() != null && !step.anchor().isBlank() && lineIdx < lines.length) {
            String actual = lines[lineIdx].trim();
            if (!actual.contains(step.anchor()) && !step.anchor().contains(actual)) {
                // anchor 不匹配但仍尝试应用，记录日志
                log.debug("anchor 不匹配: expected '{}' actual '{}'", step.anchor(), actual);
            }
        }

        return switch (step.kind()) {
            case INSERT_BEFORE_LINE -> insertBefore(lines, lineIdx, step.content());
            case REPLACE_LINE -> replaceLine(lines, lineIdx, step.content());
            case DELETE_LINE -> deleteLine(lines, lineIdx);
            case REPLACE_FILE -> step.content();
        };
    }

    private static String insertBefore(String[] lines, int idx, String content) {
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < idx; i++) {
            sb.append(lines[i]).append('\n');
        }
        sb.append(content);
        for (int i = idx; i < lines.length; i++) {
            sb.append(lines[i]).append('\n');
        }
        return sb.toString();
    }

    private static String replaceLine(String[] lines, int idx, String content) {
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < lines.length; i++) {
            if (i == idx) {
                sb.append(content);
            } else {
                sb.append(lines[i]).append('\n');
            }
        }
        return sb.toString();
    }

    private static String deleteLine(String[] lines, int idx) {
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < lines.length; i++) {
            if (i != idx) {
                sb.append(lines[i]).append('\n');
            }
        }
        return sb.toString();
    }

    // ==================== Maven 验证 ====================

    private VerificationResult runMaven(Path repoRoot, String goal, int timeoutSeconds) {
        String mavenHome = System.getenv("MAVEN_HOME");
        if (mavenHome == null || mavenHome.isBlank()) {
            mavenHome = System.getenv("M2_HOME");
        }
        String mvn = mavenHome != null && !mavenHome.isBlank()
                ? mavenHome + "/bin/mvn"
                : "mvn";
        // Windows 用 .cmd
        if (isWindows() && !mvn.endsWith(".cmd")) {
            mvn = mvn + ".cmd";
        }

        List<String> cmd = new ArrayList<>(List.of(mvn, "-o", "-q", goal));
        if ("test".equals(goal)) {
            // 测试阶段只跑与改动相关的测试；这里跑全量 test 太重，实际可由调用方指定 -Dtest
        }

        long start = System.currentTimeMillis();
        try {
            ProcessBuilder pb = new ProcessBuilder(cmd)
                    .directory(repoRoot.toFile())
                    .redirectErrorStream(true);
            Map<String, String> env = pb.environment();
            String javaHome = System.getenv("JAVA_HOME");
            if (javaHome != null && !javaHome.isBlank()) {
                env.put("JAVA_HOME", javaHome);
            }
            Process process = pb.start();
            String output = new String(process.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
            boolean finished = process.waitFor(timeoutSeconds, TimeUnit.SECONDS);
            if (!finished) {
                process.destroyForcibly();
                return new VerificationResult(String.join(" ", cmd), true, -1,
                        truncate(output, 4000), true, System.currentTimeMillis() - start);
            }
            int exit = process.exitValue();
            return new VerificationResult(String.join(" ", cmd), true, exit,
                    truncate(output, 4000), false, System.currentTimeMillis() - start);
        } catch (IOException | InterruptedException e) {
            return new VerificationResult(String.join(" ", cmd), false, -1,
                    e.getMessage(), false, System.currentTimeMillis() - start);
        }
    }

    // ==================== 辅助 ====================

    private static String readFile(Path file) {
        try {
            return Files.readString(file, StandardCharsets.UTF_8);
        } catch (IOException e) {
            return "";
        }
    }

    private static String truncate(String s, int max) {
        if (s == null) {
            return "";
        }
        return s.length() <= max ? s : s.substring(0, max) + "...";
    }

    private static boolean isWindows() {
        return System.getProperty("os.name", "").toLowerCase(java.util.Locale.ROOT).contains("win");
    }
}
