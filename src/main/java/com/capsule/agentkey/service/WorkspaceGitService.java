package com.capsule.agentkey.service;

import com.capsule.agentkey.exception.BusinessException;
import com.fasterxml.jackson.annotation.JsonProperty;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;

/**
 * 工作区只读 Git 服务。
 *
 * <p>安全边界：
 * <ul>
 *   <li>直接通过 {@link ProcessBuilder} 传参数数组调用 git，不经过系统 shell；</li>
 *   <li>工作目录与传入路径都先经 {@link WorkspaceFileService#resolveInWorkspace} 校验，防越界；</li>
 *   <li>路径参数放在 {@code --} 之后，避免以 {@code -} 开头被 git 当成选项；</li>
 *   <li>强制 {@code GIT_OPTIONAL_LOCKS=0} 避免与用户外部 git 操作争抢 index.lock；</li>
 *   <li>5 秒超时 + 64KB 输出上限，防止大仓库/二进制 diff 拖垮服务。</li>
 * </ul>
 */
@Service
@Slf4j
public class WorkspaceGitService {

    static final long TIMEOUT_SECONDS = 5L;
    static final int MAX_OUTPUT_BYTES = 64 * 1024;
    static final String CLEAN_MESSAGE = "工作区干净（无未提交改动）";
    private static final String TRUNCATED_NOTICE = "\n…（输出已超过 64KB，已截断）";
    private static final String EMPTY_REPO_PREFIX = "No commits yet";

    private final WorkspaceFileService workspaceFileService;

    public WorkspaceGitService(WorkspaceFileService workspaceFileService) {
        this.workspaceFileService = workspaceFileService;
    }

    /** 标题栏只读 Git 摘要；isGitRepo=false 表示非 Git 目录、未安装 git、空仓库或调用超时。 */
    public record GitSummary(
            @JsonProperty("isGitRepo") boolean isGitRepo,
            @JsonProperty("branch") String branch,
            @JsonProperty("dirtyCount") int dirtyCount) {
        public static final GitSummary NOT_GIT = new GitSummary(false, null, 0);
    }

    /** 读取工作区 Git 分支与未提交改动数；任何失败都静默降级为 NOT_GIT，绝不抛出异常。 */
    public GitSummary summary(String workspaceRoot) {
        try {
            Path root = resolveRoot(workspaceRoot);
            ProcResult result = run(root, List.of("status", "--porcelain=v1", "-b"));
            if (result.timedOut() || result.exitCode() != 0) {
                return GitSummary.NOT_GIT;
            }
            List<String> lines = result.stdout().lines().filter(line -> !line.isBlank()).toList();
            if (lines.isEmpty() || !lines.get(0).startsWith("## ")) {
                return GitSummary.NOT_GIT;
            }
            String header = lines.get(0).substring(3).trim();
            if (header.startsWith(EMPTY_REPO_PREFIX)) {
                // 空仓库没有 HEAD 提交：按接口契约降级为「非 Git 仓库」形态，前端静默隐藏
                return GitSummary.NOT_GIT;
            }
            String branch;
            if (header.startsWith("HEAD (no branch)")) {
                branch = revParseShort(root);
                if (branch == null || branch.isBlank()) {
                    return GitSummary.NOT_GIT;
                }
            } else {
                int trackingIdx = header.indexOf("...");
                String namePart = trackingIdx >= 0 ? header.substring(0, trackingIdx) : header;
                branch = namePart.trim().split("\\s+")[0];
                if (branch.isEmpty() || branch.startsWith(EMPTY_REPO_PREFIX)) {
                    return GitSummary.NOT_GIT;
                }
            }
            int dirtyCount = 0;
            for (int i = 1; i < lines.size(); i++) {
                if (!lines.get(i).isBlank()) {
                    dirtyCount++;
                }
            }
            return new GitSummary(true, branch, dirtyCount);
        } catch (Exception e) {
            log.debug("读取工作区 Git 摘要失败，按非 Git 目录降级: {}", e.getMessage());
            return GitSummary.NOT_GIT;
        }
    }

    /** git status --short --branch；工作区干净时返回固定中文提示。 */
    public String status(String workspaceRoot) {
        try {
            Path root = resolveRoot(workspaceRoot);
            ProcResult result = run(root, List.of("status", "--short", "--branch"));
            ensureSucceeded(result, "读取 Git 状态失败");
            String text = result.stdout().strip();
            List<String> lines = text.lines().filter(line -> !line.isBlank()).toList();
            boolean hasChanges = lines.stream().skip(1).anyMatch(line -> !line.isBlank());
            if (!hasChanges) {
                return CLEAN_MESSAGE;
            }
            return text;
        } catch (BusinessException e) {
            throw e;
        } catch (Exception e) {
            throw new BusinessException("读取 Git 状态失败：" + safeMessage(e));
        }
    }

    /** git diff --no-color [--cached] [-- path]；路径越界抛 BusinessException。 */
    public String diff(String workspaceRoot, String relativePath, boolean staged) {
        try {
            Path root = resolveRoot(workspaceRoot);
            List<String> args = new ArrayList<>();
            args.add("diff");
            args.add("--no-color");
            if (staged) {
                args.add("--cached");
            }
            String pathArg = validatedRelativePath(root, relativePath);
            if (pathArg != null) {
                args.add("--");
                args.add(pathArg);
            }
            ProcResult result = run(root, args);
            ensureSucceeded(result, "查看 Git 差异失败");
            String text = result.stdout().strip();
            return text.isBlank() ? "没有差异" : text;
        } catch (BusinessException e) {
            throw e;
        } catch (Exception e) {
            throw new BusinessException("查看 Git 差异失败：" + safeMessage(e));
        }
    }

    /** git log --oneline --no-decorate --no-color -n <limit> [-- path]；limit 钳位在 1..30。 */
    public String log(String workspaceRoot, String relativePath, int limit) {
        try {
            Path root = resolveRoot(workspaceRoot);
            int safeLimit = limit <= 0 ? 10 : Math.max(1, Math.min(30, limit));
            List<String> args = new ArrayList<>();
            args.add("log");
            args.add("--oneline");
            args.add("--no-decorate");
            args.add("--no-color");
            args.add("-n");
            args.add(String.valueOf(safeLimit));
            String pathArg = validatedRelativePath(root, relativePath);
            if (pathArg != null) {
                args.add("--");
                args.add(pathArg);
            }
            ProcResult result = run(root, args);
            if (result.timedOut()) {
                throw new BusinessException("查看 Git 提交历史超时（5 秒）");
            }
            if (result.exitCode() != 0) {
                String detail = errorDetail(result);
                if (detail.contains("does not have any commits yet") || detail.contains("unknown revision")) {
                    throw new BusinessException("查看 Git 提交历史失败：当前仓库还没有提交记录");
                }
                throw new BusinessException("查看 Git 提交历史失败：" + detail);
            }
            String text = result.stdout().strip();
            return text.isBlank() ? "暂无提交记录" : text;
        } catch (BusinessException e) {
            throw e;
        } catch (Exception e) {
            throw new BusinessException("查看 Git 提交历史失败：" + safeMessage(e));
        }
    }

    // ==================== 内部实现 ====================

    private Path resolveRoot(String workspaceRoot) {
        if (workspaceRoot == null || workspaceRoot.isBlank()) {
            throw new BusinessException("项目未绑定工作区，无法读取 Git 状态");
        }
        Path candidate = Path.of(workspaceRoot).toAbsolutePath().normalize();
        if (!Files.isDirectory(candidate)) {
            throw new BusinessException("工作区目录不存在：" + workspaceRoot);
        }
        return workspaceFileService.resolveInWorkspace(candidate, ".");
    }

    /**
     * 校验并归一化相对路径；越界/软链逃逸由 resolveInWorkspace 拒绝。
     * 返回的路径仅作为 git 命令 {@code --} 之后的 pathspec，不参与选项解析。
     */
    private String validatedRelativePath(Path root, String relativePath) {
        if (relativePath == null || relativePath.isBlank()) {
            return null;
        }
        Path resolved = workspaceFileService.resolveInWorkspace(root, relativePath.trim());
        String rel = root.relativize(resolved).toString().replace('\\', '/');
        if (rel.isBlank() || ".".equals(rel)) {
            return null;
        }
        return rel;
    }

    private String revParseShort(Path root) {
        try {
            ProcResult result = run(root, List.of("rev-parse", "--short", "HEAD"));
            if (result.timedOut() || result.exitCode() != 0) {
                return null;
            }
            return result.stdout().strip();
        } catch (Exception e) {
            return null;
        }
    }

    private void ensureSucceeded(ProcResult result, String action) {
        if (result.timedOut()) {
            throw new BusinessException(action + "超时（5 秒）");
        }
        if (result.exitCode() != 0) {
            throw new BusinessException(action + "：" + errorDetail(result));
        }
    }

    private static String errorDetail(ProcResult result) {
        String detail = !result.stderr().isBlank() ? result.stderr().strip() : result.stdout().strip();
        if (detail.isEmpty()) {
            return "git 退出码 " + result.exitCode();
        }
        if (detail.length() > 300) {
            return detail.substring(0, 300) + "…";
        }
        return detail;
    }

    private static String safeMessage(Exception e) {
        if (e instanceof IOException && e.getMessage() != null && e.getMessage().contains("CreateProcess")) {
            return "未找到 git 命令或无法启动 git";
        }
        String message = e.getMessage();
        return message == null || message.isBlank() ? e.getClass().getSimpleName() : message;
    }

    private ProcResult run(Path root, List<String> args) throws IOException, InterruptedException {
        List<String> command = new ArrayList<>(args.size() + 1);
        command.add("git");
        command.addAll(args);
        ProcessBuilder pb = new ProcessBuilder(command);
        pb.directory(root.toFile());
        pb.redirectErrorStream(false);
        pb.environment().put("GIT_OPTIONAL_LOCKS", "0");
        pb.environment().put("GIT_TERMINAL_PROMPT", "0");
        pb.environment().put("GIT_PAGER", "cat");

        Process process = pb.start();
        try {
            process.getOutputStream().close();
        } catch (IOException ignored) {
            // git 子进程可能已退出，关闭 stdin 失败不影响只读查询
        }
        Captured[] stdoutHolder = new Captured[1];
        Captured[] stderrHolder = new Captured[1];
        Thread stdoutReader = startReader(process.getInputStream(), stdoutHolder);
        Thread stderrReader = startReader(process.getErrorStream(), stderrHolder);
        boolean finished = process.waitFor(TIMEOUT_SECONDS, TimeUnit.SECONDS);
        if (!finished) {
            process.destroyForcibly();
            process.waitFor(1, TimeUnit.SECONDS);
            joinQuietly(stdoutReader, 300);
            joinQuietly(stderrReader, 300);
            return new ProcResult(-1, "", "git 命令超时（" + TIMEOUT_SECONDS + " 秒）", true);
        }
        joinQuietly(stdoutReader, 1000);
        joinQuietly(stderrReader, 1000);
        Captured stdout = stdoutHolder[0] == null ? Captured.EMPTY : stdoutHolder[0];
        Captured stderr = stderrHolder[0] == null ? Captured.EMPTY : stderrHolder[0];
        return new ProcResult(
                process.exitValue(),
                decode(stdout),
                decode(stderr),
                false);
    }

    private static Thread startReader(InputStream stream, Captured[] holder) {
        Thread thread = new Thread(() -> {
            try {
                holder[0] = drain(stream, MAX_OUTPUT_BYTES);
            } catch (IOException ignored) {
                holder[0] = Captured.EMPTY;
            }
        }, "workspace-git-reader");
        thread.setDaemon(true);
        thread.start();
        return thread;
    }

    private static void joinQuietly(Thread thread, long millis) {
        try {
            thread.join(millis);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    /** 读取流并最多保留 limit 字节；超过上限继续排空管道，避免子进程阻塞。 */
    private static Captured drain(InputStream in, int limit) throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        byte[] buffer = new byte[4096];
        int total = 0;
        boolean truncated = false;
        int read;
        while ((read = in.read(buffer)) != -1) {
            if (total < limit) {
                int take = Math.min(read, limit - total);
                out.write(buffer, 0, take);
                total += take;
                if (take < read) {
                    truncated = true;
                }
            } else {
                truncated = true;
            }
        }
        return new Captured(out.toByteArray(), truncated);
    }

    private static String decode(Captured captured) {
        String text = new String(captured.bytes(), StandardCharsets.UTF_8);
        if (captured.truncated()) {
            // 截断点可能落在多字节字符中间，去掉尾部替换符避免产生乱码
            if (!text.isEmpty() && text.charAt(text.length() - 1) == '\uFFFD') {
                text = text.substring(0, text.length() - 1);
            }
            text = text + TRUNCATED_NOTICE;
        }
        return text;
    }

    private record Captured(byte[] bytes, boolean truncated) {
        static final Captured EMPTY = new Captured(new byte[0], false);
    }

    private record ProcResult(int exitCode, String stdout, String stderr, boolean timedOut) {}
}
