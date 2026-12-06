package com.capsule.agentkey.service.sandbox;

import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.util.List;
import java.util.Locale;

/**
 * 按 {@code workspace.command.sandbox.windows-launcher} 选择具体启动器（docs/SANDBOX_PLAN.md §4.3）。
 *
 * <p>两个 Windows 启动器的差别：</p>
 * <ul>
 *   <li>{@link WindowsLowIntegrityLauncher}（默认）：低完整性标签隔离，工具链不用授权、装哪儿都能用，
 *       隔离粒度弱（同机其他低完整性进程也能写工作区）；</li>
 *   <li>{@link WindowsAppContainerLauncher}（严格）：AppContainer 包 SID 隔离，默认断网，
 *       但需要给工具链装目录授包 SID，遇到管理员所有的安装目录需要一次性授权。</li>
 * </ul>
 *
 * <p>这里是容器里唯一的 {@link SandboxLauncher} Bean：上层只依赖接口，换实现不改执行链。</p>
 */
@Component
@Slf4j
public class SandboxLauncherRouter implements SandboxLauncher {

    private final String launcherMode;
    private final List<SandboxLauncher> launchers;

    public SandboxLauncherRouter(
            @Value("${workspace.command.sandbox.enabled:true}") boolean enabled,
            @Value("${workspace.command.sandbox.windows-launcher:auto}") String launcherMode,
            ProcessSandbox processSandbox) {
        this.launcherMode = launcherMode == null || launcherMode.isBlank()
                ? "auto" : launcherMode.trim();
        this.launchers = List.of(
                new WindowsLowIntegrityLauncher(enabled, this.launcherMode, processSandbox),
                new WindowsAppContainerLauncher(enabled, this.launcherMode, processSandbox));
    }

    @Override
    public boolean supported() {
        return delegate() != null;
    }

    @Override
    public String name() {
        SandboxLauncher launcher = delegate();
        return launcher == null ? "none" : launcher.name();
    }

    @Override
    public Process launch(Spec spec) throws IOException {
        SandboxLauncher launcher = delegate();
        if (launcher == null) {
            throw new IOException("当前平台/配置没有可用的沙箱启动器（platform="
                    + System.getProperty("os.name") + ", windows-launcher=" + launcherMode + "）");
        }
        if (log.isDebugEnabled()) {
            log.debug("命令沙箱启动器: {}（windows-launcher={}）", launcher.name(),
                    launcherMode.toLowerCase(Locale.ROOT));
        }
        return launcher.launch(spec);
    }

    /** 第一个可用实现：Low IL 优先，AppContainer 只在显式配置时可用 */
    private SandboxLauncher delegate() {
        for (SandboxLauncher launcher : launchers) {
            if (launcher.supported()) {
                return launcher;
            }
        }
        return null;
    }
}
