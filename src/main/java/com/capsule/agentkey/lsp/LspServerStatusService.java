package com.capsule.agentkey.lsp;

import com.capsule.agentkey.lsp.LspServerCatalog.LspServerSpec;
import com.capsule.agentkey.lsp.LspServerDetector.Detection;
import com.capsule.agentkey.lsp.LspServerDetector.NodeRuntime;
import com.capsule.agentkey.lsp.LspServerDetector.Status;
import com.capsule.agentkey.lsp.LspSettingsStore.ServerOverride;
import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.List;

/**
 * 汇总内置目录、自动探测、已安装版本、连接错误与安装任务，供设置页展示。
 */
@Service
public class LspServerStatusService {

    public record NodeStatus(boolean available, String path, String version, String source, String error) {
    }

    public record OverrideView(String command, List<String> args, List<String> extensions) {
    }

    public record ServerStatus(
            String id,
            String displayName,
            List<String> languages,
            List<String> extensions,
            String status,
            String statusLabel,
            String source,
            String sourceLabel,
            String version,
            String path,
            List<String> command,
            String error,
            boolean enabled,
            boolean installed,
            String installedVersion,
            String targetVersion,
            boolean updateAvailable,
            boolean installSupported,
            String runtimeNote,
            boolean runtimeAvailable,
            String officialSource,
            String installHint,
            OverrideView override,
            LspInstallerService.LspJobView job,
            String runtimeState,
            String runtimeLabel,
            String progress) {
    }

    public record LspStatus(String dataDir, NodeStatus node, List<ServerStatus> servers) {
    }

    private final LspProperties properties;
    private final LspSettingsStore settingsStore;
    private final LspServerDetector detector;
    private final LspServerManager manager;
    private final LspInstallerService installer;

    public LspServerStatusService(LspProperties properties, LspSettingsStore settingsStore,
                                  LspServerDetector detector, LspServerManager manager,
                                  LspInstallerService installer) {
        this.properties = properties;
        this.settingsStore = settingsStore;
        this.detector = detector;
        this.manager = manager;
        this.installer = installer;
    }

    public LspStatus status() {
        NodeRuntime runtime = detector.nodeRuntime();
        NodeStatus node = new NodeStatus(runtime.available(),
                runtime.node() == null ? null : runtime.node().toString(),
                runtime.version(), runtime.source(), runtime.error());
        List<ServerStatus> servers = new ArrayList<>();
        for (LspServerSpec spec : LspServerCatalog.all()) {
            servers.add(buildServerStatus(spec));
        }
        return new LspStatus(settingsStore.dataDir().toString(), node, servers);
    }

    public LspStatus refresh() {
        detector.invalidate();
        manager.clearErrors();
        return status();
    }

    private ServerStatus buildServerStatus(LspServerSpec spec) {
        Detection detection = detector.detect(spec);
        ServerOverride override = settingsStore.getOverride(spec.id());
        boolean enabled = override.enabledOrDefault();
        String lastError = manager.lastError(spec.id());
        boolean installed = installer.isInstalled(spec.id());
        String installedVersion = settingsStore.installedMetadata(spec.id())
                .map(LspSettingsStore.InstalledMetadata::version)
                .orElse(installed ? spec.version() : null);
        String targetVersion = spec.version();
        boolean updateAvailable = installed && installedVersion != null && targetVersion != null
                && !installedVersion.equals(targetVersion);

        String status;
        String label;
        String error = null;
        if (detection.status() == Status.DISABLED) {
            status = "DISABLED";
            label = "已停用";
        } else if (detection.status() == Status.ERROR || lastError != null) {
            status = "ERROR";
            label = "运行异常";
            error = detection.error() != null ? detection.error() : lastError;
        } else if (detection.status() == Status.INSTALLED) {
            status = "INSTALLED";
            label = "已安装";
        } else if (detection.status() == Status.DETECTED) {
            status = "DETECTED";
            label = "已检测到";
        } else {
            status = "MISSING";
            label = "未安装";
        }

        String source = detection.source();
        String sourceLabel = switch (source == null ? "" : source) {
            case "custom" -> "自定义命令";
            case "installed" -> "应用数据目录";
            case "project" -> "项目本地";
            case "detected" -> "系统目录";
            case "disabled" -> "已停用";
            default -> "—";
        };

        OverrideView overrideView = new OverrideView(
                override.commandOrEmpty(),
                override.argsOrEmpty(),
                override.extensionsOrEmpty());

        LspInstallerService.LspJobView job = installer.latestJob(spec.id());
        if (job != null && !"RUNNING".equals(job.state())
                && (job.finishedAt() <= 0 || System.currentTimeMillis() - job.finishedAt() > 120_000)) {
            job = null;
        }

        // 运行时状态（best-effort）：初始化中 / 就绪 / 忙碌 / 运行异常；未启动过为 null
        String runtimeState = manager.runtimeState(spec.id());
        String runtimeLabel = switch (runtimeState == null ? "" : runtimeState) {
            case "READY" -> "就绪";
            case "BUSY" -> "忙碌";
            case "INITIALIZING" -> "初始化中";
            case "ERROR" -> "运行异常";
            default -> null;
        };
        String progress = manager.runtimeProgress(spec.id());

        return new ServerStatus(
                spec.id(),
                spec.displayName(),
                spec.languages(),
                detector.effectiveExtensions(spec),
                status,
                label,
                source,
                sourceLabel,
                detection.version(),
                detection.path(),
                detection.command(),
                error,
                enabled,
                installed,
                installedVersion,
                targetVersion,
                updateAvailable,
                spec.installSupported(),
                spec.runtimeNote(),
                detector.runtimeAvailable(spec),
                spec.officialSource(),
                spec.installHint(),
                overrideView,
                job,
                runtimeState,
                runtimeLabel,
                progress);
    }
}
