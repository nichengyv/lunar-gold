package com.capsule.agentkey.controller;

import com.capsule.agentkey.config.Capability;
import com.capsule.agentkey.config.RequiresCapability;
import com.capsule.agentkey.dto.ApiResponse;
import com.capsule.agentkey.exception.BusinessException;
import com.capsule.agentkey.exception.ErrorCode;
import com.capsule.agentkey.lsp.LspInstallerService;
import com.capsule.agentkey.lsp.LspInstallerService.LspJobView;
import com.capsule.agentkey.lsp.LspServerCatalog;
import com.capsule.agentkey.lsp.LspServerDetector;
import com.capsule.agentkey.lsp.LspServerManager;
import com.capsule.agentkey.lsp.LspServerStatusService;
import com.capsule.agentkey.lsp.LspServerStatusService.LspStatus;
import com.capsule.agentkey.lsp.LspSettingsStore;
import com.capsule.agentkey.lsp.LspSettingsStore.OverrideUpdate;
import com.capsule.agentkey.util.CurrentUser;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * 设置页「语言服务 / LSP」管理接口（仅桌面端有 LSP 能力，云端被能力拦截）。
 *
 * <p>只管理内置受控目录的探测、启停、安装/更新/卸载与自定义命令覆盖；
 * 不读取仓库内配置，不提供插件市场。</p>
 */
@RestController
@RequestMapping("/api/settings/lsp")
@RequiredArgsConstructor
@Slf4j
@RequiresCapability(Capability.LSP)
public class LspSettingsController {

    private final LspServerStatusService statusService;
    private final LspSettingsStore settingsStore;
    private final LspServerDetector detector;
    private final LspServerManager manager;
    private final LspInstallerService installer;

    @GetMapping
    public ApiResponse<LspStatus> status() {
        CurrentUser.requireId();
        return ApiResponse.success(statusService.status());
    }

    /** 重新探测本机与系统目录，并清除上次连接失败记录 */
    @PostMapping("/refresh")
    public ApiResponse<LspStatus> refresh() {
        CurrentUser.requireId();
        return ApiResponse.success(statusService.refresh());
    }

    @PutMapping("/{id}/enabled")
    public ApiResponse<LspStatus> setEnabled(@PathVariable String id, @RequestBody Map<String, Object> body) {
        CurrentUser.requireId();
        requireSpec(id);
        Object raw = body == null ? null : body.get("enabled");
        if (!(raw instanceof Boolean enabled)) {
            throw new BusinessException(ErrorCode.PARAM_INVALID, "enabled 必须为布尔值");
        }
        settingsStore.saveOverride(id, new OverrideUpdate(enabled, null, null, null));
        if (!enabled) {
            manager.closeServer(id);
        }
        detector.invalidate();
        return ApiResponse.success(statusService.status());
    }

    @PutMapping("/{id}/override")
    public ApiResponse<LspStatus> saveOverride(@PathVariable String id, @RequestBody Map<String, Object> body) {
        CurrentUser.requireId();
        requireSpec(id);
        Map<String, Object> safeBody = body == null ? Map.of() : body;
        String command = safeBody.containsKey("command") ? stringValue(safeBody.get("command")) : null;
        List<String> args = safeBody.containsKey("args") ? listValue(safeBody.get("args")) : null;
        List<String> extensions = safeBody.containsKey("extensions")
                ? listValue(safeBody.get("extensions")) : null;
        if (extensions != null) {
            for (String ext : extensions) {
                if (LspServerCatalog.normalizeExtension(ext) == null) {
                    throw new BusinessException(ErrorCode.PARAM_INVALID,
                            "扩展名格式不正确：" + ext + "（示例：.ts 或 ts）");
                }
            }
        }
        if (command != null && command.length() > 500) {
            throw new BusinessException(ErrorCode.PARAM_INVALID, "自定义命令过长");
        }
        if (args != null && args.size() > 50) {
            throw new BusinessException(ErrorCode.PARAM_INVALID, "启动参数过多");
        }
        settingsStore.saveOverride(id, new OverrideUpdate(null, command, args, extensions));
        // 覆盖配置变化时主动关闭旧连接，下次调用按新配置启动
        manager.closeServer(id);
        detector.invalidate();
        return ApiResponse.success(statusService.status());
    }

    @DeleteMapping("/{id}/override")
    public ApiResponse<LspStatus> clearOverride(@PathVariable String id) {
        CurrentUser.requireId();
        requireSpec(id);
        settingsStore.clearOverride(id);
        manager.closeServer(id);
        detector.invalidate();
        return ApiResponse.success(statusService.status());
    }

    @PostMapping("/{id}/install")
    public ApiResponse<LspJobView> install(@PathVariable String id) {
        CurrentUser.requireId();
        requireSpec(id);
        return ApiResponse.success(installer.startInstall(id));
    }

    @GetMapping("/jobs/{jobId}")
    public ApiResponse<LspJobView> job(@PathVariable String jobId) {
        CurrentUser.requireId();
        LspJobView view = installer.getJob(jobId);
        if (view == null) {
            throw new BusinessException(ErrorCode.NOT_FOUND, "安装任务不存在或已过期");
        }
        return ApiResponse.success(view);
    }

    @PostMapping("/jobs/{jobId}/cancel")
    public ApiResponse<LspJobView> cancel(@PathVariable String jobId) {
        CurrentUser.requireId();
        LspJobView view = installer.cancelJob(jobId);
        if (view == null) {
            throw new BusinessException(ErrorCode.NOT_FOUND, "安装任务不存在或已过期");
        }
        return ApiResponse.success(view);
    }

    @DeleteMapping("/{id}")
    public ApiResponse<LspStatus> uninstall(@PathVariable String id) {
        CurrentUser.requireId();
        requireSpec(id);
        installer.uninstall(id);
        detector.invalidate();
        return ApiResponse.success(statusService.status());
    }

    private static void requireSpec(String id) {
        if (LspServerCatalog.find(id).isEmpty()) {
            throw new BusinessException(ErrorCode.NOT_FOUND, "未知的语言服务：" + id);
        }
    }

    private static String stringValue(Object raw) {
        return raw == null ? "" : String.valueOf(raw);
    }

    private static List<String> listValue(Object raw) {
        List<String> result = new ArrayList<>();
        if (raw == null) {
            return result;
        }
        if (raw instanceof List<?> list) {
            for (Object item : list) {
                if (item != null && !String.valueOf(item).isBlank()) {
                    result.add(String.valueOf(item).trim());
                }
            }
            return result;
        }
        String text = String.valueOf(raw).trim();
        if (text.isEmpty()) {
            return result;
        }
        for (String part : text.split("\\r?\\n")) {
            if (!part.isBlank()) {
                result.add(part.trim());
            }
        }
        return result;
    }
}
