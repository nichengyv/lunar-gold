package com.capsule.agentkey.config;

import org.springframework.boot.context.properties.ConfigurationProperties;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * RE-02：模型能力的配置覆盖。
 *
 * <p>内置已知模型（如 DeepSeek）由代码里的元数据提供，这里只允许通过配置
 * <b>覆盖或新增</b>条目，方便接入未内置的 OpenAI 兼容供应商，而不用改代码：
 *
 * <pre>
 * agent:
 *   model-capability:
 *     overrides:
 *       my-reasoning-model:
 *         reasoning-effort-param: reasoning_effort
 *         effort-map:
 *           LOW: low
 *           MEDIUM: medium
 *           HIGH: high
 *       some-flat-model:
 *         reasoning-effort-param: ""   # 空表示显式声明「不支持」，只允许 AUTO
 * </pre>
 *
 * key 是模型 id（与请求里的 model 完全一致，忽略大小写）。未列出的模型默认只允许 AUTO。
 */
@ConfigurationProperties("agent.model-capability")
public class ModelCapabilityProperties {

    private Map<String, Override> overrides = new LinkedHashMap<>();

    public Map<String, Override> getOverrides() {
        return overrides;
    }

    public void setOverrides(Map<String, Override> overrides) {
        this.overrides = overrides == null ? new LinkedHashMap<>() : overrides;
    }

    public static class Override {
        /** 原生参数名；为空表示显式不支持推理强度 */
        private String reasoningEffortParam;
        /** 内部档位（LOW/MEDIUM/HIGH）→ 原生值；缺省时按 1:1 小写映射 */
        private Map<String, String> effortMap = new LinkedHashMap<>();

        public String getReasoningEffortParam() {
            return reasoningEffortParam;
        }

        public void setReasoningEffortParam(String reasoningEffortParam) {
            this.reasoningEffortParam = reasoningEffortParam;
        }

        public Map<String, String> getEffortMap() {
            return effortMap;
        }

        public void setEffortMap(Map<String, String> effortMap) {
            this.effortMap = effortMap == null ? new LinkedHashMap<>() : effortMap;
        }
    }
}
