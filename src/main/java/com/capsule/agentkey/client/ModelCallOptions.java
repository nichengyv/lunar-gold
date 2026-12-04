package com.capsule.agentkey.client;

/**
 * 一次模型调用的附加选项。
 *
 * <p>RE-02：把「用户选的推理强度」从编排层一路带到模型客户端，再由客户端按能力注册表
 * 翻译成供应商原生参数发出。本对象只承载意图，不决定能不能发——能不能发由
 * {@link ModelCapabilityRegistry} 查表决定。
 *
 * <p>多厂商适配：{@code baseUrl} 是本轮目标服务的 OpenAI 兼容地址（含版本段）；
 * 为 null 时沿用全局 {@code agent.spring-ai.base-url}。地址随请求下发而非写死在单例里，
 * 否则用户配置的代理网关永远不会生效。
 *
 * @param reasoningEffort  推理强度档位名（{@code AUTO/LOW/MEDIUM/HIGH}）；null 视为 AUTO
 * @param baseUrl          目标服务 base-url；null 表示用全局默认
 * @param idleTimeoutSeconds G2-02：本次调用的空闲超时（秒）；null / <=0 表示沿用全局配置
 */
public record ModelCallOptions(String reasoningEffort, String baseUrl, Integer idleTimeoutSeconds) {

    /** 兼容旧调用：不要空闲超时覆盖，地址走全局默认 */
    public ModelCallOptions(String reasoningEffort, String baseUrl) {
        this(reasoningEffort, baseUrl, null);
    }

    /** 兼容旧调用：只关心推理强度，地址走全局默认 */
    public ModelCallOptions(String reasoningEffort) {
        this(reasoningEffort, null, null);
    }

    /** 未指定推理强度：交给供应商默认行为，不额外发参数 */
    public static final String AUTO = "AUTO";

    public static ModelCallOptions none() {
        return new ModelCallOptions(AUTO, null, null);
    }

    public static ModelCallOptions ofEffort(String effort) {
        return new ModelCallOptions(effort, null, null);
    }

    public static ModelCallOptions ofEffort(String effort, String baseUrl) {
        return new ModelCallOptions(effort, baseUrl, null);
    }

    /**
     * G2-02：带 per-call 空闲超时的调用选项。
     *
     * @param idleTimeoutSeconds <=0 视为不覆盖，沿用全局 {@code modelConfig.idleTimeoutSeconds()}
     */
    public static ModelCallOptions ofEffort(String effort, String baseUrl, int idleTimeoutSeconds) {
        return new ModelCallOptions(effort, baseUrl,
                idleTimeoutSeconds > 0 ? idleTimeoutSeconds : null);
    }

    /** 归一化后的档位名，null/空统一为 AUTO */
    public String effectiveEffort() {
        return reasoningEffort == null ? AUTO : reasoningEffort;
    }

    /** 是否显式指定了非 AUTO 的推理强度；只有这时才需要查表透传 */
    public boolean effortSpecified() {
        String e = effectiveEffort();
        return !AUTO.equals(e) && !e.isBlank();
    }
}
