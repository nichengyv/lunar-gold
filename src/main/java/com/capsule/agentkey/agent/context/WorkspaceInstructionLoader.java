package com.capsule.agentkey.agent.context;

import lombok.extern.slf4j.Slf4j;

import java.io.BufferedReader;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.stream.Stream;

/**
 * 工作区项目规则的发现与渲染。
 *
 * <p>核心竞争力是「适应用户已有的规则文件」，而不是要求用户按我们的命名建文件。按优先级读取：
 * <ol>
 *   <li>{@code .lunargold/rules/} 下的 md（本应用自有目录，设置页可新建/编辑）；</li>
 *   <li>{@code .cursor/rules/} 下的 {@code .mdc} / {@code .md}（Cursor 规则，支持子目录）；</li>
 *   <li>{@code .cursorrules}（Cursor 旧版单文件）；</li>
 *   <li>{@code AGENTS.md}（Codex / 通用约定）；</li>
 *   <li>{@code CLAUDE.md}（Claude Code）；</li>
 *   <li>{@code .github/copilot-instructions.md}（GitHub Copilot）。</li>
 * </ol>
 * 全部来源按上述顺序拼接注入，内容完全相同的文件只注入一次（常见于 AGENTS.md 与 CLAUDE.md 互为副本）。
 *
 * <p>边界：不递归超出规则目录（.cursor/rules 最多 4 层）、不跟随符号链接、路径必须落在工作区内；
 * 单文件与总量都有字符上限，超长截断并显式标注；任何读取异常都降级为空，不阻断推理。
 */
@Slf4j
public final class WorkspaceInstructionLoader {

    /** 本应用自有规则目录：多份 md，设置页可维护 */
    public static final String PROJECT_DIR = ".lunargold/rules";
    /** Cursor 规则目录：.mdc / .md，允许子目录 */
    public static final String CURSOR_DIR = ".cursor/rules";
    /** 工作区根目录下的单文件来源，按此顺序读取 */
    public static final List<String> ROOT_RULE_FILES = List.of(
            ".cursorrules",
            "AGENTS.md",
            "CLAUDE.md",
            ".github/copilot-instructions.md");

    static final int MAX_FILE_CHARS = 8_000;
    static final int MAX_TOTAL_CHARS = 20_000;
    static final int CURSOR_MAX_DEPTH = 4;

    private static final String HEADER = "【项目规则文件】\n"
            + "以下内容来自工作区已有的规则文件，按 .lunargold/rules → .cursor/rules → .cursorrules → "
            + "AGENTS.md → CLAUDE.md → copilot-instructions 的顺序拼接；低于应用内显式配置的规则，高于通用提示。\n";

    private WorkspaceInstructionLoader() {
    }

    /**
     * 按优先级列出工作区内已存在的规则文件（不读内容）。设置页直接用它渲染文件列表，
     * 这样 Cursor / Copilot / AGENTS.md 等已有规则都能被发现，而不用用户重新建一份。
     */
    public static List<Path> ruleFiles(String workspacePath) {
        Path root = rootOf(workspacePath);
        return root == null ? List.of() : ruleFiles(root);
    }

    /** 规则文件发现：自有目录单层 md → Cursor 目录递归 mdc/md → 根目录单文件 */
    public static List<Path> ruleFiles(Path workspace) {
        Path root = workspace.toAbsolutePath().normalize();
        Set<Path> files = new LinkedHashSet<>(mdFilesIn(root.resolve(PROJECT_DIR), 1));
        files.addAll(mdFilesIn(root.resolve(CURSOR_DIR), CURSOR_MAX_DEPTH));
        for (String name : ROOT_RULE_FILES) {
            Path file = root.resolve(name).normalize();
            if (file.startsWith(root) && Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS)) {
                files.add(file);
            }
        }
        return new ArrayList<>(files);
    }

    /** 工作区相对路径（统一用 /），用于界面展示与注入时的来源标注 */
    public static String relativeName(Path workspace, Path file) {
        Path root = workspace.toAbsolutePath().normalize();
        return root.relativize(file.toAbsolutePath().normalize()).toString().replace('\\', '/');
    }

    /**
     * 读取并渲染全部项目规则；没有可读内容时返回空字符串。
     *
     * @param workspacePath 工作区根目录；null/空白表示当前没有绑定工作区
     */
    public static String load(String workspacePath) {
        Path root = rootOf(workspacePath);
        if (root == null) {
            return "";
        }
        StringBuilder merged = new StringBuilder();
        // 内容级去重：AGENTS.md 与 CLAUDE.md 常常互为副本，重复注入只会浪费上下文
        Set<String> seen = new HashSet<>();
        for (Path file : ruleFiles(root)) {
            String text = readBounded(file, MAX_FILE_CHARS);
            if (text.isBlank() || !seen.add(text)) {
                continue;
            }
            String name = relativeName(root, file);
            merged.append("--- ").append(name).append(" ---\n").append(text).append('\n');
            if (merged.length() >= MAX_TOTAL_CHARS) {
                return HEADER + merged.substring(0, MAX_TOTAL_CHARS)
                        + "\n…（项目规则总量超过 " + MAX_TOTAL_CHARS + " 字符，已截断）\n";
            }
        }
        return merged.isEmpty() ? "" : HEADER + merged;
    }

    /** 目录下指定扩展名的文件，按相对路径排序保证注入顺序稳定 */
    private static List<Path> mdFilesIn(Path dir, int maxDepth) {
        if (!Files.isDirectory(dir, LinkOption.NOFOLLOW_LINKS)) {
            return List.of();
        }
        try (Stream<Path> stream = Files.walk(dir, maxDepth)) {
            return stream
                    .filter(p -> Files.isRegularFile(p, LinkOption.NOFOLLOW_LINKS))
                    .filter(p -> !com.capsule.agentkey.service.WorkspaceIgnoreRules
                            .isUnderIgnoredDirectory(dir, p))
                    .filter(WorkspaceInstructionLoader::isRuleFile)
                    .sorted(Comparator.comparing(p -> p.toString().toLowerCase(Locale.ROOT)))
                    .toList();
        } catch (IOException e) {
            log.warn("规则目录读取失败: dir={}, error={}", dir, e.getMessage());
            return List.of();
        }
    }

    /** Cursor 用 .mdc，其他工具用 .md；两种都认，其余扩展名忽略 */
    private static boolean isRuleFile(Path file) {
        String name = file.getFileName().toString().toLowerCase(Locale.ROOT);
        return name.endsWith(".md") || name.endsWith(".mdc");
    }

    private static Path rootOf(String workspacePath) {
        if (workspacePath == null || workspacePath.isBlank()) {
            return null;
        }
        try {
            Path root = Path.of(workspacePath).toAbsolutePath().normalize();
            return Files.isDirectory(root) ? root : null;
        } catch (Exception e) {
            return null;
        }
    }

    /** 有界读取，避免超大文件先整体进内存；非法编码返回空 */
    private static String readBounded(Path file, int limit) {
        StringBuilder text = new StringBuilder();
        try (BufferedReader reader = Files.newBufferedReader(file, StandardCharsets.UTF_8)) {
            char[] buffer = new char[4096];
            int read;
            while (text.length() <= limit && (read = reader.read(buffer)) >= 0) {
                text.append(buffer, 0, read);
            }
        } catch (Exception e) {
            log.warn("读取项目规则文件失败，跳过: path={}, error={}", file, e.getMessage());
            return "";
        }
        String content = text.toString();
        if (!content.isEmpty() && content.charAt(0) == '\uFEFF') {
            content = content.substring(1);
        }
        content = content.strip();
        if (content.length() > limit) {
            return content.substring(0, limit) + "\n…（内容过长，已截断）";
        }
        return content;
    }
}
