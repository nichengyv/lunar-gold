package com.capsule.agentkey.service.sandbox;

import com.sun.jna.Memory;
import com.sun.jna.Native;
import com.sun.jna.Pointer;
import com.sun.jna.WString;
import com.sun.jna.ptr.LongByReference;
import com.sun.jna.ptr.PointerByReference;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.lang.ref.Reference;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;

/**
 * P2-2：Windows AppContainer 启动器（docs/SANDBOX_PLAN.md §4.2）。
 *
 * <p>做法：创建/复用一个 AppContainer profile 并拿到包 SID，按档位给工作区授 ACL，
 * 再用 {@code CreateProcessW + STARTUPINFOEXW + SECURITY_CAPABILITIES} 启动进程：
 * 文件访问默认拒绝，只有显式授权的目录可写；不追加 internetClient 能力时默认断网。
 * 进程以 {@code CREATE_SUSPENDED} 创建，先挂进 Job Object 再 Resume，避免子进程逃逸。</p>
 *
 * <p>P2-2 只交付启动器与测试，还没有接入 CommandService；接入在 P2-3。
 * profile 创建失败、ACL 授权失败或 CreateProcess 失败时抛 {@link IOException}，
 * 由调用方决定降级到 Job Object（不在这里偷偷降级，避免调用方误以为已经隔离）。</p>
 */
@Component
@Slf4j
public class WindowsAppContainerLauncher implements SandboxLauncher {

    /** AppContainer profile 名：固定值，同一台机器复用同一个包 SID */
    private static final String PROFILE_NAME = "JinyueCommandSandbox";
    private static final String PROFILE_DISPLAY = "Jinyue Command Sandbox";
    private static final String PROFILE_DESC = "金月 Agent 终端命令沙箱";

    /** 授权给沙箱的目录右值：只读档只给 RX，工作区可写档给 F */
    private static final String RIGHTS_READ_ONLY = "(OI)(CI)RX";
    private static final String RIGHTS_WRITE = "(OI)(CI)F";
    /** 单个文件的授权右值：icacls 对文件不接受继承标志 */
    private static final String RIGHTS_FILE_READ = "(R)";
    private static final String RIGHTS_FILE_WRITE = "(F)";
    /** 祖先目录只授「遍历」：工具常从 cwd 逐级向上找 .mvn/.git，但不能列目录或读文件 */
    private static final String RIGHTS_TRAVERSE = "(X)";

    /** 自定义环境块缺失时从父进程补齐的基础变量 */
    private static final List<String> ENV_BASELINE = List.of(
            "SystemRoot", "SystemDrive", "windir", "ComSpec", "PATH", "PATHEXT",
            "TEMP", "TMP", "USERPROFILE", "APPDATA", "LOCALAPPDATA", "PROGRAMDATA");

    private final boolean enabled;
    private final String launcherMode;
    private final ProcessSandbox processSandbox;
    private final boolean windows;

    private volatile Pointer appContainerSid;
    private volatile String appContainerSidString;
    private volatile boolean profileReady;
    private volatile boolean profileFailed;
    private final Set<String> grantedPaths = ConcurrentHashMap.newKeySet();

    public WindowsAppContainerLauncher(
            @Value("${workspace.command.sandbox.enabled:true}") boolean enabled,
            @Value("${workspace.command.sandbox.windows-launcher:auto}") String launcherMode,
            ProcessSandbox processSandbox) {
        this.enabled = enabled;
        this.launcherMode = launcherMode == null ? "auto" : launcherMode.trim();
        this.processSandbox = processSandbox;
        this.windows = isWindows();
    }

    @Override
    public boolean supported() {
        return windows && enabled && !"job-object".equalsIgnoreCase(launcherMode);
    }

    @Override
    public String name() {
        return "windows-appcontainer";
    }

    @Override
    public Process launch(Spec spec) throws IOException {
        if (!supported()) {
            throw new IOException("AppContainer 沙箱未启用（platform=" + System.getProperty("os.name")
                    + ", launcher=" + launcherMode + "）");
        }
        ensureProfile();
        if (!profileReady) {
            throw new IOException("AppContainer profile 初始化失败，无法启动受控进程");
        }

        AppContainerNative.Kernel32Ex api = AppContainerNative.kernel32();
        Path workDir = spec.workDir().toAbsolutePath().normalize();

        String rights = spec.tier() == SandboxTier.READ_ONLY ? RIGHTS_READ_ONLY : RIGHTS_WRITE;
        if (!grant(workDir, rights)) {
            throw new IOException("无法为工作区授予 AppContainer 访问权限：" + workDir);
        }
        // P2-6：工具链安装在用户目录/独立盘符时包 SID 读不到，按清单补最小授权
        grantToolchain(spec);
        // mvn 等脚本会从 cwd 逐级 cd .. 找 .mvn，祖先目录没有遍历权限会反复报「拒绝访问」
        grantAncestorTraverse(workDir);
        // 临时目录不在本批授权：给 %TEMP% 加可继承 ACE 会向已有子目录传播，
        // 首次启动要好几秒且污染用户临时目录。P2-3 改为给沙箱单独的 TEMP 并显式传环境块。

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
        // 使用 EXTENDED_STARTUPINFO_PRESENT 时 cb 必须是 STARTUPINFOEX 的尺寸（112），
        // 写成 STARTUPINFOW 的 104 会让 CreateProcess 直接返回 ERROR_INVALID_PARAMETER(87)
        startup.StartupInfo.cb = startup.size();
        startup.StartupInfo.dwFlags = AppContainerNative.STARTF_USESTDHANDLES;
        startup.StartupInfo.hStdInput = inReadRef.getValue();
        startup.StartupInfo.hStdOutput = outWriteRef.getValue();
        startup.StartupInfo.hStdError = outWriteRef.getValue();
        startup.write();

        Memory attributeList = null;
        Pointer capabilitySid = null;
        AppContainerNative.SID_AND_ATTRIBUTES capability = null;
        AppContainerNative.SECURITY_CAPABILITIES capabilities = new AppContainerNative.SECURITY_CAPABILITIES();
        Memory environmentBlock = spec.environment() == null ? null : buildEnvironmentBlock(spec.environment());
        try {
            String commandLine = buildCommandLine(spec.argv());

            capabilities.AppContainerSid = appContainerSid;
            if (spec.networkAllowed()) {
                capabilitySid = convertSid(AppContainerNative.INTERNET_CLIENT_SID);
                if (capabilitySid != null) {
                    capability = new AppContainerNative.SID_AND_ATTRIBUTES();
                    capability.Sid = capabilitySid;
                    capability.Attributes = AppContainerNative.SE_GROUP_ENABLED;
                    capability.write();
                    capabilities.Capabilities = capability.getPointer();
                    capabilities.CapabilityCount = 1;
                }
            }
            capabilities.write();

            LongByReference attributeSize = new LongByReference();
            api.InitializeProcThreadAttributeList(null, 2, 0, attributeSize);
            if (attributeSize.getValue() <= 0) {
                throw new IOException("InitializeProcThreadAttributeList 取尺寸失败，错误码 "
                        + Native.getLastError());
            }
            attributeList = new Memory(attributeSize.getValue());
            if (!api.InitializeProcThreadAttributeList(attributeList, 2, 0, attributeSize)) {
                throw new IOException("InitializeProcThreadAttributeList 失败，错误码 "
                        + Native.getLastError());
            }
            startup.lpAttributeList = attributeList;
            startup.write();

            if (!api.UpdateProcThreadAttribute(attributeList, 0,
                    Pointer.createConstant(AppContainerNative.PROC_THREAD_ATTRIBUTE_SECURITY_CAPABILITIES),
                    capabilities.getPointer(), capabilities.size(), null, null)) {
                throw new IOException("注册 SECURITY_CAPABILITIES 失败，错误码 " + Native.getLastError());
            }

            Memory handles = new Memory(2L * Native.POINTER_SIZE);
            handles.setPointer(0, outWriteRef.getValue());
            handles.setPointer(Native.POINTER_SIZE, inReadRef.getValue());
            if (!api.UpdateProcThreadAttribute(attributeList, 0,
                    Pointer.createConstant(AppContainerNative.PROC_THREAD_ATTRIBUTE_HANDLE_LIST),
                    handles, 2L * Native.POINTER_SIZE, null, null)) {
                throw new IOException("注册 HANDLE_LIST 失败，错误码 " + Native.getLastError());
            }

            // 传了自定义环境块后，CreateProcess 不再用父进程环境解析可执行文件；
            // 第一项是绝对路径时显式作为 lpApplicationName，避免 ERROR_ENVVAR_NOT_FOUND(203)
            String application = spec.argv().get(0);
            WString applicationName = application.indexOf('\\') >= 0 || application.indexOf('/') >= 0
                    ? new WString(application) : null;

            AppContainerNative.PROCESS_INFORMATION info = new AppContainerNative.PROCESS_INFORMATION();
            boolean created = api.CreateProcessW(applicationName, new WString(commandLine), null, null, true,
                    AppContainerNative.EXTENDED_STARTUPINFO_PRESENT
                            | AppContainerNative.CREATE_SUSPENDED
                            | AppContainerNative.CREATE_NO_WINDOW
                            | (environmentBlock != null ? AppContainerNative.CREATE_UNICODE_ENVIRONMENT : 0),
                    environmentBlock, new WString(workDir.toString()), startup, info);
            if (!created) {
                throw new IOException("CreateProcess 失败，错误码 " + Native.getLastError()
                        + "，命令：" + commandLine);
            }

            // JNA 结构/内存由 Java 对象持有，防止在 CreateProcess 之前被回收
            Reference.reachabilityFence(capabilities);
            Reference.reachabilityFence(capability);
            Reference.reachabilityFence(handles);
            Reference.reachabilityFence(attributeList);
            Reference.reachabilityFence(environmentBlock);

            ProcessSandbox.Handle job = processSandbox.attachByPid(info.dwProcessId);
            api.ResumeThread(info.hThread);

            // 子进程已持有自己的副本，父进程关掉子进程侧句柄
            closeQuietly(api, outWriteRef.getValue());
            closeQuietly(api, inReadRef.getValue());

            log.info("P2-2 沙箱: AppContainer 进程已启动 pid={}, tier={}, network={}, cwd={}",
                    info.dwProcessId, spec.tier().wireName(), spec.networkAllowed(), workDir);
            return new AppContainerProcess(api, info.hProcess, info.hThread,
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
            if (capabilitySid != null) {
                AppContainerNative.kernel32().LocalFree(capabilitySid);
            }
        }
    }

    // —— profile 与 ACL ——

    private synchronized void ensureProfile() {
        if (profileReady || profileFailed) {
            return;
        }
        try {
            AppContainerNative.UserEnv userEnv = AppContainerNative.userEnv();
            PointerByReference sidRef = new PointerByReference();
            int hr = userEnv.CreateAppContainerProfile(new WString(PROFILE_NAME),
                    new WString(PROFILE_DISPLAY), new WString(PROFILE_DESC), null, 0, sidRef);
            long code = hr & 0xFFFF_FFFFL;
            Pointer sid = sidRef.getValue();
            if (code != 0 && code != AppContainerNative.ERROR_ALREADY_EXISTS_HR) {
                log.warn("P2-2 沙箱: CreateAppContainerProfile 失败 hr=0x{}", Long.toHexString(code));
                profileFailed = true;
                return;
            }
            if (sid == null) {
                int derived = userEnv.DeriveAppContainerSidFromAppContainerName(
                        new WString(PROFILE_NAME), sidRef);
                long derivedCode = derived & 0xFFFF_FFFFL;
                sid = sidRef.getValue();
                if (derivedCode != 0 || sid == null) {
                    log.warn("P2-2 沙箱: DeriveAppContainerSid 失败 hr=0x{}",
                            Long.toHexString(derivedCode));
                    profileFailed = true;
                    return;
                }
            }
            String sidString = toSidString(sid);
            if (sidString == null) {
                log.warn("P2-2 沙箱: ConvertSidToStringSid 失败");
                profileFailed = true;
                return;
            }
            appContainerSid = sid;
            appContainerSidString = sidString;
            profileReady = true;
            log.info("P2-2 沙箱: AppContainer profile 就绪 name={}, sid={}", PROFILE_NAME, sidString);
        } catch (Throwable t) {
            log.warn("P2-2 沙箱: profile 初始化异常 {}", t.toString());
            profileFailed = true;
        }
    }

    private String toSidString(Pointer sid) {
        PointerByReference stringRef = new PointerByReference();
        if (!AppContainerNative.advapi32().ConvertSidToStringSidW(sid, stringRef)) {
            return null;
        }
        Pointer stringPointer = stringRef.getValue();
        try {
            return stringPointer.getWideString(0);
        } finally {
            AppContainerNative.kernel32().LocalFree(stringPointer);
        }
    }

    /**
     * P2-6：工具链授权。安装目录给只读、缓存目录给可写；授权失败只告警，
     * 不阻断沙箱启动——命令会以「找不到程序 / 拒绝访问」的形式暴露，比整条命令回退宿主更容易定位。
     */
    private void grantToolchain(Spec spec) {
        for (Path dir : spec.readOnlyDirs()) {
            grant(dir, Files.isRegularFile(dir) ? RIGHTS_FILE_READ : RIGHTS_READ_ONLY);
        }
        for (Path dir : spec.writableDirs()) {
            grant(dir, Files.isRegularFile(dir) ? RIGHTS_FILE_WRITE : RIGHTS_WRITE);
        }
    }

    /** 用 icacls 给包 SID 授权；同一目录同一档位只授权一次 */
    private boolean grant(Path dir, String rights) {
        if (dir == null || appContainerSidString == null) {
            return false;
        }
        Path normalized = dir.toAbsolutePath().normalize();
        if (!Files.exists(normalized)) {
            log.debug("P2-2 沙箱: 授权目标不存在，跳过 {}", normalized);
            return false;
        }
        String key = normalized + "|" + rights;
        if (grantedPaths.contains(key)) {
            return true;
        }
        try {
            Process process = new ProcessBuilder("icacls", normalized.toString(), "/grant",
                    "*" + appContainerSidString + ":" + rights, "/C", "/Q")
                    .redirectErrorStream(true)
                    .start();
            // 先等结束再读输出：先读会一直阻塞到 EOF，20 秒超时形同虚设
            boolean done = process.waitFor(20, TimeUnit.SECONDS);
            int exit = done ? process.exitValue() : -1;
            if (!done) {
                process.destroyForcibly();
            }
            String detail = new String(process.getInputStream().readAllBytes(),
                    java.nio.charset.StandardCharsets.UTF_8).trim();
            if (exit == 0) {
                // icacls 在个别路径上会返回 0 但实际没写入 ACE（例如文件系统不支持继承），
                // 读回 ACL 确认一次，避免「日志说授权成功、沙箱里还是拒绝访问」
                if (!aclContainsSandboxSid(normalized)) {
                    log.warn("P2-2 沙箱: icacls 返回成功但 ACL 中找不到包 SID path={}, detail={}",
                            normalized, detail);
                    logGrantDeniedHint(normalized, rights, detail);
                    return false;
                }
                grantedPaths.add(key);
                log.info("P2-2 沙箱: 已授权 {} -> {}（{}）", normalized, appContainerSidString, rights);
                return true;
            }
            log.warn("P2-2 沙箱: icacls 授权失败 path={}, rights={}, exit={}, detail={}",
                    normalized, rights, exit, detail);
            logGrantDeniedHint(normalized, rights, detail);
        } catch (Exception e) {
            log.warn("P2-2 沙箱: icacls 执行失败 path={}: {}", normalized, e.toString());
        }
        return false;
    }

    /** 管理员/系统所有的目录当前用户改不了 ACL，日志里直接给出可执行的下一步 */
    private void logGrantDeniedHint(Path path, String rights, String detail) {
        if (detail == null || RIGHTS_TRAVERSE.equals(rights)) {
            return;
        }
        if (detail.toLowerCase(Locale.ROOT).contains("denied") || detail.contains("拒绝访问")) {
            log.warn("P2-6 沙箱: {} 不属于当前用户，无法自动授权；请管理员执行一次 "
                            + "icacls \"{}\" /grant *{}:{} /C，"
                            + "或把工具链安装到用户目录 / Program Files",
                    path, path, appContainerSidString, rights);
        }
    }

    /**
     * P2-6：给工作区的祖先目录补「遍历」权限（不含盘根）。
     *
     * <p>Maven 的 mvn.cmd 会从当前目录逐级 {@code cd ..} 找 {@code .mvn}，AppContainer
     * 在祖先目录没有遍历权限时每次 cd 都报「拒绝访问」，最终打不出正常错误信息。
     * 只授 {@code (X)}：能穿过目录，但不能列目录、不能读里面的文件。</p>
     */
    private void grantAncestorTraverse(Path workDir) {
        Path parent = workDir.getParent();
        while (parent != null && parent.getParent() != null) {
            grant(parent, RIGHTS_TRAVERSE);
            parent = parent.getParent();
        }
    }

    /** 读回目标对象自身 ACL，确认包 SID 的授权项真的写进去了 */
    private boolean aclContainsSandboxSid(Path path) {
        try {
            Process process = new ProcessBuilder("icacls", path.toString())
                    .redirectErrorStream(true)
                    .start();
            String acl = new String(process.getInputStream().readAllBytes(),
                    java.nio.charset.StandardCharsets.UTF_8);
            process.waitFor(10, TimeUnit.SECONDS);
            return acl.contains(appContainerSidString);
        } catch (Exception e) {
            log.debug("P2-2 沙箱: 读回 ACL 失败 path={}: {}", path, e.toString());
            return false;
        }
    }

    // —— 启动参数 ——

    /** 把能力 SID 字符串转成 PSID；失败返回 null（按断网处理） */
    private Pointer convertSid(String sidString) {
        PointerByReference sidRef = new PointerByReference();
        if (!AppContainerNative.advapi32().ConvertStringSidToSidW(new WString(sidString), sidRef)) {
            return null;
        }
        return sidRef.getValue();
    }

    /** Windows 命令行引号规则：反斜杠只在引号前转义，末尾反斜杠翻倍 */
    static String buildCommandLine(List<String> argv) {
        StringBuilder line = new StringBuilder();
        for (int i = 0; i < argv.size(); i++) {
            if (i > 0) {
                line.append(' ');
            }
            line.append(quote(argv.get(i)));
        }
        return line.toString();
    }

    private static String quote(String arg) {
        if (arg.isEmpty()) {
            return "\"\"";
        }
        boolean needsQuote = false;
        for (int i = 0; i < arg.length(); i++) {
            char c = arg.charAt(i);
            if (c == ' ' || c == '\t' || c == '"') {
                needsQuote = true;
                break;
            }
        }
        if (!needsQuote) {
            return arg;
        }
        StringBuilder quoted = new StringBuilder("\"");
        int backslashes = 0;
        for (int i = 0; i < arg.length(); i++) {
            char c = arg.charAt(i);
            if (c == '\\') {
                backslashes++;
                continue;
            }
            if (c == '"') {
                quoted.append("\\".repeat(2 * backslashes + 1)).append('"');
                backslashes = 0;
                continue;
            }
            if (backslashes > 0) {
                quoted.append("\\".repeat(backslashes));
                backslashes = 0;
            }
            quoted.append(c);
        }
        if (backslashes > 0) {
            quoted.append("\\".repeat(2 * backslashes));
        }
        quoted.append('"');
        return quoted.toString();
    }

    /**
     * 构造 CreateProcess 需要的 UTF-16 环境块：按变量名排序、每条 "K=V\0"，整体再以 \0 结尾。
     * 显式传入可以避免把 JWT、数据库密码等父进程变量带进沙箱。
     */
    static Memory buildEnvironmentBlock(Map<String, String> environment) {
        Map<String, String> effective = new java.util.TreeMap<>(String.CASE_INSENSITIVE_ORDER);
        effective.putAll(environment);
        // 调用方可能只传少量变量；缺了这些基础变量，CreateProcess 会直接
        // 返回 ERROR_ENVVAR_NOT_FOUND(203)，cmd 等工具也起不来
        for (String name : ENV_BASELINE) {
            if (!effective.containsKey(name)) {
                String value = System.getenv(name);
                if (value != null) {
                    effective.put(name, value);
                }
            }
        }
        List<String> entries = effective.entrySet().stream()
                .map(e -> e.getKey() + "=" + (e.getValue() == null ? "" : e.getValue()))
                .toList();
        int chars = 1;
        for (String entry : entries) {
            chars += entry.length() + 1;
        }
        Memory block = new Memory((long) chars * 2);
        long offset = 0;
        for (String entry : entries) {
            block.setWideString(offset, entry);
            offset += (entry.length() + 1) * 2L;
        }
        block.setShort(offset, (short) 0);
        return block;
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
}
