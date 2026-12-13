package com.capsule.agentkey.service.onboarding;

import org.springframework.stereotype.Service;

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.stream.Collectors;

/**
 * M6-05：验证与复盘卡服务。
 *
 * <p>从 {@link ImplementationResult}（M6-04 apply 的产出）与 {@link ModificationPlan} 聚合生成复盘卡，
 * 自动识别未验证项与风险项，提供撤回入口与修改理由。</p>
 */
@Service
public class RetrospectiveService {

    /**
     * 生成复盘卡。
     *
     * @param result M6-04 apply 的结果
     * @param plan   本次修改的计划（用于提取意图与步骤理由）
     * @return 复盘卡
     */
    public RetrospectiveCard generate(ImplementationResult result, ModificationPlan plan) {
        List<String> modifiedFiles = result.patches().stream()
                .map(FilePatch::file)
                .distinct()
                .toList();

        List<String> unverifiedItems = detectUnverifiedItems(result, plan);
        List<String> risks = detectRisks(result, plan);
        String revertEntry = "POST /api/onboarding/revert?planId=" + result.planId();
        String rationale = buildRationale(plan, result);

        return new RetrospectiveCard(
                result.planId(),
                plan.feature(),
                plan.intent(),
                modifiedFiles,
                result.patches(),
                result.compileResult(),
                result.testResult(),
                unverifiedItems,
                risks,
                revertEntry,
                rationale,
                Instant.now()
        );
    }

    // ==================== 未验证项判定 ====================

    private List<String> detectUnverifiedItems(ImplementationResult result, ModificationPlan plan) {
        List<String> items = new ArrayList<>();
        VerificationResult compile = result.compileResult();
        VerificationResult test = result.testResult();

        if (compile == null || !compile.executed()) {
            items.add("编译未执行，无法确认代码可构建");
        } else if (compile.timedOut()) {
            items.add("编译超时，结果可能不完整");
        }

        if (test == null || !test.executed()) {
            items.add("测试未执行" + (compile != null && !compile.success() ? "（编译未通过）" : ""));
        } else if (test.timedOut()) {
            items.add("测试超时，结果不完整");
        } else if (test.exitCode() != 0) {
            items.add("测试未通过，需排查失败用例");
        }

        // 行为级变更需要手动验证
        for (ModificationStep step : plan.steps()) {
            String content = step.content() == null ? "" : step.content();
            if (content.contains("@RateLimit")) {
                items.add("限流策略（permits/period）需根据实际业务量级手动验证");
                break;
            }
        }
        for (ModificationStep step : plan.steps()) {
            String content = step.content() == null ? "" : step.content();
            if (content.contains("@Transactional")) {
                items.add("事务边界（传播行为、隔离级别）需人工确认");
                break;
            }
        }
        for (ModificationStep step : plan.steps()) {
            String content = step.content() == null ? "" : step.content();
            if (content.contains("@Cacheable")) {
                items.add("缓存 key 与过期策略需人工确认");
                break;
            }
        }

        // Controller 变更需手动调用接口验证
        boolean touchesController = result.patches().stream()
                .anyMatch(p -> p.file().contains("Controller"));
        if (touchesController) {
            items.add("Controller 接口行为变更需手动调用验证");
        }

        return items;
    }

    // ==================== 风险项判定 ====================

    private List<String> detectRisks(ImplementationResult result, ModificationPlan plan) {
        List<String> risks = new ArrayList<>();

        // 编译失败是最高优先级风险
        if (result.compileResult() != null && !result.compileResult().success()) {
            risks.add("【高】编译失败，当前代码不可用，建议撤回后排查");
        }

        // Controller 变更可能影响前端契约
        boolean touchesController = result.patches().stream()
                .anyMatch(p -> p.file().contains("Controller"));
        if (touchesController) {
            risks.add("Controller 变更可能影响前端接口契约，需确认前端调用方式与参数");
        }

        // 新增注解需确认 import 与依赖
        boolean addsAnnotation = plan.steps().stream()
                .anyMatch(s -> s.content() != null && s.content().trim().startsWith("@"));
        if (addsAnnotation) {
            risks.add("新增注解需确认对应 import 已添加、Maven 依赖已引入");
        }

        // 文件级替换/删除
        boolean destructive = plan.steps().stream()
                .anyMatch(s -> s.kind() == ModificationStepKind.REPLACE_FILE
                        || s.kind() == ModificationStepKind.DELETE_LINE);
        if (destructive) {
            risks.add("存在文件级替换/删除操作，需确认无其他代码依赖被删除的内容");
        }

        // 多文件变更
        if (result.patches().size() > 1) {
            risks.add("多文件变更（" + result.patches().size() + " 个文件），需确认各文件改动一致性");
        }

        // 公共方法签名变更（替换行且包含方法签名特征）
        boolean signatureChange = plan.steps().stream()
                .anyMatch(s -> s.kind() == ModificationStepKind.REPLACE_LINE
                        && s.content() != null
                        && (s.content().contains("public ") || s.content().contains("protected ")));
        if (signatureChange) {
            risks.add("检测到方法签名替换，可能影响调用方，需检查所有调用点");
        }

        if (risks.isEmpty()) {
            risks.add("未检测到明显风险，但仍建议人工 review diff 后再合并");
        }

        return risks;
    }

    // ==================== 理由生成 ====================

    private String buildRationale(ModificationPlan plan, ImplementationResult result) {
        StringBuilder sb = new StringBuilder();
        sb.append("修改意图：").append(plan.intent()).append("。\n");
        sb.append("功能范围：").append(plan.feature()).append("。\n");
        sb.append("共 ").append(plan.steps().size()).append(" 步修改，实际生效 ")
                .append(result.patches().size()).append(" 个文件。\n");

        // 汇总步骤理由（去重，最多列 3 条）
        List<String> reasons = plan.steps().stream()
                .map(ModificationStep::reason)
                .filter(r -> r != null && !r.isBlank())
                .distinct()
                .limit(3)
                .collect(Collectors.toList());
        if (!reasons.isEmpty()) {
            sb.append("主要修改原因：\n");
            for (String r : reasons) {
                sb.append("  - ").append(r).append("\n");
            }
        }

        sb.append("验证状态：编译").append(successText(result.compileResult()))
                .append("，测试").append(successText(result.testResult())).append("。");
        return sb.toString();
    }

    private static String successText(VerificationResult r) {
        if (r == null) return "未执行";
        if (!r.executed()) return "未执行";
        if (r.timedOut()) return "超时";
        return r.success() ? "通过" : "失败";
    }
}
