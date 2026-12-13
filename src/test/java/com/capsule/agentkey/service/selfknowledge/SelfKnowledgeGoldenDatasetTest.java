package com.capsule.agentkey.service.selfknowledge;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;

import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class SelfKnowledgeGoldenDatasetTest {

    private static final Path DATASET = Paths.get("eval", "self-knowledge-datasets", "golden-questions.json");
    private final ObjectMapper mapper = new ObjectMapper();

    @Test
    void datasetContainsTwelveQuestionsAcrossSixCategories() throws Exception {
        JsonNode root = mapper.readTree(Files.readString(DATASET));
        JsonNode questions = root.path("questions");

        assertEquals(12, questions.size());

        Map<String, Integer> categoryCounts = new LinkedHashMap<>();
        for (JsonNode question : questions) {
            String category = question.path("category").asText();
            categoryCounts.merge(category, 1, Integer::sum);
        }

        assertEquals(6, categoryCounts.size(), categoryCounts::toString);
        for (int count : categoryCounts.values()) {
            assertEquals(2, count, categoryCounts::toString);
        }
    }

    @Test
    void everyQuestionHasStructuredAnswerContractAndExistingEvidence() throws Exception {
        JsonNode root = mapper.readTree(Files.readString(DATASET));
        List<String> errors = new ArrayList<>();

        for (JsonNode question : root.path("questions")) {
            validateQuestion(question, errors);
        }

        assertTrue(errors.isEmpty(), () -> String.join("\n", errors));
    }

    private void validateQuestion(JsonNode question, List<String> errors) {
        String id = question.path("id").asText();
        if (question.path("question").asText().isBlank()) {
            errors.add(id + ": question must not be blank");
        }
        if (question.path("expectedKeyPoints").size() == 0) {
            errors.add(id + ": expectedKeyPoints must not be empty");
        }
        if (question.path("forbiddenClaims").size() == 0) {
            errors.add(id + ": forbiddenClaims must not be empty");
        }
        if (question.path("verification").asText().isBlank()) {
            errors.add(id + ": verification must not be blank");
        }

        JsonNode evidence = question.path("requiredEvidence");
        if (evidence.size() == 0) {
            errors.add(id + ": requiredEvidence must not be empty");
            return;
        }
        for (JsonNode item : evidence) {
            String path = item.path("path").asText();
            if (path.isBlank()) {
                errors.add(id + ": evidence path must not be blank");
                continue;
            }
            if (!Files.exists(Paths.get(path))) {
                errors.add(id + ": evidence path does not exist: " + path);
            }
        }
        assertFalse(errors.contains(id + ": requiredEvidence must not be empty"));
    }
}
