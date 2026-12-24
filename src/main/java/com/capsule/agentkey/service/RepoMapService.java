package com.capsule.agentkey.service;

import com.capsule.agentkey.config.AgentRepoMapProperties;
import com.capsule.agentkey.lsp.LspSemanticService;
import com.capsule.agentkey.service.index.CodeIndexService;
import com.capsule.agentkey.service.index.CodeSymbol;
import com.capsule.agentkey.service.index.CodeIndexService.IndexedFile;
import com.capsule.agentkey.service.index.CodeIndexService.ScanOptions;
import com.capsule.agentkey.service.index.CodeIndexService.WorkspaceIndex;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

/**
 * P5-04：把原来的单层目录树升级为 repo map。
 *
 * <p>只负责渲染：目录结构 + 关键符号摘要由 {@link CodeIndexService} 提供，
 * 本类按 {@code agent.repo-map.max-chars} 预算输出，并提示模型在截断后改用
 * {@code list_dir} / {@code search_files}。不建持久索引，也不做语义检索；
 * 目的是减少模型为了解项目结构而反复 list_dir/read_file 的探索成本。</p>
 */
@Service
@Slf4j
public class RepoMapService {

    private static final String TRUNCATED_NOTE =
            "…（repo map 已截断，可用 list_dir / search_files 查看其余文件）";

    private static final String LSP_PARTIAL_FOOTER =
            "（语言服务符号查询超时或失败，部分符号已回退轻量索引）";
    private static final String LSP_MISSING_FOOTER =
            "（未检测到可用语言服务，符号来自轻量索引）";

    private final AgentRepoMapProperties properties;
    private final CodeIndexService codeIndexService;
    private final LspSemanticService lspSemanticService;

    /** 兼容既有测试与离线构造：不启用 LSP */
    public RepoMapService(AgentRepoMapProperties properties, CodeIndexService codeIndexService) {
        this(properties, codeIndexService, null);
    }

    @Autowired
    public RepoMapService(AgentRepoMapProperties properties, CodeIndexService codeIndexService,
                          LspSemanticService lspSemanticService) {
        this.properties = properties;
        this.codeIndexService = codeIndexService;
        this.lspSemanticService = lspSemanticService;
    }

    /**
     * 生成 repo map 文本。
     *
     * @param workspaceRoot 工作区绝对路径；为空、不可读或关闭开关时返回空串
     */
    public String build(String workspaceRoot) {
        return build(workspaceRoot, null);
    }

    /**
     * 生成某个子目录的 repo map；深度从子目录起算，避免深层源码被全量深度上限挡掉。
     *
     * @param subPath 工作区相对子目录；空表示整个工作区
     */
    public String build(String workspaceRoot, String subPath) {
        if (!properties.isEnabled() || workspaceRoot == null || workspaceRoot.isBlank()) {
            return "";
        }
        String prefix = normalizeSubPath(subPath);
        WorkspaceIndex index = codeIndexService.snapshot(workspaceRoot,
                ScanOptions.of(properties.getMaxDepth(), properties.getMaxFiles()), prefix);
        if (index.files().isEmpty()) {
            return "";
        }
        List<String> workspaceRelative = new ArrayList<>(index.files().size());
        for (IndexedFile file : index.files()) {
            workspaceRelative.add(file.path());
        }
        LspSemanticService.RepoMapSymbols lspSymbols = null;
        if (lspSemanticService != null && lspSemanticService.enabled()) {
            lspSymbols = lspSemanticService.repoMapSymbols(Path.of(workspaceRoot), workspaceRelative,
                    lspSemanticService.repoMapMaxFiles(), lspSemanticService.repoMapTimeoutMs(),
                    properties.getMaxSymbolsPerFile());
        }

        List<FileEntry> entries = new ArrayList<>(index.files().size());
        for (IndexedFile file : index.files()) {
            String path = prefix == null ? file.path() : stripPrefix(file.path(), prefix);
            if (path.isEmpty()) {
                continue;
            }
            List<String> symbols = null;
            if (lspSymbols != null) {
                List<String> fromLsp = lspSymbols.symbolsByPath().get(file.path());
                if (fromLsp != null && !fromLsp.isEmpty()) {
                    symbols = fromLsp;
                }
            }
            if (symbols == null) {
                symbols = displaySymbols(file.symbols());
            }
            entries.add(new FileEntry(path, symbols));
        }
        if (entries.isEmpty()) {
            return "";
        }
        String footer = lspFooter(lspSymbols);
        if (index.stopReason() != null) {
            String budgetNote = "（索引达到预算已提前停止：" + index.stopReason()
                    + "，仅包含部分文件；可聚焦子目录或调高 workspace.index 预算）";
            footer = footer.isEmpty() ? budgetNote : footer + "\n" + budgetNote;
        }
        return render(entries, index.limited(), footer);
    }

    private static String lspFooter(LspSemanticService.RepoMapSymbols lspSymbols) {
        if (lspSymbols == null) {
            return "";
        }
        if (lspSymbols.fallbackOccurred()) {
            return LSP_PARTIAL_FOOTER;
        }
        if (!lspSymbols.anyServerAvailable()) {
            return LSP_MISSING_FOOTER;
        }
        return "";
    }

    private static String normalizeSubPath(String subPath) {
        if (subPath == null || subPath.isBlank()) {
            return null;
        }
        String normalized = subPath.trim().replace('\\', '/');
        while (normalized.startsWith("./")) {
            normalized = normalized.substring(2);
        }
        while (normalized.startsWith("/")) {
            normalized = normalized.substring(1);
        }
        while (normalized.endsWith("/")) {
            normalized = normalized.substring(0, normalized.length() - 1);
        }
        return normalized.isEmpty() || ".".equals(normalized) ? null : normalized;
    }

    private static String stripPrefix(String path, String prefix) {
        String withSlash = prefix.endsWith("/") ? prefix : prefix + "/";
        return path.startsWith(withSlash) ? path.substring(withSlash.length()) : "";
    }

    private List<String> displaySymbols(List<CodeSymbol> symbols) {
        int max = Math.max(0, properties.getMaxSymbolsPerFile());
        List<String> displayed = new ArrayList<>(Math.min(max, symbols.size()));
        for (int i = 0; i < symbols.size() && i < max; i++) {
            displayed.add(symbols.get(i).display());
        }
        return displayed;
    }

    private String render(List<FileEntry> entries, boolean scanLimited, String footer) {
        DirNode root = new DirNode("");
        for (FileEntry entry : entries) {
            String[] parts = entry.path().split("/");
            DirNode dir = root;
            for (int i = 0; i < parts.length - 1; i++) {
                dir = dir.dirs.computeIfAbsent(parts[i], DirNode::new);
            }
            dir.files.put(parts[parts.length - 1], entry.symbols());
        }

        String safeFooter = footer == null ? "" : footer;
        StringBuilder sb = new StringBuilder();
        int reserved = TRUNCATED_NOTE.length() + 1 + (safeFooter.isEmpty() ? 0 : safeFooter.length() + 1);
        int budget = Math.max(0, properties.getMaxChars() - reserved);
        boolean truncated = renderDir(root, 0, sb, budget);
        if (truncated || scanLimited) {
            if (!sb.isEmpty()) {
                sb.append('\n');
            }
            sb.append(TRUNCATED_NOTE);
        }
        if (!safeFooter.isEmpty()) {
            if (!sb.isEmpty()) {
                sb.append('\n');
            }
            sb.append(safeFooter);
        }
        return sb.toString();
    }

    /** @return true 表示预算不足，调用方应追加截断提示并停止 */
    private static boolean renderDir(DirNode dir, int depth, StringBuilder sb, int budget) {
        for (DirNode child : dir.dirs.values()) {
            if (!appendLine(sb, indent(depth) + child.name + "/", budget)) {
                return true;
            }
            if (renderDir(child, depth + 1, sb, budget)) {
                return true;
            }
        }
        for (Map.Entry<String, List<String>> file : dir.files.entrySet()) {
            StringBuilder line = new StringBuilder(indent(depth)).append(file.getKey());
            if (!file.getValue().isEmpty()) {
                line.append("：").append(String.join(" · ", file.getValue()));
            }
            if (!appendLine(sb, line.toString(), budget)) {
                return true;
            }
        }
        return false;
    }

    private static boolean appendLine(StringBuilder sb, String line, int budget) {
        if (sb.length() + line.length() + 1 > budget) {
            return false;
        }
        sb.append(line).append('\n');
        return true;
    }

    private static String indent(int depth) {
        return "  ".repeat(Math.max(0, depth));
    }

    private record FileEntry(String path, List<String> symbols) {}

    private static final class DirNode {
        private final String name;
        private final Map<String, DirNode> dirs = new TreeMap<>();
        private final Map<String, List<String>> files = new TreeMap<>();

        private DirNode(String name) {
            this.name = name;
        }
    }
}
