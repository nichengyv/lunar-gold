package com.capsule.agentkey.eval.selfknowledge;

import java.util.List;

/** 单题判定结果。 */
public record SelfKnowledgeQuestionResult(
        String id,
        String category,
        boolean passed,
        double keyPointScore,
        List<String> missingKeyPoints,
        List<String> forbiddenHits,
        List<String> missingEvidence,
        String details,
        String answerText,
        List<String> citedEvidence
) {
}
