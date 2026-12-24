package com.capsule.agentkey.tool;

import com.capsule.agentkey.config.Capability;
import com.capsule.agentkey.entity.PendingFileChange;
import com.capsule.agentkey.entity.Project;
import com.capsule.agentkey.repository.PendingFileChangeRepository;
import com.capsule.agentkey.service.CommandService;
import com.capsule.agentkey.service.ProjectService;
import com.capsule.agentkey.service.WorkspaceIgnoreRules;
import com.capsule.agentkey.util.SimpleDiff;
import com.fasterxml.jackson.databind.JsonNode;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.*;
import java.util.stream.Stream;

/** 在工作区内执行终端命令（构建、测试、脚本），带白名单与超时保护 */
@Component
@Slf4j
public class RunCommandTool implements BaseTool {

    private final ProjectService projectService;
    private final CommandService commandService;
    private final PendingFileChangeRepository changeRepo;

    private static final String SIDE_EFFECT_NOTICE =
            "仅工作区内可识别的文本文件变更可撤回；此命令的网络、数据库、外部服务及工作区外副作用不可撤回。";

    /** 执行模式决定给模型的说明：shell 允许管道/串联/内联脚本，restricted 不允许 */
    @org.springframework.beans.factory.annotation.Value("${workspace.command.mode:restricted}")
    private String commandMode = "restricted";

    /** 沙箱档位只影响描述文案（P2-1）；执行路径在 P2-2 接入，测试手动构造时为 null */
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private com.capsule.agentkey.service.sandbox.SandboxSettings sandboxSettings;

    /** blob 化：Spring 注入后命令副作用新记录改存旧内容 blob；单测手工 new 时保持旧全文路径 */
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private com.capsule.agentkey.service.FileBlobStore blobStore;

    public void setBlobStore(com.capsule.agentkey.service.FileBlobStore blobStore) {
        this.blobStore = blobStore;
    }

    /** 依赖/构建产物目录统一由 WorkspaceIgnoreRules 跳过，避免「改了 3000 个文件」的噪音 */

    /** 命令前后快照的规模上限：工作区再大也不会扫全盘 */
    private static final int MAX_SNAPSHOT_FILES = 4000;
    private static final int MAX_SNAPSHOT_DEPTH = 6;
    private static final int MAX_REPORTED_CHANGES = 60;
    private static final long MAX_REVERT_BYTES = 512L * 1024;
    private static final long MAX_SNAPSHOT_CONTENT_BYTES = 16L * 1024 * 1024;

    public RunCommandTool(ProjectService projectService, CommandService commandService,
                          PendingFileChangeRepository changeRepo) {
        this.projectService = projectService;
        this.commandService = commandService;
        this.changeRepo = changeRepo;
    }

    @Override
    public String getName() { return "run_command"; }

    @Override
    public Capability requiredCapability() { return Capability.COMMAND_EXEC; }

    @Override
    public String getDescription() {
        String osInfo = System.getProperty("os.name", "");
        boolean windows = osInfo.toLowerCase(Locale.ROOT).contains("win");
        String shellHint = windows
                ? "当前运行环境：Windows，shell 为 cmd.exe。"
                        + "不要使用 ls/wc/tail/cat/grep/find 等 Unix 命令（cmd.exe 不支持）。"
                        + "浏览目录用 list_dir，读文件用 read_file，统计行数用 read_file（带行号）或 python -c。"
                        + "如需执行脚本，用 python -c \"...\" 或 node -e \"...\"。"
                : "当前运行环境：类 Unix（" + osInfo + "），shell 为 /bin/sh。";
        if (shellMode()) {
            return shellHint + "在项目工作区内执行终端命令（由系统 shell 解释）。用途：构建（mvn/gradle/npm build）、"
                    + "测试（mvn test/npm test）、查看版本（mvn -version/node -v）、"
                    + "启动开发服务器（npm run dev）、git 状态等。"
                    + "规则：\n"
                    + "1. 直接写完整命令，可使用管道（|）、串联（&& 或 ;）、重定向（>）与内联脚本（如 python -c）\n"
                    + "2. 命令需命中允许列表；拒绝列表中的危险命令会被直接拦截\n"
                    + "3. 默认 120 秒超时，构建/测试类命令请显式传 timeout=300（最大 600）\n"
                    + "4. 执行前可能需要用户审批；被拒绝时请换方案，不要重复提交同一条命令\n"
                    + "5. 命令失败会返回退出码和输出，请据此修复后重试\n"
                    + "6. 浏览目录或读文件请用 list_dir / read_file，不要用 dir/cat/ls\n"
                    + "7. 删除文件或目录请用 delete_file，不要用 rm/del/rd\n"
                    + "8. 调用时请用 reason 简短说明为什么要执行这条命令（会展示给用户，如「运行测试验证改动」）"
                    + sandboxHint();
        }
        return shellHint + "在项目工作区内执行终端命令。用途：构建（mvn/gradle/npm build）、"
                + "测试（mvn test/npm test）、查看版本（mvn -version/node -v）、"
                + "启动开发服务器（npm run dev）、git 状态等。"
                + "规则：\n"
                + "1. 直接写程序名，**不要加 shell 包装器**：\n"
                + "   ❌ cmd /c mvn clean package  ❌ bash mvn clean package\n"
                + "   ✅ mvn clean package\n"
                + "   Windows/macOS/Linux 自动找 .cmd/.exe 后缀变体\n"
                + "2. 只允许安全的开发工具：npm/node/pnpm/yarn/git/mvn/java/python/go/pip/gradle 等\n"
                + "3. 默认 120 秒超时，构建/测试类命令请显式传 timeout=300（最大 600）\n"
                + "4. 不支持管道(|)、重定向(>)、命令串联(&& 或 ;)；多条命令请分多次调用本工具\n"
                + "5. 命令失败会返回退出码和输出，请据此修复后重试\n"
                + "6. 浏览目录或读文件请用 list_dir / read_file，不要用 dir/cat/ls\n"
                + "7. 删除文件或目录请用 delete_file，不要用 rm/del/rd\n"
                + "8. 调用时请用 reason 简短说明为什么要执行这条命令（会展示给用户，如「运行测试验证改动」）"
                + sandboxHint();
    }

    /** full 档返回空串，保持既有描述不变 */
    private String sandboxHint() {
        return sandboxSettings == null ? "" : sandboxSettings.toolHint();
    }

    private boolean shellMode() {
        return "shell".equalsIgnoreCase(commandMode == null ? "" : commandMode.trim());
    }

    @Override
    public Map<String, Object> getParametersSchema() {
        Map<String, Object> schema = new HashMap<>();
        schema.put("type", "object");
        Map<String, Object> props = new HashMap<>();

        Map<String, Object> command = new HashMap<>();
        command.put("type", "string");
        command.put("description", shellMode()
                ? "完整命令行，由系统 shell 解释，可用管道、串联与内联脚本，如 'npm test && npm run build'"
                : "完整命令行，不含 shell 管道或重定向，如 'npm run build'");
        props.put("command", command);

        Map<String, Object> cwd = new HashMap<>();
        cwd.put("type", "string");
        cwd.put("description", "相对工作区根目录的执行目录，如 'frontend'；留空表示根目录");
        props.put("cwd", cwd);

        Map<String, Object> timeout = new HashMap<>();
        timeout.put("type", "integer");
        timeout.put("description", "超时秒数，默认 60，最大 300；构建类命令可适当调大");
        props.put("timeout", timeout);

        Map<String, Object> reason = new HashMap<>();
        reason.put("type", "string");
        reason.put("description", "为什么要执行这条命令（简短目的说明，会展示给用户），如「运行单元测试验证修改」");
        props.put("reason", reason);

        schema.put("properties", props);
        schema.put("required", new String[]{"command"});
        return schema;
    }

    /**
     * 审批前预检：命令语法、白名单、路径这类确定性错误直接回给模型，不弹审批。
     * 否则用户批准了一条注定执行不了的命令，还得再看一次报错。
     */
    @Override
    public String preflight(JsonNode arguments) {
        WorkspaceContext ctx = WorkspaceContext.get();
        if (ctx == null) {
            return null;
        }
        try {
            Project p = projectService.getOwned(ctx.userId(), ctx.projectId());
            if (p.getWorkspacePath() == null) {
                return null;
            }
            String command = arguments.path("command").asText("");
            String cwd = arguments.path("cwd").asText(null);
            if (cwd != null && (cwd.isBlank() || ".".equals(cwd) || "null".equalsIgnoreCase(cwd))) {
                cwd = null;
            }
            commandService.validate(p.getWorkspacePath(), command, cwd);
            return null;
        } catch (Exception e) {
            return e.getMessage();
        }
    }

    @Override
    public ToolResult execute(JsonNode arguments) {
        try {
            WorkspaceContext ctx = WorkspaceContext.get();
            if (ctx == null) return ToolResult.fail("工作区上下文丢失");
            Project p = projectService.getOwned(ctx.userId(), ctx.projectId());
            if (p.getWorkspacePath() == null) return ToolResult.fail("项目未绑定工作区，请先在项目设置中选择文件夹");

            String command = arguments.path("command").asText("");
            String cwd = arguments.path("cwd").asText(null);
            if (cwd != null && (cwd.isBlank() || ".".equals(cwd) || "null".equalsIgnoreCase(cwd))) {
                cwd = null;
            }
            int timeout = arguments.path("timeout").asInt(0);

            long start = System.currentTimeMillis();
            Map<String, FileStamp> before = snapshot(p.getWorkspacePath());
            CommandService.CommandResult r;
            try {
                r = commandService.run(
                        p.getWorkspacePath(), command, cwd, timeout <= 0 ? null : timeout, ctx.cancelled());
            } catch (Exception e) {
                String notice = recordCommandChanges(p.getWorkspacePath(), before);
                return withNotice(ToolResult.fail(e.getMessage()), notice);
            }
            String notice = recordCommandChanges(p.getWorkspacePath(), before);

            String body = format(command, r);
            ToolResult result;
            if (r.cancelled()) {
                result = ToolResult.fail("命令已被用户停止执行\n" + body);
            } else if (r.timedOut()) {
                result = ToolResult.fail("命令超时被终止，请缩小执行范围或调大 timeout\n" + body);
            } else if (r.exitCode() != 0) {
                result = ToolResult.fail("命令执行失败（退出码 " + r.exitCode() + "）\n" + body);
            } else {
                result = ToolResult.ok(body, System.currentTimeMillis() - start);
            }
            return withNotice(result, notice);
        } catch (Exception e) {
            return ToolResult.fail(e.getMessage());
        }
    }

    /** null content 表示文件可读元数据、但不是可安全保存的 UTF-8 文本或超出内容预算。 */
    private record FileStamp(long mtime, long size, String content) {
    }

    private record DetectedChange(String path, String action, FileStamp before, FileStamp after) {
    }

    private Map<String, FileStamp> snapshot(String workspaceRoot) {
        Path root = Paths.get(workspaceRoot);
        Map<String, FileStamp> map = new HashMap<>();
        long[] contentBytes = {0};
        try (Stream<Path> walk = Files.walk(root, MAX_SNAPSHOT_DEPTH)) {
            Iterator<Path> it = walk.iterator();
            while (it.hasNext() && map.size() < MAX_SNAPSHOT_FILES) {
                Path p = it.next();
                try {
                    if (Files.isSymbolicLink(p)
                            || !Files.isRegularFile(p, java.nio.file.LinkOption.NOFOLLOW_LINKS)
                            || isInSkippedDir(root, p)) {
                        continue;
                    }
                    long size = Files.size(p);
                    String content = null;
                    if (size <= MAX_REVERT_BYTES
                            && contentBytes[0] + size <= MAX_SNAPSHOT_CONTENT_BYTES) {
                        try {
                            content = Files.readString(p, java.nio.charset.StandardCharsets.UTF_8);
                            contentBytes[0] += size;
                        } catch (IOException e) {
                            // 二进制或编码不可识别：仍保留元数据用于检测，但不承诺撤回
                        }
                    }
                    map.put(relative(root, p),
                            new FileStamp(Files.getLastModifiedTime(p).toMillis(), size, content));
                } catch (IOException e) {
                    // 单个文件读不到属性就跳过，不影响命令本身的结果
                }
            }
        } catch (IOException e) {
            log.debug("工作区快照失败，跳过变更检测: {}", e.getMessage());
        }
        return map;
    }

    /** 收集并持久化命令已经造成的副作用；返回面向用户的撤回边界提示。 */
    private String recordCommandChanges(String workspaceRoot, Map<String, FileStamp> before) {
        Map<String, FileStamp> after = snapshot(workspaceRoot);
        List<DetectedChange> detected = new ArrayList<>();
        for (Map.Entry<String, FileStamp> e : after.entrySet()) {
            FileStamp old = before.get(e.getKey());
            if (old == null) {
                detected.add(new DetectedChange(e.getKey(), "create", null, e.getValue()));
            } else if (changed(old, e.getValue())) {
                detected.add(new DetectedChange(e.getKey(), "modify", old, e.getValue()));
            }
        }
        for (Map.Entry<String, FileStamp> e : before.entrySet()) {
            if (!after.containsKey(e.getKey())) {
                detected.add(new DetectedChange(e.getKey(), "delete", e.getValue(), null));
            }
        }

        StringBuilder notice = new StringBuilder(SIDE_EFFECT_NOTICE);
        if (detected.isEmpty()) {
            return notice.toString();
        }
        detected.sort(Comparator.comparing(DetectedChange::path)
                .thenComparing(DetectedChange::action));
        int tracked = Math.min(detected.size(), MAX_REPORTED_CHANGES);
        List<PendingFileChange> audits = new ArrayList<>();
        WorkspaceContext ctx = WorkspaceContext.get();
        boolean hasUnrevertible = false;
        for (int i = 0; i < tracked; i++) {
            DetectedChange change = detected.get(i);
            boolean revertible = (change.before() == null || change.before().content() != null)
                    && (change.after() == null || change.after().content() != null);
            SimpleDiff.Result diff = revertible
                    ? SimpleDiff.compute(content(change.before()), content(change.after()), 400)
                    : SimpleDiff.Result.empty();
            WorkspaceContext.recordFileChange(new FileChange(
                    change.path(), change.action(), "run_command",
                    diff.additions(), diff.deletions(), diff.text()));
            if (revertible && ctx != null && changeRepo != null) {
                try {
                    audits.add(blobStore != null
                            ? pendingBlobChange(workspaceRoot, change, diff, ctx)
                            : pendingChange(change, diff, ctx));
                } catch (Exception e) {
                    log.warn("命令文件变更快照保存失败 {}: {}", change.path(), e.getMessage());
                    hasUnrevertible = true;
                }
            } else if (!revertible) {
                hasUnrevertible = true;
            }
        }
        if (hasUnrevertible) {
            notice.append(" 部分文件内容无法安全快照，对应变更不可撤回。");
        }
        if (detected.size() > tracked) {
            notice.append(" 文件变更过多，仅前 ").append(tracked).append(" 个纳入撤回范围。");
        }
        if (!audits.isEmpty()) {
            try {
                changeRepo.saveAll(audits);
            } catch (Exception e) {
                log.warn("命令文件变更落库失败，相关变更不可撤回: {}", e.getMessage());
                notice.append(" 变更记录保存失败，本次命令的文件变更不可保证撤回。");
            }
        }
        return notice.toString();
    }

    private PendingFileChange pendingChange(DetectedChange change, SimpleDiff.Result diff,
                                            WorkspaceContext ctx) {
        PendingFileChange pfc = new PendingFileChange();
        pfc.setProjectId(ctx.projectId());
        pfc.setSessionId(ctx.sessionId());
        pfc.setTurnId(ctx.turnId());
        pfc.setUserId(ctx.userId());
        pfc.setFilePath(change.path());
        pfc.setAction(change.action());
        pfc.setSource("run_command");
        pfc.setOldContent(change.before() == null ? null : change.before().content());
        pfc.setNewContent(change.after() == null ? "" : change.after().content());
        pfc.setDiffText(diff.text());
        pfc.setAdditions(diff.additions());
        pfc.setDeletions(diff.deletions());
        return pfc;
    }

    /** 新路径：命令副作用也写入旧内容 blob，记录只保留 hash，不再写全文 */
    private PendingFileChange pendingBlobChange(String workspaceRoot, DetectedChange change,
                                                SimpleDiff.Result diff, WorkspaceContext ctx)
            throws Exception {
        PendingFileChange pfc = new PendingFileChange();
        pfc.setProjectId(ctx.projectId());
        pfc.setSessionId(ctx.sessionId());
        pfc.setTurnId(ctx.turnId());
        pfc.setUserId(ctx.userId());
        pfc.setFilePath(change.path());
        pfc.setAction(change.action());
        pfc.setSource("run_command");
        String oldBlobHash = null;
        if (change.before() != null) {
            oldBlobHash = blobStore.storeBytes(Path.of(workspaceRoot),
                    change.before().content().getBytes(java.nio.charset.StandardCharsets.UTF_8));
            pfc.setOldBlobHash(oldBlobHash);
            pfc.setOldHash(oldBlobHash);
        }
        if (change.after() != null) {
            pfc.setNewHash(com.capsule.agentkey.service.WorkspaceFileService.sha256Hex(change.after().content()));
        }
        pfc.setDiffText(diff.text());
        pfc.setAdditions(diff.additions());
        pfc.setDeletions(diff.deletions());
        return pfc;
    }

    private boolean changed(FileStamp before, FileStamp after) {
        if (before.content() != null && after.content() != null) {
            return !before.content().equals(after.content());
        }
        return before.mtime() != after.mtime() || before.size() != after.size();
    }

    private String content(FileStamp stamp) {
        return stamp == null || stamp.content() == null ? "" : stamp.content();
    }

    private ToolResult withNotice(ToolResult result, String notice) {
        result.setSideEffectNotice(notice);
        return result;
    }

    private boolean isInSkippedDir(Path root, Path file) {
        return WorkspaceIgnoreRules.isUnderIgnoredDirectory(root, file);
    }

    private String relative(Path root, Path file) {
        return root.relativize(file).toString().replace('\\', '/');
    }

    private String format(String command, CommandService.CommandResult r) {
        StringBuilder sb = new StringBuilder();
        sb.append("命令: ").append(com.capsule.agentkey.util.SensitiveDataRedactor.redactSecrets(command)).append('\n');
        sb.append("耗时: ").append(r.durationMs()).append("ms，退出码: ").append(r.exitCode()).append('\n');
        if (r.timedOut()) sb.append("已超时强制终止\n");
        if (r.cancelled()) sb.append("用户已停止\n");
        sb.append("输出:\n");
        sb.append(r.output().isBlank() ? "（无输出）"
                : com.capsule.agentkey.util.SensitiveDataRedactor.redactSecrets(r.output()));
        if (r.truncated()) sb.append("\n[输出过长，已截断]");
        return sb.toString();
    }
}
