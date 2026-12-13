package com.capsule.agentkey.service.selfknowledge.extraction;

import com.capsule.agentkey.service.selfknowledge.SelfFactClaim;
import com.capsule.agentkey.service.selfknowledge.SelfFactValidator;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class SelfFactExtractorTest {

    @TempDir
    Path tempDir;

    @Test
    void extractsJavaComponentAndKeywordFacts() throws Exception {
        Path controller = tempDir.resolve("DemoController.java");
        Files.writeString(controller, """
                package demo;

                import org.springframework.web.bind.annotation.RestController;

                @RestController
                public class DemoController {
                }
                """);

        SelfFactExtractor extractor = new SelfFactExtractor();
        SelfFactExtractor.ExtractionResult result = extractor.extract(tempDir);

        assertTrue(result.claims().stream().anyMatch(claim -> claim.claim().contains("DemoController")));
        assertTrue(result.claims().stream().anyMatch(claim -> claim.evidence().path().endsWith("DemoController.java")));
        assertEquals(List.of(), SelfFactValidator.validate(result.claims(), tempDir));
    }

    @Test
    void reusesUnchangedFilesAndRebuildsChangedFiles() throws Exception {
        Path service = tempDir.resolve("DemoService.java");
        Files.writeString(service, """
                package demo;

                import org.springframework.stereotype.Service;

                @Service
                public class DemoService {
                }
                """);

        SelfFactExtractor extractor = new SelfFactExtractor();
        SelfFactExtractor.ExtractionResult first = extractor.extract(tempDir);
        SelfFactExtractor.ExtractionResult second = extractor.extract(tempDir);

        assertEquals(1, first.scannedFiles());
        assertEquals(0, first.reusedFiles());
        assertEquals(0, second.scannedFiles());
        assertEquals(1, second.reusedFiles());

        Files.writeString(service, """
                package demo;

                import org.springframework.stereotype.Service;

                @Service
                public class DemoService {
                    private final String marker = "changed";
                }
                """);
        SelfFactExtractor.ExtractionResult third = extractor.extract(tempDir);

        assertEquals(1, third.scannedFiles());
        assertEquals(0, third.reusedFiles());
    }

    @Test
    void coversGoldenQuestionEvidencePathsFromCurrentRepository() {
        Path repoRoot = Path.of("").toAbsolutePath().normalize();
        SelfFactExtractor extractor = new SelfFactExtractor();
        List<String> evidencePaths = extractor.extract(repoRoot).claims().stream()
                .map(claim -> claim.evidence().path())
                .toList();

        List<String> required = List.of(
                "src/main/java/com/capsule/agentkey/controller/AgentChatController.java",
                "src/main/java/com/capsule/agentkey/service/ReActAgentService.java",
                "src/main/java/com/capsule/agentkey/tool/ToolRegistry.java",
                "src/main/java/com/capsule/agentkey/service/CommandService.java",
                "frontend/src/api/sse.ts",
                "src/main/java/com/capsule/agentkey/service/AgentRunService.java",
                "src/main/java/com/capsule/agentkey/service/desktop/DbLifecycleManager.java",
                "desktop/updater.js",
                "src/main/java/com/capsule/agentkey/client/ProviderCatalog.java",
                "src/main/java/com/capsule/agentkey/agent/subtask/DelegateSubtasksTool.java",
                "docs/decisions-remediation-and-positioning.md",
                "src/main/java/com/capsule/agentkey/service/codegraph/MethodCallGraphService.java"
        );

        for (String path : required) {
            assertTrue(evidencePaths.contains(path), "missing evidence path: " + path);
        }
    }
}
