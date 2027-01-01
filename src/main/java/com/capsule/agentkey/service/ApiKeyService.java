package com.capsule.agentkey.service;

import com.capsule.agentkey.agent.context.ModelWindowCatalog;
import com.capsule.agentkey.client.ProviderCatalog;
import com.capsule.agentkey.entity.UserApiKey;
import com.capsule.agentkey.exception.BusinessException;
import com.capsule.agentkey.exception.ErrorCode;
import com.capsule.agentkey.repository.UserApiKeyRepository;
import com.capsule.agentkey.util.AesUtil;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.LinkedHashSet;
import java.util.List;
import java.util.concurrent.ConcurrentHashMap;
//把用户填写的第三方API-KEY加密后存入数据库
@Service
@Slf4j
public class ApiKeyService {
    private final UserApiKeyRepository repo;
    private final AesUtil aesUtil;
    private final ProviderCatalog providerCatalog;

    public ApiKeyService(UserApiKeyRepository repo, AesUtil aesUtil, ProviderCatalog providerCatalog) {
        this.repo = repo;
        this.aesUtil = aesUtil;
        this.providerCatalog = providerCatalog;
    }

    //保存API密钥
    //事务保证原子性：旧实现"先删后插"中途异常（如 AES 加密失败）会丢掉用户已存的 Key，
    //且 delete+insert 会导致主键变化；改为查询命中则原地更新（upsert）
    @Transactional
    public void saveApiKey(Long userId, String provider, String plainKey, String alias) throws Exception {
        saveApiKey(userId, provider, plainKey, alias, null, null);
    }

    /** 保留旧 5 参重载，内部委托到带 customModels 的新签名。 */
    @Transactional
    public void saveApiKey(Long userId, String provider, String plainKey, String alias,
                           String baseUrl) throws Exception {
        saveApiKey(userId, provider, plainKey, alias, baseUrl, null);
    }

    /**
     * 保存/更新 Key。
     *
     * @param baseUrl 自定义 OpenAI 兼容 base-url；为空表示使用内置厂商地址。
     *                传空串也会清空已有覆盖地址，便于用户改回内置。
     * @param customModels 自定义模型 ID 列表（支持中英文逗号/换行分隔）；传空会清空已有自定义模型。
     */
    @Transactional
    public void saveApiKey(Long userId, String provider, String plainKey, String alias,
                           String baseUrl, String customModels) throws Exception {
        String normalizedCustomModels = normalizeCustomModels(customModels);
        String normalized = ProviderCatalog.normalizeProvider(provider);
        UserApiKey key = repo.findByUserIdAndProvider(userId, normalized)
                .orElseGet(() -> {
                    UserApiKey created = new UserApiKey();
                    created.setUserId(userId);
                    created.setProvider(normalized);
                    return created;
                });
        key.setProvider(normalized);
        key.setEncryptedKey(aesUtil.encrypt(plainKey));//plainKey就是用户输入的明文apikey
        key.setKeyAlias(alias);
        String normalizedBaseUrl = ProviderCatalog.normalizeBaseUrl(baseUrl);
        // 保存前校验：未知 provider 且没给 base-url 时提前报错，避免聊天才发现无法路由；
        // TAVILY 是搜索服务、没有模型列表接口，不参与该校验。
        if (!"TAVILY".equals(normalized)) {
            providerCatalog.resolve(normalized, normalizedBaseUrl);
        }
        key.setBaseUrl(normalizedBaseUrl);
        key.setCustomModels(normalizedCustomModels);
        repo.save(key);//存在则更新，不存在则插入
        modelsCache.remove(modelsCacheKey(userId, normalized));
        log.info("API Key 已保存 [userId={}, provider={}, baseUrl={}]",
                userId, normalized, normalizedBaseUrl == null ? "内置" : normalizedBaseUrl);
    }

    private static final int MAX_CUSTOM_MODEL_ID_LENGTH = 128;
    private static final int MAX_CUSTOM_MODELS = 50;

    /**
     * 归一化用户手填的自定义模型 ID：支持中英文逗号与换行分隔，逐项去空白、过滤空串、保序去重；
     * 单个 ID 不超过 128 字符、每个 Key 最多 50 个；全空归一化为 null，便于清空已有配置。
     */
    public String normalizeCustomModels(String raw) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        LinkedHashSet<String> ids = new LinkedHashSet<>();
        for (String part : raw.split("[,\uFF0C\r\n]+")) {
            String id = part.trim();
            if (id.isEmpty()) {
                continue;
            }
            if (id.length() > MAX_CUSTOM_MODEL_ID_LENGTH) {
                throw new BusinessException(ErrorCode.PARAM_INVALID,
                        "自定义模型 ID 不能超过 " + MAX_CUSTOM_MODEL_ID_LENGTH + " 个字符");
            }
            if (id.chars().anyMatch(ch -> Character.isWhitespace(ch)
                    || Character.isSpaceChar(ch) || Character.isISOControl(ch))) {
                throw new BusinessException(ErrorCode.PARAM_INVALID,
                        "自定义模型 ID 不能包含空白或控制字符");
            }
            ids.add(id);
        }
        if (ids.isEmpty()) {
            return null;
        }
        if (ids.size() > MAX_CUSTOM_MODELS) {
            throw new BusinessException(ErrorCode.PARAM_INVALID,
                    "自定义模型最多 " + MAX_CUSTOM_MODELS + " 个");
        }
        return String.join(",", ids);
    }

    /** 解析落库的自定义模型 ID；空或历史脏数据返回空列表，保序去重。 */
    public List<String> parseCustomModels(String stored) {
        if (stored == null || stored.isBlank()) {
            return List.of();
        }
        LinkedHashSet<String> ids = new LinkedHashSet<>();
        for (String part : stored.split("[,\uFF0C\r\n]+")) {
            String id = part.trim();
            if (!id.isEmpty()) {
                ids.add(id);
            }
        }
        return List.copyOf(ids);
    }

    /** 兼容旧数据：历史行可能以小写 provider 保存，先按归一化名查，再按原文兜底 */
    private UserApiKey findKey(Long userId, String provider) {
        if (userId == null || provider == null || provider.isBlank()) {
            return null;
        }
        String normalized = ProviderCatalog.normalizeProvider(provider);
        UserApiKey key = repo.findByUserIdAndProvider(userId, normalized).orElse(null);
        if (key == null && !normalized.equals(provider.trim())) {
            key = repo.findByUserIdAndProvider(userId, provider.trim()).orElse(null);
        }
        return key;
    }

    //用户发起聊天请求时，AgentChatController 调用
    //解密后的明文 Key 被传给 SpringAiAgentClient，用于调用 DeepSeek API
    //明文只在内存中存在，不落盘
    public String getDecryptedKey(Long userId, String provider) throws Exception {
        UserApiKey key = findKey(userId, provider);
        if (key == null) {
            throw new BusinessException("未找到API Key，请先配置");
        }
        return aesUtil.decrypt(key.getEncryptedKey());
    }

    /**
     * 解析本轮真正要用的 provider：
     * 1) 请求显式指定则用指定值；
     * 2) 否则有 DEEPSEEK Key 用 DEEPSEEK（兼容旧会话与旧客户端）；
     * 3) 否则用唯一已配置的对话 provider（只配了代理/硅基流动的新用户）；
     * 4) 都没有时仍返回 DEEPSEEK，让后续取 Key 给出「请先配置」的明确提示。
     */
    public String resolveProvider(Long userId, String requested) {
        if (requested != null && !requested.isBlank()) {
            return ProviderCatalog.normalizeProvider(requested);
        }
        List<UserApiKey> keys = repo.findByUserId(userId).stream()
                .filter(k -> k.getEncryptedKey() != null && !k.getEncryptedKey().isBlank())
                .filter(k -> !"TAVILY".equals(ProviderCatalog.normalizeProvider(k.getProvider())))
                .toList();
        if (keys.stream().anyMatch(k -> "DEEPSEEK".equals(ProviderCatalog.normalizeProvider(k.getProvider())))) {
            return "DEEPSEEK";
        }
        if (keys.size() == 1) {
            return ProviderCatalog.normalizeProvider(keys.get(0).getProvider());
        }
        return "DEEPSEEK";
    }

    /**
     * 聊天目标 base-url：Key 上保存的自定义地址优先，否则用内置厂商地址。
     *
     * @throws BusinessException provider 不可路由（未知且无 base-url / 原生协议不兼容）
     */
    public String chatBaseUrl(Long userId, String provider) {
        UserApiKey key = findKey(userId, provider);
        String customBaseUrl = key == null ? null : key.getBaseUrl();
        return providerCatalog.chatEndpoint(provider, customBaseUrl).chatBaseUrl();
    }

    /** 只判断是否已保存非空 Key，不涉及解密；用于联网开关状态判断 */
    public boolean hasKey(Long userId, String provider) {
        if (userId == null || provider == null || provider.isBlank()) {
            return false;
        }
        UserApiKey key = findKey(userId, provider);
        return key != null && key.getEncryptedKey() != null && !key.getEncryptedKey().isBlank();
    }

    public List<UserApiKey> listByUserId(Long userId) {
        return repo.findByUserId(userId);
    }

    /**
     * 用用户已存的 Key 实时拉取该 provider 实际可用的模型 id 列表（GET /models，不消耗 token）。
     *
     * <p>背景：模型目录硬编码会和账号真实可用模型脱节（例如代理网关只开通
     * deepseek-v4.1-flash，UI 却列 deepseek-chat），所以模型列表以 provider 返回为准。</p>
     *
     * <p>地址来源：Key 上保存的自定义 base-url 优先，否则用 ProviderCatalog 的内置地址；
     * 因此接入新厂商不需要改这里。</p>
     *
     * @throws BusinessException Key 未配置或 provider 无法解析模型地址
     * @throws Exception 网络/鉴权/解析失败，由调用方决定是否提示用户
     */
    public List<String> listRemoteModels(Long userId, String provider) throws Exception {
        String normalized = ProviderCatalog.normalizeProvider(provider);
        UserApiKey key = findKey(userId, normalized);
        if (key == null) {
            throw new BusinessException("未找到API Key，请先配置");
        }
        ProviderCatalog.Endpoint endpoint = providerCatalog.resolve(normalized, key.getBaseUrl());
        String plainKey = aesUtil.decrypt(key.getEncryptedKey());
        okhttp3.Request.Builder builder = new okhttp3.Request.Builder()
                .url(endpoint.modelsUrl())
                .get();
        applyAuth(builder, endpoint.authStyle(), plainKey);
        try (okhttp3.Response resp = newOkhttp().newCall(builder.build()).execute()) {
            if (!resp.isSuccessful()) {
                throw new BusinessException(ErrorCode.BUSINESS_ERROR,
                        normalized + " 拉取模型列表失败（HTTP " + resp.code() + "）");
            }
            String body = resp.body() == null ? "" : resp.body().string();
            com.fasterxml.jackson.databind.JsonNode root =
                    new com.fasterxml.jackson.databind.ObjectMapper().readTree(body);
            List<String> ids = new java.util.ArrayList<>();
            for (com.fasterxml.jackson.databind.JsonNode node : root.path("data")) {
                String id = node.path("id").asText("");
                if (!id.isBlank()) {
                    ids.add(id);
                    // 模型自身的上下文窗口配置（如 OpenRouter 的 context_length）优先用于压缩预算，
                    // 查不到时再回落到本地 ModelWindowCatalog 目录
                    Integer contextWindow = extractContextWindow(node);
                    if (contextWindow != null) {
                        ModelWindowCatalog.registerProviderWindow(id, contextWindow);
                    }
                }
            }
            return ids;
        }
    }

    /** 常见 OpenAI 兼容 /models 条目里的上下文窗口字段别名（不同厂商命名不同） */
    private static final String[] CONTEXT_WINDOW_FIELDS = {
            "context_length", "context_window", "max_context_length",
            "max_model_len", "max_input_tokens"
    };

    /**
     * 从单个 /models 模型条目解析上下文窗口 tokens；没有或非法返回 null。
     * 支持顶层别名字段与 OpenRouter 的 {@code top_provider.context_length}。
     */
    static Integer extractContextWindow(com.fasterxml.jackson.databind.JsonNode node) {
        if (node == null) {
            return null;
        }
        for (String field : CONTEXT_WINDOW_FIELDS) {
            Integer value = positiveInt(node.path(field));
            if (value != null) {
                return value;
            }
        }
        return positiveInt(node.path("top_provider").path("context_length"));
    }

    private static Integer positiveInt(com.fasterxml.jackson.databind.JsonNode valueNode) {
        if (valueNode == null || valueNode.isMissingNode() || valueNode.isNull()) {
            return null;
        }
        long value;
        if (valueNode.isNumber()) {
            value = valueNode.asLong();
        } else {
            try {
                value = Long.parseLong(valueNode.asText("").trim());
            } catch (NumberFormatException e) {
                return null;
            }
        }
        if (value <= 0) {
            return null;
        }
        return value > Integer.MAX_VALUE ? Integer.MAX_VALUE : (int) value;
    }

    /** 按服务约定附加鉴权头：OpenAI 兼容用 Bearer，Anthropic 用 x-api-key + 版本号 */
    private void applyAuth(okhttp3.Request.Builder builder,
                           ProviderCatalog.AuthStyle style, String plainKey) {
        if (style == ProviderCatalog.AuthStyle.ANTHROPIC) {
            builder.addHeader("x-api-key", plainKey.trim())
                    .addHeader("anthropic-version", "2023-06-01");
        } else {
            builder.addHeader("Authorization", "Bearer " + plainKey.trim());
        }
    }

    public void deleteById(Long id, Long userId) {
        UserApiKey key = repo.findById(id).orElseThrow(() -> new BusinessException("Key不存在"));
        if (!key.getUserId().equals(userId)) {
            throw new BusinessException("无权操作");
        }
        repo.delete(key);
        modelsCache.remove(modelsCacheKey(userId, key.getProvider()));
    }

    // ========== 远端模型列表缓存 ==========
    // /api/models 每次打开对话页/设置页都会触发，无缓存时每个已配 Key 的 provider 都要实时
    // 打一次远端 GET /models（5s 连接 + 10s 读超时），网络稍慢整个页面就被拖住。
    // 成功与失败都缓存：失败缓存空列表，provider 恢复前用户不会被反复卡住。
    // Key 增删改时主动失效，保证保存后下一次请求就能拉到新列表。
    private record CachedModels(List<String> models, long expiresAt) {}

    private static final long MODELS_CACHE_TTL_MS = 60_000;
    private final ConcurrentHashMap<String, CachedModels> modelsCache = new ConcurrentHashMap<>();

    private static String modelsCacheKey(Long userId, String provider) {
        return userId + ":" + ProviderCatalog.normalizeProvider(provider);
    }

    /** 清除某用户某 provider 的模型列表缓存（Key 保存/删除后调用） */
    public void invalidateModelsCache(Long userId, String provider) {
        modelsCache.remove(modelsCacheKey(userId, provider));
    }

    /**
     * 带缓存的模型列表：60s TTL 内直接返回缓存；未命中实时拉取并把结果写入缓存。
     * 拉取失败返回空列表不抛出——该 provider 视为暂无可用模型，由缓存挡住后续重试。
     */
    public List<String> listRemoteModelsCached(Long userId, String provider) {
        String cacheKey = modelsCacheKey(userId, provider);
        long now = System.currentTimeMillis();
        CachedModels hit = modelsCache.get(cacheKey);
        if (hit != null && hit.expiresAt() > now) {
            return hit.models();
        }
        try {
            List<String> models = listRemoteModels(userId, provider);
            modelsCache.put(cacheKey, new CachedModels(List.copyOf(models), now + MODELS_CACHE_TTL_MS));
            return models;
        } catch (Exception e) {
            log.warn("拉取模型列表失败，{}s 内不再重试 [userId={}, provider={}]: {}",
                    MODELS_CACHE_TTL_MS / 1000, userId, provider, e.getMessage());
            modelsCache.put(cacheKey, new CachedModels(List.of(), now + MODELS_CACHE_TTL_MS));
            return List.of();
        }
    }

    /**
     * 测试 API Key 是否可用：按 provider 调一次最便宜的只读端点。
     *
     * 背景：用户保存了错误的 Key 只能等到聊天时才发现，体验差。
     * 这里在保存前/列表中提供"测试连接"，成功即返回，失败抛 BusinessException 并附带可读原因。
     *
     * 各 provider 选择的探活端点原则：成本最低、不改用户数据、能验证鉴权。
     * OpenAI 兼容协议的 provider（DEEPSEEK / 智谱 GLM / Moonshot / Ollama 等）
     * 统一走 GET /models，由 provider 配置的 base-url 决定目标地址。
     */
    public void testConnection(String provider, String plainKey) {
        testConnection(provider, plainKey, null);
    }

    /** 用已保存的 Key 测试连接：解密只发生在内存里，不回传给前端 */
    public void testSavedKey(Long userId, Long keyId) {
        UserApiKey key = repo.findById(keyId)
                .filter((k) -> userId != null && userId.equals(k.getUserId()))
                .orElseThrow(() -> new BusinessException("API Key 不存在"));
        try {
            String plainKey = aesUtil.decrypt(key.getEncryptedKey());
            testConnection(key.getProvider(), plainKey, key.getBaseUrl());
        } catch (BusinessException e) {
            throw e;
        } catch (Exception e) {
            log.warn("已保存 Key 测试连接失败 [keyId={}, provider={}]: {}", keyId, key.getProvider(), e.getMessage());
            throw new BusinessException(ErrorCode.BUSINESS_ERROR, "连接失败: " + e.getMessage());
        }
    }

    /**
     * 测试连接（支持自定义 base-url）。
     *
     * <p>OpenAI 兼容服务统一走 GET /models：成本最低、不改用户数据、能验证鉴权；
     * Tavily 是搜索服务，单独发一次最简搜索。
     *
     * @param baseUrl 自定义 OpenAI 兼容地址；为空用内置地址
     */
    public void testConnection(String provider, String plainKey, String baseUrl) {
        if (provider == null || plainKey == null || plainKey.isBlank()) {
            throw new BusinessException(ErrorCode.PARAM_INVALID, "provider 与 apiKey 不能为空");
        }
        String normalized = ProviderCatalog.normalizeProvider(provider);
        try {
            if ("TAVILY".equals(normalized)) {
                testTavily(plainKey.trim());
                return;
            }
            ProviderCatalog.Endpoint endpoint = providerCatalog.resolve(normalized, baseUrl);
            testOpenAiCompat(plainKey.trim(), endpoint, normalized);
        } catch (BusinessException e) {
            throw e;
        } catch (Exception e) {
            log.warn("API Key 测试连接失败 [provider={}]: {}", provider, e.getMessage());
            throw new BusinessException(ErrorCode.BUSINESS_ERROR, "连接失败: " + e.getMessage());
        }
    }

    /** OpenAI 兼容协议通用鉴权测试：GET /models，最便宜、不消耗 token */
    private void testOpenAiCompat(String apiKey, ProviderCatalog.Endpoint endpoint,
                                  String provider) throws Exception {
        okhttp3.Request.Builder builder = new okhttp3.Request.Builder()
                .url(endpoint.modelsUrl())
                .get();
        applyAuth(builder, endpoint.authStyle(), apiKey);
        try (okhttp3.Response resp = newOkhttp().newCall(builder.build()).execute()) {
            if (!resp.isSuccessful()) {
                throw new BusinessException(ErrorCode.BUSINESS_ERROR,
                        describeOpenAiCompatFailure(provider, resp.code()));
            }
        }
    }

    /** 把 HTTP 状态码翻译成用户能直接照做的排查提示，避免所有错误都只说“鉴权失败” */
    private String describeOpenAiCompatFailure(String provider, int statusCode) {
        if (statusCode == 401 || statusCode == 403) {
            return provider + " 鉴权失败（HTTP " + statusCode + "）：API Key 无效或已过期，请重新复制完整 Key";
        }
        if (statusCode == 402) {
            return provider + " 账户余额不足（HTTP 402）：请到服务商控制台充值，或更换一个可用 Key";
        }
        if (statusCode == 404) {
            return provider + " 接口地址不存在（HTTP 404）：请检查 Base URL 是否包含版本前缀（如 /v1 或 /api/paas/v4）";
        }
        if (statusCode == 429) {
            return provider + " 请求被限流或额度不足（HTTP 429）：请稍后重试，并检查账户余额与限流策略";
        }
        if (statusCode >= 500) {
            return provider + " 服务暂时不可用（HTTP " + statusCode + "）：请稍后重试，或检查服务端状态页";
        }
        return provider + " 测试失败（HTTP " + statusCode + "）：请检查 Key、Base URL 与模型服务配置";
    }

    /** Tavily：发一次最简 search */
    private void testTavily(String apiKey) throws Exception {
        com.fasterxml.jackson.databind.ObjectMapper mapper = new com.fasterxml.jackson.databind.ObjectMapper();
        com.fasterxml.jackson.databind.node.ObjectNode body = mapper.createObjectNode();
        body.put("api_key", apiKey);
        body.put("query", "ping");
        body.put("max_results", 1);
        okhttp3.Request req = new okhttp3.Request.Builder()
                .url("https://api.tavily.com/search")
                .addHeader("Content-Type", "application/json")
                .post(okhttp3.RequestBody.create(mapper.writeValueAsString(body),
                        okhttp3.MediaType.get("application/json; charset=utf-8")))
                .build();
        try (okhttp3.Response resp = newOkhttp().newCall(req).execute()) {
            if (!resp.isSuccessful()) {
                throw new BusinessException(ErrorCode.BUSINESS_ERROR,
                        "Tavily 鉴权失败（HTTP " + resp.code() + "），请检查 Key 是否正确");
            }
        }
    }

    /** 测试连接用短超时，避免错误 Key 卡住上传流程 */
    private okhttp3.OkHttpClient newOkhttp() {
        return new okhttp3.OkHttpClient.Builder()
                .connectTimeout(5, java.util.concurrent.TimeUnit.SECONDS)
                .readTimeout(10, java.util.concurrent.TimeUnit.SECONDS)
                .build();
    }
}
