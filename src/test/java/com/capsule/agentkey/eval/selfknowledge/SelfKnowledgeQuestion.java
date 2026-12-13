package com.capsule.agentkey.eval.selfknowledge;

import com.fasterxml.jackson.annotation.JsonProperty;

import java.util.List;

/** 自我知识黄金题。 */
public record SelfKnowledgeQuestion(
        @JsonProperty("id") String id,
        @JsonProperty("category") String category,
        @JsonProperty("question") String question,
        @JsonProperty("expectedKeyPoints") List<String> expectedKeyPoints,
        @JsonProperty("requiredEvidence") List<SelfKnowledgeEvidence> requiredEvidence,
        @JsonProperty("forbiddenClaims") List<String> forbiddenClaims,
        @JsonProperty("verification") String verification
) {
}
