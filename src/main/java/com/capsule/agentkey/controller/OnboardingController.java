package com.capsule.agentkey.controller;

import com.capsule.agentkey.service.onboarding.BusinessChain;
import com.capsule.agentkey.service.onboarding.BusinessChainService;
import com.capsule.agentkey.service.onboarding.ImplementationResult;
import com.capsule.agentkey.service.onboarding.ImplementationService;
import com.capsule.agentkey.service.onboarding.ModificationPlan;
import com.capsule.agentkey.service.onboarding.ModificationPlanService;
import com.capsule.agentkey.service.onboarding.ModificationScope;
import com.capsule.agentkey.service.onboarding.ModificationScopeService;
import com.capsule.agentkey.service.onboarding.RepositoryHealthReport;
import com.capsule.agentkey.service.onboarding.RepositoryOnboardingService;
import com.capsule.agentkey.service.onboarding.RetrospectRequest;
import com.capsule.agentkey.service.onboarding.RetrospectiveCard;
import com.capsule.agentkey.service.onboarding.RetrospectiveService;
import com.capsule.agentkey.service.onboarding.ReviewResult;
import java.nio.file.Path;
import java.util.Map;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/**
 * M6：陌生仓库接手接口。
 */
@RestController
@RequestMapping("/api/onboarding")
public class OnboardingController {

    private final RepositoryOnboardingService onboardingService;
    private final BusinessChainService businessChainService;
    private final ModificationScopeService modificationScopeService;
    private final ModificationPlanService modificationPlanService;
    private final ImplementationService implementationService;
    private final RetrospectiveService retrospectiveService;

    public OnboardingController(RepositoryOnboardingService onboardingService,
                                BusinessChainService businessChainService,
                                ModificationScopeService modificationScopeService,
                                ModificationPlanService modificationPlanService,
                                ImplementationService implementationService,
                                RetrospectiveService retrospectiveService) {
        this.onboardingService = onboardingService;
        this.businessChainService = businessChainService;
        this.modificationScopeService = modificationScopeService;
        this.modificationPlanService = modificationPlanService;
        this.implementationService = implementationService;
        this.retrospectiveService = retrospectiveService;
    }

    @GetMapping("/health")
    public RepositoryHealthReport health(@RequestParam String repoRoot) {
        return onboardingService.analyze(Path.of(repoRoot));
    }

    /** M6-02：业务链理解。 */
    @GetMapping("/chain")
    public BusinessChain chain(@RequestParam String repoRoot, @RequestParam String feature) {
        return businessChainService.analyze(Path.of(repoRoot), feature);
    }

    /** M6-03：修改定位。 */
    @GetMapping("/scope")
    public ModificationScope scope(@RequestParam String repoRoot,
                                   @RequestParam String feature,
                                   @RequestParam String intent) {
        return modificationScopeService.analyze(Path.of(repoRoot), feature, intent);
    }

    /** M6-04：生成修改计划（带 file:line 锚点）。 */
    @GetMapping("/plan")
    public ModificationPlan plan(@RequestParam String repoRoot,
                                 @RequestParam String feature,
                                 @RequestParam String intent) {
        return modificationPlanService.plan(Path.of(repoRoot), feature, intent);
    }

    /** M6-04：按方案修改。执行计划、产出 diff、运行编译/测试验证。 */
    @PostMapping("/apply")
    public ImplementationResult apply(@RequestParam String repoRoot,
                                      @RequestBody ModificationPlan plan) {
        return implementationService.apply(Path.of(repoRoot), plan);
    }

    /** M6-04：我自己修改。审查用户变更是否覆盖范围表，运行验证。 */
    @GetMapping("/review")
    public ReviewResult review(@RequestParam String repoRoot,
                               @RequestParam String feature,
                               @RequestParam String intent) {
        ModificationScope scope = modificationScopeService.analyze(Path.of(repoRoot), feature, intent);
        return implementationService.review(Path.of(repoRoot), scope);
    }

    /** M6-04：撤回指定 plan 的修改。 */
    @PostMapping("/revert")
    public Map<String, Object> revert(@RequestParam String repoRoot,
                                      @RequestParam String planId) {
        boolean ok = implementationService.revert(Path.of(repoRoot), planId);
        return Map.of("planId", planId, "reverted", ok);
    }

    /** M6-05：验证与复盘卡。聚合 apply 结果，输出修改文件、diff、验证结果、未验证项、风险与撤回入口。 */
    @PostMapping("/retrospect")
    public RetrospectiveCard retrospect(@RequestBody RetrospectRequest request) {
        return retrospectiveService.generate(request.result(), request.plan());
    }
}
