package com.capsule.agentkey.service.sandbox;

import com.sun.jna.Memory;
import com.sun.jna.Native;
import com.sun.jna.Pointer;
import com.sun.jna.WString;
import com.sun.jna.ptr.LongByReference;
import com.sun.jna.ptr.PointerByReference;
import lombok.extern.slf4j.Slf4j;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Locale;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;

/**
 * P2-7：Windows 低完整性（Low IL）沙箱启动器（docs/SANDBOX_PLAN.md §4.2）。
 *
 * <p>做法：复制当前进程的主令牌，把令牌的完整性级别降到 Low，再 {@code CreateProcessAsUserW}
 * 启动命令。Windows 的「禁止向上写（no-write-up）」会让低完整性进程只能写低完整性对象：
 * 工作区与缓存目录降到 Low 后命令能正常读写，用户目录、系统目录保持 Medium 一律拒写。</p>
 *
 * <p>与 {@link WindowsAppContainerLauncher} 的关键差别是**不需要给工具链装目录授任何权限**：
 * 读 Medium 对象是允许的，JDK / Maven / Node 装在哪儿都能直接用，不用改安装位置、
 * 也不要求管理员授包 SID。代价是工作区要标成 Low（同机其他低完整性进程也能写工作区），
 * 隔离粒度弱于 AppContainer，所以 AppContainer 保留为显式可选的严格模式。</p>
 *
 * <p>启动失败一律抛 {@link IOException}，由调用方决定回退宿主进程，不在这里偷偷降级。</p>
 */
@Slf4j
public class WindowsLowIntegrityLauncher implements SandboxLauncher {

    /** 目录降级：可继承，新建子对象自动继承 Low */
    private static final String DIR_LABEL = "(OI)(CI)L";
    /** 单个文件不需要继承标志 */
    private static final String FILE_LABEL = "L";

    private final boolean enabled;
    private final String launcherMode;
    private final ProcessSandbox processSandbox;
    private final boolean windows;

    /** 已处理过的路径：同一 JVM 内不重复走 icacls（大仓库首次要几秒到几十秒） */
    private final Set<String> labeled = ConcurrentHashMap.newKeySet();
    private volatile String currentUserSid;

    public WindowsLowIntegrityLauncher(boolean enabled, String launcherMode, ProcessSandbox processSandbox) {
        this.enabled = enabled;
        this.launcherMode = launcherMode == null ? "auto" : launcherMode.trim();
        this.processSandbox = processSandbox;
        this.windows = isWindows();
    }

    @Override
    public boolean supported() {
        if (!windows || !enabled) {
            return false;
        }
        String mode = launcherMode.toLowerCase(Locale.ROOT);
        // appcontainer 走严格模式；job-object 表示只回收进程树、不做隔离
        return !"appcontainer".equals(mode) && !"job-object".equals(mode);
    }

    @Override
    public String name() {
        return "windows-lowil";
    }

    @Override
    public Process launch(Spec spec) throws IOException {
        if (!supported()) {
            throw new IOException("低完整性沙箱未启用（platform=" + System.getProperty("os.name")
                    + ", launcher=" + launcherMode + "）");
        }
        Path workDir = spec.workDir().toAbsolutePath().normalize();

        // 工作区：workspace-write 才降级；read-only 保持 Medium，命令自然写不进去
        if (spec.tier() != SandboxTier.READ_ONLY) {
            markLow(workDir, true);
        }
        // 可写缓存与沙箱 TEMP：read-only 档只给 TEMP，缓存仍拒绝写
        for (Path dir : spec.writableDirs()) {
            if (dir == null) {
                continue;
            }
            Path normalized = dir.toAbsolutePath().normalize();
            boolean temp = isSandboxTemp(normalized);
            if (spec.tier() == SandboxTier.READ_ONLY && !temp) {
                continue;
            }
            markLow(normalized, Files.isDirectory(normalized));
        }

        Pointer token = createLowIntegrityToken();
        try {
            return startProcess(spec, workDir, token);
        } finally {
            LowIntegrityNative.kernel32().CloseHandle(token);
        }
    }

    // —— 进程启动 ——

    private Process startProcess(Spec spec, Path workDir, Pointer token) throws IOException {
        AppContainerNative.Kernel32Ex api = AppContainerNative.kernel32();
        LowIntegrityNative.Advapi32Token advapi = LowIntegrityNative.advapi32();

        PointerByReference outReadRef = new PointerByReference();
        PointerByReference outWriteRef = new PointerByReference();
        PointerByReference inReadRef = new PointerByReference();
        PointerByReference inWriteRef = new PointerByReference();

        AppContainerNative.SECURITY_ATTRIBUTES sa = new AppContainerNative.SECURITY_ATTRIBUTES();
        sa.bInheritHandle = true;
        sa.write();

        if (!api.CreatePipe(outReadRef, outWriteRef, sa, 0)) {
            throw new IOException("CreatePipe(stdout) 失败，错误码 " + Native.getLastError());
        }
        if (!api.CreatePipe(inReadRef, inWriteRef, sa, 0)) {
            closeQuietly(api, outReadRef.getValue());
            closeQuietly(api, outWriteRef.getValue());
            throw new IOException("CreatePipe(stdin) 失败，错误码 " + Native.getLastError());
        }
        // 父进程侧句柄不能被孙进程继承，只传子进程侧
        api.SetHandleInformation(outReadRef.getValue(), AppContainerNative.HANDLE_FLAG_INHERIT, 0);
        api.SetHandleInformation(inWriteRef.getValue(), AppContainerNative.HANDLE_FLAG_INHERIT, 0);

        AppContainerNative.STARTUPINFOEXW startup = new AppContainerNative.STARTUPINFOEXW();
        startup.StartupInfo.cb = startup.size();
        startup.StartupInfo.dwFlags = AppContainerNative.STARTF_USESTDHANDLES;
        startup.StartupInfo.hStdInput = inReadRef.getValue();
        startup.StartupInfo.hStdOutput = outWriteRef.getValue();
        startup.StartupInfo.hStdError = outWriteRef.getValue();
        startup.write();

        Memory attributeList = null;
        Memory environmentBlock = spec.environment() == null ? null : WindowsAppContainerLauncher
                .buildEnvironmentBlock(spec.environment());
        try {
            String commandLine = WindowsAppContainerLauncher.buildCommandLine(spec.argv());

            LongByReference attributeSize = new LongByReference();
            api.InitializeProcThreadAttributeList(null, 1, 0, attributeSize);
            if (attributeSize.getValue() <= 0) {
                throw new IOException("InitializeProcThreadAttributeList 取尺寸失败，错误码 "
                        + Native.getLastError());
            }
            attributeList = new Memory(attributeSize.getValue());
            if (!api.InitializeProcThreadAttributeList(attributeList, 1, 0, attributeSize)) {
                throw new IOException("InitializeProcThreadAttributeList 失败，错误码 "
                        + Native.getLastError());
            }
            startup.lpAttributeList = attributeList;
            startup.write();

            // 只让子进程继承 stdin/stdout 两个句柄：父进程里其他可继承句柄（含别的命令的管道）
            // 不会被带进去，避免并发命令之间互相串管道
            Memory handles = new Memory(2L * Native.POINTER_SIZE);
            handles.setPointer(0, outWriteRef.getValue());
            handles.setPointer(Native.POINTER_SIZE, inReadRef.getValue());
            if (!api.UpdateProcThreadAttribute(attributeList, 0,
                    Pointer.createConstant(AppContainerNative.PROC_THREAD_ATTRIBUTE_HANDLE_LIST),
                    handles, 2L * Native.POINTER_SIZE, null, null)) {
                throw new IOException("注册 HANDLE_LIST 失败，错误码 " + Native.getLastError());
            }

            String application = spec.argv().get(0);
            WString applicationName = application.indexOf('\\') >= 0 || application.indexOf('/') >= 0
                    ? new WString(application) : null;

            AppContainerNative.PROCESS_INFORMATION info = new AppContainerNative.PROCESS_INFORMATION();
            boolean created = advapi.CreateProcessAsUserW(token, applicationName, new WString(commandLine),
                    null, null, true,
                    AppContainerNative.EXTENDED_STARTUPINFO_PRESENT
                            | AppContainerNative.CREATE_SUSPENDED
                            | AppContainerNative.CREATE_NO_WINDOW
                            | (environmentBlock != null ? AppContainerNative.CREATE_UNICODE_ENVIRONMENT : 0),
                    environmentBlock, new WString(workDir.toString()), startup, info);
            if (!created) {
                throw new IOException("CreateProcessAsUser 失败，错误码 " + Native.getLastError()
                        + "，命令：" + commandLine);
            }

            // JNA 内存由 Java 对象持有，CreateProcess 返回前不能被回收
            java.lang.ref.Reference.reachabilityFence(handles);
            java.lang.ref.Reference.reachabilityFence(attributeList);
            java.lang.ref.Reference.reachabilityFence(environmentBlock);

            // 挂起态先挂进 Job 再放行，避免派生出的子进程逃出 Job
            ProcessSandbox.Handle job = processSandbox.attachByPid(info.dwProcessId);
            api.ResumeThread(info.hThread);

            closeQuietly(api, outWriteRef.getValue());
            closeQuietly(api, inReadRef.getValue());

            log.info("P2-7 沙箱: 低完整性进程已启动 pid={}, tier={}, network={}, cwd={}",
                    info.dwProcessId, spec.tier().wireName(), spec.networkAllowed(), workDir);
            return new NativeProcess(api, info.hProcess, info.hThread,
                    outReadRef.getValue(), inWriteRef.getValue(), job, info.dwProcessId);
        } catch (IOException e) {
            closeQuietly(api, outReadRef.getValue());
            closeQuietly(api, outWriteRef.getValue());
            closeQuietly(api, inReadRef.getValue());
            closeQuietly(api, inWriteRef.getValue());
            throw e;
        } finally {
            if (attributeList != null) {
                api.DeleteProcThreadAttributeList(attributeList);
            }
        }
    }

    /** 复制当前进程主令牌并把完整性级别降到 Low */
    private Pointer createLowIntegrityToken() throws IOException {
        LowIntegrityNative.Advapi32Token advapi = LowIntegrityNative.advapi32();
        LowIntegrityNative.Kernel32Token kernel = LowIntegrityNative.kernel32();

        Pointer self = kernel.GetCurrentProcess();
        if (self == null) {
            self = Pointer.createConstant(-1L);
        }
        PointerByReference selfTokenRef = new PointerByReference();
        if (!advapi.OpenProcessToken(self, LowIntegrityNative.TOKEN_ALL_ACCESS, selfTokenRef)) {
            throw new IOException("OpenProcessToken 失败，错误码 " + Native.getLastError());
        }
        Pointer selfToken = selfTokenRef.getValue();
        PointerByReference primaryRef = new PointerByReference();
        try {
            if (!advapi.DuplicateTokenEx(selfToken, LowIntegrityNative.MAXIMUM_ALLOWED, null,
                    LowIntegrityNative.SECURITY_IMPERSONATION, LowIntegrityNative.TOKEN_PRIMARY, primaryRef)) {
                throw new IOException("DuplicateTokenEx 失败，错误码 " + Native.getLastError());
            }
        } finally {
            kernel.CloseHandle(selfToken);
        }

        Pointer primary = primaryRef.getValue();
        Pointer lowSid = convertSid(LowIntegrityNative.LOW_INTEGRITY_SID);
        if (lowSid == null) {
            kernel.CloseHandle(primary);
            throw new IOException("无法解析低完整性 SID " + LowIntegrityNative.LOW_INTEGRITY_SID);
        }
        try {
            int labelSize = new AppContainerNative.SID_AND_ATTRIBUTES().size();
            Memory label = new Memory(labelSize);
            label.setPointer(0, lowSid);
            label.setInt(Native.POINTER_SIZE, LowIntegrityNative.SE_GROUP_INTEGRITY);
            if (!advapi.SetTokenInformation(primary, LowIntegrityNative.TOKEN_INTEGRITY_LEVEL,
                    label, labelSize)) {
                kernel.CloseHandle(primary);
                throw new IOException("SetTokenInformation(TokenIntegrityLevel) 失败，错误码 "
                        + Native.getLastError());
            }
        } finally {
            kernel.LocalFree(lowSid);
        }
        return primary;
    }

    private static Pointer convertSid(String sidString) {
        PointerByReference sidRef = new PointerByReference();
        if (!LowIntegrityNative.advapi32().ConvertStringSidToSidW(new WString(sidString), sidRef)) {
            return null;
        }
        return sidRef.getValue();
    }

    // —— 完整性标签 ——

    /**
     * 把路径（目录含子树）降到低完整性。
     *
     * <p>改完整性标签需要对象的 {@code WRITE_OWNER} 权限，而「属主」只隐含 {@code WRITE_DAC}，
     * 所以二次盘符或继承来的 ACL 上直接改标签会 {@code Access is denied}。对这种情况先给自己的
     * 账号补一个 {@code (WO)} 访问项再重试——这一步需要 {@code WRITE_DAC}，属主天然具备。
     * 仍然失败说明对象不属于当前用户（系统盘上管理员安装的目录），显式报错，不静默降级。</p>
     */
    private void markLow(Path path, boolean recursive) throws IOException {
        if (!Files.exists(path)) {
            throw new IOException("低完整性沙箱需要可写目录，但它不存在：" + path);
        }
        String key = path + "|" + recursive;
        if (labeled.contains(key)) {
            return;
        }
        // 已经标过就不再走 icacls：~/.m2 这种几万个对象的大目录每次 start 都重标要 20 多秒
        if (alreadyLow(path, recursive)) {
            labeled.add(key);
            log.debug("P2-7 沙箱: {} 已是低完整性，跳过", path);
            return;
        }
        long started = System.currentTimeMillis();
        IcallResult result = setIntegrity(path, recursive);
        boolean rootIsLow = isLowIntegrity(path);
        // icacls /C 部分失败时退出码仍为 0，但根目录可能没标上（如 .git 只有继承 ACE）；
        // 退出码非零或根目录未 Low 都触发 WRITE_OWNER 回退
        if (result.exitCode() != 0 || !rootIsLow) {
            String sid = currentUserSid();
            if (sid != null) {
                log.debug("P2-7 沙箱: 直接改标签失败或根目录未标 Low，补充 WRITE_OWNER 后重试 path={}", path);
                runIcall(path, recursive, "/grant", "*" + sid + ":(WO)", "/C", "/Q");
                result = setIntegrity(path, recursive);
                rootIsLow = isLowIntegrity(path);
            }
        }
        if (result.exitCode() != 0 || !rootIsLow) {
            throw new IOException("无法把 " + path + " 标记为低完整性（低完整性沙箱要求工作区可写）："
                    + result.summary());
        }
        labeled.add(key);
        long elapsed = System.currentTimeMillis() - started;
        log.info("P2-7 沙箱: {} 已标记为低完整性（recursive={}, {}ms）", path, recursive, elapsed);
    }

    private IcallResult setIntegrity(Path path, boolean recursive) {
        return runIcall(path, recursive, "/setintegritylevel",
                recursive ? DIR_LABEL : FILE_LABEL, "/C", "/Q");
    }

    private IcallResult runIcall(Path path, boolean recursive, String... extra) {
        java.util.List<String> argv = new java.util.ArrayList<>();
        argv.add("icacls");
        argv.add(path.toString());
        argv.addAll(java.util.List.of(extra));
        if (recursive) {
            argv.add("/T");
        }
        try {
            Process process = new ProcessBuilder(argv).redirectErrorStream(true).start();
            boolean done = process.waitFor(10, TimeUnit.MINUTES);
            if (!done) {
                process.destroyForcibly();
                return new IcallResult(-1, "icacls 超时");
            }
            String output = new String(process.getInputStream().readAllBytes(), StandardCharsets.UTF_8).trim();
            return new IcallResult(process.exitValue(), output);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return new IcallResult(-1, "icacls 被中断");
        } catch (IOException e) {
            return new IcallResult(-1, "icacls 执行失败：" + e);
        }
    }

    /** 读回标签确认确实是 Low：icacls 在无权场景下会返回 0 却没写入 */
    private boolean isLowIntegrity(Path path) {
        IcallResult acl = runIcall(path, false);
        if (acl.exitCode() != 0) {
            return false;
        }
        String text = acl.output().toLowerCase(Locale.ROOT);
        return text.contains("low mandatory level") || text.contains("低强制级别")
                || text.contains(LowIntegrityNative.LOW_INTEGRITY_SID);
    }

    /**
     * 是否已经降级过：目录再抽查几个直接子项。
     *
     * <p>只查根不够——历史状态里可能是「根已标 Low、子目录还是 Medium」（早期版本只标根），
     * 抽查到 Medium 就重跑一次全树，代价只是一次 {@code /T}；全部命中则省掉这次全树扫描。</p>
     */
    private boolean alreadyLow(Path path, boolean recursive) {
        if (!isLowIntegrity(path)) {
            return false;
        }
        if (!recursive || !Files.isDirectory(path)) {
            return true;
        }
        try (java.util.stream.Stream<Path> children = Files.list(path)) {
            return children.limit(8).allMatch(this::isLowIntegrity);
        } catch (IOException e) {
            return false;
        }
    }

    /** 当前登录用户的 SID，用于补 WRITE_OWNER；取不到时返回 null */
    private String currentUserSid() {
        String cached = currentUserSid;
        if (cached != null) {
            return cached;
        }
        LowIntegrityNative.Advapi32Token advapi = LowIntegrityNative.advapi32();
        LowIntegrityNative.Kernel32Token kernel = LowIntegrityNative.kernel32();
        Pointer self = kernel.GetCurrentProcess();
        if (self == null) {
            self = Pointer.createConstant(-1L);
        }
        PointerByReference tokenRef = new PointerByReference();
        if (!advapi.OpenProcessToken(self, LowIntegrityNative.TOKEN_QUERY, tokenRef)) {
            return null;
        }
        Pointer token = tokenRef.getValue();
        try {
            // TokenUser=1：先取长度，再按长度读 SID_AND_ATTRIBUTES
            com.sun.jna.ptr.IntByReference size = new com.sun.jna.ptr.IntByReference();
            advapi.GetTokenInformation(token, 1, null, 0, size);
            int length = size.getValue();
            if (length <= 0) {
                return null;
            }
            Memory buffer = new Memory(length);
            if (!advapi.GetTokenInformation(token, 1, buffer, length, size)) {
                return null;
            }
            Pointer sid = buffer.getPointer(0);
            PointerByReference stringRef = new PointerByReference();
            if (!advapi.ConvertSidToStringSidW(sid, stringRef)) {
                return null;
            }
            Pointer stringPointer = stringRef.getValue();
            try {
                currentUserSid = stringPointer.getWideString(0);
                return currentUserSid;
            } finally {
                kernel.LocalFree(stringPointer);
            }
        } finally {
            kernel.CloseHandle(token);
        }
    }

    private static boolean isSandboxTemp(Path path) {
        Path name = path.getFileName();
        return name != null && ToolchainAccess.TEMP_DIR_NAME.equals(name.toString());
    }

    private static void closeQuietly(AppContainerNative.Kernel32Ex api, Pointer handle) {
        if (handle == null) {
            return;
        }
        try {
            api.CloseHandle(handle);
        } catch (Throwable ignore) {
            // 已失效的句柄无需补偿
        }
    }

    private static boolean isWindows() {
        return System.getProperty("os.name", "").toLowerCase(Locale.ROOT).contains("win");
    }

    /** icacls 调用的返回：退出码 + 输出（输出只保留前三行用于报错） */
    private record IcallResult(int exitCode, String output) {

        String summary() {
            if (output == null || output.isBlank()) {
                return "exit=" + exitCode;
            }
            return "exit=" + exitCode + "，" + String.join(" | ", output.lines().limit(3).toList());
        }
    }
}
