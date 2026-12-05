package com.capsule.agentkey.service.sandbox;

import com.sun.jna.Library;
import com.sun.jna.Native;
import com.sun.jna.Pointer;
import com.sun.jna.Structure;
import com.sun.jna.WString;
import com.sun.jna.ptr.IntByReference;
import com.sun.jna.ptr.LongByReference;
import com.sun.jna.ptr.PointerByReference;

/**
 * P2-2：AppContainer 启动器用到的 Win32 声明，集中在一处，避免 JNA 细节散落到业务代码。
 *
 * <p>只声明实际用到的函数；结构体布局按 x64 对齐，尺寸由单元测试钉住。
 * 这些 API 全部属于 Win8+ 的用户态接口，不需要管理员权限，也不需要 WDK。</p>
 */
final class AppContainerNative {

    private AppContainerNative() {
    }

    // —— 常量 ——
    static final int STARTF_USESTDHANDLES = 0x0000_0100;
    static final int CREATE_SUSPENDED = 0x0000_0004;
    static final int CREATE_NO_WINDOW = 0x0800_0000;
    static final int EXTENDED_STARTUPINFO_PRESENT = 0x0008_0000;
    static final int CREATE_UNICODE_ENVIRONMENT = 0x0000_0400;
    static final int HANDLE_FLAG_INHERIT = 0x0000_0001;
    static final int WAIT_OBJECT_0 = 0;
    static final int WAIT_TIMEOUT = 0x0000_0102;
    static final int STILL_ACTIVE = 259;
    static final long PROC_THREAD_ATTRIBUTE_HANDLE_LIST = 0x0002_0002L;
    static final long PROC_THREAD_ATTRIBUTE_SECURITY_CAPABILITIES = 0x0002_0009L;
    /** HRESULT_FROM_WIN32(ERROR_ALREADY_EXISTS)，profile 已存在时视为成功 */
    static final long ERROR_ALREADY_EXISTS_HR = 0x8007_00B7L;
    /** internetClient 能力 SID（S-1-15-3-1；S-1-15-2-* 是 AppContainer 包 SID，不能当能力用） */
    static final String INTERNET_CLIENT_SID = "S-1-15-3-1";
    static final int SE_GROUP_ENABLED = 0x0000_0004;

    private static volatile Kernel32Ex kernel32;
    private static volatile UserEnv userEnv;
    private static volatile Advapi32Ex advapi32;

    static Kernel32Ex kernel32() {
        Kernel32Ex local = kernel32;
        if (local == null) {
            synchronized (AppContainerNative.class) {
                local = kernel32;
                if (local == null) {
                    local = Native.load("kernel32", Kernel32Ex.class);
                    kernel32 = local;
                }
            }
        }
        return local;
    }

    static UserEnv userEnv() {
        UserEnv local = userEnv;
        if (local == null) {
            synchronized (AppContainerNative.class) {
                local = userEnv;
                if (local == null) {
                    local = Native.load("userenv", UserEnv.class);
                    userEnv = local;
                }
            }
        }
        return local;
    }

    static Advapi32Ex advapi32() {
        Advapi32Ex local = advapi32;
        if (local == null) {
            synchronized (AppContainerNative.class) {
                local = advapi32;
                if (local == null) {
                    local = Native.load("advapi32", Advapi32Ex.class);
                    advapi32 = local;
                }
            }
        }
        return local;
    }

    /** kernel32 里本模块用到的子集 */
    interface Kernel32Ex extends Library {

        boolean CreatePipe(PointerByReference hReadPipe, PointerByReference hWritePipe,
                           SECURITY_ATTRIBUTES lpPipeAttributes, int nSize);

        boolean SetHandleInformation(Pointer hObject, int dwMask, int dwFlags);

        boolean CreateProcessW(WString lpApplicationName, WString lpCommandLine,
                               Pointer lpProcessAttributes, Pointer lpThreadAttributes,
                               boolean bInheritHandles, int dwCreationFlags,
                               Pointer lpEnvironment, WString lpCurrentDirectory,
                               STARTUPINFOEXW lpStartupInfo, PROCESS_INFORMATION lpProcessInformation);

        int ResumeThread(Pointer hThread);

        int WaitForSingleObject(Pointer hHandle, int dwMilliseconds);

        boolean GetExitCodeProcess(Pointer hProcess, IntByReference lpExitCode);

        boolean TerminateProcess(Pointer hProcess, int uExitCode);

        boolean CloseHandle(Pointer hObject);

        int GetProcessId(Pointer process);

        boolean ReadFile(Pointer hFile, byte[] lpBuffer, int nNumberOfBytesToRead,
                         IntByReference lpNumberOfBytesRead, Pointer lpOverlapped);

        boolean WriteFile(Pointer hFile, byte[] lpBuffer, int nNumberOfBytesToWrite,
                          IntByReference lpNumberOfBytesWritten, Pointer lpOverlapped);

        boolean InitializeProcThreadAttributeList(Pointer lpAttributeList, int dwAttributeCount,
                                                  int dwFlags, LongByReference lpSize);

        boolean UpdateProcThreadAttribute(Pointer lpAttributeList, int dwFlags, Pointer attribute,
                                          Pointer lpValue, long cbSize,
                                          Pointer lpPreviousValue, Pointer lpReturnSize);

        void DeleteProcThreadAttributeList(Pointer lpAttributeList);

        Pointer LocalFree(Pointer hMem);
    }

    /** userenv.dll：AppContainer profile 与 SID 派生 */
    interface UserEnv extends Library {

        int CreateAppContainerProfile(WString pszAppContainerName, WString pszDisplayName,
                                      WString pszDescription, Pointer pCapabilities,
                                      int dwCapabilityCount, PointerByReference ppSidAppContainerSid);

        int DeriveAppContainerSidFromAppContainerName(WString pszAppContainerName,
                                                      PointerByReference ppsidAppContainerSid);
    }

    /** advapi32.dll：SID 转字符串 */
    interface Advapi32Ex extends Library {

        boolean ConvertSidToStringSidW(Pointer sid, PointerByReference stringSid);

        boolean ConvertStringSidToSidW(WString stringSid, PointerByReference sid);
    }

    @Structure.FieldOrder({"nLength", "lpSecurityDescriptor", "bInheritHandle"})
    public static class SECURITY_ATTRIBUTES extends Structure {
        public int nLength;
        public Pointer lpSecurityDescriptor;
        public boolean bInheritHandle;

        public SECURITY_ATTRIBUTES() {
            nLength = size();
        }
    }

    /** x64 下 104 字节 */
    @Structure.FieldOrder({"cb", "lpReserved", "lpDesktop", "lpTitle",
            "dwX", "dwY", "dwXSize", "dwYSize", "dwXCountChars", "dwYCountChars",
            "dwFillAttribute", "dwFlags", "wShowWindow", "cbReserved2", "lpReserved2",
            "hStdInput", "hStdOutput", "hStdError"})
    public static class STARTUPINFOW extends Structure {
        public int cb;
        public Pointer lpReserved;
        public Pointer lpDesktop;
        public Pointer lpTitle;
        public int dwX;
        public int dwY;
        public int dwXSize;
        public int dwYSize;
        public int dwXCountChars;
        public int dwYCountChars;
        public int dwFillAttribute;
        public int dwFlags;
        public short wShowWindow;
        public short cbReserved2;
        public Pointer lpReserved2;
        public Pointer hStdInput;
        public Pointer hStdOutput;
        public Pointer hStdError;
    }

    /** x64 下 112 字节 */
    @Structure.FieldOrder({"StartupInfo", "lpAttributeList"})
    public static class STARTUPINFOEXW extends Structure {
        public STARTUPINFOW StartupInfo = new STARTUPINFOW();
        public Pointer lpAttributeList;
    }

    @Structure.FieldOrder({"hProcess", "hThread", "dwProcessId", "dwThreadId"})
    public static class PROCESS_INFORMATION extends Structure {
        public Pointer hProcess;
        public Pointer hThread;
        public int dwProcessId;
        public int dwThreadId;
    }

    @Structure.FieldOrder({"AppContainerSid", "Capabilities", "CapabilityCount", "Reserved"})
    public static class SECURITY_CAPABILITIES extends Structure {
        public Pointer AppContainerSid;
        public Pointer Capabilities;
        public int CapabilityCount;
        public int Reserved;
    }

    @Structure.FieldOrder({"Sid", "Attributes"})
    public static class SID_AND_ATTRIBUTES extends Structure {
        public Pointer Sid;
        public int Attributes;
    }
}
