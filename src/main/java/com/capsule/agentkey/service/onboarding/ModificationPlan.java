package com.capsule.agentkey.service.onboarding;

import java.time.Instant;
import java.util.List;

/**
 * M6-04：修改计划。
 *
 * <p>从 M6-03 的修改范围表生成，每个步骤带文件:行号锚点，可直接 apply。</p>
 */
public record ModificationPlan(
        String planId,
        String feature,
        String intent,
        List<ModificationStep> steps,
        Instant generatedAt
) {
}
