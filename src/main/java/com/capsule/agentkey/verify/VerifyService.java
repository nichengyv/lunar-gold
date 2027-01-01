package com.capsule.agentkey.verify;

import com.capsule.agentkey.config.AgentVerifyProperties;
import com.capsule.agentkey.exception.BusinessException;
import com.capsule.agentkey.service.CommandService;
import com.fasterxml.jackson.databind.ObjectMapper;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * P5-06：项目验证回路。
 *
 * <p>读取工作区 `.lunargold/verify.json`，按顺序通过 {@link CommandService} 执行命令。
 * 所有异常都转换成 {@link VerifyResult.Status}，不向 ReAct 主循环抛出；只有显式预算耗尽
 * 才由调用方停止。
 */
@Service
@Slf4j
public class VerifyService {

    private final AgentVerifyProperties properties;
    private final CommandService commandService;
    private final ObjectMapper mapper = new ObjectMapper();

    public VerifyService(AgentVerifyProperties properties, CommandService commandService) {
        this.properties = properties;
        this.commandService = commandService;
    }

    /**
     * 执行一次验证。
     *
     * @param workspaceRoot 工作区根目录
     * @param attempt       当前 run 内的第几次验证（从 1 开始）
     * @param cancelled     用户显式停止标记（断流不会置位）
     */
    public VerifyResult verify(Path workspaceRoot, int attempt, AtomicBoolean cancelled) {
        int safeAttempt = Math.max(1, attempt);
        String configPath = properties.getConfigPath();
        if (!properties.isEnabled()) {
            return notConfigured(safeAttempt, 1, configPath, "验证已在服务端关闭");
        }
        if (workspaceRoot == null) {
            return unavailable(safeAttempt, 1, configPath, false, List.of(), "工作区为空，无法执行验证");
        }

        Path root;
        try {
            root = workspaceRoot.toAbsolutePath().normalize();
        } catch (Exception e) {
            return unavailable(safeAttempt, 1, configPath, false, List.of(), "工作区路径无效：" + e.getMessage());
        }

        VerifyConfig config;
        String autoSource = null;
        try {
            config = load(root);
        } catch (Exception e) {
            log.warn("验证配置无法解析: path={}, error={}", configPath, e.getMessage());
            return unavailable(safeAttempt, 1, configPath, false, List.of(),
                    "验证配置无法解析：" + e.getMessage());
        }
        if (config == null) {
            //R7c L5：没有显式配置时按构建文件自动探测，让完成判定仍能走工具验证
            List<VerifyCommandDetector.Detected> detected = properties.isAutoDetect()
                    ? VerifyCommandDetector.detect(root, properties.getAutoDetectTimeoutSeconds())
                    : List.of();
            if (detected.isEmpty()) {
                //R7c L5：连构建文件都没有时，退回纯 Java 源码的有界全量编译
                return verifyJavaSources(root, safeAttempt, configPath, cancelled);
            }
            // 后端 + 前端同仓库等场景按固定顺序逐条验证，避免只覆盖其中一种构建
            // maxRetries=null：继承全局 properties.getMaxRetries()（默认 2），与显式 verify.json 和 verifyJavaSources 一致
            config = new VerifyConfig(Boolean.TRUE, null, detected.stream()
                    .map(VerifyCommandDetector.Detected::command)
                    .toList());
            autoSource = String.join("+", detected.stream()
                    .map(VerifyCommandDetector.Detected::source)
                    .distinct()
                    .toList());
            log.info("验证命令自动探测: workspace={}, source={}, commands={}", root, autoSource,
                    detected.stream().map(d -> d.command().command()).toList());
        }

        int maxAttempts = maxAttempts(config);
        if (!config.isEnabled()) {
            return notConfigured(safeAttempt, maxAttempts, configPath, "验证配置已关闭");
        }
        if (config.commands().isEmpty()) {
            return notConfigured(safeAttempt, maxAttempts, configPath, "验证配置没有命令");
        }
        for (int i = 0; i < config.commands().size(); i++) {
            VerifyConfig.VerifyCommand command = config.commands().get(i);
            if (command.command() == null || command.command().isBlank()) {
                return unavailable(safeAttempt, maxAttempts, configPath, false, List.of(),
                        "第 " + (i + 1) + " 条验证命令为空");
            }
        }

        List<VerifyResult.CommandOutcome> outcomes = new ArrayList<>();
        boolean requiredFailed = false;
        boolean optionalFailed = false;

        for (VerifyConfig.VerifyCommand command : config.commands()) {
            if (cancelled != null && cancelled.get()) {
                return unavailable(safeAttempt, maxAttempts, configPath, true, outcomes, "验证已取消");
            }
            String name = command.name().isBlank() ? firstToken(command.command()) : command.name();
            Integer timeout = command.timeoutSeconds() == null || command.timeoutSeconds() <= 0
                    ? properties.getDefaultTimeoutSeconds() : command.timeoutSeconds();
            try {
                CommandService.CommandResult result = commandService.run(
                        root.toString(), command.command(), command.cwd(), timeout, cancelled);
                String tail = tail(result.output());
                String issue = !result.timedOut()
                        && reportsZeroTests(name, command.command(), result.output())
                        ? "测试命令未发现任何测试（Ran 0 tests），不能视为验证通过" : "";
                outcomes.add(new VerifyResult.CommandOutcome(
                        name, command.command(), command.cwd(), command.isRequired(),
                        result.exitCode(), result.timedOut(), result.durationMs(), false, tail,
                        result.truncated(), issue));
                boolean failed = result.timedOut() || result.exitCode() != 0 || !issue.isEmpty();
                if (failed) {
                    if (command.isRequired()) {
                        requiredFailed = true;
                    } else {
                        optionalFailed = true;
                    }
                }
                log.info("验证命令审计: config={}, name={}, command={}, required={}, exit={}, "
                                + "timedOut={}, cost={}ms",
                        configPath, name, command.command(), command.isRequired(),
                        result.exitCode(), result.timedOut(), result.durationMs());
                if (result.cancelled() || (cancelled != null && cancelled.get())) {
                    return unavailable(safeAttempt, maxAttempts, configPath, true, outcomes, "验证已取消");
                }
            } catch (BusinessException e) {
                // 禁用、白名单、找不到可执行程序、启动失败、目录不存在 → 环境不可用
                log.warn("验证命令无法执行: name={}, command={}, error={}",
                        name, command.command(), e.getMessage());
                return unavailable(safeAttempt, maxAttempts, configPath, true, outcomes,
                        enrichUnavailable(root, e.getMessage()));
            } catch (Exception e) {
                log.warn("验证命令执行异常: name={}, command={}", name, command.command(), e);
                return unavailable(safeAttempt, maxAttempts, configPath, true, outcomes,
                        "验证命令执行异常：" + e.getMessage());
            }
        }

        if (requiredFailed) {
            long failedCount = outcomes.stream()
                    .filter(o -> o.required() && o.failed())
                    .count();
            boolean zeroTests = outcomes.stream().anyMatch(o -> !o.issue().isBlank());
            return new VerifyResult(VerifyResult.Status.FAILED, configPath, true,
                    safeAttempt, maxAttempts, outcomes, fingerprint(outcomes),
                    failedCount + " 条必跑验证命令失败"
                            + (zeroTests ? "（其中测试命令未发现任何测试，按失败处理）" : "")
                            + autoNote(autoSource));
        }

        String message = optionalFailed
                ? "必跑验证命令通过，但存在可选命令失败" + autoNote(autoSource)
                : "验证命令全部通过（" + outcomes.size() + " 条）" + autoNote(autoSource);
        return new VerifyResult(VerifyResult.Status.PASSED, configPath, true,
                safeAttempt, maxAttempts, outcomes, "", message);
    }

    /** 自动探测时在结论里显式标注来源，避免用户误以为是自己配置的命令 */
    private String autoNote(String autoSource) {
        return autoSource == null ? "" : "（自动探测自 " + autoSource + "）";
    }

    /**
     * R7c L5：无显式配置、无构建文件时的纯 Java 源码验证。
     *
     * <p>只有全量、成功、无错误的编译才算通过；混合语言、扫描超限、无 JDK、超时与取消都如实降级，
     * 不截取子集冒充通过。扫描与编译异常在这里吞掉并转为 {@link VerifyResult.Status#UNAVAILABLE}。
     */
    private VerifyResult verifyJavaSources(Path root, int attempt, String configPath,
                                           AtomicBoolean cancelled) {
        // 裸源码兜底也遵守全局重试预算（默认 2 次重试），保证首次编译失败时 agent 仍有修复机会，
        // 同时达到上限后由上层明确停止，不再无限重试
        int maxAttempts = 1 + Math.max(0, Math.min(2, properties.getMaxRetries()));
        if (!properties.isAutoDetect()) {
            return notConfigured(attempt, maxAttempts, configPath, "项目未配置验证命令");
        }
        JavaSourceVerifier.Limits limits = new JavaSourceVerifier.Limits(
                properties.getSourceScanMaxDepth(),
                properties.getSourceScanMaxFiles(),
                properties.getSourceScanMaxBytes());

        JavaSourceVerifier.Scan scan;
        try {
            scan = JavaSourceVerifier.scan(root, limits, cancelled);
        } catch (Exception e) {
            log.warn("扫描工作区 Java 源码失败: workspace={}, error={}", root, e.getMessage());
            return unavailable(attempt, maxAttempts, configPath, false, List.of(),
                    "扫描工作区 Java 源码失败：" + e.getMessage());
        }
        if (cancelled != null && cancelled.get()) {
            return unavailable(attempt, maxAttempts, configPath, false, List.of(), "验证已取消");
        }
        if (scan.truncated()) {
            return unavailable(attempt, maxAttempts, configPath, false, List.of(),
                    scan.truncationReason() + "，无法保证全量编译；请显式配置 " + configPath);
        }
        if (scan.javaFiles().isEmpty()) {
            String reason = scan.foreignCount() > 0
                    ? "项目未配置验证命令，未发现 Java 源码（检测到其他语言源码），"
                            + "如需验证请显式配置验证配置"
                    : "项目未配置验证命令，也未探测到可识别的构建文件或 Java 源码";
            return notConfigured(attempt, maxAttempts, configPath, reason);
        }
        if (scan.foreignCount() > 0) {
            return unavailable(attempt, maxAttempts, configPath, true, List.of(),
                    "工作区同时存在 Java 与其他语言源码（" + String.join("、", scan.foreignSamples())
                            + "），裸源码编译无法保证全量验证；请显式配置 " + configPath);
        }

        JavaSourceVerifier.Result result = JavaSourceVerifier.compile(root, scan,
                properties.getAutoDetectTimeoutSeconds(), properties.getMaxOutputChars(), cancelled);
        log.info("裸 Java 源码验证: workspace={}, files={}, status={}",
                root, scan.javaFiles().size(), result.status());
        String message = result.message() + autoNote(JavaSourceVerifier.SOURCE);
        String fingerprint = result.status() == VerifyResult.Status.FAILED
                ? fingerprint(result.outcomes()) : "";
        return new VerifyResult(result.status(), configPath, result.configured(),
                attempt, maxAttempts, result.outcomes(), fingerprint, message);
    }

    /**
     * 读取项目验证配置；文件不存在返回 null，格式错误抛出异常由调用方转为 UNAVAILABLE。
     * 包内可见，便于测试直接断言默认值与路径校验。
     */
    VerifyConfig load(Path workspaceRoot) throws IOException {
        Path root = workspaceRoot.toAbsolutePath().normalize();
        Path file = root.resolve(properties.getConfigPath()).normalize();
        if (!file.startsWith(root)) {
            throw new IOException("验证配置路径越界：" + properties.getConfigPath());
        }
        if (!Files.isRegularFile(file)) {
            return null;
        }
        return mapper.readValue(file.toFile(), VerifyConfig.class);
    }

    private int maxAttempts(VerifyConfig config) {
        int global = Math.max(0, Math.min(2, properties.getMaxRetries()));
        return 1 + Math.min(config.maxRetriesValue(), global);
    }

    private VerifyResult notConfigured(int attempt, int maxAttempts, String configPath, String reason) {
        return new VerifyResult(VerifyResult.Status.NOT_CONFIGURED, configPath, false,
                attempt, maxAttempts, List.of(), "",
                reason + "（" + configPath + "）");
    }

    private VerifyResult unavailable(int attempt, int maxAttempts, String configPath,
                                     boolean configured, List<VerifyResult.CommandOutcome> outcomes,
                                     String reason) {
        return new VerifyResult(VerifyResult.Status.UNAVAILABLE, configPath, configured,
                attempt, maxAttempts, outcomes, "", reason);
    }

    /**
     * M2：unittest discover 在没有任何测试时输出 "Ran 0 tests"；
     * Python <= 3.11 退出码为 0，Python 3.12+ 退出码为 5（NO_TESTS_RUN）。
     * 两种情况都不能当成验证通过，需识别为失败并把原因结构化回灌给模型。
     */
    static boolean reportsZeroTests(String name, String command, String output) {
        if (output == null || output.isBlank()) {
            return false;
        }
        String nameLower = name == null ? "" : name.toLowerCase(java.util.Locale.ROOT);
        String cmdLower = command == null ? "" : command.toLowerCase(java.util.Locale.ROOT);
        if (!nameLower.contains("unittest") && !cmdLower.contains("unittest")) {
            return false;
        }
        return java.util.regex.Pattern.compile("(?i)\\bRan 0 tests?\\b").matcher(output).find()
                || output.contains("NO TESTS RAN");
    }

    /** 环境不可用时补充项目环境探测结果与构建包装器说明，帮助模型修复或换命令 */
    private String enrichUnavailable(Path root, String message) {
        String base = message == null ? "" : message;
        if (root == null) {
            return base;
        }
        try {
            ProjectEnvironment env = ProjectEnvironment.detect(root);
            StringBuilder sb = new StringBuilder(base);
            if (base.contains("找不到可执行程序") || base.contains("命令不在白名单内")) {
                sb.append("\n项目环境探测：").append(env.describe());
                if (!env.buildWrappers().isEmpty()) {
                    sb.append("\n检测到构建包装器 ").append(String.join("、", env.buildWrappers()))
                            .append("，但自动验证不执行工作区脚本；请安装对应构建工具，或在配置文件中显式指定验证命令。");
                }
            }
            return sb.toString();
        } catch (Exception e) {
            return base;
        }
    }

    /** 输出尾部：构建错误通常在末尾，保留尾部比头部更有用 */
    private String tail(String output) {
        if (output == null || output.isBlank()) {
            return "";
        }
        int limit = Math.max(200, properties.getMaxOutputChars());
        String normalized = output.replace("\r\n", "\n").replace('\r', '\n');
        return normalized.length() <= limit
                ? normalized
                : normalized.substring(normalized.length() - limit);
    }

    private String firstToken(String command) {
        String trimmed = command == null ? "" : command.trim();
        int space = trimmed.indexOf(' ');
        return space > 0 ? trimmed.substring(0, space) : trimmed;
    }

    /** 同一失败内容产生稳定指纹；只有失败命令参与计算，顺序与命令配置一致 */
    static String fingerprint(List<VerifyResult.CommandOutcome> outcomes) {
        if (outcomes == null || outcomes.isEmpty()) {
            return "";
        }
        StringBuilder sb = new StringBuilder();
        for (VerifyResult.CommandOutcome outcome : outcomes) {
            if (!outcome.failed()) {
                continue;
            }
            sb.append(outcome.name()).append('|')
                    .append(outcome.command()).append('|')
                    .append(outcome.exitCode()).append('|')
                    .append(outcome.timedOut()).append('|')
                    .append(outcome.issue() == null ? "" : outcome.issue()).append('|')
                    .append(outcome.outputTail() == null ? ""
                            : outcome.outputTail().trim().replaceAll("\\s+", " "))
                    .append('\n');
        }
        if (sb.length() == 0) {
            return "";
        }
        return sha256(sb.toString());
    }

    private static String sha256(String value) {
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            byte[] bytes = digest.digest(value.getBytes(StandardCharsets.UTF_8));
            StringBuilder hex = new StringBuilder(bytes.length * 2);
            for (byte b : bytes) {
                hex.append(Character.forDigit((b >> 4) & 0xF, 16));
                hex.append(Character.forDigit(b & 0xF, 16));
            }
            return hex.substring(0, 32);
        } catch (Exception e) {
            return Integer.toHexString(value.hashCode());
        }
    }
}
