package com.capsule.agentkey.service;

import com.capsule.agentkey.exception.BusinessException;
import com.capsule.agentkey.service.sandbox.ProcessSandbox;
import com.capsule.agentkey.service.sandbox.ProjectSandboxConfig;
import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.annotation.PostConstruct;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.Charset;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * 工作区终端命令执行器（沙箱）。
 *
 * 五道限制：
 * 1. 程序白名单：只允许 npm / node / git / mvn / python 等开发工具，
 *    rm、del、sh、powershell 这类破坏性程序一律拒绝；
 * 2. 工作目录必须落在工作区内（复用 WorkspaceFileService.resolveInWorkspace 的越界校验）；
 * 3. 超时强制终止整棵进程树，避免 build 卡死把会话拖到 SSE 超时；
 * 4. 输出截断，防止一次 build 日志把模型上下文撑爆。
 * 5. 【P4-01】Windows 下把进程挂进 Job Object，句柄关闭由内核回收整棵进程树
 *    （含脱离父进程的后台 daemon），并限制单进程内存与 Job 内进程数。
 *
 * 另外：命令不经过 shell 解释。自己分词后直接交给 ProcessBuilder，
 * 因此 "&&"、"|"、">" 都不会被当成管道/重定向执行（含这些字符的参数直接拒绝）。
 */
@Service
@Slf4j
public class CommandService {

    @Value("${workspace.command.enabled:true}")
    private boolean enabled;

    @Value("${workspace.command.timeout-seconds:60}")
    private int defaultTimeoutSeconds;

    @Value("${workspace.command.max-timeout-seconds:300}")
    private int maxTimeoutSeconds;

    @Value("${workspace.command.max-output-bytes:8192}")
    private int maxOutputBytes;

    @Value("${workspace.command.allowed:npm,npx,node,pnpm,yarn,poetry,uv,git,mvn,mvnw,java,javac,gradle,gradlew,python,python3,pip,pip3,pytest,go,dotnet,cargo,make,cmake,tsc,vite}")
    private String allowedRaw;

    /**
     * JDK / Maven 安装目录：IDEA 能编译不代表它们在系统 PATH 里
     * （IDEA 用自己的 bundled Maven 和项目 SDK），所以这里允许显式指定。
     * 为空时回退到 JAVA_HOME / MAVEN_HOME / M2_HOME 环境变量，再回退到 PATH。
     */
    @Value("${workspace.command.java-home:}")
    private String javaHomeRaw;

    @Value("${workspace.command.maven-home:}")
    private String mavenHomeRaw;

    /** 额外参与程序查找的目录，多个用系统路径分隔符（Windows 为分号） */
    @Value("${workspace.command.extra-path:}")
    private String extraPathRaw;

    /** 执行模式：shell=整条命令交给系统 shell（管道/串联/内联脚本都可用）；
     * restricted=token 化 + 程序白名单。默认 restricted，桌面端在 application-desktop.yml 切到 shell；
     * Web、多租户与测试保持 restricted，兜底不暴露 shell 能力。
     */
    @Value("${workspace.command.mode:restricted}")
    private String commandMode = "restricted";

    /** Windows 下使用的 shell：cmd / powershell；POSIX 固定 /bin/sh */
    @Value("${workspace.command.shell-type:cmd}")
    private String commandShell = "cmd";

    /** shell 模式的允许/拒绝规则；允许列表留空时回落 ShellCommandPolicy 的默认值 */
    @Value("${workspace.command.allow:}")
    private String shellAllowRaw = "";

    @Value("${workspace.command.deny:}")
    private String shellDenyRaw = "";

    /** 用户级允许/拒绝列表（P1-4）；测试手动 new 时为 null，回落到上面的配置 */
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private CommandSettingsService commandSettingsService;

    /** 项目级沙箱配置（`.lunargold/sandbox.json`）解析 */
    private static final ObjectMapper SANDBOX_JSON = new ObjectMapper();

    /** 项目级沙箱配置相对工作区根的路径 */
    private static final String SANDBOX_CONFIG_PATH = ".lunargold/sandbox.json";

    /** 命令字符串本身的上限，避免异常输入 */
    private static final int MAX_COMMAND_LENGTH = 1000;

    /** shell 元字符：不经过 shell 也拒绝，防止程序把它当参数再拼进子命令 */
    private static final String SHELL_META = "&|<>^;`\n\r";

    /** 必须命中白名单，否则拒绝。白名单故意不放 shell 包装器（cmd/powershell/sh）——
     * 因为本服务不经过 shell 解释，直接 ProcessBuilder 起进程；
     * Agent 只要传 "mvn clean package" 而不是 "cmd /c mvn clean package" 就行，
     * Windows 上会自动在 PATH 里找 .cmd/.exe 变体。 */
    private static final Set<String> SHELL_WRAPPERS = Set.of(
            "cmd", "cmd.exe", "command.com",
            "powershell", "powershell.exe", "pwsh", "pwsh.exe",
            "sh", "bash", "zsh", "fish", "dash", "busybox");

    /** 解释器白名单里的 eval 程序：eval 参数会绕过白名单再执行任意命令 */
    private static final Set<String> INTERPRETERS = Set.of(
            "node", "nodejs", "npm", "npx", "pnpm", "yarn",
            "python", "python3", "pypy", "pypy3", "pip", "pip3",
            "ruby", "perl", "php", "java", "javac", "groovy");

    /** 解释器的 eval 形参数 */
    private static final Set<String> EVAL_FLAGS = Set.of(
            "-e", "--eval", "-c", "--command", "-r", "--run", "-R");

    /** 禁止 git 破坏性子命令（在 git 白名单下拦截具体子命令，避免误伤正常开发） */
    private static final Set<String> DANGEROUS_GIT_SUBS = Set.of(
            "push", "reset", "checkout", "clean", "revert", "am");

    /** 程序自身的路径参数：这些命令允许绝对路径（mvn -f /some/path, git -C /some/path） */
    private static final Set<String> PROGRAMS_ALLOWING_ABS_PATH = Set.of(
            "mvn", "mvnw", "java", "javac", "git", "go", "dotnet", "cargo", "cmake", "make");

    /** 系统敏感路径前缀：即使白名单里的工具也不允许读写这些位置 */
    private static final Set<String> SENSITIVE_PATH_PREFIXES = Set.of(
            "/etc", "/root", "/var", "/proc", "/sys", "/dev", "/boot", "/srv");

    /** C3: Docker 沙箱镜像（Linux 容器里执行命令）——默认 alpine:latest，可通过配置覆盖 */
    @Value("${workspace.command.docker.image:alpine:latest}")
    private String dockerImage = "alpine:latest";

    /** C3: Docker 沙箱开关——auto=自动检测 Docker daemon 是否在线，always/never=强制 */
    @Value("${workspace.command.docker.mode:auto}")
    private String dockerMode = "auto";

    /** C3: Docker daemon 是否可用（启动时探测一次，失败则整个会话 fallback 宿主） */
    private boolean dockerAvailable = false;

    private final WorkspaceFileService workspaceFileService;

    /** P4-01：OS 级沙箱（Windows Job Object），不支持的平台内部退化为 NOOP */
    private final ProcessSandbox processSandbox;

    public CommandService(WorkspaceFileService workspaceFileService, ProcessSandbox processSandbox) {
        this.workspaceFileService = workspaceFileService;
        this.processSandbox = processSandbox;
    }

    /** 启动时探测 Docker daemon——只测一次，避免每次 run() 都 fork 进程 */
    @PostConstruct
    void probeDocker() {
        boolean windows = System.getProperty("os.name", "").toLowerCase(Locale.ROOT).contains("win");
        if (windows) {
            log.info("C3 沙箱: 当前 Windows 环境，Docker Linux 容器无法运行宿主 .exe 工具链，跳过 Docker 探测");
            return;
        }
        try {
            ProcessBuilder probe = new ProcessBuilder("docker", "info").redirectErrorStream(true);
            sanitizeEnvironment(probe);
            Process p = probe.start();
            boolean ok = p.waitFor(3, TimeUnit.SECONDS) && p.exitValue() == 0;
            dockerAvailable = ok;
            if (ok) {
                log.info("C3 沙箱: Docker daemon 在线，run_command 将在容器内执行 (image={})", dockerImage);
            } else {
                log.info("C3 沙箱: Docker daemon 不可用，run_command 走宿主进程（可启动 Docker Desktop 后生效）");
            }
        } catch (Exception e) {
            log.info("C3 沙箱: Docker 未安装 ({})，run_command 走宿主进程", e.getMessage());
        }
    }

    /** 启动时打印一次工具链位置，找不到时日志里能直接看到原因，不用等用户跑命令才发现 */
    @PostConstruct
    void logToolchain() {
        Path javaHome = resolveJavaHome();
        Path mavenHome = resolveMavenHome();
        log.info("终端工具链: java-home={}, maven-home={}",
                javaHome == null ? "未找到（java 只能走 PATH）" : javaHome,
                mavenHome == null ? "未找到（mvn 只能走 PATH）" : mavenHome);
    }

    /** 命令执行结果 */
    public record CommandResult(int exitCode, String output, boolean truncated,
                                boolean timedOut, boolean cancelled, long durationMs) {}

    /** M2：后台命令启动句柄；stdin 保持打开以支持交互输入，sandboxHandle 在停止/退出时关闭 */
    public record BackgroundProcess(Process process, ProcessSandbox.Handle sandboxHandle) {}

    /**
     * 在工作区内执行一条命令。
     *
     * @param workspaceRoot 工作区根目录
     * @param command       完整命令行，如 "npm run build"
     * @param cwd           相对工作区的执行目录，空则根目录
     * @param timeoutSeconds 超时秒数，null 用默认值
     * @param cancelled     用户显式停止标记（断流不会置位），运行中每 200ms 检查一次
     */
    public CommandResult run(String workspaceRoot, String command, String cwd,
                             Integer timeoutSeconds, AtomicBoolean cancelled) {
        if (!enabled) {
            throw new BusinessException("终端命令执行已被管理员禁用");
        }
        if (command == null || command.isBlank()) {
            throw new BusinessException("命令不能为空");
        }
        boolean shellMode = shellMode();
        int maxLength = shellMode ? ShellCommandPolicy.MAX_COMMAND_LENGTH : MAX_COMMAND_LENGTH;
        if (command.length() > maxLength) {
            throw new BusinessException("命令过长，请拆分成多条更小的命令");
        }

        Path root = Paths.get(workspaceRoot);
        Path workDir = workspaceFileService.resolveInWorkspace(root, cwd);
        if (!Files.isDirectory(workDir)) {
            throw new BusinessException("执行目录不存在：" + (cwd == null ? "." : cwd));
        }

        // 项目级沙箱配置（.lunargold/sandbox.json）可覆盖全局 network；未配置则用全局值
        boolean effectiveNetwork = resolveNetworkAllowed(root);

        int timeout = clampTimeout(timeoutSeconds);

        // C3: Docker 沙箱——daemon 可用且不是 Windows 时，在容器里执行
        ProcessBuilder pb = null;
        if (shellMode) {
            // 安全边界：审批 + 拒绝规则硬拦截 + 未命中允许列表转审批；命令原样交给 shell，不再做参数级过滤
            checkShellPolicy(command);
            if (shouldUseDocker()) {
                pb = buildDockerShellProcessBuilder(workDir, command, effectiveNetwork);
                log.info("C3 沙箱模式: docker run /bin/sh -c (image={})", dockerImage);
            } else {
                pb = buildShellProcessBuilder(command, workDir);
            }
        } else {
            Prepared prepared = prepare(root, command, workDir);
            List<String> tokens = prepared.tokens();
            Path executable = prepared.executable();
            if (shouldUseDocker()) {
                pb = buildDockerProcessBuilder(workDir, tokens, timeout, effectiveNetwork);
                log.info("C3 沙箱模式: docker run (image={})", dockerImage);
            } else {
                pb = buildHostProcessBuilder(executable, tokens, workDir);
            }
        }

        long start = System.currentTimeMillis();
        Process process;
        try {
            process = pb.start();
            // 立刻关闭 stdin：子进程若尝试读输入会收到 EOF 而不是挂起
            process.getOutputStream().close();
        } catch (IOException e) {
            throw new BusinessException("命令启动失败：" + e.getMessage());
        }

        // P4-01：挂进 OS 级沙箱。句柄 close() 时由内核回收整棵进程树，
        // 覆盖 descendants() 枚举不到的后台 daemon；接入失败会退化为 NONE，不影响命令本身。
        ProcessSandbox.Handle sandboxHandle = processSandbox.attach(process);

        log.info("执行命令: {} (cwd={}, timeout={}s)",
                com.capsule.agentkey.util.SensitiveDataRedactor.redact(command),
                cwd == null ? "." : cwd, timeout);

        // 启动成功后再取最终引用：process 在分支里可能被赋值多次，lambda 需要 effectively final
        final Process running = process;
        StringBuilder output = new StringBuilder();
        AtomicBoolean truncated = new AtomicBoolean(false);
        Thread reader = new Thread(() -> readOutput(running.getInputStream(), output, truncated),
                "cmd-output-" + running.pid());
        reader.setDaemon(true);
        reader.start();

        boolean timedOut = false;
        boolean stopped = false;
        int exitCode = -1;
        try {
            try {
                while (true) {
                    if (running.waitFor(200, TimeUnit.MILLISECONDS)) {
                        break;
                    }
                    if (cancelled != null && cancelled.get()) {
                        stopped = true;
                        killTree(running);
                        break;
                    }
                    if (System.currentTimeMillis() - start > timeout * 1000L) {
                        timedOut = true;
                        killTree(running);
                        break;
                    }
                }
                // 给被强杀的子进程一点收尾时间，避免 exitValue 抛 IllegalThreadStateException
                running.waitFor(3, TimeUnit.SECONDS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                killTree(running);
            }

            try {
                reader.join(2000);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }

            exitCode = running.isAlive() ? -1 : running.exitValue();
        } finally {
            sandboxHandle.close();
        }

        long duration = System.currentTimeMillis() - start;
        log.info("命令结束: exit={}, cost={}ms, timedOut={}, cancelled={}",
                exitCode, duration, timedOut, stopped);
        if (exitCode != 0 && !output.isEmpty()) {
            String tail = output.length() > 1500
                    ? output.substring(output.length() - 1500)
                    : output.toString();
            log.warn("命令输出（exit={}）: {}", exitCode,
                    com.capsule.agentkey.util.SensitiveDataRedactor.redact(tail.replace("\r", "")));
        }
        // P1-3：命令输出脱敏凭据后回给模型，保留工作区路径以免破坏编译/报错定位
        String safeOutput = com.capsule.agentkey.util.SensitiveDataRedactor.redactSecrets(output.toString());
        return new CommandResult(exitCode, safeOutput, truncated.get(), timedOut, stopped, duration);
    }

    /**
     * M2：启动长驻后台命令（开发服务器、watch、交互式命令）。
     *
     * <p>复用与 {@link #run} 完全相同的安全校验（开关、白名单/Shell 策略、工作区目录、软沙箱）；
     * 不设超时、不关闭 stdin（支持通过管理器写入输入），输出由调用方持续读取增量日志。
     * 进程结束后调用方必须关闭返回的 sandboxHandle，由内核回收整棵进程树与端口占用。</p>
     */
    public BackgroundProcess startBackground(String workspaceRoot, String command, String cwd) {
        if (!enabled) {
            throw new BusinessException("终端命令执行已被管理员禁用");
        }
        if (command == null || command.isBlank()) {
            throw new BusinessException("命令不能为空");
        }
        boolean shellMode = shellMode();
        int maxLength = shellMode ? ShellCommandPolicy.MAX_COMMAND_LENGTH : MAX_COMMAND_LENGTH;
        if (command.length() > maxLength) {
            throw new BusinessException("命令过长，请拆分成多条更小的命令");
        }
        Path root = Paths.get(workspaceRoot);
        Path workDir = workspaceFileService.resolveInWorkspace(root, cwd);
        if (!Files.isDirectory(workDir)) {
            throw new BusinessException("执行目录不存在：" + (cwd == null ? "." : cwd));
        }
        ProcessBuilder pb;
        if (shellMode) {
            checkShellPolicy(command);
            pb = buildShellProcessBuilder(command, workDir);
        } else {
            Prepared prepared = prepare(root, command, workDir);
            pb = buildHostProcessBuilder(prepared.executable(), prepared.tokens(), workDir);
        }
        Process process;
        try {
            process = pb.start();
        } catch (IOException e) {
            throw new BusinessException("命令启动失败：" + e.getMessage());
        }
        ProcessSandbox.Handle sandboxHandle = processSandbox.attach(process);
        log.info("启动后台命令: {} (cwd={}, pid={})",
                command, cwd == null ? "." : cwd, process.pid());
        return new BackgroundProcess(process, sandboxHandle);
    }

    /**
     * 预检：只做与执行完全相同的安全校验，不启动进程。
     * 审批前调用——命中了白名单/语法等确定性错误时直接把原因回给模型，不打扰用户。
     */
    public void validate(String workspaceRoot, String command, String cwd) {
        if (!enabled) {
            throw new BusinessException("终端命令执行已被管理员禁用");
        }
        if (command == null || command.isBlank()) {
            throw new BusinessException("命令不能为空");
        }
        boolean shellMode = shellMode();
        int maxLength = shellMode ? ShellCommandPolicy.MAX_COMMAND_LENGTH : MAX_COMMAND_LENGTH;
        if (command.length() > maxLength) {
            throw new BusinessException("命令过长，请拆分成多条更小的命令");
        }
        Path root = Paths.get(workspaceRoot);
        Path workDir = workspaceFileService.resolveInWorkspace(root, cwd);
        if (!Files.isDirectory(workDir)) {
            throw new BusinessException("执行目录不存在：" + (cwd == null ? "." : cwd));
        }
        if (shellMode) {
            checkShellPolicy(command);
            return;
        }
        prepare(root, command, workDir);
    }

    /** 当前是否走系统 shell（桌面端默认开启，Web/测试保持 restricted） */
    private boolean shellMode() {
        return "shell".equalsIgnoreCase(commandMode == null ? "" : commandMode.trim());
    }

    /** 规则很少，解析成本可忽略；有用户设置时以用户设置为准（P1-4） */
    private ShellCommandPolicy.Rules shellRules() {
        if (commandSettingsService != null) {
            com.capsule.agentkey.tool.WorkspaceContext ctx =
                    com.capsule.agentkey.tool.WorkspaceContext.get();
            if (ctx != null && ctx.userId() != null) {
                return commandSettingsService.rulesFor(ctx.userId());
            }
        }
        return ShellCommandPolicy.parse(shellAllowRaw, shellDenyRaw);
    }

    /** shell 模式的审批前校验：只有 DENY（空/超长/拒绝规则）硬拒绝；ALLOW 与 ASK 进入后续审批链路 */
    private void checkShellPolicy(String command) {
        ShellCommandPolicy.Decision decision = ShellCommandPolicy.check(command, shellRules(), false);
        if (decision.verdict() == ShellCommandPolicy.Verdict.DENY) {
            throw new BusinessException(decision.reason());
        }
    }

    /**
     * 容器沙箱是否允许联网：只取工作区 {@code .lunargold/sandbox.json} 的 network，
     * 未配置即按断网处理（宿主机执行不看这个值）。
     */
    private boolean resolveNetworkAllowed(Path root) {
        ProjectSandboxConfig cfg = loadProjectSandboxConfig(root);
        return cfg != null && cfg.hasNetworkOverride() && cfg.networkValue();
    }

    /**
     * 读取工作区 {@code .lunargold/sandbox.json}。
     * 文件不存在、解析失败或路径越界时返回 null（调用方回退全局配置）。
     */
    private ProjectSandboxConfig loadProjectSandboxConfig(Path root) {
        try {
            Path file = root.resolve(SANDBOX_CONFIG_PATH).normalize();
            if (!file.startsWith(root)) {
                log.warn("项目沙箱配置路径越界：{}", file);
                return null;
            }
            if (!Files.isRegularFile(file)) {
                return null;
            }
            return SANDBOX_JSON.readValue(file.toFile(), ProjectSandboxConfig.class);
        } catch (Exception e) {
            log.warn("读取项目沙箱配置失败，回退全局值：{}", e.toString());
            return null;
        }
    }

    private record Prepared(List<String> tokens, Path executable) {
    }

    /** run 与 validate 共用的校验链：分词 → 元字符（忽略引号内）→ eval → git → 路径 → 程序白名单 */
    private Prepared prepare(Path root, String command, Path workDir) {
        List<String> tokens = tokenize(command);
        if (tokens.isEmpty()) {
            throw new BusinessException("命令不能为空");
        }
        checkShellMeta(command);

        String programBase = stripExtension(tokens.get(0)).toLowerCase(Locale.ROOT);

        // 校验 1：解释器 eval 参数绕过白名单（node -e / python -c 等）
        if (INTERPRETERS.contains(programBase)) {
            for (int i = 1; i < tokens.size(); i++) {
                if (EVAL_FLAGS.contains(tokens.get(i))) {
                    throw new BusinessException(
                            "命令包含解释器 eval 参数（" + tokens.get(i) + "），会绕过白名单安全限制，"
                                    + "请改用脚本文件（写入工作区后 'npm run xxx' / 'python script.py'）执行");
                }
            }
        }

        // 校验 2：git 破坏性子命令拦截（push/reset/checkout/clean/revert/am 的危险变体）
        if ("git".equals(programBase) && tokens.size() >= 2) {
            String sub = tokens.get(1);
            if ("push".equals(sub)) {
                if (tokens.stream().anyMatch(t -> t.startsWith("--force") || t.equals("-f"))) {
                    throw new BusinessException("git push --force 不在允许范围内，避免强制推送覆盖远程历史");
                }
            } else if ("reset".equals(sub)) {
                if (tokens.stream().anyMatch(t -> t.equals("--hard") || t.equals("--merge") || t.equals("--keep") || t.equals("--mixed"))) {
                    throw new BusinessException("git reset --hard 不在允许范围内，避免丢失工作区修改");
                }
            } else if ("checkout".equals(sub)) {
                if (tokens.stream().anyMatch(t -> t.equals("-f") || t.equals("--force"))) {
                    throw new BusinessException("git checkout --force 不在允许范围内，避免覆盖本地未提交修改");
                }
            } else if ("clean".equals(sub)) {
                throw new BusinessException("git clean 不在允许范围内，避免删除未跟踪文件");
            } else if ("revert".equals(sub)) {
                throw new BusinessException("git revert 不在允许范围内，请手动在终端执行");
            } else if ("am".equals(sub)) {
                throw new BusinessException("git am 不在允许范围内，请手动在终端执行");
            }
        }

        // 校验 3：参数里的绝对路径（防止工具读写系统位置，如 'cat C:\\\\Windows\\\\System32\\\\xxx'）
        // 例外：mvn -f /some/path、git -C /some/path 这类工具自身接受绝对路径
        if (!PROGRAMS_ALLOWING_ABS_PATH.contains(programBase)) {
            for (int i = 1; i < tokens.size(); i++) {
                checkNoSensitivePath(tokens.get(i), command, root);
            }
        }
        // mvn -f /path、git -C /path 也检查敏感路径（只是允许带绝对路径的格式）
        else {
            for (int i = 1; i < tokens.size(); i++) {
                String t = tokens.get(i);
                // -f /path 取下一个 token 做检查
                if ("-f".equals(t) || "--file".equals(t) || "-C".equals(t) || "--git-dir".equals(t)) {
                    if (i + 1 < tokens.size()) checkNoSensitivePath(tokens.get(i + 1), command, root);
                } else {
                    // git checkout /etc/passwd 这种路径参数也拦住
                    checkNoSensitivePath(t, command, root);
                }
            }
        }

        // 校验 4：绝对禁止执行工作区内的相对脚本（./evil.py / ./script.sh）
        // 理由：Agent 可以先 write_file 写恶意脚本再执行，绕过白名单对解释器本身的限制
        // M2 例外：项目虚拟环境解释器（.venv/venv/env 下固定 python 路径）允许使用，
        // 由 resolveExecutable 做严格路径模式校验；其余相对脚本仍一律拒绝。
        if (tokens.get(0).startsWith("./") && !isWorkspaceVenvInterpreter(tokens.get(0))) {
            throw new BusinessException(
                    "不允许执行工作区内的相对脚本（" + tokens.get(0) + "），"
                            + "请改用对应的解释器程序名（如 'python script.py' / 'node script.js'）");
        }

        return new Prepared(tokens, resolveExecutable(tokens.get(0), workDir));
    }

    /**
     * 元字符校验只看引号外：`git commit -m "fix; typo"` 里的分号是普通参数，
     * 而 `npm test; npm run build` 里的分号确实在串联命令。
     */
    private static void checkShellMeta(String command) {
        boolean inSingle = false;
        boolean inDouble = false;
        for (char c : command.toCharArray()) {
            if (c == '\'' && !inDouble) {
                inSingle = !inSingle;
            } else if (c == '"' && !inSingle) {
                inDouble = !inDouble;
            } else if (!inSingle && !inDouble && SHELL_META.indexOf(c) >= 0) {
                throw new BusinessException(shellMetaMessage(c));
            }
        }
    }

    /** 不同的元字符给不同的修复建议，比统一「包含不允许的字符」更容易让模型一次改对 */
    private static String shellMetaMessage(char c) {
        return switch (c) {
            case ';' -> "不支持用分号串联多条命令：请拆成多次 run_command 调用，每次只执行一条命令";
            case '&', '|' -> "不支持管道或命令串联（" + c + "）：请拆成多次 run_command 调用";
            case '>', '<' -> "不支持重定向（" + c + "）：请改用专用工具，或把逻辑写进脚本文件再执行";
            default -> "命令包含不允许的字符：" + c;
        };
    }

    /** 把命令行按空白拆分，支持单/双引号包裹含空格的参数（如 git commit -m "fix bug"） */
    static List<String> tokenize(String command) {
        List<String> tokens = new ArrayList<>();
        StringBuilder cur = new StringBuilder();
        boolean inSingle = false;
        boolean inDouble = false;
        boolean hasToken = false;
        for (char c : command.toCharArray()) {
            if (c == '\'' && !inDouble) {
                inSingle = !inSingle;
                hasToken = true;
            } else if (c == '"' && !inSingle) {
                inDouble = !inDouble;
                hasToken = true;
            } else if (Character.isWhitespace(c) && !inSingle && !inDouble) {
                if (hasToken || cur.length() > 0) {
                    tokens.add(cur.toString());
                    cur.setLength(0);
                    hasToken = false;
                }
            } else {
                cur.append(c);
            }
        }
        if (inSingle || inDouble) {
            throw new BusinessException("命令中的引号未闭合");
        }
        if (hasToken || cur.length() > 0) {
            tokens.add(cur.toString());
        }
        return tokens;
    }

    /** 校验并解析可执行程序：只接受程序名（或工作区内的 ./脚本），必须命中白名单 */
    private Path resolveExecutable(String raw, Path workDir) {
        Path venvInterpreter = resolveWorkspaceVenvInterpreter(raw, workDir);
        if (venvInterpreter != null) {
            return venvInterpreter;
        }
        String name = raw.replace('\\', '/');
        boolean relative = name.startsWith("./");
        String bare = relative ? name.substring(2) : name;
        if (bare.contains("/")) {
            throw new BusinessException("命令必须是不带路径的程序名：" + raw);
        }
        String base = stripExtension(bare).toLowerCase(Locale.ROOT);

        // 先拦截 shell 包装器（cmd/powershell/sh/bash）——给明确的友好提示
        if (SHELL_WRAPPERS.contains(base)) {
            throw new BusinessException(
                    "不能用 shell 包装器（" + base + "）调用命令。"
                    + "本终端直接起进程，不经过 shell 解释，"
                    + "请直接写要执行的程序名：\n"
                    + "  ❌ cmd /c mvn clean package\n"
                    + "  ✅ mvn clean package\n"
                    + "（Windows 上会自动找 .cmd/.exe 后缀变体）");
        }

        Set<String> allowed = allowedCommands();
        if (!allowed.contains(base)) {
            throw new BusinessException("命令不在白名单内：" + base
                    + "，可用：" + String.join(", ", allowed)
                    + "\n提示：不要用 cmd / powershell / bash 这类 shell 包装器，"
                    + "直接写程序名即可");
        }

        if (relative) {
            Path local = workDir.resolve(bare).normalize();
            if (!local.startsWith(workDir) || !Files.isRegularFile(local)) {
                throw new BusinessException("工作区内找不到脚本：" + bare);
            }
            return local;
        }

        boolean windows = System.getProperty("os.name", "").toLowerCase(Locale.ROOT).contains("win");
        // Windows 上优先找 .exe/.cmd/.bat 变体，最后才试无后缀（可能是 Unix shell 脚本，不能被 CreateProcess 直接起）
        List<String> suffixes = windows
                ? Arrays.asList(".exe", ".cmd", ".bat", "")
                : List.of("");

        for (Path dir : searchDirs()) {
            for (String suffix : suffixes) {
                Path candidate = dir.resolve(bare + suffix);
                if (Files.isRegularFile(candidate)) {
                    return candidate;
                }
            }
        }
        throw new BusinessException("找不到可执行程序：" + base + missingProgramHint(base));
    }

    /** 找不到程序时给出可操作的修复建议，而不是一句"请安装" */
    private String missingProgramHint(String base) {
        return switch (base) {
            case "mvn", "mvnw" -> "。解决办法（任选其一）：\n"
                    + "1. 在 application.yml 配置 workspace.command.maven-home（IDEA 自带 Maven 位于 <IDEA 安装目录>\\plugins\\maven\\lib\\maven3）\n"
                    + "2. 设置环境变量 MAVEN_HOME 后重启后端\n"
                    + "3. 项目自带 Maven Wrapper 时改用 './mvnw.cmd clean package'";
            case "java", "javac" -> "。请在 application.yml 配置 workspace.command.java-home（JDK 安装目录），"
                    + "或设置 JAVA_HOME 环境变量后重启后端";
            case "pnpm" -> "。项目可能使用 pnpm（pnpm-lock.yaml）；请安装 pnpm（如 npm install -g pnpm），"
                    + "或在 .lunargold/verify.json 中显式覆盖验证命令";
            case "yarn" -> "。项目可能使用 yarn（yarn.lock）；请安装 yarn（如 npm install -g yarn），"
                    + "或在 .lunargold/verify.json 中显式覆盖验证命令";
            case "uv" -> "。项目检测到 uv.lock；请安装 uv，或在 .lunargold/verify.json 中显式指定项目虚拟环境解释器";
            case "poetry" -> "。项目检测到 poetry.lock；请安装 Poetry，或在 .lunargold/verify.json 中显式指定项目虚拟环境解释器";
            default -> "，请确认已安装并在 PATH 中，或用 workspace.command.extra-path 指定所在目录";
        };
    }

    /**
     * M2：判断并解析项目虚拟环境解释器。只允许固定目录（.venv / venv / env）下的
     * python 可执行路径，禁止其他任意工作区相对脚本，兼顾项目环境适配与安全边界。
     */
    private Path resolveWorkspaceVenvInterpreter(String raw, Path workDir) {
        String relative = workspaceVenvRelative(raw);
        if (relative == null) {
            return null;
        }
        Path base = workDir.toAbsolutePath().normalize();
        Path candidate = base.resolve(relative).normalize();
        if (!candidate.startsWith(base)) {
            throw new BusinessException("虚拟环境解释器路径越界：" + raw);
        }
        if (!Files.isRegularFile(candidate)) {
            throw new BusinessException("找不到项目虚拟环境解释器：" + raw
                    + "，请检查虚拟环境是否完整，或在 .lunargold/verify.json 中显式配置验证命令");
        }
        return candidate;
    }

    static boolean isWorkspaceVenvInterpreter(String raw) {
        return workspaceVenvRelative(raw) != null;
    }

    /** 返回规范化相对路径；不属于已知虚拟环境 python 位置时返回 null */
    private static String workspaceVenvRelative(String raw) {
        if (raw == null) {
            return null;
        }
        String norm = raw.trim().replace('\\', '/');
        if (norm.startsWith("./")) {
            norm = norm.substring(2);
        }
        if (!norm.matches("(?i)^(\\.venv|venv|env)/(Scripts/python([0-9]+(\\.[0-9]+)*)?\\.exe|bin/python([0-9]+(\\.[0-9]+)*)?)$")) {
            return null;
        }
        return norm;
    }

    /** 程序查找目录：配置的 JDK/Maven → 额外目录 → 系统 PATH */
    private List<Path> searchDirs() {
        List<Path> dirs = new ArrayList<>();
        Path javaHome = resolveJavaHome();
        if (javaHome != null) dirs.add(javaHome.resolve("bin"));
        Path mavenHome = resolveMavenHome();
        if (mavenHome != null) dirs.add(mavenHome.resolve("bin"));
        if (extraPathRaw != null && !extraPathRaw.isBlank()) {
            for (String item : extraPathRaw.split(File.pathSeparator)) {
                Path dir = existingDir(item);
                if (dir != null) dirs.add(dir);
            }
        }
        String pathEnv = System.getenv("PATH");
        if (pathEnv != null) {
            for (String dir : pathEnv.split(File.pathSeparator)) {
                if (!dir.isBlank()) dirs.add(Paths.get(dir));
            }
        }
        return dirs;
    }

    /**
     * 环境探测：按真实查找顺序定位程序（不执行、不校验白名单）。
     * 供 probe_toolchain 使用，让模型不必用 run_command 试探 where / --version。
     */
    public java.util.Optional<Path> locateProgram(String raw) {
        String name = raw == null ? "" : raw.trim();
        if (name.isEmpty() || name.contains("/") || name.contains("\\")) {
            return java.util.Optional.empty();
        }
        boolean windows = System.getProperty("os.name", "").toLowerCase(Locale.ROOT).contains("win");
        List<String> suffixes = windows
                ? Arrays.asList(".exe", ".cmd", ".bat", "")
                : List.of("");
        for (Path dir : searchDirs()) {
            for (String suffix : suffixes) {
                Path candidate = dir.resolve(name + suffix);
                if (Files.isRegularFile(candidate)) {
                    return java.util.Optional.of(candidate);
                }
            }
        }
        return java.util.Optional.empty();
    }

    /** 环境探测：参与程序查找的目录（按优先级） */
    public List<Path> programSearchDirs() {
        return List.copyOf(searchDirs());
    }

    /** JDK 目录：配置项 → JAVA_HOME */
    private Path resolveJavaHome() {        Path configured = existingDir(javaHomeRaw);
        return configured != null ? configured : existingDir(System.getenv("JAVA_HOME"));
    }

    /** Maven 目录：配置项 → MAVEN_HOME → M2_HOME */
    private Path resolveMavenHome() {
        Path configured = existingDir(mavenHomeRaw);
        if (configured != null) return configured;
        Path home = existingDir(System.getenv("MAVEN_HOME"));
        return home != null ? home : existingDir(System.getenv("M2_HOME"));
    }

    private Path existingDir(String raw) {
        if (raw == null || raw.isBlank()) return null;
        try {
            Path p = Paths.get(raw.trim());
            return Files.isDirectory(p) ? p : null;
        } catch (Exception e) {
            return null;
        }
    }

    private String stripExtension(String name) {
        String lower = name.toLowerCase(Locale.ROOT);
        for (String ext : List.of(".exe", ".cmd", ".bat", ".sh")) {
            if (lower.endsWith(ext)) {
                return name.substring(0, name.length() - ext.length());
            }
        }
        return name;
    }

    private Set<String> allowedCommands() {
        Set<String> set = new LinkedHashSet<>();
        for (String s : allowedRaw.split(",")) {
            String item = s.trim().toLowerCase(Locale.ROOT);
            if (!item.isEmpty()) set.add(item);
        }
        return set;
    }

    private int clampTimeout(Integer timeoutSeconds) {
        if (timeoutSeconds == null || timeoutSeconds <= 0) {
            return defaultTimeoutSeconds;
        }
        return Math.min(timeoutSeconds, maxTimeoutSeconds);
    }

    /** 读取合并后的 stdout+stderr，超过上限只保留头部，标记截断 */
    private void readOutput(InputStream in, StringBuilder sink, AtomicBoolean truncated) {
        int limit = maxOutputBytes * 4; // 按字节粗算，给多字节字符留余量
        ByteArrayOutputStream buffer = new ByteArrayOutputStream();
        long total = 0;
        byte[] buf = new byte[4096];
        int n;
        try {
            while ((n = in.read(buf)) != -1) {
                total += n;
                if (buffer.size() < limit) {
                    int allowed = Math.min(n, limit - buffer.size());
                    buffer.write(buf, 0, allowed);
                }
            }
        } catch (IOException e) {
            log.debug("读取命令输出中断: {}", e.getMessage());
        }
        if (total > limit) {
            truncated.set(true);
        }
        String text = decode(buffer.toByteArray());
        synchronized (sink) {
            sink.append(text.length() > maxOutputBytes ? text.substring(0, maxOutputBytes) : text);
            if (text.length() > maxOutputBytes) {
                truncated.set(true);
            }
        }
    }

    /** 优先按 UTF-8 解码，失败回退 GBK（Windows 控制台中文输出常见编码） */
    private String decode(byte[] bytes) {
        try {
            return StandardCharsets.UTF_8.newDecoder()
                    .onMalformedInput(CodingErrorAction.REPORT)
                    .onUnmappableCharacter(CodingErrorAction.REPORT)
                    .decode(ByteBuffer.wrap(bytes))
                    .toString();
        } catch (CharacterCodingException e) {
            try {
                return new String(bytes, Charset.forName("GBK"));
            } catch (Exception ignore) {
                return new String(bytes, StandardCharsets.UTF_8);
            }
        }
    }

    /** 强制杀掉整棵进程树（npm/mvn 都会派生子进程，只杀父进程会留孤儿） */
    private void killTree(Process process) {
        try {
            process.descendants().forEach(ProcessHandle::destroyForcibly);
        } catch (Exception e) {
            log.debug("终止子进程失败: {}", e.getMessage());
        }
        process.destroyForcibly();
    }

    /** 检查参数是否命中工作区外路径：盘符、Unix 绝对路径、系统敏感目录，命中直接拒绝 */
    private void checkNoSensitivePath(String arg, String command, Path workspaceRoot) {
        if (arg == null || arg.isBlank() || arg.startsWith("-")) return;
        // Windows 盘符：C:\、D:\、C:/
        if (arg.length() >= 2 && Character.isLetter(arg.charAt(0)) && arg.charAt(1) == ':'
                && arg.length() >= 3 && (arg.charAt(2) == '\\' || arg.charAt(2) == '/')) {
            throw new BusinessException("命令参数包含系统绝对路径（" + arg + "），不允许访问工作区外位置。"
                    + "请改用工作区内的相对路径，例如 -d build/classes");
        }
        // Unix 风格绝对路径：在 Windows 上会被解析成 C:\tmp\...，从而绕出工作区。
        // 只放行确实落在工作区内的绝对路径（如 git -C <workspace>）。
        if (arg.startsWith("/") && !arg.startsWith("//")) {
            Path resolved = Paths.get(arg).normalize();
            Path root = workspaceRoot.toAbsolutePath().normalize();
            if (!resolved.toAbsolutePath().normalize().startsWith(root)) {
                throw new BusinessException("命令参数包含工作区外的绝对路径（" + arg + "），"
                        + "请改用工作区内的相对路径，例如 -d build/classes");
            }
        }
        // 相对路径上跳：-d ../../tmp 这类写法同样能逃出工作区，黑名单式校验拦不住。
        if (arg.indexOf("..") >= 0) {
            for (String segment : arg.split("[/\\\\]")) {
                if ("..".equals(segment)) {
                    throw new BusinessException("命令参数包含上跳路径（" + arg + "），"
                            + "不允许访问工作区外位置，请改用工作区内的相对路径");
                }
            }
        }
        // Unix 系统路径
        String lower = arg.toLowerCase(Locale.ROOT);
        for (String prefix : SENSITIVE_PATH_PREFIXES) {
            if (lower.startsWith(prefix + "/") || lower.equals(prefix)) {
                throw new BusinessException("命令参数包含系统敏感路径（" + arg + "），不允许访问系统目录");
            }
        }
    }

    // —— C3: Docker 沙箱辅助方法 ——

    private boolean shouldUseDocker() {
        return switch (dockerMode.toLowerCase(Locale.ROOT)) {
            case "always" -> true;
            case "never" -> false;
            default -> dockerAvailable; // auto：探测结果
        };
    }

    /**
     * 子进程只继承运行工具链所需的少量变量，避免 JWT、数据库密码、云端凭据等随进程泄露。
     * 各工具需要的安装目录随后由配置显式补回，不继承 *_KEY / *_TOKEN / *_SECRET。
     */
    /** 子进程只继承工具链需要的变量，JWT、数据库密码、云凭据等一律不带 */
    private static final Set<String> ENV_ALLOWLIST = Set.of(
            "PATH", "PATHEXT", "HOME", "USERPROFILE", "APPDATA", "LOCALAPPDATA",
            "TEMP", "TMP", "TMPDIR", "LANG", "LC_ALL", "LC_CTYPE", "TZ",
            "SYSTEMROOT", "SYSTEMDRIVE", "WINDIR", "COMSPEC", "OS", "PROCESSOR_ARCHITECTURE");

    private void sanitizeEnvironment(ProcessBuilder pb) {
        filterByAllowlist(pb.environment());
    }

    /**
     * 只保留白名单内的环境变量。直接操作 ProcessBuilder 的环境 map——
     * Windows 上该 map 大小写不敏感，不会出现自建 LinkedHashMap 时
     * key 为 "Path" 而 get("PATH") 拿不到值的问题。
     */
    private static void filterByAllowlist(Map<String, String> env) {
        env.entrySet().removeIf(
                e -> !ENV_ALLOWLIST.contains(e.getKey().toUpperCase(Locale.ROOT)));
    }

    /** 宿主进程执行：ProcessBuilder 直接跑，带 JDK/Maven 显式环境变量 */
    private ProcessBuilder buildHostProcessBuilder(Path executable, List<String> tokens, Path workDir) {
        List<String> argv = new ArrayList<>();
        argv.add(executable.toString());
        argv.addAll(tokens.subList(1, tokens.size()));

        ProcessBuilder pb = new ProcessBuilder(argv);
        pb.directory(workDir.toFile());
        pb.redirectErrorStream(true);
        applyHostEnvironment(pb);
        return pb;
    }

    /**
     * shell 模式执行：整条命令原样交给平台 shell 解释。
     * 管道、串联、重定向、内联脚本都由 shell 处理；安全边界是审批 + ShellCommandPolicy。
     */
    private ProcessBuilder buildShellProcessBuilder(String command, Path workDir) {
        ProcessBuilder pb = new ProcessBuilder(shellArgv(command));
        pb.directory(workDir.toFile());
        pb.redirectErrorStream(true);
        applyHostEnvironment(pb);
        return pb;
    }

    /** shell 启动参数：宿主与沙箱启动器共用，避免两处拼参不一致 */
    private List<String> shellArgv(String command) {
        List<String> argv = new ArrayList<>();
        if (isWindows()) {
            if ("powershell".equalsIgnoreCase(commandShell == null ? "" : commandShell.trim())) {
                argv.add("powershell.exe");
                argv.add("-NoProfile");
                argv.add("-NonInteractive");
                argv.add("-Command");
            } else {
                String comspec = System.getenv("COMSPEC");
                argv.add(comspec == null || comspec.isBlank() ? "cmd.exe" : comspec);
                argv.add("/d");
                argv.add("/s");
                argv.add("/c");
            }
        } else {
            argv.add("/bin/sh");
            argv.add("-c");
        }
        argv.add(command);
        return argv;
    }

    /** 子进程环境：只保留工具链必需变量，并关闭交互式提示 */
    private void applyHostEnvironment(ProcessBuilder pb) {
        Map<String, String> env = pb.environment();
        filterByAllowlist(env);
        // 关闭交互：git 凭据提示、分页器都会让子进程一直等输入
        env.put("GIT_TERMINAL_PROMPT", "0");
        env.put("GIT_PAGER", "cat");
        env.put("PAGER", "cat");
        env.put("NO_COLOR", "1");
        // Windows 控制台默认 cp1252/gbk：Python 打印含中文的输出/源码会抛 UnicodeEncodeError，
        // 强制 UTF-8 模式与 stdio 编码，避免模型为看代码反复换写法重试
        env.put("PYTHONUTF8", "1");
        env.put("PYTHONIOENCODING", "utf-8");
        // 显式 JDK/Maven，避免子进程找不到。
        // 注意：Windows 上 ProcessBuilder.environment() 的 key 是 "Path"，env.get("PATH") 拿不到值
        // （JDK 21 实测是大小写敏感的 Map）；若按 null 覆盖 PATH，会把用户的 python/node/git/System32
        // 等整条 PATH 丢掉，子进程只能看到 java/maven，导致命令报「不是内部或外部命令」。
        Path javaHome = resolveJavaHome();
        if (javaHome != null) {
            env.put("JAVA_HOME", javaHome.toString());
            prependPath(env, javaHome.resolve("bin"));
        }
        Path mavenHome = resolveMavenHome();
        if (mavenHome != null) {
            env.put("MAVEN_HOME", mavenHome.toString());
            // 只设 MAVEN_HOME 不够：命令是以裸名 mvn 交给 cmd 执行的，PATH 里没有 bin 就会
            // 报「'mvn' 不是内部或外部命令」，所以和 JDK 一样把 bin 前置进 PATH
            prependPath(env, mavenHome.resolve("bin"));
        }
    }

    /** 大小写无关地取 PATH 并在原 key 上更新，避免 Windows 上出现 "Path" 与 "PATH" 两套或丢失原 PATH */
    private static void prependPath(Map<String, String> env, Path binDir) {
        String key = "PATH";
        String oldPath = null;
        for (Map.Entry<String, String> entry : env.entrySet()) {
            if (entry.getKey().equalsIgnoreCase("PATH")) {
                key = entry.getKey();
                oldPath = entry.getValue();
                break;
            }
        }
        env.put(key, binDir + File.pathSeparator + (oldPath == null ? "" : oldPath));
    }

    private static boolean isWindows() {
        return System.getProperty("os.name", "").toLowerCase(Locale.ROOT).contains("win");
    }

    /** Docker 沙箱执行：docker run --rm -v workspace:/work -w /work image cmd args */
    private ProcessBuilder buildDockerProcessBuilder(Path workDir, List<String> tokens, int timeout, boolean networkAllowed) {
        // 宿主工作区路径 → 容器 /work
        // alpine 镜像里需要工具预装（或用 toolbox 镜像），否则容器里找不到 npm/mvn/git
        // 这里只做框架——实际部署 Linux 时建议用带 toolchain 的自定义镜像
        List<String> argv = dockerArgv(workDir, networkAllowed);
        argv.addAll(tokens);
        return dockerProcessBuilder(argv);
    }

    /** Docker 沙箱执行 shell：命令原样交给容器内 /bin/sh -c */
    private ProcessBuilder buildDockerShellProcessBuilder(Path workDir, String command, boolean networkAllowed) {
        List<String> argv = dockerArgv(workDir, networkAllowed);
        argv.add("/bin/sh");
        argv.add("-c");
        argv.add(command);
        return dockerProcessBuilder(argv);
    }

    /** docker run 的公共参数：断网、只读根文件系统、进程/内存/CPU 上限、工作区挂载 */
    private List<String> dockerArgv(Path workDir, boolean networkAllowed) {
        List<String> argv = new ArrayList<>();
        argv.add("docker");
        argv.add("run");
        argv.add("--rm");
        // P2-4：默认断网；全局或项目级 network=true 时放开为 bridge
        argv.add(networkAllowed ? "--network=bridge" : "--network=none");
        argv.add("--read-only");                 // 根文件系统只读
        argv.add("--pids-limit=64");             // 进程数上限
        argv.add("--memory=512m");               // 内存上限
        argv.add("--cpus=1");                    // CPU 上限
        argv.add("-v");
        argv.add(workDir.toAbsolutePath() + ":/work");
        argv.add("-w");
        argv.add("/work");
        argv.add(dockerImage);
        return argv;
    }

    private ProcessBuilder dockerProcessBuilder(List<String> argv) {
        ProcessBuilder pb = new ProcessBuilder(argv);
        pb.redirectErrorStream(true);
        sanitizeEnvironment(pb);
        // Docker 模式不需要宿主 JDK/Maven——容器里有自己的工具链
        return pb;
    }
}
