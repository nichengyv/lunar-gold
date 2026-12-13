package com.capsule.agentkey.service.onboarding;

/**
 * M6-04：单个修改步骤。
 *
 * <p>每个步骤都带 {@code line}（1-based 行号）与 {@code anchor}（该行当前预期文本），
 * 确保变更可定位、可复查。{@code content} 是要插入/替换的新内容。</p>
 */
public record ModificationStep(
        String id,
        String file,
        ModificationStepKind kind,
        int line,
        String anchor,
        String content,
        String reason,
        double confidence
) {
}
