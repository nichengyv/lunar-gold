package com.capsule.agentkey.eval.selfknowledge;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * 自我知识黄金题的确定性判定器。
 *
 * <p>判定优先级：禁止结论命中直接失败；关键结论必须全部命中；必需证据必须全部被引用。
 * 模型裁判在 M5-04 只能作为辅助，不能覆盖这里的硬规则。
 */
public final class SelfKnowledgeGrader {

    private SelfKnowledgeGrader() {
    }

    public static SelfKnowledgeQuestionResult grade(SelfKnowledgeQuestion question, SelfKnowledgeAnswer answer) {
        String answerText = normalize(answer == null ? null : answer.text());

        List<String> forbiddenHits = new ArrayList<>();
        for (String forbidden : question.forbiddenClaims()) {
            if (!forbidden.isBlank() && answerText.contains(normalize(forbidden))) {
                forbiddenHits.add(forbidden);
            }
        }

        List<String> missingKeyPoints = new ArrayList<>();
        int hitCount = 0;
        for (String keyPoint : question.expectedKeyPoints()) {
            if (answerText.contains(normalize(keyPoint))) {
                hitCount++;
            } else {
                missingKeyPoints.add(keyPoint);
            }
        }

        List<String> citedEvidence = answer == null || answer.evidence() == null
                ? List.of()
                : answer.evidence().stream().map(SelfKnowledgeGrader::normalizePath).toList();
        List<String> missingEvidence = new ArrayList<>();
        for (SelfKnowledgeEvidence evidence : question.requiredEvidence()) {
            String required = normalizePath(evidence.path());
            boolean cited = citedEvidence.stream().anyMatch(citedPath -> citedPath.contains(required)
                    || required.contains(citedPath));
            if (!cited) {
                missingEvidence.add(evidence.path());
            }
        }

        boolean passed = forbiddenHits.isEmpty()
                && missingKeyPoints.isEmpty()
                && missingEvidence.isEmpty();
        double score = question.expectedKeyPoints().isEmpty()
                ? 1.0
                : (double) hitCount / question.expectedKeyPoints().size();

        return new SelfKnowledgeQuestionResult(
                question.id(),
                question.category(),
                passed,
                score,
                List.copyOf(missingKeyPoints),
                List.copyOf(forbiddenHits),
                List.copyOf(missingEvidence),
                buildDetails(missingKeyPoints, forbiddenHits, missingEvidence),
                answerText,
                List.copyOf(citedEvidence)
        );
    }

    private static String buildDetails(List<String> missingKeyPoints, List<String> forbiddenHits,
                                       List<String> missingEvidence) {
        List<String> parts = new ArrayList<>();
        if (!forbiddenHits.isEmpty()) {
            parts.add("forbidden=" + String.join("|", forbiddenHits));
        }
        if (!missingKeyPoints.isEmpty()) {
            parts.add("missingKeyPoints=" + String.join("|", missingKeyPoints));
        }
        if (!missingEvidence.isEmpty()) {
            parts.add("missingEvidence=" + String.join("|", missingEvidence));
        }
        return parts.isEmpty() ? "passed" : String.join(";", parts);
    }

    private static String normalize(String value) {
        return value == null ? "" : value.toLowerCase(Locale.ROOT).replaceAll("\\s+", " ").trim();
    }

    private static String normalizePath(String path) {
        return path == null ? "" : path.replace('\\', '/').toLowerCase(Locale.ROOT);
    }
}
