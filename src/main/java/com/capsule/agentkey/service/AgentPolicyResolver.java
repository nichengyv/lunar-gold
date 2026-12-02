package com.capsule.agentkey.service;

import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.util.Arrays;
import java.util.LinkedHashSet;
import java.util.Set;

/**
 * 把前端传来的零散字符串归一化成合法策略：
 * 模型必须在配置允许列表内（防止用户传任意模型名推高费用），
 * 推理强度/权限非法或缺失时回落到默认值，任何情况都不抛异常打断对话。
 */
@Component
@Slf4j
public class AgentPolicyResolver {

    private final String defaultModel;
    private final Set<String> allowedModels;

    public AgentPolicyResolver(@Value("${deepseek.model:deepseek-chat}") String defaultModel,
                               @Value("${deepseek.allowed-models:}") String allowedModels) {
        String fallback = (defaultModel == null || defaultModel.isBlank()) ? "deepseek-chat" : defaultModel.trim();
        this.defaultModel = fallback;

        Set<String> set = new LinkedHashSet<>();
        if (allowedModels != null) {
            Arrays.stream(allowedModels.split(","))
                    .map(String::trim)
                    .filter(s -> !s.isEmpty())
                    .forEach(set::add);
        }
        // 空集合表示不限制：多厂商接入后无法预知各家的模型名，
        // 强行给默认白名单会把用户自己 Key 下的模型全部回落掉。
        this.allowedModels = Set.copyOf(set);
    }

    public String defaultModel() {
        return defaultModel;
    }

    public Set<String> allowedModels() {
        return allowedModels;
    }

    /**
     * 解析本轮运行策略。
     *
     * <p>用户只能指定推理强度（AUTO/LOW/MEDIUM/HIGH）；内部执行预算由强度推导，
     * 客户端无法直接指定工具轮次或执行档位。
     *
     * @param model           请求指定的模型，可为空
     * @param reasoningEffort 推理强度（AUTO/LOW/MEDIUM/HIGH），为空按 AUTO
     * @param permission      工作权限，可为空
     */
    public AgentPolicy resolve(String model, String reasoningEffort, String permission) {
        String resolvedModel = defaultModel;
        if (model != null && !model.isBlank()) {
            String candidate = model.trim();
            // 未配置白名单 = 允许任意模型（用户自己的 Key 自己付费）；配置后才做严格拦截
            if (allowedModels.isEmpty() || allowedModels.contains(candidate)) {
                resolvedModel = candidate;
            } else {
                log.warn("模型 [{}] 不在允许列表 {} 内，回落到默认模型 {}", candidate, allowedModels, defaultModel);
            }
        }
        AgentPolicy.ReasoningEffort effort = AgentPolicy.ReasoningEffort.from(reasoningEffort);
        // 非法值不猜档位：回落到自动，且不会向模型发送任何原生参数
        if (reasoningEffort != null && !reasoningEffort.isBlank()
                && !effort.name().equalsIgnoreCase(reasoningEffort.trim())) {
            log.warn("未知推理强度 [{}]，按自动处理", reasoningEffort);
        }
        AgentPolicy.Reasoning reasoning = effort.executionProfile() == null
                ? AgentPolicy.Reasoning.STANDARD
                : effort.executionProfile();
        return new AgentPolicy(resolvedModel, reasoning,
                AgentPolicy.Permission.from(permission), effort);
    }
}
