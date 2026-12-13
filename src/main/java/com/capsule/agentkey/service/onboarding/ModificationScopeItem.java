package com.capsule.agentkey.service.onboarding;

/**
 * M6-03：修改范围表中的一行。
 *
 * <p>对应业务链上的一个节点，附带分类、理由与置信度。</p>
 */
public record ModificationScopeItem(
        String nodeId,
        String name,
        String kind,
        String file,
        int line,
        ModificationCategory category,
        String reason,
        double confidence
) {
}
