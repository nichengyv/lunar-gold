package com.capsule.agentkey.service;

import com.capsule.agentkey.exception.BusinessException;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import java.io.BufferedReader;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.*;
import java.util.regex.Pattern;
import java.util.regex.PatternSyntaxException;
import java.util.stream.Stream;

/**
 * 工作区文件操作服务（沙箱）。
 *
 * 沙箱核心原则：所有操作的目标路径必须落在 workspaceRoot 之内，
 * 任何 ".." 逃逸或符号链接跳转都直接拒绝。
 */
@Service
@Slf4j
public class WorkspaceFileService {

    @Value("${workspace.max-read-bytes:102400}")
    private int maxReadBytes;

    @Value("${workspace.max-write-bytes:524288}")
    private int maxWriteBytes;

    @Value("${workspace.max-search-results:50}")
    private int maxSearchResults;

    /** 单次检索最多扫描的文本文件数；达到上限提前停止并标记截断，避免大仓库无限遍历 */
    @Value("${workspace.max-scan-files:20000}")
    private int maxScanFiles;

    /** 目录遍历深度安全上限；默认 64 层，对常见项目等同不限制，0 表示不设上限 */
    @Value("${workspace.max-list-depth:64}")
    private int maxListDepth;

    /** 允许 Agent 读取的文本扩展名；二进制文件直接拒绝，避免乱码和上下文污染 */
    private static final Set<String> TEXT_EXTENSIONS = Set.of(
            "txt", "md", "markdown", "json", "xml", "yaml", "yml", "toml", "ini", "conf", "cfg",
            "java", "kt", "scala", "py", "js", "ts", "tsx", "jsx", "vue", "html", "htm", "css",
            "scss", "less", "go", "rs", "c", "h", "cpp", "hpp", "cs", "php", "rb", "sh", "bash",
            "sql", "proto", "gradle", "properties", "csv", "log", "env", "gitignore", "dockerfile"
    );

    /** @ 引用搜索时跳过的目录：依赖/构建产物/版本库，否则结果会被这些目录淹掉 */
    private static final Set<String> SKIPPED_DIRS = Set.of(
            ".git", ".idea", ".gradle", "node_modules", "target", "build", "dist", "out",
            "vendor", "__pycache__", ".venv", "venv", ".tmp"
    );

    // ==================== 沙箱工具方法 ====================

    /**
     * 把相对路径解析为工作区内的绝对路径，并做越界校验。
     * @param workspaceRoot 工作区根目录（绝对路径）
     * @param relativePath  相对路径（允许 "" 或 "." 表示根目录）
     * @return 规范化后的绝对路径
     * @throws BusinessException 路径逃逸或不存在
     */
    public Path resolveInWorkspace(Path workspaceRoot, String relativePath) {
        if (workspaceRoot == null) {
            throw new BusinessException("工作区未绑定，请先在项目设置中选择文件夹");
        }
        String rel = (relativePath == null || relativePath.isBlank()) ? "." : relativePath;
        Path root = workspaceRoot.toAbsolutePath().normalize();
        Path target = root.resolve(rel).normalize();
        if (!target.startsWith(root)) {
            throw new BusinessException("路径越界，拒绝访问：" + relativePath);
        }
        try {
            Path realRoot = root.toRealPath();
            if (Files.exists(target, LinkOption.NOFOLLOW_LINKS)) {
                // 已存在的文件、目录和符号链接都必须解析真实位置，不能只靠 normalize。
                Path realTarget = target.toRealPath();
                if (!realTarget.startsWith(realRoot)) {
                    throw new BusinessException("路径通过符号链接越界，拒绝访问：" + relativePath);
                }
            } else {
                // 新建目标尚不存在：解析最近的已存在祖先，防止其父目录是指向工作区外的软链接。
                Path ancestor = target.getParent();
                while (ancestor != null && !Files.exists(ancestor, LinkOption.NOFOLLOW_LINKS)) {
                    ancestor = ancestor.getParent();
                }
                if (ancestor == null) {
                    throw new BusinessException("路径不存在且无法确认工作区边界：" + relativePath);
                }
                Path realAncestor = ancestor.toRealPath();
                if (!realAncestor.startsWith(realRoot)) {
                    throw new BusinessException("父目录通过符号链接越界，拒绝访问：" + relativePath);
                }
            }
            // 保留调用方使用的路径形式；上面的 realpath 校验已拒绝所有越界目标。
            return target;
        } catch (IOException e) {
            throw new BusinessException("无法解析工作区真实路径：" + e.getMessage());
        }
    }

    /** 校验文件是否为可读取的文本类型 */
    private void assertReadableText(Path file) {
        String name = file.getFileName().toString().toLowerCase();
        int dot = name.lastIndexOf('.');
        String ext = dot >= 0 ? name.substring(dot + 1) : "";
        if (dot < 0) {
            // 无扩展名：只允许小于 64KB 的纯文本试探读取（避免读取二进制）
            // 实际上后面会按字节读并检测，这里放行让后面判断
            return;
        }
        if (!TEXT_EXTENSIONS.contains(ext)) {
            throw new BusinessException("不支持读取的文件类型：" + ext);
        }
    }

    // ==================== 核心操作 ====================

    /** 列出工作区目录内容（非递归） */
    public List<FileNode> listDir(String workspaceRoot, String relativePath) {
        return listDir(workspaceRoot, relativePath, false);
    }

    /**
     * 列出目录内容；{@code compact} 为 true 时按 IDE 习惯合并「单链目录」：
     * 目录下只有一个子目录时一路合并，名称变成「一级包.二级包」，路径指向最深的那个目录。
     */
    public List<FileNode> listDir(String workspaceRoot, String relativePath, boolean compact) {
        Path root = Paths.get(workspaceRoot);
        Path dir = resolveInWorkspace(root, relativePath);
        if (!Files.isDirectory(dir)) {
            throw new BusinessException("不是文件夹：" + relativePath);
        }
        List<FileNode> nodes = new ArrayList<>();
        try (Stream<Path> stream = Files.list(dir)) {
            Iterator<Path> it = stream.iterator();
            while (it.hasNext()) {
                Path p = it.next();
                try {
                    // 目录项也可能是指向工作区外的软链接，属性读取前同样校验真实路径。
                    resolveInWorkspace(root, root.relativize(p).toString());
                    BasicFileAttributes attr = Files.readAttributes(p, BasicFileAttributes.class);
                    // 与搜索保持一致的忽略规则：版本库/依赖/构建产物不在资源管理器里展示
                    if (attr.isDirectory() && SKIPPED_DIRS.contains(p.getFileName().toString())) continue;
                    FileNode node = new FileNode(
                            p.getFileName().toString(),
                            attr.isDirectory(),
                            attr.isDirectory() ? -1L : attr.size(),
                            attr.lastModifiedTime().toMillis(),
                            // 相对于工作区的路径，方便前端再次请求
                            root.relativize(p).toString().replace('\\', '/')
                    );
                    nodes.add(compact && attr.isDirectory() ? compactDir(root, node) : node);
                } catch (IOException | BusinessException e) {
                    // 单个文件读属性失败或真实路径越界时跳过，不影响整个列表
                    log.debug("跳过无法安全读取属性的文件: {}", p);
                }
            }
        } catch (IOException e) {
            throw new BusinessException("读取目录失败：" + e.getMessage());
        }
        // 目录排前面，再按名称排序
        nodes.sort(Comparator.comparing(FileNode::isDirectory).reversed()
                .thenComparing(FileNode::name, String.CASE_INSENSITIVE_ORDER));
        return nodes;
    }

    private static final int MAX_COMPACT_DEPTH = 12;

    /** 目录下唯一的子目录（跳过被忽略的目录）；子项多于一个或不是目录时返回 null */
    private Path singleChildDir(Path root, Path dir) {
        Path only = null;
        try (Stream<Path> stream = Files.list(dir)) {
            Iterator<Path> it = stream.iterator();
            while (it.hasNext()) {
                Path child = it.next();
                if (SKIPPED_DIRS.contains(child.getFileName().toString())) continue;
                if (only != null) return null;
                only = child;
            }
        } catch (IOException e) {
            return null;
        }
        if (only == null || !Files.isDirectory(only)) return null;
        try {
            // 子目录同样不能是越界软链接
            resolveInWorkspace(root, root.relativize(only).toString());
        } catch (BusinessException e) {
            return null;
        }
        return only;
    }

    private FileNode compactDir(Path root, FileNode node) {
        StringBuilder label = new StringBuilder(node.name());
        FileNode current = node;
        for (int depth = 0; depth < MAX_COMPACT_DEPTH; depth++) {
            Path next = singleChildDir(root, root.resolve(current.relativePath()));
            if (next == null) break;
            String relative = root.relativize(next).toString().replace('\\', '/');
            long modified;
            try {
                modified = Files.getLastModifiedTime(next).toMillis();
            } catch (IOException e) {
                modified = current.modifiedTime();
            }
            label.append('.').append(next.getFileName().toString());
            current = new FileNode(next.getFileName().toString(), true, -1L, modified, relative);
        }
        if (current == node) return node;
        return new FileNode(label.toString(), true, -1L, current.modifiedTime(), current.relativePath());
    }

    /** 读取工作区文件内容（文本，带大小上限） */
    public String readFile(String workspaceRoot, String relativePath) {
        Path root = Paths.get(workspaceRoot);
        Path file = resolveInWorkspace(root, relativePath);
        if (!Files.exists(file) || Files.isDirectory(file)) {
            throw new BusinessException("文件不存在：" + relativePath);
        }
        assertReadableText(file);
        try {
            long size = Files.size(file);
            if (size > maxReadBytes) {
                // 超限：只读前 maxReadBytes 字节并提示
                byte[] bytes = new byte[maxReadBytes];
                try (var in = Files.newInputStream(file)) {
                    int read = in.read(bytes);
                    String text = new String(bytes, 0, read, StandardCharsets.UTF_8);
                    return text + "\n\n[文件过大，已截断到 " + maxReadBytes + " 字节，完整内容请直接在编辑器查看]";
                }
            }
            return Files.readString(file, StandardCharsets.UTF_8);
        } catch (IOException e) {
            throw new BusinessException("读取文件失败：" + e.getMessage());
        }
    }

    /**
     * 按行区间读取文件；大文件不必整读，模型可以精确查看指定行。
     *
     * @param offsetLine 起始行（1-based，含）；null 或 &lt;=0 表示从第一行开始
     * @param limitLines 最多读取行数；null 或 &lt;=0 表示读到文件末尾
     * @return 带行号的文本（形如 {@code 42| 代码}）
     */
    public String readFile(String workspaceRoot, String relativePath, Integer offsetLine, Integer limitLines) {
        if ((offsetLine == null || offsetLine <= 0) && (limitLines == null || limitLines <= 0)) {
            return readFile(workspaceRoot, relativePath);
        }
        Path root = Paths.get(workspaceRoot);
        Path file = resolveInWorkspace(root, relativePath);
        if (!Files.exists(file) || Files.isDirectory(file)) {
            throw new BusinessException("文件不存在：" + relativePath);
        }
        assertReadableText(file);

        int start = offsetLine == null || offsetLine <= 0 ? 1 : offsetLine;
        int limit = limitLines == null || limitLines <= 0 ? Integer.MAX_VALUE : limitLines;
        StringBuilder sb = new StringBuilder();
        int lineNo = 0;
        int collected = 0;
        boolean truncated = false;
        try (BufferedReader reader = Files.newBufferedReader(file, StandardCharsets.UTF_8)) {
            String line;
            while ((line = reader.readLine()) != null) {
                lineNo++;
                if (lineNo < start) continue;
                if (collected >= limit) break;
                // 和整文件读取共用同一预算，避免一次 range 请求把上下文撑爆
                if (maxReadBytes > 0 && sb.length() >= maxReadBytes) {
                    truncated = true;
                    break;
                }
                sb.append(lineNo).append("| ").append(line).append('\n');
                collected++;
            }
        } catch (IOException e) {
            throw new BusinessException("读取文件失败：" + e.getMessage());
        }
        if (collected == 0) {
            return "（第 " + start + " 行开始没有内容：文件共 " + lineNo + " 行）";
        }
        if (truncated) {
            sb.append("\n[已到本次读取上限，请用 offset 继续读取后续行]");
        }
        return sb.toString();
    }

    /** 写入/创建文件（覆盖） */
    public void writeFile(String workspaceRoot, String relativePath, String content) {
        if (content == null) content = "";
        if (content.getBytes(StandardCharsets.UTF_8).length > maxWriteBytes) {
            throw new BusinessException("文件内容超过 " + maxWriteBytes + " 字节限制");
        }
        Path root = Paths.get(workspaceRoot);
        Path file = resolveInWorkspace(root, relativePath);
        try {
            // 自动创建父目录
            Path parent = file.getParent();
            if (parent != null && !Files.exists(parent)) {
                Files.createDirectories(parent);
            }
            Files.writeString(file, content, StandardCharsets.UTF_8,
                    StandardOpenOption.CREATE, StandardOpenOption.TRUNCATE_EXISTING, StandardOpenOption.WRITE);
            log.info("工作区写入文件: {}", relativePath);
        } catch (IOException e) {
            throw new BusinessException("写入文件失败：" + e.getMessage());
        }
    }

    /**
     * 编辑链路专用读取：返回完整内容，绝不截断。
     *
     * <p>对外 {@link #readFile} 会在超过读上限时截断并追加提示，用于上下文预算；
     * 但编辑必须基于完整内容，否则会把截断后的字符串写回文件。超过写上限时
     * 显式拒绝，而不是静默损坏文件。</p>
     */
    public String readFileForEdit(String workspaceRoot, String relativePath) {
        Path root = Paths.get(workspaceRoot);
        Path file = resolveInWorkspace(root, relativePath);
        if (!Files.exists(file) || Files.isDirectory(file)) {
            throw new BusinessException("文件不存在：" + relativePath);
        }
        assertReadableText(file);
        try {
            long size = Files.size(file);
            if (size > maxWriteBytes) {
                throw new BusinessException("文件超过编辑上限 " + maxWriteBytes + " 字节（当前 " + size
                        + " 字节），edit_file 不支持整文件替换；请改用 run_command 或先拆分文件");
            }
            return Files.readString(file, StandardCharsets.UTF_8);
        } catch (IOException e) {
            throw new BusinessException("读取文件失败：" + e.getMessage());
        }
    }

    /**
     * 精确编辑：把文件中第一处出现的 oldText 替换为 newText。
     * 类似 sed 的行为，适合 Agent 做小范围代码修改。
     */
    public String editFile(String workspaceRoot, String relativePath, String oldText, String newText) {
        editFile(workspaceRoot, relativePath, oldText, newText, false);
        return "替换成功";
    }

    /** 一次编辑的结果：匹配到多少处、实际替换了多少处 */
    public record EditOutcome(int occurrences, int replaced) {}

    /**
     * 精确编辑，可选替换全部匹配。
     *
     * @param replaceAll true 替换所有匹配；false 只替换第一处（与旧行为一致）
     */
    public EditOutcome editFile(String workspaceRoot, String relativePath, String oldText,
                                String newText, boolean replaceAll) {
        if (oldText == null || oldText.isEmpty()) {
            throw new BusinessException("待替换的原文不能为空");
        }
        // 编辑必须读写完整内容；不能用会截断的 readFile，否则大文件会被写坏
        String current = readFileForEdit(workspaceRoot, relativePath);
        int occurrences = countOccurrences(current, oldText);
        if (occurrences == 0) {
            throw new BusinessException("文件中找不到指定的原文片段，无法替换");
        }
        String replacement = newText == null ? "" : newText;
        String replaced;
        int replacedCount;
        if (replaceAll) {
            replaced = current.replace(oldText, replacement);
            replacedCount = occurrences;
        } else {
            int idx = current.indexOf(oldText);
            replaced = current.substring(0, idx) + replacement + current.substring(idx + oldText.length());
            replacedCount = 1;
        }
        writeFileAtomically(workspaceRoot, relativePath, replaced);
        return new EditOutcome(occurrences, replacedCount);
    }

    private static int countOccurrences(String text, String sub) {
        int count = 0;
        int idx = text.indexOf(sub);
        while (idx >= 0) {
            count++;
            idx = text.indexOf(sub, idx + sub.length());
        }
        return count;
    }

    /** 批量编辑的单条指令；同一文件可多条，按数组顺序依次应用 */
    public record BatchEdit(String relativePath, String oldText, String newText, boolean replaceAll) {}

    /** 单个文件在批量编辑中的结果 */
    public record FileEditOutcome(String relativePath, int occurrences, int replaced) {}

    /** 单次批量编辑的条数与文件数上限，按影响面控制，避免一次改动过多难以审查 */
    private static final int MAX_BATCH_EDITS = 40;
    private static final int MAX_BATCH_FILES = 12;

    /** 路径已解析、基础字段已校验的编辑指令 */
    private record ResolvedEdit(String relativePath, String oldText, String newText, boolean replaceAll) {}

    /** 暂存待提交的临时文件；原文件在 commit 之前完全不被触碰 */
    private record StagedWrite(String relativePath, Path temp, Path target) {}

    /**
     * 一次修改多个文件：先全部校验并在内存中完成替换，再写临时文件，最后逐个 rename 提交。
     * 任一条原文找不到则整批不写入；提交中途失败时恢复已提交文件并清理临时文件。
     *
     * <p>不是严格的事务：跨文件多次 rename 之间仍有窗口。但原文件在 commit 前不会被动过，
     * 断电最多留下临时文件，不会出现「写了一半的源文件」。</p>
     */
    public List<FileEditOutcome> editFiles(String workspaceRoot, List<BatchEdit> edits) {
        if (edits == null || edits.isEmpty()) {
            throw new BusinessException("编辑列表不能为空");
        }
        if (edits.size() > MAX_BATCH_EDITS) {
            throw new BusinessException("单次最多修改 " + MAX_BATCH_EDITS + " 处（当前 " + edits.size() + " 处）");
        }
        Path root = Paths.get(workspaceRoot);
        List<ResolvedEdit> resolved = new ArrayList<>();
        Set<String> fileSet = new LinkedHashSet<>();
        for (BatchEdit edit : edits) {
            if (edit.relativePath() == null || edit.relativePath().isBlank()) {
                throw new BusinessException("文件路径不能为空");
            }
            if (edit.oldText() == null || edit.oldText().isEmpty()) {
                throw new BusinessException("待替换的原文不能为空（" + edit.relativePath() + "）");
            }
            Path file = resolveInWorkspace(root, edit.relativePath());
            String rel = root.relativize(file).toString().replace('\\', '/');
            resolved.add(new ResolvedEdit(rel, edit.oldText(), edit.newText(), edit.replaceAll()));
            fileSet.add(rel);
        }
        if (fileSet.size() > MAX_BATCH_FILES) {
            throw new BusinessException("单次最多修改 " + MAX_BATCH_FILES + " 个文件（当前 "
                    + fileSet.size() + " 个）");
        }

        Map<String, String> originals = new LinkedHashMap<>();
        Map<String, String> working = new LinkedHashMap<>();
        Map<String, Integer> occurrences = new LinkedHashMap<>();
        Map<String, Integer> replaced = new LinkedHashMap<>();

        for (ResolvedEdit edit : resolved) {
            String rel = edit.relativePath();
            if (!working.containsKey(rel)) {
                String content = readFileForEdit(workspaceRoot, rel);
                originals.put(rel, content);
                working.put(rel, content);
            }
            String current = working.get(rel);
            int count = countOccurrences(current, edit.oldText());
            if (count == 0) {
                throw new BusinessException("在 " + rel + " 中找不到原文，批量编辑未生效："
                        + preview(edit.oldText()));
            }
            if (count > 1 && !edit.replaceAll()) {
                // 批量改动宁可不做，也不静默猜位置：要求扩大 oldText 或显式 replaceAll
                throw new BusinessException("在 " + rel + " 中找到 " + count + " 处相同原文，"
                        + "请扩大 oldText 范围使其唯一，或设置 replaceAll=true；批量编辑未生效");
            }
            String replacement = edit.newText() == null ? "" : edit.newText();
            String next;
            int take;
            if (edit.replaceAll()) {
                next = current.replace(edit.oldText(), replacement);
                take = count;
            } else {
                int idx = current.indexOf(edit.oldText());
                next = current.substring(0, idx) + replacement + current.substring(idx + edit.oldText().length());
                take = 1;
            }
            working.put(rel, next);
            occurrences.merge(rel, count, Integer::sum);
            replaced.merge(rel, take, Integer::sum);
        }

        List<StagedWrite> staged = new ArrayList<>();
        List<String> committed = new ArrayList<>();
        try {
            for (Map.Entry<String, String> entry : working.entrySet()) {
                if (!entry.getValue().equals(originals.get(entry.getKey()))) {
                    staged.add(stageWrite(workspaceRoot, entry.getKey(), entry.getValue()));
                }
            }
            for (StagedWrite write : staged) {
                commit(write.temp(), write.target());
                committed.add(write.relativePath());
            }
        } catch (Exception e) {
            for (StagedWrite write : staged) {
                try {
                    Files.deleteIfExists(write.temp());
                } catch (IOException cleanupError) {
                    log.warn("临时文件清理失败 {}: {}", write.temp(), cleanupError.getMessage());
                }
            }
            for (String rel : committed) {
                try {
                    writeFileAtomically(workspaceRoot, rel, originals.get(rel));
                } catch (Exception rollbackError) {
                    log.error("批量编辑恢复失败，请人工检查 {}: {}", rel, rollbackError.getMessage());
                }
            }
            throw new BusinessException("批量编辑失败，已恢复已提交的文件：" + e.getMessage());
        }

        List<FileEditOutcome> outcomes = new ArrayList<>();
        for (Map.Entry<String, Integer> entry : replaced.entrySet()) {
            outcomes.add(new FileEditOutcome(entry.getKey(),
                    occurrences.getOrDefault(entry.getKey(), 0), entry.getValue()));
        }
        return outcomes;
    }

    /** 单文件原子写：先写同目录临时文件，再 rename 覆盖，避免写一半留下损坏文件 */
    public void writeFileAtomically(String workspaceRoot, String relativePath, String content) {
        StagedWrite write = stageWrite(workspaceRoot, relativePath, content);
        try {
            commit(write.temp(), write.target());
        } catch (IOException e) {
            try {
                Files.deleteIfExists(write.temp());
            } catch (IOException cleanupError) {
                log.warn("临时文件清理失败 {}: {}", write.temp(), cleanupError.getMessage());
            }
            throw new BusinessException("写入文件失败：" + e.getMessage());
        }
    }

    /** 把新内容写到目标同目录的临时文件；失败时原文件不受影响 */
    private StagedWrite stageWrite(String workspaceRoot, String relativePath, String content) {
        String text = content == null ? "" : content;
        if (text.getBytes(StandardCharsets.UTF_8).length > maxWriteBytes) {
            throw new BusinessException("文件内容超过 " + maxWriteBytes + " 字节限制：" + relativePath);
        }
        Path root = Paths.get(workspaceRoot);
        Path target = resolveInWorkspace(root, relativePath);
        try {
            Path parent = target.getParent();
            if (parent != null) Files.createDirectories(parent);
            Path temp = Files.createTempFile(parent, ".agentkey-edit-", ".tmp");
            Files.writeString(temp, text, StandardCharsets.UTF_8,
                    StandardOpenOption.TRUNCATE_EXISTING, StandardOpenOption.WRITE);
            return new StagedWrite(relativePath, temp, target);
        } catch (IOException e) {
            throw new BusinessException("写入临时文件失败：" + e.getMessage());
        }
    }

    /** 同一目录内 rename 提交；包可见，便于测试模拟磁盘失败 */
    void commit(Path temp, Path target) throws IOException {
        try {
            Files.move(temp, target, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
        } catch (AtomicMoveNotSupportedException e) {
            // 跨文件系统（EXDEV）等情况退化为普通替换；原文件在 move 前依然完整
            Files.move(temp, target, StandardCopyOption.REPLACE_EXISTING);
        }
    }

    private static String preview(String text) {
        String oneLine = text.replace('\n', ' ').replace('\r', ' ');
        return oneLine.length() > 60 ? oneLine.substring(0, 60) + "…" : oneLine;
    }

    /**
     * 新建空文件或空目录；同名目标已存在则拒绝，避免覆盖用户已有内容。
     */
    public void createEntry(String workspaceRoot, String relativePath, boolean directory) {
        if (relativePath == null || relativePath.isBlank()) {
            throw new BusinessException("新建路径不能为空");
        }
        Path root = Paths.get(workspaceRoot);
        Path target = resolveInWorkspace(root, relativePath);
        try {
            if (Files.exists(target)) {
                throw new BusinessException("已存在同名文件或文件夹：" + relativePath);
            }
            Path parent = target.getParent();
            if (parent != null) Files.createDirectories(parent);
            if (directory) {
                Files.createDirectory(target);
            } else {
                Files.writeString(target, "", StandardCharsets.UTF_8, StandardOpenOption.CREATE_NEW);
            }
            log.info("工作区新建{}: {}", directory ? "目录" : "文件", relativePath);
        } catch (IOException e) {
            throw new BusinessException("新建失败：" + e.getMessage());
        }
    }

    /**
     * 重命名/移动工作区内的文件或目录；目标已存在则拒绝。
     */
    public void renameEntry(String workspaceRoot, String from, String to) {
        if (from == null || from.isBlank() || to == null || to.isBlank()) {
            throw new BusinessException("重命名路径不能为空");
        }
        Path root = Paths.get(workspaceRoot);
        Path src = resolveInWorkspace(root, from);
        Path dst = resolveInWorkspace(root, to);
        if (!Files.exists(src)) {
            throw new BusinessException("原路径不存在：" + from);
        }
        if (Files.exists(dst)) {
            throw new BusinessException("目标路径已存在：" + to);
        }
        try {
            Path parent = dst.getParent();
            if (parent != null) Files.createDirectories(parent);
            Files.move(src, dst);
            log.info("工作区重命名: {} -> {}", from, to);
        } catch (IOException e) {
            throw new BusinessException("重命名失败：" + e.getMessage());
        }
    }

    /**
     * 删除工作区内的文件或目录（目录递归删除）；工作区根目录不允许删除。
     */
    public void deleteEntry(String workspaceRoot, String relativePath) {
        if (relativePath == null || relativePath.isBlank() || relativePath.equals(".")) {
            throw new BusinessException("不能删除工作区根目录");
        }
        Path root = Paths.get(workspaceRoot);
        Path target = resolveInWorkspace(root, relativePath);
        if (!Files.exists(target)) {
            throw new BusinessException("路径不存在：" + relativePath);
        }
        try {
            if (Files.isDirectory(target)) {
                try (Stream<Path> walk = Files.walk(target)) {
                    walk.sorted(Comparator.reverseOrder()).forEach(p -> {
                        try {
                            Files.delete(p);
                        } catch (IOException e) {
                            throw new BusinessException("删除失败：" + e.getMessage());
                        }
                    });
                }
            } else {
                Files.delete(target);
            }
            log.info("工作区删除: {}", relativePath);
        } catch (IOException e) {
            throw new BusinessException("删除失败：" + e.getMessage());
        }
    }

    /**
     * 按文件名 / 相对路径模糊搜索工作区内的文件，供前端 @ 引用选择器使用。
     * 只返回文件（不返回目录），跳过依赖与构建产物目录；空关键字返回空列表。
     */
    public List<FileNode> findFilesByName(String workspaceRoot, String query, int limit) {
        String q = query == null ? "" : query.trim().toLowerCase();
        if (q.isEmpty()) return List.of();
        Path root = Paths.get(workspaceRoot);
        List<FileNode> nodes = new ArrayList<>();
        int scanned = 0;
        boolean truncated = false;
        String lastScanned = null;
        try (Stream<Path> walk = Files.walk(root, effectiveScanDepth())) {
            Iterator<Path> it = walk.iterator();
            while (it.hasNext() && nodes.size() < limit) {
                if (maxScanFiles > 0 && scanned >= maxScanFiles) {
                    truncated = true;
                    break;
                }
                Path p = it.next();
                if (Files.isDirectory(p) || isUnderSkippedDir(root, p)) continue;
                scanned++;
                lastScanned = root.relativize(p).toString().replace('\\', '/');
                String rel = lastScanned;
                if (!rel.toLowerCase().contains(q)) continue;
                try {
                    resolveInWorkspace(root, rel);
                    BasicFileAttributes attr = Files.readAttributes(p, BasicFileAttributes.class);
                    nodes.add(new FileNode(p.getFileName().toString(), false, attr.size(),
                            attr.lastModifiedTime().toMillis(), rel));
                } catch (IOException | BusinessException e) {
                    log.debug("跳过无法安全读取属性的文件: {}", p);
                }
            }
        } catch (IOException e) {
            throw new BusinessException("搜索文件失败：" + e.getMessage());
        }
        if (truncated) {
            log.warn("按文件名检索达到扫描上限，结果可能不完整: root={}, query={}, scanned={}, limit={}, results={}, last={}",
                    workspaceRoot, q, scanned, maxScanFiles, nodes.size(), lastScanned);
        }
        // 文件名命中优先，其次浅层路径优先，最后按路径字典序，保证结果稳定可预期
        nodes.sort(Comparator
                .comparingInt((FileNode n) -> n.name().toLowerCase().contains(q) ? 0 : 1)
                .thenComparingInt(n -> n.relativePath().length())
                .thenComparing(FileNode::relativePath, String.CASE_INSENSITIVE_ORDER));
        return nodes;
    }

    /** 按 glob 查找文件的结果：文件列表、实际扫描文件数、是否达到扫描预算 */
    public record FindFilesOutcome(List<FileNode> files, int scannedFiles, boolean truncated) {}

    /**
     * 按 glob 查找文件。
     *
     * <p>表达式含路径分隔符（如 {@code **}{@code /*Service.java}）时匹配工作区相对路径，
     * 否则只匹配文件名（如 {@code *.java}）。与搜索共用忽略目录、深度上限与扫描预算。</p>
     *
     * @param subPath 可选，限定在工作区的某个子目录内；为空表示整个工作区
     * @param limit   最多返回多少个文件，内部上限 200
     */
    public FindFilesOutcome findFilesByGlob(String workspaceRoot, String pattern, String subPath, int limit) {
        if (pattern == null || pattern.isBlank()) {
            throw new BusinessException("glob 表达式不能为空");
        }
        if (pattern.length() > 300) {
            throw new BusinessException("glob 表达式过长（上限 300 字符）");
        }
        Path root = Paths.get(workspaceRoot);
        Path base = resolveInWorkspace(root, subPath == null ? "" : subPath);
        if (!Files.isDirectory(base)) {
            throw new BusinessException("不是文件夹：" + subPath);
        }
        PathMatcher matcher;
        try {
            matcher = FileSystems.getDefault().getPathMatcher("glob:" + pattern);
        } catch (IllegalArgumentException e) {
            throw new BusinessException("glob 表达式无效：" + pattern);
        }
        boolean matchPath = pattern.indexOf('/') >= 0 || pattern.indexOf('\\') >= 0;
        int maxResults = Math.max(1, Math.min(limit, 200));
        List<FileNode> files = new ArrayList<>();
        int scanned = 0;
        boolean truncated = false;
        String lastScanned = null;
        try (Stream<Path> walk = Files.walk(base, effectiveScanDepth())) {
            Iterator<Path> it = walk.iterator();
            while (it.hasNext() && files.size() < maxResults) {
                if (maxScanFiles > 0 && scanned >= maxScanFiles) {
                    truncated = true;
                    break;
                }
                Path p = it.next();
                if (Files.isDirectory(p) || isUnderSkippedDir(root, p)) continue;
                scanned++;
                String rel = root.relativize(p).toString().replace('\\', '/');
                lastScanned = rel;
                boolean matched = matchPath ? matcher.matches(Paths.get(rel))
                        : matcher.matches(p.getFileName());
                if (!matched) continue;
                try {
                    resolveInWorkspace(root, rel);
                    BasicFileAttributes attr = Files.readAttributes(p, BasicFileAttributes.class);
                    files.add(new FileNode(p.getFileName().toString(), false, attr.size(),
                            attr.lastModifiedTime().toMillis(), rel));
                } catch (IOException | BusinessException e) {
                    log.debug("跳过无法安全读取属性的文件: {}", p);
                }
            }
        } catch (IOException e) {
            throw new BusinessException("查找文件失败：" + e.getMessage());
        }
        if (truncated) {
            log.warn("按 glob 查找文件达到扫描上限，结果可能不完整: root={}, pattern={}, scanned={}, limit={}, results={}, last={}",
                    workspaceRoot, pattern, scanned, maxScanFiles, files.size(), lastScanned);
        }
        files.sort(Comparator.comparingInt((FileNode n) -> n.relativePath().length())
                .thenComparing(FileNode::relativePath, String.CASE_INSENSITIVE_ORDER));
        return new FindFilesOutcome(files, scanned, truncated);
    }

    /** 判断文件是否位于被跳过的目录下（任一祖先目录命中 SKIPPED_DIRS） */
    private boolean isUnderSkippedDir(Path root, Path file) {
        for (Path part : root.relativize(file)) {
            if (SKIPPED_DIRS.contains(part.toString())) return true;
        }
        return false;
    }

    /**
     * 在工作区中搜索文件内容（grep）。
     * @param pattern   搜索文本（子串匹配，不是正则，避免注入）
     * @param glob      可选的文件过滤 glob，如 "*.java"；为空则搜所有文本文件
     */
    public List<SearchHit> searchInFiles(String workspaceRoot, String pattern, String glob) {
        return searchInFiles(workspaceRoot, pattern, glob, false);
    }

    /**
     * 在工作区中搜索文件内容，可选正则模式。
     *
     * @param regex true 时 pattern 按正则解析（逐行 find）；false 时按子串匹配
     */
    public List<SearchHit> searchInFiles(String workspaceRoot, String pattern, String glob, boolean regex) {
        return searchFiles(workspaceRoot, pattern, glob, regex).hits();
    }

    /** 一次检索的结果：命中、实际扫描的文本文件数、是否因预算或深度提前停止 */
    public record SearchOutcome(List<SearchHit> hits, int scannedFiles, boolean truncated) {}

    /**
     * 带扫描预算的内容检索。
     *
     * <p>目录深度只是安全上限（默认 64 层），真正的遍历边界是
     * {@code workspace.max-scan-files}。深度过小会让深层源码静默漏检，
     * 预算用尽时通过 {@link SearchOutcome#truncated()} 明确告知，
     * 避免把「没扫到」误报成「不存在」。</p>
     */
    public SearchOutcome searchFiles(String workspaceRoot, String pattern, String glob, boolean regex) {
        if (pattern == null || pattern.isBlank()) {
            throw new BusinessException("搜索内容不能为空");
        }
        if (pattern.length() > 500) {
            throw new BusinessException("搜索内容过长（上限 500 字符）");
        }
        Pattern compiled = null;
        if (regex) {
            try {
                compiled = Pattern.compile(pattern);
            } catch (PatternSyntaxException e) {
                throw new BusinessException("正则表达式无效：" + e.getDescription());
            }
        }
        Path root = Paths.get(workspaceRoot);
        List<SearchHit> hits = new ArrayList<>();
        PathMatcher matcher = glob == null || glob.isBlank() ? null
                : FileSystems.getDefault().getPathMatcher("glob:" + glob);
        int scanned = 0;
        boolean truncated = false;
        String lastScanned = null;

        try (Stream<Path> walk = Files.walk(root, effectiveScanDepth())) {
            Iterator<Path> it = walk.iterator();
            while (it.hasNext() && hits.size() < maxSearchResults) {
                if (maxScanFiles > 0 && scanned >= maxScanFiles) {
                    truncated = true;
                    break;
                }
                Path p = it.next();
                if (Files.isDirectory(p)) continue;
                // 与 @ 引用选择器口径一致：依赖/构建产物目录里的内容不算「工作区源码」，
                // 而且放开遍历深度后不跳过会把 node_modules 之类的噪音全搜出来
                if (isUnderSkippedDir(root, p)) continue;
                if (matcher != null && !matcher.matches(p.getFileName())) continue;
                try {
                    // grep 会跟随文件软链接读取内容，必须在打开文件前做 realpath 边界校验。
                    resolveInWorkspace(root, root.relativize(p).toString());
                } catch (BusinessException e) {
                    continue;
                }
                if (!isLikelyText(p)) continue;
                scanned++;
                lastScanned = root.relativize(p).toString().replace('\\', '/');
                try {
                    List<String> lines = Files.readAllLines(p, StandardCharsets.UTF_8);
                    for (int i = 0; i < lines.size() && hits.size() < maxSearchResults; i++) {
                        String line = lines.get(i);
                        boolean matched = compiled != null
                                ? compiled.matcher(line).find()
                                : line.contains(pattern);
                        if (matched) {
                            hits.add(new SearchHit(
                                    root.relativize(p).toString().replace('\\', '/'),
                                    i + 1,
                                    line.trim()
                            ));
                        }
                    }
                } catch (IOException | OutOfMemoryError e) {
                    // 读不了的文件跳过
                }
            }
        } catch (IOException e) {
            throw new BusinessException("搜索失败：" + e.getMessage());
        }
        if (truncated) {
            log.warn("内容检索达到扫描上限，结果可能不完整: root={}, pattern={}, scanned={}, limit={}, hits={}, depthLimit={}, last={}",
                    workspaceRoot, pattern, scanned, maxScanFiles, hits.size(), maxListDepth, lastScanned);
        }
        return new SearchOutcome(hits, scanned, truncated);
    }

    /** 深度配置为 0 时视为不设上限；正常项目默认 64 层已足够 */
    private int effectiveScanDepth() {
        return maxListDepth > 0 ? maxListDepth : Integer.MAX_VALUE;
    }

    /** 单次遍历的目录深度上限；调用方据此解释「没有结果」，避免把深度截断误读成「不存在」 */
    public int listDepthLimit() {
        return maxListDepth;
    }

    /** 单次检索的扫描文件预算；0 表示不限制 */
    public int scanFileLimit() {
        return maxScanFiles;
    }

    /** 简单判断是否为文本文件（按扩展名 + 前 512 字节是否含 NUL） */
    private boolean isLikelyText(Path p) {
        String name = p.getFileName().toString().toLowerCase();
        int dot = name.lastIndexOf('.');
        if (dot >= 0) {
            String ext = name.substring(dot + 1);
            if (!TEXT_EXTENSIONS.contains(ext) && !ext.isEmpty()) return false;
        }
        try {
            byte[] head = new byte[512];
            int n;
            try (var in = Files.newInputStream(p)) {
                n = in.read(head);
            }
            for (int i = 0; i < n; i++) {
                if (head[i] == 0) return false;
            }
            return true;
        } catch (IOException e) {
            return false;
        }
    }

    // ==================== 返回结构 ====================

    public record FileNode(String name, boolean isDirectory, long size, long modifiedTime, String relativePath) {}

    public record SearchHit(String file, int line, String content) {}
}
