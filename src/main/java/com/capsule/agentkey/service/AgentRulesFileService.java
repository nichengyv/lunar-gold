package com.capsule.agentkey.service;

import com.capsule.agentkey.agent.context.WorkspaceInstructionLoader;
import com.capsule.agentkey.entity.AgentRule;
import com.capsule.agentkey.entity.AgentRule.RuleScope;
import com.capsule.agentkey.exception.BusinessException;
import com.capsule.agentkey.exception.ErrorCode;
import com.capsule.agentkey.repository.AgentRuleRepository;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.regex.Pattern;
import java.util.stream.Stream;

/**
 * Agent 规则文件服务（docs/agent-rules-files.md）：
 * <ul>
 *   <li>全局规则是 {@code <app.desktop.data-dir>/rules/} 下的多份 md 文件——按文件名排序拼接后
 *       注入 system prompt，设置页只做「列出 + 选中编辑 + 新建/删除」的代理；</li>
 *   <li>项目规则文件——工作区 {@code .lunargold/rules/} 下的多份 md（与全局规则同款多文件模型），
 *       目录为空时回落到仓库自带的 {@code .lunargold/rules.md} / {@code AGENTS.md} /
 *       {@code CLAUDE.md}（择一），由 {@link WorkspaceInstructionLoader} 实现；</li>
 *   <li>DB 用户规则迁移——GLOBAL 在启动时一次性导出到全局规则文件，PROJECT 在构建注入时
 *       按工作区懒迁移到 {@code .lunargold/rules.md}；导出成功才标 {@code migrated}，
 *       失败保持 false 由 DB 注入兜底，避免「导出失败即丢数据」。</li>
 * </ul>
 */
@Service
@Slf4j
public class AgentRulesFileService {

    /** 首次使用自动创建的缺省文件；用户可删除，删光后全局规则不生效 */
    static final String DEFAULT_FILE_NAME = "global.md";
    /** 项目规则目录：与全局规则同一套「多份 md 按文件名排序拼接」模型 */
    static final String PROJECT_DIR = WorkspaceInstructionLoader.PROJECT_DIR;
    /** 项目规则迁移的落点：放在自有目录里，能被设置页当作普通文件维护 */
    static final String PROJECT_MIGRATED_FILE = "migrated.md";

    /** 单个全局规则文件大小上限（UTF-8 字节）：注入侧另有总量约束，超大内容没有意义 */
    static final int MAX_FILE_BYTES = 256 * 1024;

    /** 注入侧总量上限：多份文件拼接后的字符数，超过截断并在末尾标注 */
    static final int MAX_INJECT_CHARS = 20_000;

    /**
     * 文件名白名单：单层、以 .md 结尾、不含路径分隔符。
     * 这既是 UI 的合法输入，也是防路径穿越的唯一屏障（文件只落在 rules/ 目录下）。
     */
    private static final Pattern FILE_NAME_PATTERN =
            Pattern.compile("^[\\p{IsHan}A-Za-z0-9._()\\- ]{1,64}\\.md$");

    /** 首次打开时的模板内容：注释行会一并注入 system prompt，所以保持简短且无害 */
    static final String TEMPLATE = """
            # 全局 Agent 指令

            <!-- 把规则写在下面。本文件对所有工作区、所有会话生效，保存后下一轮对话即生效。
                 示例：回答使用中文，代码、命令与配置保持英文；修改代码前先读原文件。 -->
            """;

    private final Path rulesDir;
    private final AgentRuleRepository ruleRepo;

    public AgentRulesFileService(
            @Value("${app.desktop.data-dir:${user.home}/.lunargold/desktop}") String dataDir,
            AgentRuleRepository ruleRepo) {
        this.rulesDir = Path.of(dataDir).toAbsolutePath().normalize().resolve("rules");
        this.ruleRepo = ruleRepo;
    }

    /** 一份规则文件（全局或项目）：name 用于列表展示，path 用于「打开」按钮与复制 */
    public record RuleFile(String name, String path, String content, int chars) {
    }

    /**
     * 项目规则状态：files 是工作区内已有的全部规则文件——自有 {@code .lunargold/rules/}、Cursor 的
     * {@code .cursor/rules/} 与 {@code .cursorrules}、{@code AGENTS.md}、{@code CLAUDE.md}、
     * {@code .github/copilot-instructions.md}，按优先级排序，name 为工作区相对路径。
     */
    public record ProjectRulesState(String workspacePath, List<RuleFile> files) {
    }

    public Path rulesDir() {
        return rulesDir;
    }

    public Path globalFile() {
        return rulesDir.resolve(DEFAULT_FILE_NAME);
    }

    // ========== 全局规则文件（多文件） ==========

    /**
     * 列出 rules/ 下全部 md 文件，按文件名排序。
     * 首次使用（rules/ 目录还不存在）自动创建 global.md 模板；目录存在但为空说明用户删光了，
     * 此时返回空列表，由 UI 提示「全局规则不生效」，不再偷偷重建。
     */
    public List<RuleFile> listGlobalFiles() {
        ensureTemplateOnce();
        List<RuleFile> files = new ArrayList<>();
        for (Path file : listMdFiles(rulesDir)) {
            String name = file.getFileName().toString();
            try {
                String content = Files.readString(file, StandardCharsets.UTF_8);
                files.add(new RuleFile(name, file.toString(), content, content.length()));
            } catch (Exception e) {
                // 读不出来的文件仍然列出（否则用户会以为文件丢了），内容按空处理
                log.warn("全局规则文件读取失败: path={}, error={}", file, e.getMessage());
                files.add(new RuleFile(name, file.toString(), "", 0));
            }
        }
        return files;
    }

    /** 读取单份全局规则文件；不存在或文件名非法都按参数错误处理 */
    public RuleFile readGlobalFile(String name) {
        Path target = fileOf(name);
        if (!Files.isRegularFile(target)) {
            throw new BusinessException(ErrorCode.PARAM_INVALID, "规则文件不存在：" + name);
        }
        try {
            String content = Files.readString(target, StandardCharsets.UTF_8);
            return new RuleFile(target.getFileName().toString(), target.toString(),
                    content, content.length());
        } catch (Exception e) {
            log.warn("全局规则文件读取失败: path={}, error={}", target, e.getMessage());
            throw new BusinessException(ErrorCode.IO_ERROR, "全局规则文件读取失败，请稍后重试");
        }
    }

    /** 新建或覆盖单份全局规则文件（临时文件 + 原子改名） */
    public RuleFile writeGlobalFile(String name, String content) {
        Path target = fileOf(name);
        String text = content == null ? "" : content;
        if (text.getBytes(StandardCharsets.UTF_8).length > MAX_FILE_BYTES) {
            throw new BusinessException(ErrorCode.PARAM_INVALID, "单个规则文件超过 256KB 上限，请精简后再保存");
        }
        try {
            Files.createDirectories(rulesDir);
            atomicReplace(target, text);
            log.info("全局规则文件已保存 [path={}, bytes={}]", target, text.getBytes(StandardCharsets.UTF_8).length);
        } catch (IOException e) {
            log.warn("全局规则文件保存失败: dir={}, error={}", rulesDir, e.getMessage());
            throw new BusinessException(ErrorCode.IO_ERROR, "全局规则文件保存失败，请稍后重试");
        }
        return new RuleFile(target.getFileName().toString(), target.toString(), text, text.length());
    }

    /** 删除单份全局规则文件；允许删光（等价于停用所有全局规则，UI 会提示） */
    public void deleteGlobalFile(String name) {
        Path target = fileOf(name);
        try {
            if (!Files.deleteIfExists(target)) {
                throw new BusinessException(ErrorCode.PARAM_INVALID, "规则文件不存在：" + name);
            }
            log.info("全局规则文件已删除 [path={}]", target);
        } catch (BusinessException e) {
            throw e;
        } catch (IOException e) {
            log.warn("全局规则文件删除失败: path={}, error={}", target, e.getMessage());
            throw new BusinessException(ErrorCode.IO_ERROR, "全局规则文件删除失败，请稍后重试");
        }
    }

    /**
     * 注入侧专用：按文件名排序拼接全部 md 文件，任何异常降级为空串。
     * 每轮构建 system prompt 都会调用，不允许抛异常阻断推理。
     */
    public String readGlobalQuietly() {
        try {
            StringBuilder merged = new StringBuilder();
            for (Path file : listMdFiles(rulesDir)) {
                String text;
                try {
                    text = Files.readString(file, StandardCharsets.UTF_8);
                } catch (Exception e) {
                    log.warn("全局规则文件读取失败，跳过: path={}, error={}", file, e.getMessage());
                    continue;
                }
                if (text.isBlank()) {
                    continue;
                }
                if (!merged.isEmpty()) {
                    merged.append("\n\n");
                }
                merged.append(text.strip());
                if (merged.length() >= MAX_INJECT_CHARS) {
                    return merged.substring(0, MAX_INJECT_CHARS)
                            + "\n…（全局规则总量超过 " + MAX_INJECT_CHARS + " 字符，已截断）";
                }
            }
            return merged.toString();
        } catch (Exception e) {
            return "";
        }
    }

    /** dir 下的 md 文件（单层，按文件名排序，保证注入顺序稳定） */
    private List<Path> listMdFiles(Path dir) {
        if (!Files.isDirectory(dir)) {
            return List.of();
        }
        try (Stream<Path> stream = Files.list(dir)) {
            return stream
                    .filter(Files::isRegularFile)
                    .filter(p -> p.getFileName().toString().toLowerCase(Locale.ROOT).endsWith(".md"))
                    .sorted(Comparator.comparing(p -> p.getFileName().toString()))
                    .toList();
        } catch (IOException e) {
            log.warn("规则目录读取失败: dir={}, error={}", dir, e.getMessage());
            return List.of();
        }
    }

    /** 只在 rules/ 目录从不存在时建模板；目录存在（哪怕为空）说明用户已经主动管理过 */
    private void ensureTemplateOnce() {
        if (Files.isDirectory(rulesDir)) {
            return;
        }
        try {
            Files.createDirectories(rulesDir);
            atomicReplace(globalFile(), TEMPLATE);
            log.info("全局规则模板已创建 [path={}]", globalFile());
        } catch (Exception e) {
            log.warn("全局规则模板创建失败: dir={}, error={}", rulesDir, e.getMessage());
        }
    }

    /** 文件名 → rules/ 下的绝对路径；白名单校验是防路径穿越的唯一屏障 */
    private Path fileOf(String name) {
        return rulesDir.resolve(requireFileName(name));
    }

    /** 校验文件名：单层、以 .md 结尾、最长 64 字符 */
    private String requireFileName(String name) {
        if (name == null || name.isBlank()) {
            throw new BusinessException(ErrorCode.PARAM_INVALID, "缺少规则文件名");
        }
        String trimmed = name.trim();
        if (!FILE_NAME_PATTERN.matcher(trimmed).matches()) {
            throw new BusinessException(ErrorCode.PARAM_INVALID,
                    "规则文件名不合法：只允许单层文件、以 .md 结尾，最长 64 个字符");
        }
        return trimmed;
    }

    /** 同目录临时文件 + 原子改名覆盖；目标所在目录必须已存在 */
    private void atomicReplace(Path target, String text) throws IOException {
        Path tmp = Files.createTempFile(target.getParent(), target.getFileName().toString(), ".tmp");
        Files.writeString(tmp, text, StandardCharsets.UTF_8);
        try {
            Files.move(tmp, target, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
        } catch (AtomicMoveNotSupportedException e) {
            Files.move(tmp, target, StandardCopyOption.REPLACE_EXISTING);
        }
    }

    // ========== 项目规则文件（兼容用户已有的 Cursor / AGENTS / Copilot 规则） ==========

    /**
     * 列出工作区里全部可识别的规则文件（按注入优先级排序），
     * name 为工作区相对路径，例如 {@code .cursor/rules/style.mdc}、{@code AGENTS.md}。
     */
    public ProjectRulesState readProjectRules(String workspacePath) {
        Path workspace = requireWorkspace(workspacePath);
        List<RuleFile> files = new ArrayList<>();
        for (Path file : WorkspaceInstructionLoader.ruleFiles(workspace)) {
            String name = WorkspaceInstructionLoader.relativeName(workspace, file);
            try {
                String content = Files.readString(file, StandardCharsets.UTF_8);
                files.add(new RuleFile(name, file.toString(), content, content.length()));
            } catch (Exception e) {
                log.warn("项目规则文件读取失败: path={}, error={}", file, e.getMessage());
                files.add(new RuleFile(name, file.toString(), "", 0));
            }
        }
        return new ProjectRulesState(workspace.toString(), files);
    }

    /** 新建或覆盖单份项目规则文件（相对路径必须是受支持的规则位置，防路径穿越） */
    public RuleFile writeProjectFile(String workspacePath, String relativePath, String content) {
        Path workspace = requireWorkspace(workspacePath);
        Path target = resolveProjectFile(workspace, relativePath);
        String text = content == null ? "" : content;
        if (text.getBytes(StandardCharsets.UTF_8).length > MAX_FILE_BYTES) {
            throw new BusinessException(ErrorCode.PARAM_INVALID, "单个规则文件超过 256KB 上限，请精简后再保存");
        }
        try {
            Files.createDirectories(target.getParent());
            atomicReplace(target, text);
            log.info("项目规则文件已保存 [path={}, bytes={}]", target, text.getBytes(StandardCharsets.UTF_8).length);
        } catch (IOException e) {
            log.warn("项目规则文件保存失败: path={}, error={}", target, e.getMessage());
            throw new BusinessException(ErrorCode.IO_ERROR, "项目规则文件保存失败，请检查工作区是否可写");
        }
        return new RuleFile(WorkspaceInstructionLoader.relativeName(workspace, target),
                target.toString(), text, text.length());
    }

    /** 删除单份项目规则文件（只能删受支持的规则位置） */
    public void deleteProjectFile(String workspacePath, String relativePath) {
        Path workspace = requireWorkspace(workspacePath);
        Path target = resolveProjectFile(workspace, relativePath);
        try {
            if (!Files.deleteIfExists(target)) {
                throw new BusinessException(ErrorCode.PARAM_INVALID, "规则文件不存在：" + relativePath);
            }
            log.info("项目规则文件已删除 [path={}]", target);
        } catch (BusinessException e) {
            throw e;
        } catch (IOException e) {
            log.warn("项目规则文件删除失败: path={}, error={}", target, e.getMessage());
            throw new BusinessException(ErrorCode.IO_ERROR, "项目规则文件删除失败，请稍后重试");
        }
    }

    /**
     * 把相对路径解析成工作区内的规则文件，只放行受支持的规则位置：
     * <ul>
     *   <li>{@code .lunargold/rules/<文件名>.md}（单层，本应用自有目录）；</li>
     *   <li>{@code .cursor/rules/**} 下的 {@code .md} / {@code .mdc}（最多 5 层）；</li>
     *   <li>根目录规则文件 {@code .cursorrules} / {@code AGENTS.md} / {@code CLAUDE.md} /
     *       {@code .github/copilot-instructions.md}。</li>
     * </ul>
     */
    private Path resolveProjectFile(Path workspace, String relativePath) {
        if (relativePath == null || relativePath.isBlank()) {
            throw new BusinessException(ErrorCode.PARAM_INVALID, "缺少规则文件路径");
        }
        String rel = relativePath.trim().replace('\\', '/');
        if (rel.startsWith("/") || rel.contains("..")) {
            throw new BusinessException(ErrorCode.PARAM_INVALID, "规则文件路径不合法");
        }
        boolean ownDir = rel.startsWith(PROJECT_DIR + "/");
        boolean cursorDir = rel.startsWith(WorkspaceInstructionLoader.CURSOR_DIR + "/");
        boolean rootFile = WorkspaceInstructionLoader.ROOT_RULE_FILES.contains(rel);
        List<String> allowed = new ArrayList<>();
        allowed.add(PROJECT_DIR + "/<文件名>.md");
        allowed.add(WorkspaceInstructionLoader.CURSOR_DIR + "/**/*.mdc");
        allowed.addAll(WorkspaceInstructionLoader.ROOT_RULE_FILES);
        if (!ownDir && !cursorDir && !rootFile) {
            throw new BusinessException(ErrorCode.PARAM_INVALID,
                    "只能编辑规则文件：" + String.join("、", allowed));
        }
        String lower = rel.toLowerCase(Locale.ROOT);
        if (ownDir) {
            String fileName = rel.substring(PROJECT_DIR.length() + 1);
            requireFileName(fileName);
        } else if (cursorDir) {
            String rest = rel.substring(WorkspaceInstructionLoader.CURSOR_DIR.length() + 1);
            if (rest.isBlank() || rest.split("/").length > 5
                    || !(lower.endsWith(".md") || lower.endsWith(".mdc"))) {
                throw new BusinessException(ErrorCode.PARAM_INVALID,
                        "Cursor 规则路径不合法：只允许 .cursor/rules 下的 .md / .mdc");
            }
        }
        Path target = workspace.resolve(rel).normalize();
        if (!target.startsWith(workspace)) {
            throw new BusinessException(ErrorCode.PARAM_INVALID, "规则文件路径越出工作区范围");
        }
        return target;
    }

    /** 工作区必须已绑定且可访问，否则多文件读写无从落笔 */
    private Path requireWorkspace(String workspacePath) {
        if (workspacePath == null || workspacePath.isBlank()) {
            throw new BusinessException(ErrorCode.PARAM_INVALID, "当前项目还没有绑定工作区文件夹");
        }
        Path workspace;
        try {
            workspace = Path.of(workspacePath).toAbsolutePath().normalize();
        } catch (Exception e) {
            throw new BusinessException(ErrorCode.PARAM_INVALID, "工作区路径不合法");
        }
        if (!Files.isDirectory(workspace)) {
            throw new BusinessException(ErrorCode.PARAM_INVALID, "工作区文件夹不存在或不可访问");
        }
        return workspace;
    }

    // ========== DB 用户规则迁移（docs/agent-rules-files.md「迁移安全」） ==========

    /**
     * 启动时一次性迁移：用户自建 GLOBAL 规则（builtin=false 且 migrated=false）导出到全局文件。
     * 导出成功才逐条标记 migrated；失败不标记，下次启动重试，期间 DB 注入继续兜底。
     *
     * @return 本次成功迁移的规则数
     */
    public int migrateGlobalIfNeeded() {
        List<AgentRule> pending = ruleRepo.findByScopeAndBuiltin(RuleScope.GLOBAL, false).stream()
                .filter(r -> !r.isMigrated())
                .toList();
        if (pending.isEmpty()) {
            return 0;
        }
        int migrated = exportRulesToGlobal(pending);
        log.info("AgentRule GLOBAL 迁移完成：{}/{} 条已导出到 {}", migrated, pending.size(), globalFile());
        return migrated;
    }

    /**
     * PROJECT 懒迁移：构建注入时发现某项目还有未迁移的用户规则且工作区可用，导出到
     * {@code <工作区>/.lunargold/rules/migrated.md}（追加，不覆盖已有内容）。迁移成功后原实体
     * {@code migrated} 被置 true，调用方按内存状态过滤即可避免同一轮双份注入。
     *
     * @return 本次成功迁移的规则数
     */
    public int migrateProjectRulesIfNeeded(List<AgentRule> pending, String workspacePath) {
        if (pending.isEmpty() || workspacePath == null || workspacePath.isBlank()) {
            return 0;
        }
        Path target;
        try {
            Path workspace = Path.of(workspacePath).toAbsolutePath().normalize();
            if (!Files.isDirectory(workspace)) {
                return 0;
            }
            target = workspace.resolve(PROJECT_DIR).resolve(PROJECT_MIGRATED_FILE).normalize();
            if (!target.startsWith(workspace)) {
                return 0;
            }
        } catch (Exception e) {
            log.warn("项目规则迁移跳过：工作区路径非法 [{}]", e.getMessage());
            return 0;
        }

        try {
            String existing = Files.isRegularFile(target)
                    ? Files.readString(target, StandardCharsets.UTF_8)
                    : "";
            StringBuilder merged = new StringBuilder(existing == null ? "" : existing);
            int count = 0;
            for (AgentRule r : pending) {
                if (!containsRule(merged.toString(), r)) {
                    merged.append(renderRuleBlock(r));
                }
                count++;
            }
            // 先落盘成功，再标记 migrated：写失败时保持未迁移，DB 注入继续兜底
            Files.createDirectories(target.getParent());
            atomicReplace(target, merged.toString());
            for (AgentRule r : pending) {
                r.setMigrated(true);
                ruleRepo.save(r);
            }
            log.info("AgentRule PROJECT 迁移完成：{} 条已导出到 {}", count, target);
            return count;
        } catch (Exception e) {
            log.warn("项目规则迁移失败（DB 注入继续兜底）: target={}, error={}",
                    workspacePath, e.getMessage());
            return 0;
        }
    }

    /** 追加进缺省全局文件；文件写入成功后才逐条标记 migrated，写失败保持未迁移 */
    private int exportRulesToGlobal(List<AgentRule> pending) {
        try {
            Path target = globalFile();
            String existing = Files.isRegularFile(target)
                    ? Files.readString(target, StandardCharsets.UTF_8)
                    : "";
            StringBuilder merged = new StringBuilder(existing == null ? "" : existing);
            for (AgentRule r : pending) {
                if (!containsRule(merged.toString(), r)) {
                    merged.append(renderRuleBlock(r));
                }
            }
            Files.createDirectories(rulesDir);
            atomicReplace(target, merged.toString());
            for (AgentRule r : pending) {
                r.setMigrated(true);
                ruleRepo.save(r);
            }
            return pending.size();
        } catch (Exception e) {
            log.warn("AgentRule GLOBAL 迁移失败（DB 注入继续兜底）: {}", e.getMessage());
            return 0;
        }
    }

    /**
     * 规则块渲染：启用规则导出为正文；停用规则进「归档」小节——内容不丢但要和正文区分开，
     * 模型不会把归档区当成有效指令，用户想启用时把它移回正文即可。
     */
    private String renderRuleBlock(AgentRule r) {
        String content = r.getContent() == null ? "" : r.getContent().trim();
        String name = r.getName() == null ? "未命名规则" : r.getName();
        StringBuilder sb = new StringBuilder();
        if (r.isEnabled()) {
            sb.append("\n<!-- migrated from app DB: ").append(name).append(" -->\n");
            sb.append("## ").append(name).append('\n');
            sb.append(content).append('\n');
        } else {
            sb.append("\n<!-- migrated from app DB: ").append(name).append("（迁移时未启用，如需启用请移入正文） -->\n");
            sb.append("### ").append(name).append("（未启用）\n");
            sb.append(content).append('\n');
        }
        return sb.toString();
    }

    /** 防止标记失败后重试时重复追加：按规则正文判断文件里是否已有这条 */
    private boolean containsRule(String fileContent, AgentRule r) {
        String content = r.getContent();
        return content != null && !content.isBlank() && fileContent.contains(content.trim());
    }
}
