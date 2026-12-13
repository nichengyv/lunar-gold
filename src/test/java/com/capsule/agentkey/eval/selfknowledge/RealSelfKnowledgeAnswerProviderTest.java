package com.capsule.agentkey.eval.selfknowledge;

import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class RealSelfKnowledgeAnswerProviderTest {

    @Test
    void parsesJsonAnswerAndEvidence() {
        String raw = """
                {"answer":"Run 成功不等于任务完成，需要查看 CompletionStatus 和验证证据。","evidence":["src/main/java/com/capsule/agentkey/service/ReActAgentService.java"]}
                """;

        SelfKnowledgeAnswer answer = RealSelfKnowledgeAnswerProvider.parse(raw);

        assertTrue(answer.text().contains("CompletionStatus"));
        assertEquals(List.of("src/main/java/com/capsule/agentkey/service/ReActAgentService.java"), answer.evidence());
    }

    @Test
    void keepsRawTextWhenJsonIsMissing() {
        SelfKnowledgeAnswer answer = RealSelfKnowledgeAnswerProvider.parse("不是 JSON 的回答");

        assertEquals("不是 JSON 的回答", answer.text());
        assertTrue(answer.evidence().isEmpty());
    }
}
