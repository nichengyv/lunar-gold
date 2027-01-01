package com.capsule.agentkey.service;

import com.capsule.agentkey.exception.BusinessException;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * B6b：WorkspaceGitService 只读 Git 能力测试（真实临时仓库，缺 git 时跳过）。
 */
class WorkspaceGitServiceTest {

    @TempDir
    Path tempDir;

    private WorkspaceGitService service;

    @BeforeEach
    void setUp() {
        Assumptions.assumeTrue(gitAvailable(), "本机未安装 git，跳过 WorkspaceGitServiceTest");
        service = new WorkspaceGitService(new WorkspaceFileService());
    }

    @Test
    void 非Git目录与不存在的目录均降级返回isGitRepoFalse() throws Exception {
        Path plain = Files.createDirectories(tempDir.resolve("plain"));

        WorkspaceGitService.GitSummary summary = service.summary(plain.toString());
        WorkspaceGitService.GitSummary missing = service.summary(tempDir.resolve("not-exists").toString());

        assertFalse(summary.isGitRepo());
        assertEquals(null, summary.branch());
        assertEquals(0, summary.dirtyCount());
        assertFalse(missing.isGitRepo());
        assertEquals(0, missing.dirtyCount());
    }

    @Test
    void 干净仓库返回当前分支且dirtyCount为零() throws Exception {
        Path repo = initRepo();

        WorkspaceGitService.GitSummary summary = service.summary(repo.toString());

        assertTrue(summary.isGitRepo());
        assertEquals("main", summary.branch());
        assertEquals(0, summary.dirtyCount());
        assertEquals(WorkspaceGitService.CLEAN_MESSAGE, service.status(repo.toString()));
    }

    @Test
    void 修改暂存与未跟踪文件均计入dirtyCount() throws Exception {
        Path repo = initRepo();
        Files.writeString(repo.resolve("a.txt"), "changed\n");
        Files.writeString(repo.resolve("untracked.txt"), "new\n");
        runGit(repo, "add", "a.txt");

        WorkspaceGitService.GitSummary summary = service.summary(repo.toString());

        assertTrue(summary.isGitRepo());
        assertEquals(2, summary.dirtyCount());
        String status = service.status(repo.toString());
        assertTrue(status.contains("a.txt"));
        assertTrue(status.contains("untracked.txt"));
    }

    @Test
    void diff支持相对路径与暂存区() throws Exception {
        Path repo = initRepo();
        Files.writeString(repo.resolve("a.txt"), "changed-v1\n");

        String unstaged = service.diff(repo.toString(), "a.txt", false);
        assertTrue(unstaged.contains("+changed-v1"));
        assertEquals("没有差异", service.diff(repo.toString(), "a.txt", true));

        runGit(repo, "add", "a.txt");
        String staged = service.diff(repo.toString(), "a.txt", true);
        assertTrue(staged.contains("+changed-v1"));
    }

    @Test
    void log支持相对路径与limit钳位() throws Exception {
        Path repo = initRepo();
        Files.writeString(repo.resolve("a.txt"), "second\n");
        runGit(repo, "add", "a.txt");
        runGit(repo, "commit", "-m", "second commit");
        Files.writeString(repo.resolve("a.txt"), "third\n");
        runGit(repo, "add", "a.txt");
        runGit(repo, "commit", "-m", "third commit");
        Files.writeString(repo.resolve("other.txt"), "other\n");
        runGit(repo, "add", "other.txt");
        runGit(repo, "commit", "-m", "other commit");

        String fileLog = service.log(repo.toString(), "a.txt", 10);
        assertTrue(fileLog.contains("third commit"));
        assertTrue(fileLog.contains("second commit"));
        assertTrue(fileLog.contains("initial commit"));
        assertFalse(fileLog.contains("other commit"));

        String limited = service.log(repo.toString(), null, 2);
        assertEquals(2, limited.lines().count());
        assertEquals(1, service.log(repo.toString(), null, 1).lines().count());
        // 0 回落到默认 10，100 钳位到 30，都不抛异常
        assertDoesNotThrow(() -> service.log(repo.toString(), null, 0));
        assertDoesNotThrow(() -> service.log(repo.toString(), null, 100));
    }

    @Test
    void 越界路径被拒绝且短横线开头路径不会被当成git选项() throws Exception {
        Path repo = initRepo();
        Files.writeString(repo.resolve("a.txt"), "changed\n");

        assertThrows(BusinessException.class, () -> service.diff(repo.toString(), "../outside.txt", false));
        assertThrows(BusinessException.class, () -> service.log(repo.toString(), "../outside.txt", 5));

        String weird = "--output=evil.diff";
        assertFalse(Files.exists(repo.resolve("evil.diff")));
        String diffResult = assertDoesNotThrow(() -> service.diff(repo.toString(), weird, false));
        assertEquals("没有差异", diffResult);
        assertFalse(Files.exists(repo.resolve("evil.diff")));
        assertFalse(Files.exists(tempDir.resolve("evil.diff")));

        assertDoesNotThrow(() -> service.log(repo.toString(), "--output=evil.log", 5));
        assertFalse(Files.exists(repo.resolve("evil.log")));
        assertFalse(Files.exists(tempDir.resolve("evil.log")));
    }

    @Test
    void 巨大diff输出硬截断在64KB附近() throws Exception {
        Path repo = initRepo();
        Files.writeString(repo.resolve("big.txt"), "small\n");
        runGit(repo, "add", "big.txt");
        runGit(repo, "commit", "-m", "add big");
        String huge = "x".repeat(100_000) + "\n";
        Files.writeString(repo.resolve("big.txt"), huge);

        String result = service.diff(repo.toString(), "big.txt", false);

        assertTrue(result.contains("截断"));
        int bytes = result.getBytes(StandardCharsets.UTF_8).length;
        assertTrue(bytes <= WorkspaceGitService.MAX_OUTPUT_BYTES + 128,
                "输出应被限制在 64KB 附近，实际 " + bytes);
    }

    @Test
    void 空仓库降级为非Git且log给出清晰错误() throws Exception {
        Path repo = Files.createDirectories(tempDir.resolve("empty-repo"));
        runGit(repo, "init");

        WorkspaceGitService.GitSummary summary = service.summary(repo.toString());

        assertFalse(summary.isGitRepo());
        assertEquals(null, summary.branch());
        assertEquals(0, summary.dirtyCount());
        BusinessException error = assertThrows(BusinessException.class,
                () -> service.log(repo.toString(), null, 5));
        assertTrue(error.getMessage().contains("还没有提交记录"));
    }

    @Test
    void 游离HEAD返回短SHA作为分支名() throws Exception {
        Path repo = initRepo();
        runGit(repo, "checkout", "--detach", "HEAD");
        String expected = runGit(repo, "rev-parse", "--short", "HEAD").strip();

        WorkspaceGitService.GitSummary summary = service.summary(repo.toString());

        assertTrue(summary.isGitRepo());
        assertEquals(expected, summary.branch());
    }

    private Path initRepo() throws Exception {
        Path repo = Files.createDirectories(tempDir.resolve("repo"));
        runGit(repo, "init");
        runGit(repo, "symbolic-ref", "HEAD", "refs/heads/main");
        runGit(repo, "config", "user.name", "B6b Test");
        runGit(repo, "config", "user.email", "b6b@example.com");
        runGit(repo, "config", "commit.gpgsign", "false");
        Files.writeString(repo.resolve("a.txt"), "line1\nline2\n");
        runGit(repo, "add", ".");
        runGit(repo, "commit", "-m", "initial commit");
        return repo;
    }

    private static String runGit(Path dir, String... args) throws Exception {
        List<String> command = new ArrayList<>();
        command.add("git");
        command.addAll(Arrays.asList(args));
        ProcessBuilder pb = new ProcessBuilder(command);
        pb.directory(dir.toFile());
        pb.redirectErrorStream(true);
        pb.environment().put("GIT_OPTIONAL_LOCKS", "0");
        Process process = pb.start();
        String output = new String(process.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        assertTrue(process.waitFor(15, TimeUnit.SECONDS), "git 命令超时: " + command);
        assertEquals(0, process.exitValue(), "git 命令失败: " + command + " -> " + output);
        return output;
    }

    private static boolean gitAvailable() {
        try {
            Process process = new ProcessBuilder("git", "--version")
                    .redirectErrorStream(true)
                    .start();
            return process.waitFor(5, TimeUnit.SECONDS) && process.exitValue() == 0;
        } catch (Exception e) {
            return false;
        }
    }
}
