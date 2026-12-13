package com.capsule.agentkey.eval.selfknowledge;

import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.util.List;
import java.util.stream.Collectors;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class SelfKnowledgeEvalRunnerTest {

    @Test
    void runnerPassesAllQuestionsWithScriptedPerfectProvider() throws IOException {
        SelfKnowledgeAnswerProvider provider = question -> new SelfKnowledgeAnswer(
                String.join("。", question.expectedKeyPoints()),
                question.requiredEvidence().stream().map(SelfKnowledgeEvidence::path).collect(Collectors.toList())
        );

        SelfKnowledgeEvalRunner.RunResult result = SelfKnowledgeEvalRunner.execute(provider);

        assertEquals(12, result.results().size());
        assertEquals(12, result.report().path("passed").asInt());
        assertTrue(result.results().stream().allMatch(SelfKnowledgeQuestionResult::passed));
    }
}
