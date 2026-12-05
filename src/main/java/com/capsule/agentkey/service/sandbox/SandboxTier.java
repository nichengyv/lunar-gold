package com.capsule.agentkey.service.sandbox;

import java.util.Locale;

/**
 * 命令沙箱档位（docs/SANDBOX_PLAN.md §2）。
 *
 * <p>与审批档 {@link com.capsule.agentkey.service.AgentPolicy.Permission} 正交：
 * 审批档决定「要不要用户确认」，沙箱档决定「命令能碰哪些文件、能不能联网」。
 * 与执行方式 {@code workspace.command.mode} 也相互独立。</p>
 *
 * <p>P2-1 只有档位语义与标注，OS 级隔离（Windows AppContainer）在 P2-2 接入；
 * 因此当前 {@link SandboxSettings#enforced()} 恒为 false，文案必须如实标注「未强制」。</p>
 */
public enum SandboxTier {

    /** 只读：工作区与系统均不可写，仅进程私有临时目录可写；网络关闭 */
    READ_ONLY("read-only", "只读"),

    /** 工作区可写：工作区与临时目录可写，系统其他位置只读；网络默认关闭 */
    WORKSPACE_WRITE("workspace-write", "工作区可写"),

    /** 完全放开：不限制文件与网络，等价 P1 的行为 */
    FULL("full", "完全放开");

    private final String wireName;
    private final String label;

    SandboxTier(String wireName, String label) {
        this.wireName = wireName;
        this.label = label;
    }

    /** 配置与日志里使用的名字 */
    public String wireName() {
        return wireName;
    }

    /** 给用户看的名字 */
    public String label() {
        return label;
    }

    /** 是否声明了隔离（full 之外的两档） */
    public boolean isolates() {
        return this != FULL;
    }

    /**
     * 解析配置值；空白或未知值一律按 {@link #FULL} 处理。
     *
     * 未知值不静默收紧，是因为档位写错时若被当成只读，会让用户以为「构建突然坏了」；
     * 启动日志会打印解析后的档位，配置写错能直接看出来。
     */
    public static SandboxTier from(String raw) {
        if (raw == null || raw.isBlank()) {
            return FULL;
        }
        return switch (raw.trim().toLowerCase(Locale.ROOT)) {
            case "read-only", "read_only", "readonly", "ro" -> READ_ONLY;
            case "workspace-write", "workspace_write", "workspacewrite", "workspace" -> WORKSPACE_WRITE;
            case "full", "danger-full-access", "none" -> FULL;
            default -> FULL;
        };
    }
}
