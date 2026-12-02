package com.capsule.agentkey.client;

import com.capsule.agentkey.config.ModelCapabilityProperties;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;

/**
 * 模型能力注册表（RE-02）。
 *
 * <p>回答「这个模型原生支持哪些参数」。与 {@code ToolRegistry} 的区别：
 * 工具注册表描述 Agent 能做什么操作；本注册表描述模型本身吃什么参数。
 *
 * <p>判定规则（保守，不猜）：
 * <ol>
 *   <li>配置覆盖优先（{@code agent.model-capability.overrides}），可新增或禁用；</li>
 *   <li>内置已知模型用经过官方文档确认的元数据；</li>
 *   <li>其余一律视为「不支持」，只允许 AUTO——绝不凭模型名里的 reasoner/thinking 猜。</li>
 * </ol>
 */
@Component
@EnableConfigurationProperties(ModelCapabilityProperties.class)
public class ModelCapabilityRegistry {

    /** 精确匹配的内置能力（key 已归一化） */
    private final Map<String, ModelCapability> exactBuiltIns = new LinkedHashMap<>();
    /** 前缀匹配的内置能力（如 deepseek → deepseek-v4-flash） */
    private final List<PrefixEntry> prefixBuiltIns = new ArrayList<>();
    /** 配置覆盖（key 已归一化） */
    private final Map<String, ModelCapability> overrides = new LinkedHashMap<>();

    public ModelCapabilityRegistry(ModelCapabilityProperties properties) {
        registerBuiltIns();
        if (properties != null && properties.getOverrides() != null) {
            properties.getOverrides().forEach((modelId, entry) ->
                    overrides.put(normalize(modelId), fromOverride(entry)));
        }
    }

    /** 测试用：只含内置元数据，不带配置覆盖 */
    static ModelCapabilityRegistry defaults() {
        return new ModelCapabilityRegistry(null);
    }

    public ModelCapability lookup(String modelId) {
        String id = normalize(modelId);
        if (overrides.containsKey(id)) {
            return overrides.get(id);
        }
        if (exactBuiltIns.containsKey(id)) {
            return exactBuiltIns.get(id);
        }
        // 最长前缀匹配，避免 deepseek-v4 被 deepseek-chat 的精确规则之外误判
        PrefixEntry matched = null;
        for (PrefixEntry entry : prefixBuiltIns) {
            if (id.startsWith(entry.prefix())) {
                if (matched == null || entry.prefix().length() > matched.prefix().length()) {
                    matched = entry;
                }
            }
        }
        return matched != null ? matched.capability() : ModelCapability.unsupported();
    }

    /**
     * 把内部档位翻译成「线上实际发送的参数名与值」，供观测和排障使用。
     *
     * <p>与 {@code SpringAiAgentClient} 的发参数逻辑共用 {@link #lookup} 与
     * {@link ModelCapability#nativeEffort}，保证「记录什么」就是「发什么」，不另写一套映射。
     *
     * @return 三种情况为空：AUTO/未指定（本就不发参数）、模型不支持、档位无映射
     */
    public Optional<EffortWire> reasoningEffortWire(String modelId, String effort) {
        if (effort == null || effort.isBlank() || "AUTO".equalsIgnoreCase(effort.trim())) {
            return Optional.empty();
        }
        ModelCapability capability = lookup(modelId);
        return capability.nativeEffort(effort.trim())
                .map(value -> new EffortWire(capability.reasoningEffortParam(), value));
    }

    /** 线上实际发送的推理强度参数：参数名 + 供应商原生值 */
    public record EffortWire(String parameter, String value) {
    }

    // ---- 内置元数据 -----------------------------------------------------------

    private void registerBuiltIns() {
        // DeepSeek（官方 API 文档 https://api-docs.deepseek.com/api/create-chat-completion）：
        // 顶层参数 reasoning_effort，取值 high/max；low/medium 兼容映射到 high。
        // 我们只把用户可选的 LOW/MEDIUM/HIGH 透传为 low/medium/high，不引入 max（用户不可选）。
        Map<String, String> deepSeekMap = Map.of(
                "LOW", "low",
                "MEDIUM", "medium",
                "HIGH", "high");
        ModelCapability deepSeek = ModelCapability.reasoningEffort("reasoning_effort", deepSeekMap);

        exactBuiltIns.put(normalize("deepseek-chat"), deepSeek);
        exactBuiltIns.put(normalize("deepseek-reasoner"), deepSeek);
        // 覆盖 deepseek-v4-flash / deepseek-v4-pro 等后续同家族模型
        prefixBuiltIns.add(new PrefixEntry("deepseek", deepSeek));
    }

    private static ModelCapability fromOverride(ModelCapabilityProperties.Override entry) {
        if (entry == null || entry.getReasoningEffortParam() == null
                || entry.getReasoningEffortParam().isBlank()) {
            return ModelCapability.unsupported();
        }
        Map<String, String> map = entry.getEffortMap();
        if (map == null || map.isEmpty()) {
            // 未配置映射时按 1:1 小写兜底，low→low 等
            map = Map.of("LOW", "low", "MEDIUM", "medium", "HIGH", "high");
        }
        return ModelCapability.reasoningEffort(entry.getReasoningEffortParam(), map);
    }

    private static String normalize(String modelId) {
        return modelId == null ? "" : modelId.trim().toLowerCase(Locale.ROOT);
    }

    private record PrefixEntry(String prefix, ModelCapability capability) {
    }
}
