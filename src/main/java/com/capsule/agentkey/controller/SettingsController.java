package com.capsule.agentkey.controller;

import com.capsule.agentkey.client.ModelCapability;
import com.capsule.agentkey.client.ModelCapabilityRegistry;
import com.capsule.agentkey.client.ProviderCatalog;
import com.capsule.agentkey.dto.ApiResponse;
import com.capsule.agentkey.entity.UserApiKey;
import com.capsule.agentkey.entity.UserSetting;
import com.capsule.agentkey.exception.BusinessException;
import com.capsule.agentkey.exception.ErrorCode;
import com.capsule.agentkey.repository.UserSettingRepository;
import com.capsule.agentkey.service.ApiKeyService;
import com.capsule.agentkey.service.CommandSettingsService;
import com.capsule.agentkey.service.WebSearchSettingsService;
import com.capsule.agentkey.util.CurrentUser;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.http.ResponseEntity;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.*;

import java.time.Instant;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executors;

/**
 * 设置中心接口（前端 SettingsView.vue 契约后端实现）。
 *
 * 4 组接口：
 *   GET/PUT /api/settings/defaults — 默认对话参数（默认模型/推理强度/权限）
 *   GET /api/models — 可切换的模型列表（available 取决于该 provider 是否有 API Key）
 *   GET /api/health — 健康检查 + 版本号 + 运行时长
 *   GET /api/mcp/status + PUT /api/mcp/enabled — MCP 全局开关（现有 McpController 扩展）
 *
 * 设计决策：默认值用 upsert（query → 没有就新建），保证第一次访问就有数据。
 */
@RestController
@RequestMapping("/api/settings")
@RequiredArgsConstructor
@Slf4j
public class SettingsController {

    private final UserSettingRepository settingRepo;
    private final ApiKeyService apiKeyService;
    private final WebSearchSettingsService webSearchSettingsService;
    private final CommandSettingsService commandSettingsService;
    private final ModelCapabilityRegistry capabilityRegistry;
    private final ProviderCatalog providerCatalog;

    /** 推理强度只有这四档；不支持原生参数的模型只开放 AUTO */
    private static final List<String> EFFORT_LEVELS = List.of("AUTO", "LOW", "MEDIUM", "HIGH");

    // ========== 默认对话参数 ==========

    @GetMapping("/defaults")
    public ApiResponse<Map<String, String>> getDefaults() {
        Long userId = CurrentUser.requireId();
        UserSetting s = settingRepo.findByUserId(userId).orElseGet(UserSetting::new);
        Map<String, String> resp = new LinkedHashMap<>();
        resp.put("model", s.getDefaultModel());
        resp.put("provider", s.getDefaultProvider());
        resp.put("reasoningEffort", s.getDefaultReasoningEffort());
        resp.put("permission", s.getDefaultPermission());
        return ApiResponse.success(resp);
    }

    @PutMapping("/defaults")
    @Transactional
    public ApiResponse<Map<String, String>> updateDefaults(@RequestBody Map<String, String> body) {
        Long userId = CurrentUser.requireId();
        UserSetting s = settingRepo.findByUserId(userId).orElseGet(() -> {
            UserSetting created = new UserSetting();
            created.setUserId(userId);
            return created;
        });
        if (body.containsKey("model") && !body.get("model").isBlank()) {
            s.setDefaultModel(body.get("model"));
        }
        // provider 允许空串清除（回落到按已配置 Key 自动解析）
        if (body.containsKey("provider")) {
            String provider = body.get("provider");
            s.setDefaultProvider(provider == null || provider.isBlank()
                    ? null : ProviderCatalog.normalizeProvider(provider));
        }
        if (body.containsKey("reasoningEffort") && !body.get("reasoningEffort").isBlank()) {
            s.setDefaultReasoningEffort(normalizeEffort(body.get("reasoningEffort")));
        }
        if (body.containsKey("permission") && !body.get("permission").isBlank()) {
            s.setDefaultPermission(body.get("permission"));
        }
        settingRepo.save(s);
        log.info("对话默认值已更新 [userId={}]", userId);
        // 读回完整值返回（body 可能只传了部分字段）
        Map<String, String> resp = new LinkedHashMap<>();
        resp.put("model", s.getDefaultModel());
        resp.put("provider", s.getDefaultProvider());
        resp.put("reasoningEffort", s.getDefaultReasoningEffort());
        resp.put("permission", s.getDefaultPermission());
        return ApiResponse.success(resp);
    }

    /** 推理强度是闭环枚举，非法值直接拒绝，不静默改成自动 */
    private static String normalizeEffort(String raw) {
        String v = raw == null ? "" : raw.trim().toUpperCase(Locale.ROOT);
        if (!EFFORT_LEVELS.contains(v)) {
            throw new BusinessException(ErrorCode.PARAM_INVALID,
                    "推理强度只能是 AUTO / LOW / MEDIUM / HIGH");
        }
        return v;
    }

    // ========== 命令执行规则（P1-4） ==========

    /** 命令执行设置：模式只读展示，允许/拒绝列表用户可编辑 */
    @GetMapping("/command")
    public ApiResponse<CommandSettingsService.State> getCommandSettings() {
        return ApiResponse.success(commandSettingsService.state(CurrentUser.requireId()));
    }

    /** 保存允许/拒绝列表；非法规则（星号不在末尾、裸星号）当场拒绝 */
    @PutMapping("/command")
    public ApiResponse<CommandSettingsService.State> updateCommandSettings(
            @RequestBody Map<String, String> body) {
        String allow = body == null ? "" : body.getOrDefault("allow", "");
        String deny = body == null ? "" : body.getOrDefault("deny", "");
        return ApiResponse.success(
                commandSettingsService.save(CurrentUser.requireId(), allow, deny));
    }

    // ========== 联网搜索 ==========

    @GetMapping("/web-search")
    public ResponseEntity<ApiResponse<WebSearchSettingsService.State>> getWebSearch() {
        return ResponseEntity.ok(ApiResponse.success(
                webSearchSettingsService.state(CurrentUser.requireId())));
    }

    @PutMapping("/web-search")
    public ResponseEntity<ApiResponse<WebSearchSettingsService.State>> updateWebSearch(
            @RequestBody Map<String, Object> body) {
        Object raw = body.get("enabled");
        if (!(raw instanceof Boolean enabled)) {
            throw new BusinessException(ErrorCode.PARAM_INVALID, "enabled 必须为布尔值");
        }
        Long userId = CurrentUser.requireId();
        webSearchSettingsService.setEnabled(userId, enabled);
        return ResponseEntity.ok(ApiResponse.success(
                webSearchSettingsService.state(userId)));
    }

    // ========== 模型列表 ==========

    /**
     * 模型列表：只返回"用户自己配过 API Key 的 provider"下可用的模型。
     *
     * <p>规则：
     * <ul>
     *   <li>有 Key 的 provider → 走 ApiKeyService 的 60s 缓存拉远端 /models 实时列表，再追加该 Key 手填的
     *       自定义模型（LinkedHashSet 保序去重）；远端失败或为空时仍返回自定义模型（不硬编码兜底）</li>
     *   <li>各 provider 用虚拟线程并行拉取，互相不阻塞——一个慢/不可达的 provider
     *       不再串行拖累整个列表（修复前最坏 5s 连接 + 10s 读超时 × provider 数）</li>
     *   <li>Ollama 本地 → 不需要 Key 也算 available（但也不硬编码具体模型名，由用户自己配）</li>
     *   <li>没有任何 Key → 返回空数组，前端据此提示"请先添加 API Key"</li>
     * </ul>
     */
    @GetMapping("/models")
    public ApiResponse<List<Map<String, Object>>> listModels() {
        Long userId = CurrentUser.requireId();
        List<UserApiKey> myKeys = apiKeyService.listByUserId(userId);
        Set<String> configuredProviders = new LinkedHashSet<>();
        Map<String, LinkedHashSet<String>> customModelsByProvider = new LinkedHashMap<>();
        for (UserApiKey k : myKeys) {
            if (k.getEncryptedKey() == null || k.getEncryptedKey().isBlank()) {
                continue;
            }
            String provider = k.getProvider().toUpperCase(Locale.ROOT);
            // Tavily 是搜索服务，不是对话 provider，混进模型列表只会产生无意义告警
            if ("TAVILY".equals(provider)) {
                continue;
            }
            configuredProviders.add(provider);
            String customModels = k.getCustomModels();
            if (customModels != null && !customModels.isBlank()) {
                customModelsByProvider
                        .computeIfAbsent(provider, ignored -> new LinkedHashSet<>())
                        .addAll(apiKeyService.parseCustomModels(customModels));
            }
        }

        List<String> chatProviders = new ArrayList<>(configuredProviders);
        Map<String, List<String>> modelsByProvider = new ConcurrentHashMap<>();
        try (var executor = Executors.newVirtualThreadPerTaskExecutor()) {
            for (String provider : chatProviders) {
                executor.submit(() -> {
                    modelsByProvider.put(provider, apiKeyService.listRemoteModelsCached(userId, provider));
                    return null;
                });
            }
        } // close() 等待全部拉取完成；任务内异常已被 listRemoteModelsCached 吞掉，不会中断其它 provider

        // 按 provider 的稳定顺序回填；远端在前、自定义追加在后，LinkedHashSet 保序去重
        List<Map<String, Object>> models = new ArrayList<>();
        for (String provider : chatProviders) {
            LinkedHashSet<String> merged = new LinkedHashSet<>(
                    modelsByProvider.getOrDefault(provider, List.of()));
            LinkedHashSet<String> custom = customModelsByProvider.get(provider);
            if (custom != null) {
                merged.addAll(custom);
            }
            for (String id : merged) {
                addModel(models, id, id, provider, true);
            }
        }
        // Ollama 本地是特例：不需要 Key，也不硬编码模型名，只提示前端可配置
        return ApiResponse.success(models);
    }

    /**
     * 内置 provider 清单：供 Key 页的 provider 建议与 base-url 提示使用。
     * 只暴露公开地址，不含任何密钥。
     */
    @GetMapping("/providers")
    public ApiResponse<List<Map<String, Object>>> listProviders() {
        List<Map<String, Object>> list = new ArrayList<>();
        for (ProviderCatalog.Endpoint endpoint : providerCatalog.builtins()) {
            Map<String, Object> item = new LinkedHashMap<>();
            item.put("provider", endpoint.provider());
            item.put("chatBaseUrl", endpoint.chatBaseUrl());
            item.put("modelsUrl", endpoint.modelsUrl());
            item.put("chatCompatible", endpoint.chatCompatible());
            list.add(item);
        }
        return ApiResponse.success(list);
    }

    /**
     * 单个模型条目。除可用性外带上推理强度能力：
     * 不支持的模型只允许「自动」，前端据此禁用其余档位，避免伪造可选。
     */
    private void addModel(List<Map<String, Object>> list, String id, String name,
                          String provider, boolean available) {
        ModelCapability capability = capabilityRegistry.lookup(id);
        boolean supportsEffort = capability.supportsReasoningEffort();
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("id", id);
        m.put("name", name);
        m.put("provider", provider);
        m.put("available", available);
        m.put("supportsReasoningEffort", supportsEffort);
        m.put("reasoningEfforts", supportsEffort ? EFFORT_LEVELS : List.of("AUTO"));
        // 模型自身的上下文窗口：优先 provider /models 元数据，其次本地目录；都没有则不返回该字段
        com.capsule.agentkey.agent.context.ModelWindowCatalog.lookupProviderWindow(id)
                .or(() -> com.capsule.agentkey.agent.context.ModelWindowCatalog.lookup(id))
                .ifPresent(window -> m.put("contextWindowTokens", window));
        list.add(m);
    }
}
