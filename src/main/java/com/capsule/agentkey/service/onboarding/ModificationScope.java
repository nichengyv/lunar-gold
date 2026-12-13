package com.capsule.agentkey.service.onboarding;

import java.time.Instant;
import java.util.List;

/**
 * M6-03：修改定位结果。
 *
 * <p>给定业务链与修改意图，返回一张修改范围表：每个节点被分类为
 * 必须修改 / 仅经过 / 可复用 / 需补测试 / 影响调用方。
 * 不直接开始改代码，只给出范围与理由。</p>
 */
public record ModificationScope(
        String feature,
        String repoRoot,
        String intent,
        List<ModificationScopeItem> items,
        List<String> unknowns,
        Instant generatedAt
) {
}
