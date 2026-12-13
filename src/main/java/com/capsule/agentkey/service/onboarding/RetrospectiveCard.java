package com.capsule.agentkey.service.onboarding;

import java.time.Instant;
import java.util.List;

/**
 * M6-05：验证与复盘卡。
 *
 * <p>完成一次修改后输出的结构化复盘，包含修改文件、diff、构建/测试结果、
 * 未验证项、风险与人工确认项、撤回入口、以及"为什么这样改"的理由。</p>
 */
public record RetrospectiveCard(
        String planId,
        String feature,
        String intent,
        List<String> modifiedFiles,
        List<FilePatch> patches,
        VerificationResult compileResult,
        VerificationResult testResult,
        List<String> unverifiedItems,
        List<String> risks,
        String revertEntry,
        String rationale,
        Instant generatedAt
) {
}
