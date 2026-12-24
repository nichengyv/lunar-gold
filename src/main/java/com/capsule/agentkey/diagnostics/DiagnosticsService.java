package com.capsule.agentkey.diagnostics;

import com.capsule.agentkey.config.AgentDiagnosticsProperties;
import com.capsule.agentkey.tool.FileChange;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

/**
 * P5-05：变更文件诊断编排。
 *
 * <p>负责选择 provider、过滤本批变更文件、限量截断与降级。任何异常都在这里吸收，
 * 保证诊断永远不会让工具调用失败或中断 ReAct。</p>
 *
 * <p>M1 起默认 provider 为 {@code auto}：优先对存在可用语言服务器的文件走 LSP
 * （复用常驻连接），LSP 不可用/启动失败/超时时 Java 文件回退进程内 javac，
 * 其余语言显式标记为诊断不可用，不把“没有诊断”伪装成编译通过。</p>
 */
@Service
@Slf4j
public class DiagnosticsService {

    private static final Pattern WHITESPACE = Pattern.compile("\\s+");

    private final AgentDiagnosticsProperties properties;
    private final Map<String, DiagnosticsProvider> providers;

    public DiagnosticsService(AgentDiagnosticsProperties properties, List<DiagnosticsProvider> providers) {
        this.properties = properties;
        this.providers = providers.stream()
                .collect(Collectors.toMap(DiagnosticsProvider::name, p -> p, (a, b) -> a, LinkedHashMap::new));
    }

    public boolean enabled() {
        return properties.isEnabled() && !"none".equalsIgnoreCase(resolveProviderName());
    }

    public String resolveProviderName() {
        String configured = properties.getProvider();
        if (configured == null || configured.isBlank()) {
            return "auto";
        }
        String name = configured.trim().toLowerCase();
        if ("auto".equals(name) || "none".equals(name)) {
            return name;
        }
        if (!providers.containsKey(name)) {
            log.warn("未知的诊断 provider [{}]，回落 javac", configured);
            return "javac";
        }
        return name;
    }

    /**
     * 采集本批变更文件的诊断。工作区为空、开关关闭、无受支持文件或 provider 不可用时
     * 返回 available=false 的空结果，不抛异常。
     */
    public DiagnosticsResult collect(Path workspaceRoot, List<FileChange> changes) {
        String providerName = resolveProviderName();
        if (!properties.isEnabled() || "none".equals(providerName)
                || workspaceRoot == null || changes == null || changes.isEmpty()) {
            return new DiagnosticsResult(providerName, false, 0, List.of(), 0, false);
        }
        Path root = workspaceRoot.toAbsolutePath().normalize();
        if ("auto".equals(providerName)) {
            return collectAuto(root, changes);
        }
        DiagnosticsProvider provider = providers.get(providerName);
        if (provider == null) {
            return new DiagnosticsResult(providerName, false, 0, List.of(), 0, false);
        }

        List<Path> files = selectFiles(root, provider, changes);
        if (files.isEmpty()) {
            return new DiagnosticsResult(providerName, false, 0, List.of(), 0, false);
        }

        try {
            DiagnosticsProvider.ProviderResult result =
                    provider.diagnose(root, files, Math.max(500, properties.getTimeoutMs()));
            if (result == null || !result.available()) {
                return new DiagnosticsResult(providerName, false, files.size(), List.of(), 0, false);
            }
            return limit(providerName, files.size(), result.diagnostics());
        } catch (Exception e) {
            log.warn("诊断采集失败，降级为不可用: provider={}, error={}", providerName, e.getMessage());
            return new DiagnosticsResult(providerName, false, files.size(), List.of(), 0, false);
        }
    }

    /** auto：LSP 优先；LSP 不可用时 Java 回退 javac；都不是则显式不可用 */
    private DiagnosticsResult collectAuto(Path root, List<FileChange> changes) {
        DiagnosticsProvider lsp = providers.get("lsp");
        DiagnosticsProvider javac = providers.get("javac");
        List<Path> allFiles = selectAllFiles(root, changes);
        if (allFiles.isEmpty()) {
            return new DiagnosticsResult("auto", false, 0, List.of(), 0, false);
        }
        int attemptedFiles = 0;
        for (Path file : allFiles) {
            boolean lspHandles = lsp != null && lsp.canHandle(root, file);
            boolean javacHandles = javac != null && javac.supports(file);
            if (lspHandles || javacHandles) {
                attemptedFiles++;
            }
        }
        if (attemptedFiles == 0) {
            return new DiagnosticsResult("auto", false, 0, List.of(), 0, false);
        }

        List<Path> lspFiles = new ArrayList<>();
        List<Path> javacFiles = new ArrayList<>();
        for (Path file : allFiles) {
            if (lsp != null && lsp.canHandle(root, file)) {
                lspFiles.add(file);
            } else {
                javacFiles.add(file);
            }
        }

        List<Diagnostic> combined = new ArrayList<>();
        LinkedHashSet<String> usedLabels = new LinkedHashSet<>();
        LinkedHashSet<String> attemptedLabels = new LinkedHashSet<>();
        int analyzed = 0;
        boolean anyAvailable = false;
        long timeout = Math.max(500, properties.getTimeoutMs());

        if (!lspFiles.isEmpty()) {
            attemptedLabels.add("lsp");
            try {
                DiagnosticsProvider.ProviderResult result = lsp.diagnose(root, lspFiles, timeout);
                if (result != null && result.available()) {
                    anyAvailable = true;
                    analyzed += lspFiles.size();
                    usedLabels.add("lsp");
                    combined.addAll(result.diagnostics());
                } else {
                    // LSP 启动失败/超时/不可用：Java 文件回退 javac，其余保持未分析
                    fallbackJavaFiles(lspFiles, javac, javacFiles);
                }
            } catch (Exception e) {
                log.warn("LSP 诊断失败，降级为 javac（Java 文件）: {}", e.getMessage());
                fallbackJavaFiles(lspFiles, javac, javacFiles);
            }
        }

        List<Path> javacTargets = javac == null ? List.of()
                : javacFiles.stream().filter(javac::supports).distinct().toList();
        if (!javacTargets.isEmpty()) {
            attemptedLabels.add("javac");
            try {
                DiagnosticsProvider.ProviderResult result = javac.diagnose(root, javacTargets, timeout);
                if (result != null && result.available()) {
                    anyAvailable = true;
                    analyzed += javacTargets.size();
                    usedLabels.add("javac");
                    combined.addAll(result.diagnostics());
                }
            } catch (Exception e) {
                log.warn("javac 诊断失败，降级为不可用: {}", e.getMessage());
            }
        }

        if (!anyAvailable) {
            String label = attemptedLabels.isEmpty() ? "auto" : String.join("+", attemptedLabels);
            return new DiagnosticsResult(label, false, attemptedFiles, List.of(), 0, false);
        }
        String label = usedLabels.isEmpty() ? "auto" : String.join("+", usedLabels);
        return limit(label, analyzed, combined);
    }

    private static void fallbackJavaFiles(List<Path> lspFiles, DiagnosticsProvider javac,
                                          List<Path> javacFiles) {
        if (javac == null) {
            return;
        }
        for (Path file : lspFiles) {
            if (javac.supports(file)) {
                javacFiles.add(file);
            }
        }
    }

    /** 文件版本用于把诊断与具体内容关联：mtime + size 足够区分本轮改动 */
    public String fileVersion(Path file) {
        try {
            return Files.getLastModifiedTime(file).toMillis() + ":" + Files.size(file);
        } catch (Exception e) {
            return "";
        }
    }

    /** 诊断指纹：与路径、行号、严重级和归一化消息相关；排序保证同一批诊断顺序无关 */
    public static String fingerprint(List<Diagnostic> diagnostics) {
        if (diagnostics == null || diagnostics.isEmpty()) {
            return "";
        }
        return diagnostics.stream()
                .map(d -> d.file() + "|" + d.line() + "|" + d.severity() + "|"
                        + WHITESPACE.matcher(d.message() == null ? "" : d.message().trim()).replaceAll(" "))
                .sorted()
                .collect(Collectors.joining("\n"));
    }

    private List<Path> selectAllFiles(Path root, List<FileChange> changes) {
        LinkedHashSet<Path> paths = new LinkedHashSet<>();
        int maxFiles = Math.max(1, properties.getMaxFiles());
        for (FileChange change : changes) {
            if (change == null || change.path() == null || change.path().isBlank()) {
                continue;
            }
            if ("delete".equalsIgnoreCase(change.action())) {
                continue;
            }
            try {
                Path file = root.resolve(change.path()).normalize();
                if (!file.startsWith(root) || !Files.isRegularFile(file)) {
                    continue;
                }
                paths.add(file);
                if (paths.size() >= maxFiles) {
                    break;
                }
            } catch (Exception e) {
                log.debug("跳过无法解析的变更路径: {}", change.path());
            }
        }
        return new ArrayList<>(paths);
    }

    private List<Path> selectFiles(Path root, DiagnosticsProvider provider, List<FileChange> changes) {
        LinkedHashSet<Path> paths = new LinkedHashSet<>();
        int maxFiles = Math.max(1, properties.getMaxFiles());
        for (FileChange change : changes) {
            if (change == null || change.path() == null || change.path().isBlank()) {
                continue;
            }
            if ("delete".equalsIgnoreCase(change.action())) {
                continue;
            }
            try {
                Path file = root.resolve(change.path()).normalize();
                if (!file.startsWith(root) || !provider.supports(file) || !Files.isRegularFile(file)) {
                    continue;
                }
                paths.add(file);
                if (paths.size() >= maxFiles) {
                    break;
                }
            } catch (Exception e) {
                log.debug("跳过无法解析的变更路径: {}", change.path());
            }
        }
        return new ArrayList<>(paths);
    }

    private DiagnosticsResult limit(String provider, int analyzedFiles, List<Diagnostic> all) {
        List<Diagnostic> source = all == null ? List.of() : all;
        int total = source.size();
        int maxItems = Math.max(1, properties.getMaxItems());
        int maxChars = Math.max(200, properties.getMaxChars());

        List<Diagnostic> kept = new ArrayList<>(source.subList(0, Math.min(total, maxItems)));
        boolean truncated = total > kept.size();

        DiagnosticsResult result = new DiagnosticsResult(provider, true, analyzedFiles, kept, total, truncated);
        while (!kept.isEmpty() && result.formatForPrompt().length() > maxChars) {
            kept.remove(kept.size() - 1);
            truncated = true;
            result = new DiagnosticsResult(provider, true, analyzedFiles, kept, total, truncated);
        }
        return result;
    }
}
