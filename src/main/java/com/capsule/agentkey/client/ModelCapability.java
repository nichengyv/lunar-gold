package com.capsule.agentkey.client;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Optional;

/**
 * 单个模型的原生能力描述（RE-02）。
 *
 * <p>只记录「模型吃什么参数」，不记录「Agent 能做什么工具」——后者属于 ToolRegistry。
 * 当前只覆盖推理强度相关能力，后续流式温度、工具并发等可在同一对象上扩展。
 */
public final class ModelCapability {

    private final boolean supportsReasoningEffort;
    private final String reasoningEffortParam;
    /** key：内部档位名（LOW/MEDIUM/HIGH，大写）；value：供应商原生参数值 */
    private final Map<String, String> effortToNative;

    private ModelCapability(boolean supportsReasoningEffort,
                            String reasoningEffortParam,
                            Map<String, String> effortToNative) {
        this.supportsReasoningEffort = supportsReasoningEffort;
        this.reasoningEffortParam = reasoningEffortParam;
        this.effortToNative = effortToNative == null ? Map.of() : Map.copyOf(effortToNative);
    }

    public static ModelCapability unsupported() {
        return new ModelCapability(false, null, Map.of());
    }

    public static ModelCapability reasoningEffort(String param, Map<String, String> effortToNative) {
        if (param == null || param.isBlank()) {
            throw new IllegalArgumentException("reasoningEffortParam 不能为空");
        }
        Map<String, String> normalized = new LinkedHashMap<>();
        if (effortToNative != null) {
            effortToNative.forEach((k, v) -> {
                if (k != null && v != null) {
                    normalized.put(k.toUpperCase(), v);
                }
            });
        }
        return new ModelCapability(true, param, normalized);
    }

    public boolean supportsReasoningEffort() {
        return supportsReasoningEffort;
    }

    public String reasoningEffortParam() {
        return reasoningEffortParam;
    }

    /**
     * 把内部档位翻译成供应商原生值。不支持或档位未定义时返回 empty，
     * 由调用方决定报错而不是静默省略。
     */
    public Optional<String> nativeEffort(String effortLevel) {
        if (!supportsReasoningEffort || effortLevel == null) {
            return Optional.empty();
        }
        return Optional.ofNullable(effortToNative.get(effortLevel.toUpperCase()));
    }
}
