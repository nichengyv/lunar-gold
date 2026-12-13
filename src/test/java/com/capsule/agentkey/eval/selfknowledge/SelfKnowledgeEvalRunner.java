package com.capsule.agentkey.eval.selfknowledge;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.List;

/**
 * M5-03：自我知识黄金题评测执行器。
 *
 * <p>当前不调用真实模型；答案由 {@link SelfKnowledgeAnswerProvider} 提供，便于离线验证判定逻辑。
 */
public final class SelfKnowledgeEvalRunner {

    private static final ObjectMapper MAPPER = new ObjectMapper().enable(SerializationFeature.INDENT_OUTPUT);

    private SelfKnowledgeEvalRunner() {
    }

    public static RunResult execute(SelfKnowledgeAnswerProvider provider) throws IOException {
        return execute(SelfKnowledgeDatasetLoader.DEFAULT_DATASET, provider);
    }

    public static RunResult execute(Path dataset, SelfKnowledgeAnswerProvider provider) throws IOException {
        return execute(SelfKnowledgeDatasetLoader.load(dataset), provider);
    }

    public static RunResult execute(List<SelfKnowledgeQuestion> questions, SelfKnowledgeAnswerProvider provider) {
        List<SelfKnowledgeQuestionResult> results = new ArrayList<>();
        for (SelfKnowledgeQuestion question : questions) {
            SelfKnowledgeAnswer answer = provider.answer(question);
            results.add(SelfKnowledgeGrader.grade(question, answer));
        }
        return new RunResult(results, buildReport(results), null);
    }

    private static ObjectNode buildReport(List<SelfKnowledgeQuestionResult> results) {
        ObjectNode report = MAPPER.createObjectNode();
        report.put("total", results.size());
        report.put("passed", (int) results.stream().filter(SelfKnowledgeQuestionResult::passed).count());
        report.put("failed", (int) results.stream().filter(r -> !r.passed()).count());
        ArrayNode cases = report.putArray("cases");
        for (SelfKnowledgeQuestionResult result : results) {
            ObjectNode node = MAPPER.valueToTree(result);
            cases.add(node);
        }
        return report;
    }

    public record RunResult(List<SelfKnowledgeQuestionResult> results, ObjectNode report, Path reportPath) {
    }
}
