package com.capsule.agentkey.service.onboarding;

/**
 * 仓库体检证据定位。
 */
public record OnboardingEvidence(
        String kind,
        String path,
        String lineRange,
        String verification,
        double confidence
) {
}
