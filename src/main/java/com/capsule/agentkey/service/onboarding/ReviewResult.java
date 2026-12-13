package com.capsule.agentkey.service.onboarding;

import java.time.Instant;
import java.util.List;

/**
 * M6-04：用户自改模式的审查结果。
 */
public record ReviewResult(
        List<String> modifiedScopeFiles,
        List<String> untouchedScopeItems,
        VerificationResult compileResult,
        VerificationResult testResult,
        List<String> findings,
        Instant reviewedAt
) {
}
