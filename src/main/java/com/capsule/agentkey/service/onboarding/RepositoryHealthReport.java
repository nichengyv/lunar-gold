package com.capsule.agentkey.service.onboarding;

import com.capsule.agentkey.service.selfknowledge.SelfFactClaim;
import java.time.Instant;
import java.util.List;

/**
 * M6 仓库体检结果。
 *
 * <p>所有结论都带证据；无法确认的内容放入 {@code unknowns}，不能伪装成已验证。
 */
public record RepositoryHealthReport(
        String repoRoot,
        List<String> techStacks,
        List<String> entryPoints,
        List<String> buildCommands,
        List<String> testCommands,
        List<String> runCommands,
        List<String> envHints,
        String gitStatus,
        List<SelfFactClaim> codeFacts,
        List<OnboardingEvidence> evidence,
        List<String> unknowns,
        Instant generatedAt
) {
}
