package com.capsule.agentkey.service.sandbox;

import com.sun.jna.Library;
import com.sun.jna.Native;
import com.sun.jna.Pointer;
import com.sun.jna.WString;
import com.sun.jna.ptr.IntByReference;
import com.sun.jna.ptr.PointerByReference;

/**
 * P2-7：低完整性（Low IL）启动器用到的 Win32 声明。
 *
 * <p>与 {@link AppContainerNative} 的区别：AppContainer 靠「包 SID + 能力」限制进程，
 * 需要给每个可访问目录授包 SID；低完整性靠「完整性标签」限制，只需把工作区与缓存目录
 * 降到 Low，工具链安装目录一律不用动。这里只声明令牌与 {@code CreateProcessAsUser} 相关的
 * 子集，管道、结构体、进程句柄操作继续复用 {@link AppContainerNative} 的声明。</p>
 */
final class LowIntegrityNative {

    private LowIntegrityNative() {
    }

    /** Low 完整性级别 SID（S-1-16-4096）；Medium 是 -8192，High 是 -12288 */
    static final String LOW_INTEGRITY_SID = "S-1-16-4096";
    /** TokenIntegrityLevel */
    static final int TOKEN_INTEGRITY_LEVEL = 25;
    /** SE_GROUP_INTEGRITY：标签 SID 必须带这个属性才会被当成完整性级别 */
    static final int SE_GROUP_INTEGRITY = 0x0000_0020;
    static final int TOKEN_QUERY = 0x0000_0008;
    static final int TOKEN_ALL_ACCESS = 0x000F_01FF;
    static final int MAXIMUM_ALLOWED = 0x0200_0000;
    /** SecurityImpersonation */
    static final int SECURITY_IMPERSONATION = 2;
    /** TokenPrimary */
    static final int TOKEN_PRIMARY = 1;

    private static volatile Advapi32Token advapi32;
    private static volatile Kernel32Token kernel32;

    static Advapi32Token advapi32() {
        Advapi32Token local = advapi32;
        if (local == null) {
            synchronized (LowIntegrityNative.class) {
                local = advapi32;
                if (local == null) {
                    local = Native.load("advapi32", Advapi32Token.class);
                    advapi32 = local;
                }
            }
        }
        return local;
    }

    static Kernel32Token kernel32() {
        Kernel32Token local = kernel32;
        if (local == null) {
            synchronized (LowIntegrityNative.class) {
                local = kernel32;
                if (local == null) {
                    local = Native.load("kernel32", Kernel32Token.class);
                    kernel32 = local;
                }
            }
        }
        return local;
    }

    /** advapi32 里令牌与进程创建相关的子集 */
    interface Advapi32Token extends Library {

        boolean OpenProcessToken(Pointer processHandle, int desiredAccess, PointerByReference tokenHandle);

        boolean DuplicateTokenEx(Pointer existingToken, int desiredAccess, Pointer tokenAttributes,
                                 int impersonationLevel, int tokenType, PointerByReference newToken);

        boolean SetTokenInformation(Pointer tokenHandle, int tokenInformationClass,
                                    Pointer tokenInformation, int tokenInformationLength);

        boolean GetTokenInformation(Pointer tokenHandle, int tokenInformationClass,
                                    Pointer tokenInformation, int tokenInformationLength,
                                    IntByReference returnLength);

        boolean CreateProcessAsUserW(Pointer token, WString applicationName, WString commandLine,
                                     Pointer processAttributes, Pointer threadAttributes,
                                     boolean inheritHandles, int creationFlags,
                                     Pointer environment, WString currentDirectory,
                                     AppContainerNative.STARTUPINFOEXW startupInfo,
                                     AppContainerNative.PROCESS_INFORMATION processInformation);

        boolean ConvertSidToStringSidW(Pointer sid, PointerByReference stringSid);

        boolean ConvertStringSidToSidW(WString stringSid, PointerByReference sid);
    }

    /** kernel32 里本模块额外用到的子集（管道与句柄操作复用 AppContainerNative.kernel32()） */
    interface Kernel32Token extends Library {

        Pointer GetCurrentProcess();

        boolean CloseHandle(Pointer handle);

        Pointer LocalFree(Pointer memory);
    }
}
