package com.capsule.agentkey.eval.selfknowledge;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.List;

/**
 * M5-04：真实模型小样本基线。
 *
 * <p>默认不运行；只有设置 {@code -Dselfknowledge.live=true} 时才执行。
 * 默认 {@code smoke} 只跑 2 个代表题；设置 {@code -Dselfknowledge.live.mode=full} 才跑完整 12 题。
 */
@EnabledIfSystemProperty(named = "selfknowledge.live", matches = "true")
public class RealSelfKnowledgeLiveRunner {

    private static final ObjectMapper MAPPER = new ObjectMapper().enable(SerializationFeature.INDENT_OUTPUT);
    private static final Path REPORT_DIR = Paths.get("eval", "self-knowledge-reports");
    private static final List<String> SMOKE_IDS = List.of(
            "self-knowledge-runtime-001",
            "self-knowledge-doc-002"
    );

    @Test
    void runLiveEvaluation() throws Exception {
        execute();
    }

    public static SelfKnowledgeEvalRunner.RunResult execute() throws Exception {
        String mode = System.getProperty("selfknowledge.live.mode", "smoke");
        List<SelfKnowledgeQuestion> all = SelfKnowledgeDatasetLoader.load();
        List<SelfKnowledgeQuestion> selected = "full".equals(mode)
                ? all
                : all.stream().filter(q -> SMOKE_IDS.contains(q.id())).toList();

        RealSelfKnowledgeAnswerProvider provider = RealSelfKnowledgeAnswerProvider.fromEnv();
        SelfKnowledgeEvalRunner.RunResult result = SelfKnowledgeEvalRunner.execute(selected, provider);

        Path reportPath = writeReport(mode, selected.size(), result.report());
        printSummary(result, reportPath);
        return new SelfKnowledgeEvalRunner.RunResult(result.results(), result.report(), reportPath);
    }

    private static Path writeReport(String mode, int selectedCount, ObjectNode report) throws IOException {
        Files.createDirectories(REPORT_DIR);
        String timestamp = LocalDateTime.now().format(DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss"));
        ObjectNode fullReport = report.deepCopy();
        fullReport.put("mode", mode);
        fullReport.put("selectedCount", selectedCount);
        fullReport.put("generatedAt", timestamp);
        Path reportPath = REPORT_DIR.resolve("self-knowledge-" + mode + "-" + timestamp + ".json");
        Files.writeString(reportPath, MAPPER.writeValueAsString(fullReport) + System.lineSeparator());
        return reportPath;
    }

    private static void printSummary(SelfKnowledgeEvalRunner.RunResult result, Path reportPath) {
        System.out.println("\n========== 自我知识真实模型评测 ==========");
        for (SelfKnowledgeQuestionResult r : result.results()) {
            System.out.printf("%-38s %s score=%.2f %s%n", r.id(), r.passed() ? "PASS" : "FAIL",
                    r.keyPointScore(), r.details());
            System.out.printf("  answer=%s%n", truncate(r.answerText(), 500));
            System.out.printf("  evidence=%s%n", r.citedEvidence());
        }
        System.out.printf("passed=%d failed=%d report=%s%n",
                result.report().path("passed").asInt(),
                result.report().path("failed").asInt(),
                reportPath);
    }

    private static String truncate(String value, int maxLength) {
        if (value == null) {
            return "";
        }
        String normalized = value.replaceAll("\\s+", " ").trim();
        return normalized.length() <= maxLength ? normalized : normalized.substring(0, maxLength) + "...";
    }
}
