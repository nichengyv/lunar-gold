package com.capsule.agentkey.eval.selfknowledge;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.List;

/** 加载自我知识黄金题库。 */
public final class SelfKnowledgeDatasetLoader {

    public static final Path DEFAULT_DATASET =
            Paths.get("eval", "self-knowledge-datasets", "golden-questions.json");

    private static final ObjectMapper MAPPER = new ObjectMapper();

    private SelfKnowledgeDatasetLoader() {
    }

    public static List<SelfKnowledgeQuestion> load() throws IOException {
        return load(DEFAULT_DATASET);
    }

    public static List<SelfKnowledgeQuestion> load(Path dataset) throws IOException {
        JsonNode root = MAPPER.readTree(Files.readString(dataset));
        List<SelfKnowledgeQuestion> questions = new ArrayList<>();
        for (JsonNode node : root.path("questions")) {
            questions.add(MAPPER.convertValue(node, SelfKnowledgeQuestion.class));
        }
        return questions;
    }
}
