package com.capsule.agentkey.service.selfknowledge;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;

import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class SelfFactStoreTest {

    private final ObjectMapper objectMapper = new ObjectMapper();
    private final SelfFactStore store = new SelfFactStore(objectMapper);

    @Test
    void loadsCuratedSelfFactsWithoutParseErrors() {
        List<SelfFactClaim> claims = store.loadClaims();

        assertEquals(12, claims.size());
        assertEquals(12, claims.stream().map(SelfFactClaim::id).distinct().count());
    }

    @Test
    void curatedFactsPassOfflineEvidenceValidation() {
        List<SelfFactClaim> claims = store.loadClaims();
        Path repositoryRoot = Paths.get(".");

        List<String> errors = SelfFactValidator.validate(claims, repositoryRoot);

        assertTrue(errors.isEmpty(), () -> String.join("\n", errors));
    }

    @Test
    void validatorRejectsMissingEvidencePath() {
        SelfFactClaim claim = new SelfFactClaim(
                "broken",
                "broken claim",
                SelfFactSourceKind.CODE,
                new SelfFactEvidence(SelfFactSourceKind.CODE, "does-not-exist.java", null, "current", null),
                "static",
                0.9
        );

        List<String> errors = SelfFactValidator.validate(List.of(claim), Paths.get("."));

        assertFalse(errors.isEmpty());
        assertTrue(errors.stream().anyMatch(error -> error.contains("does-not-exist.java")));
    }
}
