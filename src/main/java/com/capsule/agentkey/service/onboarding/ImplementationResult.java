package com.capsule.agentkey.service.onboarding;

import java.time.Instant;
import java.util.List;

/**
 * M6-04：参与式实现结果（按方案修改模式）。
 */
public record ImplementationResult(
        String planId,
        List<FilePatch> patches,
        VerificationResult compileResult,
        VerificationResult testResult,
        String status,
        Instant appliedAt
) {
}
