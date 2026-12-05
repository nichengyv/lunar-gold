package com.capsule.agentkey.service.sandbox;

import jakarta.annotation.PostConstruct;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

/**
 * 命令沙箱配置与对外文案（docs/SANDBOX_PLAN.md §4.3）。
 *
 * <p>P2-1 只落地档位模型：配置解析、启动日志、审批卡片与工具描述里的标注。
 * 真正的文件/网络隔离在 P2-2 由 Windows AppContainer 启动器实现，
 * 在那之前 {@link #enforced()} 必须保持 false，避免文案宣称一个不存在的边界。</p>
 */
@Component
@Slf4j
public class SandboxSettings {

    private final SandboxTier tier;
    private final boolean networkAllowed;
    private final String windowsLauncher;

    /** P2-3：沙箱生效时是否放宽允许列表为任意命令（内置/用户拒绝列表仍生效） */
    @Value("${workspace.command.sandbox.relax-allowlist:true}")
    private boolean relaxAllowlist = true;

    /** 执行链注入；手动构造（测试）时为 null，视为没有隔离能力 */
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private SandboxLauncher sandboxLauncher;

    /** 首次运行期失败后置位：之后的文案如实标注「未强制」，不再假装隔离可用 */
    private volatile boolean runtimeFailed;

    public SandboxSettings(
            @Value("${workspace.command.sandbox.mode:full}") String mode,
            @Value("${workspace.command.sandbox.network:false}") boolean networkAllowed,
            @Value("${workspace.command.sandbox.windows-launcher:auto}") String windowsLauncher) {
        this.tier = SandboxTier.from(mode);
        this.networkAllowed = networkAllowed;
        this.windowsLauncher = windowsLauncher == null || windowsLauncher.isBlank()
                ? "auto" : windowsLauncher.trim();
    }

    public SandboxTier tier() {
        return tier;
    }

    public boolean networkAllowed() {
        return networkAllowed;
    }

    public String windowsLauncher() {
        return windowsLauncher;
    }

    /** OS 级隔离是否已生效：声明了隔离档、启动器可用且运行期没有失败过 */
    public boolean enforced() {
        return tier.isolates() && !runtimeFailed
                && sandboxLauncher != null && sandboxLauncher.supported();
    }

    /** 沙箱生效时是否放宽允许列表（docs/SANDBOX_PLAN.md §4.2） */
    public boolean relaxAllowlist() {
        return relaxAllowlist;
    }

    /** 启动器运行期失败后调用：降级为宿主进程，并让后续文案标注「未强制」 */
    public void markRuntimeFailure(String reason) {
        if (!runtimeFailed) {
            runtimeFailed = true;
            log.warn("P2-3 沙箱: 运行期降级，后续命令按未隔离处理（{}）", reason);
        }
    }

    /**
     * 审批卡片 note 的附加说明；full 档返回 null（不标注）。
     * 形如「沙箱：工作区可写（未强制），网络关闭」。
     */
    public String commandNote() {
        if (!tier.isolates()) {
            return null;
        }
        return "沙箱：" + tier.label() + (enforced() ? "" : "（未强制）")
                + (networkAllowed ? "，允许联网" : "，网络关闭");
    }

    /** 工具描述里的补充说明；full 档返回空串 */
    public String toolHint() {
        if (!tier.isolates()) {
            return "";
        }
        return "\n8. 沙箱档位：" + tier.label()
                + (enforced() ? "" : "（隔离尚未生效，实际限制仍来自允许列表与审批）")
                + (networkAllowed ? "，可联网" : "，不能联网");
    }

    /** 启动日志 / 诊断用的一句话 */
    public String describe() {
        if (!tier.isolates()) {
            return "完全放开（无沙箱）";
        }
        return tier.label() + (enforced() ? "，已强制" : "，未强制（仅审批 + 允许列表）")
                + (networkAllowed ? "，允许联网" : "，网络关闭");
    }

    @PostConstruct
    void logStartup() {
        log.info("命令沙箱: mode={}, {}, windows-launcher={}",
                tier.wireName(), describe(), windowsLauncher);
    }
}
