package com.capsule.agentkey.service.sandbox;

import com.sun.jna.Native;
import com.sun.jna.Pointer;
import com.sun.jna.ptr.IntByReference;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.util.Arrays;
import java.util.concurrent.TimeUnit;

/**
 * 用 Win32 句柄模拟 {@link Process}，供自建启动的沙箱进程复用。
 *
 * <p>AppContainer（{@link WindowsAppContainerLauncher}）与低完整性
 * （{@link WindowsLowIntegrityLauncher}）都用 {@code CreateProcess} 起进程，
 * 拿到的是一对句柄而不是 {@link ProcessBuilder}，所以在这里包成 {@code Process}。
 * stdout 与 stderr 共用同一个管道（等价 redirectErrorStream）；
 * stdin 由调用方 close 后变成 EOF。{@link #release()} 关闭全部句柄并释放 Job
 * （KILL_ON_JOB_CLOSE 会回收整棵进程树）。</p>
 */
class NativeProcess extends Process implements AutoCloseable {

    private final AppContainerNative.Kernel32Ex api;
    private final Pointer processHandle;
    private final Pointer threadHandle;
    private final Pointer stdoutRead;
    private final Pointer stdinWrite;
    private final ProcessSandbox.Handle jobHandle;
    private final int pid;
    private final InputStream stdout;

    private volatile boolean stdinClosed;
    private volatile boolean released;

    NativeProcess(AppContainerNative.Kernel32Ex api, Pointer processHandle, Pointer threadHandle,
                  Pointer stdoutRead, Pointer stdinWrite, ProcessSandbox.Handle jobHandle, int pid) {
        this.api = api;
        this.processHandle = processHandle;
        this.threadHandle = threadHandle;
        this.stdoutRead = stdoutRead;
        this.stdinWrite = stdinWrite;
        this.jobHandle = jobHandle == null ? ProcessSandbox.Handle.NOOP : jobHandle;
        this.pid = pid;
        this.stdout = new HandleInputStream(api, stdoutRead);
    }

    @Override
    public OutputStream getOutputStream() {
        return new OutputStream() {
            @Override
            public void write(int b) throws IOException {
                write(new byte[]{(byte) b}, 0, 1);
            }

            @Override
            public void write(byte[] b, int off, int len) throws IOException {
                if (stdinClosed) {
                    throw new IOException("stdin 已关闭");
                }
                byte[] slice = Arrays.copyOfRange(b, off, off + len);
                IntByReference written = new IntByReference();
                if (!api.WriteFile(stdinWrite, slice, slice.length, written, null)) {
                    throw new IOException("写入子进程 stdin 失败，错误码 " + Native.getLastError());
                }
            }

            @Override
            public void close() {
                closeStdin();
            }
        };
    }

    @Override
    public InputStream getInputStream() {
        return stdout;
    }

    @Override
    public InputStream getErrorStream() {
        // stderr 已合并进 stdout
        return InputStream.nullInputStream();
    }

    @Override
    public int waitFor() throws InterruptedException {
        while (true) {
            if (Thread.interrupted()) {
                throw new InterruptedException();
            }
            if (waitFor(200, TimeUnit.MILLISECONDS)) {
                return exitValue();
            }
        }
    }

    @Override
    public boolean waitFor(long timeout, TimeUnit unit) {
        long millis = unit.toMillis(timeout);
        int rc = api.WaitForSingleObject(processHandle,
                (int) Math.min(Integer.MAX_VALUE, Math.max(0, millis)));
        return rc == AppContainerNative.WAIT_OBJECT_0;
    }

    @Override
    public int exitValue() {
        IntByReference code = new IntByReference();
        if (!api.GetExitCodeProcess(processHandle, code)) {
            throw new IllegalThreadStateException("无法获取沙箱进程退出码");
        }
        int value = code.getValue();
        if (value == AppContainerNative.STILL_ACTIVE) {
            throw new IllegalThreadStateException("进程仍在运行");
        }
        return value;
    }

    @Override
    public boolean isAlive() {
        if (released) {
            return false;
        }
        IntByReference code = new IntByReference();
        return api.GetExitCodeProcess(processHandle, code)
                && code.getValue() == AppContainerNative.STILL_ACTIVE;
    }

    @Override
    public void destroy() {
        // 关 Job 句柄 = KILL_ON_JOB_CLOSE，整棵进程树一起回收；再兜底杀直接子进程
        jobHandle.close();
        api.TerminateProcess(processHandle, 1);
    }

    @Override
    public Process destroyForcibly() {
        destroy();
        return this;
    }

    @Override
    public long pid() {
        return pid;
    }

    /** CommandService 在命令结束后通过 AutoCloseable 释放句柄 */
    @Override
    public void close() {
        release();
    }

    /** 关闭全部句柄；重复调用安全 */
    void release() {
        if (released) {
            return;
        }
        released = true;
        closeStdin();
        jobHandle.close();
        closeQuietly(stdoutRead);
        closeQuietly(threadHandle);
        closeQuietly(processHandle);
    }

    private synchronized void closeStdin() {
        if (stdinClosed) {
            return;
        }
        stdinClosed = true;
        closeQuietly(stdinWrite);
    }

    private void closeQuietly(Pointer handle) {
        if (handle == null) {
            return;
        }
        try {
            api.CloseHandle(handle);
        } catch (Throwable ignore) {
            // 句柄已失效时没有可用的补偿手段
        }
    }

    /** 把管道读句柄包成 InputStream：ReadFile 阻塞直到有数据或管道关闭 */
    private static final class HandleInputStream extends InputStream {

        private final AppContainerNative.Kernel32Ex api;
        private final Pointer handle;
        private final byte[] buffer = new byte[8192];
        private int position;
        private int limit;
        private boolean eof;

        private HandleInputStream(AppContainerNative.Kernel32Ex api, Pointer handle) {
            this.api = api;
            this.handle = handle;
        }

        @Override
        public int read() throws IOException {
            byte[] one = new byte[1];
            int n = read(one, 0, 1);
            return n < 0 ? -1 : (one[0] & 0xFF);
        }

        @Override
        public int read(byte[] b, int off, int len) throws IOException {
            if (len == 0) {
                return 0;
            }
            if (position >= limit && !fill()) {
                return -1;
            }
            int n = Math.min(len, limit - position);
            System.arraycopy(buffer, position, b, off, n);
            position += n;
            return n;
        }

        private boolean fill() throws IOException {
            if (eof) {
                return false;
            }
            IntByReference read = new IntByReference();
            boolean ok = api.ReadFile(handle, buffer, buffer.length, read, null);
            if (!ok || read.getValue() <= 0) {
                // 管道写端关闭或进程被终止：都按 EOF 处理
                eof = true;
                return false;
            }
            position = 0;
            limit = read.getValue();
            return true;
        }
    }
}
