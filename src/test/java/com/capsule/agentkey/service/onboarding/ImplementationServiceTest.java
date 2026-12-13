package com.capsule.agentkey.service.onboarding;

import com.capsule.agentkey.service.codegraph.MethodCallGraphService;
import com.capsule.agentkey.service.index.CodeIndexService;
import com.capsule.agentkey.service.index.LightweightCodeIndexer;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * M6-04：参与式实现测试（apply / revert / review）。
 */
class ImplementationServiceTest {

    @TempDir
    Path workspace;

    private final ModificationScopeService scopeService = new ModificationScopeService(
            new BusinessChainService(new MethodCallGraphService(new CodeIndexService(new LightweightCodeIndexer()))),
            new MethodCallGraphService(new CodeIndexService(new LightweightCodeIndexer())));
    private final ModificationPlanService planService = new ModificationPlanService(scopeService);
    private final ImplementationService implService = new ImplementationService();

    @Test
    void applyInsertsAnnotationAndCanRevert() throws IOException {
        String controller = """
                package com.demo.controller;

                import org.springframework.web.bind.annotation.GetMapping;
                import org.springframework.web.bind.annotation.RequestMapping;
                import org.springframework.web.bind.annotation.RestController;

                @RestController
                @RequestMapping("/api/orders")
                public class OrderController {

                    @GetMapping("/list")
                    public void listOrders() {
                    }
                }
                """;
        write("src/main/java/com/demo/controller/OrderController.java", controller);

        ModificationScope scope = scopeService.analyze(workspace, "order", "加限流");
        ModificationPlan plan = planService.plan(scope);
        assertFalse(plan.steps().isEmpty());

        // apply
        ImplementationResult result = implService.apply(workspace, plan);
        assertFalse(result.patches().isEmpty());

        // 验证文件已被修改（插入了 RateLimit 注解）
        String modified = Files.readString(
                workspace.resolve("src/main/java/com/demo/controller/OrderController.java"),
                StandardCharsets.UTF_8);
        assertTrue(modified.contains("RateLimit"));
        // diff 非空
        assertTrue(result.patches().stream().anyMatch(p -> p.additions() > 0));

        // revert
        boolean reverted = implService.revert(workspace, plan.planId());
        assertTrue(reverted);
        String restored = Files.readString(
                workspace.resolve("src/main/java/com/demo/controller/OrderController.java"),
                StandardCharsets.UTF_8);
        // 恢复后不应有 RateLimit
        assertFalse(restored.contains("RateLimit"));
        assertEquals(controller, restored);
    }

    @Test
    void reviewReportsCoverage() throws IOException {
        write("src/main/java/com/demo/controller/OrderController.java", """
                package com.demo.controller;

                import org.springframework.web.bind.annotation.GetMapping;
                import org.springframework.web.bind.annotation.RequestMapping;
                import org.springframework.web.bind.annotation.RestController;

                @RestController
                @RequestMapping("/api/orders")
                public class OrderController {

                    @GetMapping("/list")
                    public void listOrders() {
                    }
                }
                """);

        ModificationScope scope = scopeService.analyze(workspace, "order", "加限流");
        ReviewResult review = implService.review(workspace, scope);

        // 文件存在即视为已覆盖
        assertFalse(review.modifiedScopeFiles().isEmpty());
        // 没有缺失的必须修改节点
        assertTrue(review.untouchedScopeItems().isEmpty());
    }

    @Test
    void revertUnknownPlanReturnsFalse() {
        boolean reverted = implService.revert(workspace, "nonexistent-plan-id");
        assertFalse(reverted);
    }

    private void write(String relative, String content) throws IOException {
        Path path = workspace.resolve(relative);
        Files.createDirectories(path.getParent());
        Files.writeString(path, content);
    }
}
