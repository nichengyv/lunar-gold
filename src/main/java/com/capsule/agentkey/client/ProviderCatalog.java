package com.capsule.agentkey.client;

import com.capsule.agentkey.exception.BusinessException;
import com.capsule.agentkey.exception.ErrorCode;
import org.springframework.stereotype.Component;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * 内置模型服务厂商目录。
 *
 * <p>为什么集中在一处：模型列表、Key 测试、聊天路由三处都要知道「这家服务的
 * /models 在哪、聊天请求发到哪、鉴权头怎么写」。旧实现把这些地址写死在多个 switch 里，
 * 新增一家要改三处且容易漏；现在只改本类。
 *
 * <p>base-url 约定：包含版本段但不含 /chat/completions（OpenAI Java SDK 会自动追加）。
 * 用户自定义 base-url 优先于内置地址，便于接入公司代理网关或私有化部署。
 */
@Component
public class ProviderCatalog {

    /** 模型列表接口的鉴权方式：绝大多数 OpenAI 兼容服务用 Bearer，Anthropic 用 x-api-key */
    public enum AuthStyle { BEARER, ANTHROPIC }

    /**
     * 一家 provider 的接入信息。
     *
     * @param chatBaseUrl    聊天请求 base-url；null 表示该服务不提供 OpenAI 兼容聊天
     * @param modelsUrl      模型列表地址；null 表示没有可枚举的模型接口
     * @param chatCompatible 是否支持 OpenAI 兼容 /chat/completions
     */
    public record Endpoint(String provider, String chatBaseUrl, String modelsUrl,
                           AuthStyle authStyle, boolean chatCompatible) {
    }

    private static final Map<String, Endpoint> BUILTIN = builtin();

    private static Map<String, Endpoint> builtin() {
        Map<String, Endpoint> map = new LinkedHashMap<>();
        // DeepSeek 文档同时接受 https://api.deepseek.com 与 /v1；统一带版本段，SDK 追加 /chat/completions
        map.put("DEEPSEEK", new Endpoint("DEEPSEEK",
                "https://api.deepseek.com/v1", "https://api.deepseek.com/models",
                AuthStyle.BEARER, true));
        map.put("OPENAI", new Endpoint("OPENAI",
                "https://api.openai.com/v1", "https://api.openai.com/v1/models",
                AuthStyle.BEARER, true));
        map.put("ZHIPU", new Endpoint("ZHIPU",
                "https://open.bigmodel.cn/api/paas/v4", "https://open.bigmodel.cn/api/paas/v4/models",
                AuthStyle.BEARER, true));
        map.put("MOONSHOT", new Endpoint("MOONSHOT",
                "https://api.moonshot.cn/v1", "https://api.moonshot.cn/v1/models",
                AuthStyle.BEARER, true));
        map.put("SILICONFLOW", new Endpoint("SILICONFLOW",
                "https://api.siliconflow.cn/v1", "https://api.siliconflow.cn/v1/models",
                AuthStyle.BEARER, true));
        map.put("OLLAMA", new Endpoint("OLLAMA",
                "http://localhost:11434/v1", "http://localhost:11434/v1/models",
                AuthStyle.BEARER, true));
        // Anthropic 原生协议是 /v1/messages，与 OpenAI 兼容层不同：模型列表可读，聊天必须另填兼容网关
        map.put("ANTHROPIC", new Endpoint("ANTHROPIC",
                null, "https://api.anthropic.com/v1/models",
                AuthStyle.ANTHROPIC, false));
        // Tavily 是搜索服务，没有模型列表与聊天协议，仅用于联网搜索 Key 的保存与探活
        map.put("TAVILY", new Endpoint("TAVILY",
                null, null, AuthStyle.BEARER, false));
        return Map.copyOf(map);
    }

    /** 设置页展示用：内置 provider 清单（顺序按接入常见度） */
    public List<Endpoint> builtins() {
        return BUILTIN.values().stream()
                .sorted(java.util.Comparator.comparingInt(e -> {
                    List<String> order = List.of("DEEPSEEK", "OPENAI", "SILICONFLOW", "ZHIPU",
                            "MOONSHOT", "OLLAMA", "ANTHROPIC", "TAVILY");
                    int i = order.indexOf(e.provider());
                    return i < 0 ? Integer.MAX_VALUE : i;
                }))
                .toList();
    }

    public static String normalizeProvider(String provider) {
        return provider == null ? "" : provider.trim().toUpperCase(Locale.ROOT);
    }

    /**
     * 解析某 provider 的接入信息：自定义 base-url 优先，否则用内置地址。
     *
     * @throws BusinessException 未知 provider 且未提供 base-url，或该 provider 没有模型列表接口
     */
    public Endpoint resolve(String provider, String customBaseUrl) {
        String normalized = normalizeProvider(provider);
        if (normalized.isEmpty()) {
            throw new BusinessException(ErrorCode.PARAM_INVALID, "provider 不能为空");
        }
        String custom = normalizeBaseUrl(customBaseUrl);
        Endpoint builtin = BUILTIN.get(normalized);
        if (custom != null) {
            // 自定义地址一律视为 OpenAI 兼容；鉴权沿用该 provider 的内置方式（Anthropic 仍用 x-api-key）
            return new Endpoint(normalized, custom, custom + "/models",
                    builtin == null ? AuthStyle.BEARER : builtin.authStyle(), true);
        }
        if (builtin == null) {
            throw new BusinessException(ErrorCode.PARAM_INVALID,
                    "未知 provider「" + provider + "」，请填写 OpenAI 兼容 base-url（如 https://xxx/v1）");
        }
        if (builtin.modelsUrl() == null) {
            throw new BusinessException(ErrorCode.PARAM_INVALID,
                    "provider「" + normalized + "」没有模型列表接口，请填写 base-url");
        }
        return builtin;
    }

    /**
     * 解析聊天目标地址；不支持 OpenAI 兼容协议的服务直接给出可读错误，不静默失败。
     */
    public Endpoint chatEndpoint(String provider, String customBaseUrl) {
        Endpoint endpoint = resolve(provider, customBaseUrl);
        if (!endpoint.chatCompatible() || endpoint.chatBaseUrl() == null) {
            String normalized = normalizeProvider(provider);
            if ("ANTHROPIC".equals(normalized)) {
                throw new BusinessException(ErrorCode.PARAM_INVALID,
                        "Anthropic 原生协议（/v1/messages）暂不支持直接聊天，请在 Key 配置里填写 OpenAI 兼容 base-url");
            }
            throw new BusinessException(ErrorCode.PARAM_INVALID,
                    "provider「" + normalized + "」不支持对话，请填写 OpenAI 兼容 base-url");
        }
        return endpoint;
    }

    /**
     * base-url 归一化：去空白、去尾部斜杠，并兼容用户直接粘贴完整 chat/completions 地址。
     *
     * @return null 表示未提供自定义地址
     */
    public static String normalizeBaseUrl(String raw) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        String url = raw.trim().replaceAll("/+$", "");
        url = url.replaceFirst("/(chat/completions|completions)$", "");
        return url.isBlank() ? null : url;
    }
}
