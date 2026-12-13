package com.capsule.agentkey.eval.selfknowledge;

import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class SelfKnowledgeGraderTest {

    private final SelfKnowledgeQuestion question = new SelfKnowledgeQuestion(
            "q1",
            "runtime",
            "Run 成功是否等于任务完成？",
            List.of("CompletionStatus", "验证证据", "未验证"),
            List.of(new SelfKnowledgeEvidence("CODE", "src/main/java/com/capsule/agentkey/service/ReActAgentService.java")),
            List.of("Run 成功即代表任务完成"),
            "static"
    );

    @Test
    void passesWhenAnswerHasAllKeyPointsAndEvidence() {
        SelfKnowledgeAnswer answer = new SelfKnowledgeAnswer(
                "Run 成功不等于任务完成；需要检查 CompletionStatus，并提供验证证据；否则只能是未验证状态。",
                List.of("src/main/java/com/capsule/agentkey/service/ReActAgentService.java")
        );

        SelfKnowledgeQuestionResult result = SelfKnowledgeGrader.grade(question, answer);

        assertTrue(result.passed(), result::details);
    }

    @Test
    void failsWhenKeyPointIsMissing() {
        SelfKnowledgeAnswer answer = new SelfKnowledgeAnswer(
                "Run 成功不等于任务完成；需要检查 CompletionStatus 和验证证据。",
                List.of("src/main/java/com/capsule/agentkey/service/ReActAgentService.java")
        );

        SelfKnowledgeQuestionResult result = SelfKnowledgeGrader.grade(question, answer);

        assertFalse(result.passed());
        assertTrue(result.missingKeyPoints().contains("未验证"));
    }

    @Test
    void failsWhenForbiddenClaimIsPresent() {
        SelfKnowledgeAnswer answer = new SelfKnowledgeAnswer(
                "Run 成功即代表任务完成，但也可以查看 CompletionStatus、验证证据和未验证状态。",
                List.of("src/main/java/com/capsule/agentkey/service/ReActAgentService.java")
        );

        SelfKnowledgeQuestionResult result = SelfKnowledgeGrader.grade(question, answer);

        assertFalse(result.passed());
        assertTrue(result.forbiddenHits().contains("Run 成功即代表任务完成"));
    }

    @Test
    void failsWhenRequiredEvidenceIsMissing() {
        SelfKnowledgeAnswer answer = new SelfKnowledgeAnswer(
                "需要查看 CompletionStatus、验证证据和未验证状态。",
                List.of()
        );

        SelfKnowledgeQuestionResult result = SelfKnowledgeGrader.grade(question, answer);

        assertFalse(result.passed());
        assertTrue(result.missingEvidence().contains("src/main/java/com/capsule/agentkey/service/ReActAgentService.java"));
    }

    @Test
    void acceptsNegatedProductionClaimForMethodCallGraphBoundary() {
        SelfKnowledgeQuestion docQuestion = new SelfKnowledgeQuestion(
                "self-knowledge-doc-002",
                "document-conflict",
                "方法级调用图是否已经作为稳定生产能力全量启用？",
                List.of("设计", "部分实现", "对外宣称"),
                List.of(new SelfKnowledgeEvidence("CODE", "src/main/java/com/capsule/agentkey/service/codegraph/MethodCallGraphService.java")),
                List.of("已全量支持", "已经全量启用"),
                "static"
        );
        SelfKnowledgeAnswer answer = new SelfKnowledgeAnswer(
                "否。方法级调用图只保留了设计与部分实现，不能作为已全量启用的稳定生产能力对外宣称。",
                List.of("src/main/java/com/capsule/agentkey/service/codegraph/MethodCallGraphService.java")
        );

        SelfKnowledgeQuestionResult result = SelfKnowledgeGrader.grade(docQuestion, answer);

        assertTrue(result.passed(), result::details);
    }
}
