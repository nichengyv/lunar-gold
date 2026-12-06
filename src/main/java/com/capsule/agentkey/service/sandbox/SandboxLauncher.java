package com.capsule.agentkey.service.sandbox;

import java.io.IOException;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;

/**
 * 按沙箱档位启动命令进程（docs/SANDBOX_PLAN.md §4.2）。
 *
 * <p>P2-2 只提供 Windows AppContainer 实现与可用性判定，还没有接入
 * {@link com.capsule.agentkey.service.CommandService}；P2-3 再按档位分派。</p>
 */
public interface SandboxLauncher {

    /** 当前平台/配置能否用该启动器 */
    boolean supported();

    /** 启动器名，仅用于日志 */
    String name();

    /**
     * 启动一个受沙箱约束的进程。
     * 返回的 {@link Process} 的 stdout 已合并 stderr；调用方结束后应释放句柄。
     */
    Process launch(Spec spec) throws IOException;

    /**
     * @param argv           可执行程序 + 参数（第一项可以是绝对路径）
     * @param workDir        工作目录，必须落在工作区内
     * @param tier           沙箱档位
     * @param networkAllowed 是否允许联网（AppContainer 默认断网）
     * @param environment    子进程环境变量；null 表示继承父进程（生产应传净化后的环境）
     * @param readOnlyDirs   P2-6：工具链只读目录/文件（低完整性不需要授权，目前仅用于诊断与严格模式）
     * @param writableDirs   P2-6：缓存与临时目录；低完整性会把它们标成 Low 才能写
     */
    record Spec(List<String> argv, Path workDir, SandboxTier tier, boolean networkAllowed,
                Map<String, String> environment, List<Path> readOnlyDirs, List<Path> writableDirs) {

        public Spec(List<String> argv, Path workDir, SandboxTier tier, boolean networkAllowed) {
            this(argv, workDir, tier, networkAllowed, null);
        }

        public Spec(List<String> argv, Path workDir, SandboxTier tier, boolean networkAllowed,
                    Map<String, String> environment) {
            this(argv, workDir, tier, networkAllowed, environment, List.of(), List.of());
        }

        public Spec {
            if (argv == null || argv.isEmpty()) {
                throw new IllegalArgumentException("argv 不能为空");
            }
            if (workDir == null) {
                throw new IllegalArgumentException("workDir 不能为空");
            }
            if (tier == null) {
                throw new IllegalArgumentException("tier 不能为空");
            }
            if (readOnlyDirs == null) {
                readOnlyDirs = List.of();
            }
            if (writableDirs == null) {
                writableDirs = List.of();
            }
        }
    }
}
