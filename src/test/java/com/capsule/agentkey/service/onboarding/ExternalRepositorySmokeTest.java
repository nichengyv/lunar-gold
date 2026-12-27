package com.capsule.agentkey.service.onboarding;

import com.capsule.agentkey.service.codegraph.MethodCallGraphService;
import com.capsule.agentkey.service.index.CodeIndexService;
import com.capsule.agentkey.service.index.LightweightCodeIndexer;
import com.capsule.agentkey.service.selfknowledge.extraction.SelfFactExtractor;
import org.junit.jupiter.api.Test;

import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * M6-06：外部仓库端到端验收。
 *
 * <p>对 spring-petclinic（真实 Spring Boot + Maven 开源仓库）完整走通：
 * 仓库体检 → 业务链 → 修改定位 → 参与式实现 → 验证复盘 → 撤回。</p>
 *
 * <p>前置：已将 spring-petclinic 浅克隆到 {@code $TEMP/m6-06-petclinic}。</p>
 */
class ExternalRepositorySmokeTest {

    private static final Path PETCLINIC = Path.of(System.getProperty("java.io.tmpdir"), "m6-06-petclinic");

    private final RepositoryOnboardingService onboardingService =
            new RepositoryOnboardingService(new SelfFactExtractor());
    private final BusinessChainService chainService =
            new BusinessChainService(new MethodCallGraphService(new CodeIndexService(new LightweightCodeIndexer())));
    private final ModificationScopeService scopeService = new ModificationScopeService(
            chainService,
            new MethodCallGraphService(new CodeIndexService(new LightweightCodeIndexer())));
    private final ModificationPlanService planService = new ModificationPlanService(scopeService);
    private final ImplementationService implService = new ImplementationService();
    private final RetrospectiveService retroService = new RetrospectiveService();

    @Test
    void fullPipelineOnPetclinic() {
        // 外部仓库是可选环境依赖：缺失时跳过，避免把环境缺失误判为回归失败
        assumeTrue(java.nio.file.Files.exists(PETCLINIC.resolve("pom.xml")),
                "petclinic 仓库未找到，请先克隆到 " + PETCLINIC);

        // ============ M6-01 仓库体检 ============
        System.out.println("\n========== M6-01 仓库体检 ==========");
        RepositoryHealthReport health = onboardingService.analyze(PETCLINIC);
        System.out.printf("技术栈: %s%n", health.techStacks());
        System.out.printf("入口: %s%n", health.entryPoints());
        System.out.printf("构建命令: %s%n", health.buildCommands());
        System.out.printf("测试命令: %s%n", health.testCommands());
        assertNotNull(health.techStacks());
        assertTrue(health.techStacks().stream().anyMatch(s -> s.toLowerCase().contains("maven")),
                "应识别为 Maven 项目");

        // ============ M6-02 业务链（owner 功能） ============
        System.out.println("\n========== M6-02 业务链 (owner) ==========");
        BusinessChain chain = chainService.analyze(PETCLINIC, "owner");
        System.out.printf("节点数: %d, 边数: %d%n", chain.nodes().size(), chain.edges().size());
        long confirmed = chain.nodes().stream().filter(n -> n.confidence() >= 1.0).count();
        System.out.printf("confirmed 节点: %d%n", confirmed);
        assertTrue(chain.nodes().stream().anyMatch(n -> n.name().contains("OwnerController")),
                "业务链应包含 OwnerController");

        // ============ M6-03 修改定位（给 owner 接口加限流） ============
        System.out.println("\n========== M6-03 修改定位 (owner + 加限流) ==========");
        ModificationScope scope = scopeService.analyze(PETCLINIC, "owner", "给 owner 接口加限流");
        long mustModify = scope.items().stream()
                .filter(i -> i.category() == ModificationCategory.MUST_MODIFY).count();
        System.out.printf("范围项总数: %d, MUST_MODIFY: %d%n", scope.items().size(), mustModify);
        scope.items().stream()
                .filter(i -> i.category() == ModificationCategory.MUST_MODIFY)
                .limit(5)
                .forEach(i -> System.out.printf("  MUST_MODIFY: %s (%s:%d) conf=%.2f%n",
                        i.name(), i.file(), i.line(), i.confidence()));
        assertTrue(mustModify > 0, "应至少有一个 MUST_MODIFY 节点");

        // ============ M6-04 生成计划并 apply ============
        System.out.println("\n========== M6-04 计划生成与 apply ==========");
        ModificationPlan plan = planService.plan(scope);
        System.out.printf("planId=%s, steps=%d%n", plan.planId(), plan.steps().size());
        assertFalse(plan.steps().isEmpty(), "计划不应为空");

        ImplementationResult result = implService.apply(PETCLINIC, plan);
        System.out.printf("status=%s, patches=%d%n", result.status(), result.patches().size());
        System.out.printf("编译: exitCode=%d, success=%b%n",
                result.compileResult().exitCode(), result.compileResult().success());
        System.out.printf("测试: executed=%b, success=%b%n",
                result.testResult().executed(), result.testResult().success());

        // 验证文件确实被修改了（至少有一个 patch）
        assertFalse(result.patches().isEmpty(), "apply 应产出至少一个 patch");
        // 验证修改内容含限流注解
        boolean hasRateLimit = result.patches().stream()
                .anyMatch(p -> p.newContent().contains("RateLimit"));
        assertTrue(hasRateLimit, "修改内容应包含 RateLimit 注解");

        // ============ M6-05 复盘卡 ============
        System.out.println("\n========== M6-05 验证与复盘卡 ==========");
        RetrospectiveCard card = retroService.generate(result, plan);
        System.out.printf("修改文件: %d 个%n", card.modifiedFiles().size());
        System.out.printf("未验证项: %d 项%n", card.unverifiedItems().size());
        card.unverifiedItems().forEach(u -> System.out.printf("  - %s%n", u));
        System.out.printf("风险项: %d 项%n", card.risks().size());
        card.risks().forEach(r -> System.out.printf("  - %s%n", r));
        System.out.printf("撤回入口: %s%n", card.revertEntry());

        assertNotNull(card.rationale());
        assertTrue(card.rationale().contains("加限流"));
        // Controller 变更应触发前端契约风险
        assertTrue(card.risks().stream().anyMatch(r -> r.contains("Controller")),
                "Controller 变更应触发风险");
        // 撤回入口应包含 planId
        assertTrue(card.revertEntry().contains(plan.planId()));

        // ============ 撤回 ============
        System.out.println("\n========== 撤回 ==========");
        boolean reverted = implService.revert(PETCLINIC, plan.planId());
        System.out.printf("reverted=%b%n", reverted);
        assertTrue(reverted, "撤回应成功");

        // 验证撤回后文件不再含 RateLimit
        boolean stillModified = result.patches().stream()
                .anyMatch(p -> {
                    try {
                        String content = java.nio.file.Files.readString(PETCLINIC.resolve(p.file()));
                        return content.contains("RateLimit");
                    } catch (Exception e) {
                        return false;
                    }
                });
        assertFalse(stillModified, "撤回后文件不应包含 RateLimit");

        System.out.println("\n========== M6-06 全链路验收通过 ==========");
    }
}
