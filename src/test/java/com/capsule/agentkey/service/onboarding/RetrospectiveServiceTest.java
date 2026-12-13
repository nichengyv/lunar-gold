package com.capsule.agentkey.service.onboarding;

import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * M6-05：验证与复盘卡测试。
 */
class RetrospectiveServiceTest {

    private final RetrospectiveService service = new RetrospectiveService();

    @Test
    void successfulApplyProducesCardWithModifiedFilesAndRevertEntry() {
        ModificationPlan plan = new ModificationPlan(
                "plan-1", "order", "加限流",
                List.of(step("s1", "src/main/java/com/demo/controller/OrderController.java",
                        "@RateLimit(permits = 10, period = 60)\n", "给订单接口加限流")),
                Instant.now());

        FilePatch patch = new FilePatch(
                "src/main/java/com/demo/controller/OrderController.java",
                "original", "modified", 1, 0, "+ @RateLimit");
        ImplementationResult result = new ImplementationResult(
                "plan-1", List.of(patch),
                new VerificationResult("mvn compile", true, 0, "", false, 100),
                new VerificationResult("mvn test", true, 0, "", false, 200),
                "SUCCESS", Instant.now());

        RetrospectiveCard card = service.generate(result, plan);

        assertEquals("plan-1", card.planId());
        assertEquals(1, card.modifiedFiles().size());
        assertTrue(card.modifiedFiles().contains("src/main/java/com/demo/controller/OrderController.java"));
        // 撤回入口指向本 plan
        assertTrue(card.revertEntry().contains("plan-1"));
        // 理由包含意图
        assertTrue(card.rationale().contains("加限流"));
        // Controller 变更触发前端契约风险
        assertTrue(card.risks().stream().anyMatch(r -> r.contains("Controller")));
        // 限流需手动验证
        assertTrue(card.unverifiedItems().stream().anyMatch(r -> r.contains("限流")));
    }

    @Test
    void compileFailureIsFlaggedAsHighRisk() {
        ModificationPlan plan = new ModificationPlan(
                "plan-2", "order", "重构",
                List.of(step("s1", "src/main/java/com/demo/OrderService.java",
                        "// TODO 重构", "重构订单服务")),
                Instant.now());

        FilePatch patch = new FilePatch(
                "src/main/java/com/demo/OrderService.java", "a", "b", 1, 0, "+ line");
        ImplementationResult result = new ImplementationResult(
                "plan-2", List.of(patch),
                new VerificationResult("mvn compile", true, 1, "compile error", false, 100),
                new VerificationResult("mvn test", false, -1, "编译未通过，跳过测试", false, 0),
                "COMPILE_FAILED", Instant.now());

        RetrospectiveCard card = service.generate(result, plan);

        // 编译失败是高风险
        assertTrue(card.risks().stream().anyMatch(r -> r.contains("编译失败")));
        // 测试未执行
        assertTrue(card.unverifiedItems().stream().anyMatch(r -> r.contains("测试未执行")));
    }

    @Test
    void replaceFileIsFlaggedAsDestructiveRisk() {
        ModificationPlan plan = new ModificationPlan(
                "plan-3", "order", "重写",
                List.of(new ModificationStep("s1", "src/main/java/com/demo/OrderService.java",
                        ModificationStepKind.REPLACE_FILE, 1, null,
                        "new content", "重写整个文件", 0.5)),
                Instant.now());

        FilePatch patch = new FilePatch(
                "src/main/java/com/demo/OrderService.java", "old", "new", 5, 3, "diff");
        ImplementationResult result = new ImplementationResult(
                "plan-3", List.of(patch),
                new VerificationResult("mvn compile", true, 0, "", false, 100),
                new VerificationResult("mvn test", true, 0, "", false, 200),
                "SUCCESS", Instant.now());

        RetrospectiveCard card = service.generate(result, plan);

        // REPLACE_FILE 触发破坏性风险
        assertTrue(card.risks().stream().anyMatch(r -> r.contains("替换") || r.contains("删除")));
    }

    @Test
    void emptyPatchesProducesCardWithDefaultRisk() {
        ModificationPlan plan = new ModificationPlan(
                "plan-4", "order", "加日志",
                List.of(),
                Instant.now());

        ImplementationResult result = new ImplementationResult(
                "plan-4", List.of(),
                new VerificationResult("mvn compile", true, 0, "", false, 100),
                new VerificationResult("mvn test", true, 0, "", false, 200),
                "SUCCESS", Instant.now());

        RetrospectiveCard card = service.generate(result, plan);

        assertTrue(card.modifiedFiles().isEmpty());
        // 无风险时给出默认建议
        assertTrue(card.risks().stream().anyMatch(r -> r.contains("人工 review")));
    }

    private static ModificationStep step(String id, String file, String content, String reason) {
        return new ModificationStep(id, file, ModificationStepKind.INSERT_BEFORE_LINE,
                10, "@GetMapping", content, reason, 0.6);
    }
}
