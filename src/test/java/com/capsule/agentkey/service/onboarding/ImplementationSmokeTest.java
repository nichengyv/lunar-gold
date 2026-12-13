package com.capsule.agentkey.service.onboarding;

import com.capsule.agentkey.service.codegraph.MethodCallGraphService;
import com.capsule.agentkey.service.index.CodeIndexService;
import com.capsule.agentkey.service.index.LightweightCodeIndexer;
import org.junit.jupiter.api.Test;

import java.nio.file.Path;

/**
 * 真实仓库冒烟验证：对金月自身生成修改计划，确认端到端可用。
 * 只生成并打印计划，不在真实仓库 apply（避免留脏改动）。
 */
class ImplementationSmokeTest {

    private final ModificationScopeService scopeService = new ModificationScopeService(
            new BusinessChainService(new MethodCallGraphService(new CodeIndexService(new LightweightCodeIndexer()))),
            new MethodCallGraphService(new CodeIndexService(new LightweightCodeIndexer())));
    private final ModificationPlanService planService = new ModificationPlanService(scopeService);

    @Test
    void generatePlanForCurrentRepository() {
        Path root = Path.of("").toAbsolutePath().normalize();
        ModificationPlan plan = planService.plan(root, "chat", "给 chat 接口加限流");

        System.out.println("=== feature=chat, intent=给 chat 接口加限流 ===");
        System.out.printf("planId=%s, steps=%d%n", plan.planId(), plan.steps().size());
        System.out.println("--- 修改步骤（前 10 条）---");
        plan.steps().stream().limit(10).forEach(s -> System.out.printf(
                "  [%s] %s:%d  anchor='%s'%n    -> %s  (%s, conf=%.1f)%n",
                s.kind(), s.file(), s.line(), truncate(s.anchor(), 60),
                truncate(s.content(), 80), s.reason(), s.confidence()));
    }

    private static String truncate(String s, int max) {
        if (s == null) {
            return "";
        }
        String oneLine = s.replace("\n", "\\n");
        return oneLine.length() <= max ? oneLine : oneLine.substring(0, max) + "...";
    }
}
