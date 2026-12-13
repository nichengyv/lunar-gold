package com.capsule.agentkey.service.onboarding;

import com.capsule.agentkey.service.codegraph.MethodCallGraphService;
import com.capsule.agentkey.service.index.CodeIndexService;
import com.capsule.agentkey.service.index.LightweightCodeIndexer;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * M6-04：修改计划生成测试。
 */
class ModificationPlanServiceTest {

    @TempDir
    Path workspace;

    private final ModificationScopeService scopeService = new ModificationScopeService(
            new BusinessChainService(new MethodCallGraphService(new CodeIndexService(new LightweightCodeIndexer()))),
            new MethodCallGraphService(new CodeIndexService(new LightweightCodeIndexer())));

    private final ModificationPlanService planService = new ModificationPlanService(scopeService);

    @Test
    void generatesPlanWithLineAnchors() throws IOException {
        writeFixture();

        ModificationScope scope = scopeService.analyze(workspace, "order", "给订单接口加限流");
        ModificationPlan plan = planService.plan(scope);

        assertFalse(plan.steps().isEmpty());
        // 每个步骤都带 file、line、anchor
        assertTrue(plan.steps().stream().allMatch(s ->
                s.file() != null && s.line() > 0 && s.anchor() != null));
        // 限流意图应产生注解插入步骤
        assertTrue(plan.steps().stream().anyMatch(s -> s.content().contains("RateLimit")));
    }

    @Test
    void generatesTodoMarkerForUnknownIntent() throws IOException {
        writeFixture();

        ModificationScope scope = scopeService.analyze(workspace, "order", "完全自定义的意图 xyz");
        ModificationPlan plan = planService.plan(scope);

        assertTrue(plan.steps().stream().anyMatch(s -> s.content().contains("TODO")));
    }

    @Test
    void emptyScopeProducesEmptyPlan() throws IOException {
        writeFixture();

        ModificationScope scope = scopeService.analyze(workspace, "order", "");
        ModificationPlan plan = planService.plan(scope);

        assertTrue(plan.steps().isEmpty());
    }

    private void writeFixture() throws IOException {
        write("src/main/java/com/demo/controller/OrderController.java", """
                package com.demo.controller;

                import com.demo.service.OrderService;
                import org.springframework.web.bind.annotation.GetMapping;
                import org.springframework.web.bind.annotation.RequestMapping;
                import org.springframework.web.bind.annotation.RestController;

                @RestController
                @RequestMapping("/api/orders")
                public class OrderController {
                    private final OrderService orderService = new OrderService();

                    @GetMapping("/list")
                    public void listOrders() {
                        orderService.findAll();
                    }
                }
                """);
        write("src/main/java/com/demo/service/OrderService.java", """
                package com.demo.service;

                public class OrderService {
                    public void findAll() {
                    }
                }
                """);
    }

    private void write(String relative, String content) throws IOException {
        Path path = workspace.resolve(relative);
        Files.createDirectories(path.getParent());
        Files.writeString(path, content);
    }
}
