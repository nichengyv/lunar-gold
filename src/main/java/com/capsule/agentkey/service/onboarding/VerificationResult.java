package com.capsule.agentkey.service.onboarding;

/**
 * M6-04：构建/测试验证结果。
 */
public record VerificationResult(
        String command,
        boolean executed,
        int exitCode,
        String output,
        boolean timedOut,
        long durationMs
) {
    public boolean success() {
        return executed && exitCode == 0 && !timedOut;
    }
}
