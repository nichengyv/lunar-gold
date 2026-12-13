package com.capsule.agentkey.eval.selfknowledge;

import com.fasterxml.jackson.annotation.JsonProperty;

/** 黄金题中的一条必需证据。 */
public record SelfKnowledgeEvidence(
        @JsonProperty("kind") String kind,
        @JsonProperty("path") String path
) {
}
