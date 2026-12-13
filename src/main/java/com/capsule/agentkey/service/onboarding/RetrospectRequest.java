package com.capsule.agentkey.service.onboarding;

/**
 * M6-05：复盘卡请求体，包含修改计划与 apply 结果。
 */
public record RetrospectRequest(
        ModificationPlan plan,
        ImplementationResult result
) {
}
