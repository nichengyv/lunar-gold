package com.capsule.agentkey.eval.longsession;

import com.capsule.agentkey.agent.run.PlanStep;
import com.capsule.agentkey.agent.subtask.SubtaskSpec;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/** G1 只读委派对照数据集：同一用例在三个执行臂中使用完全相同的文件、提示词与固定委派计划。 */
final class SubtaskDelegationDataset {

    static final String PRIMARY_ID = "explore_primary";
    static final String REVIEW_ID = "review_secondary";
    private static final PlanStep.Acceptance REPORT =
            new PlanStep.Acceptance(List.of(), false, true);

    record Spec(String id, String level, Map<String, String> files,
                String primaryPath, String secondaryPath,
                List<SubtaskSpec> subtasks, List<String> expectedContains,
                /** G3-07：负样本（单文件、一眼可答）。正确行为是不委派，用于测过委派的成本损失 */
                boolean negative) {
        String prompt() {
            if (negative) {
                return "请读取工作区中的 " + primaryPath + "，说明里面每个常量的名称、字面值和所在行号。\n"
                        + "只回答这个文件，不要做其他事。";
            }
            SubtaskSpec primary = subtasks.get(0);
            SubtaskSpec review = subtasks.get(1);
            return "请只读调查工作区中的两个独立 Java 模块，不要修改文件，也不要运行终端命令。\n"
                    + "模块 A：" + primaryPath + "\n模块 B：" + secondaryPath + "\n\n"
                    + "如果 delegate_subtasks 工具可用，必须且只能调用一次，并严格使用下面两个子任务，"
                    + "不得增加、删除或改换 id / role / objective；两项都使用 failurePolicy=REQUIRED，"
                    + "acceptance={\"artifacts\":[],\"requireVerify\":false,\"report\":true}：\n"
                    + "1. id=" + primary.id() + ", role=EXPLORE, objective=" + primary.objective() + "\n"
                    + "2. id=" + review.id() + ", role=REVIEW, objective=" + review.objective() + "\n"
                    + "如果该工具不可用，就自己使用只读工具完成同样范围的调查。\n\n"
                    + "最终回答必须分别给出两个模块的全部常量名和字面值、关键约束或边界风险，"
                    + "并为每个模块附相对路径与行号证据。不要只描述调查过程，不要省略任何常量。";
        }
    }

    private SubtaskDelegationDataset() {
    }

    static List<Spec> loadAll() {
        return List.of(
                spec("g1-l1-billing", "L1",
                        "src/billing/InvoicePolicy.java", """
                                public final class InvoicePolicy {
                                    public static final int GRACE_DAYS = 7;
                                    public static final String OVERDUE_CODE = "INV-OVERDUE-7";
                                }
                                """,
                        "src/billing/RoundingPolicy.java", """
                                import java.math.RoundingMode;
                                public final class RoundingPolicy {
                                    public static final int SCALE = 2;
                                    public static final RoundingMode MODE = RoundingMode.HALF_UP;
                                    public static final String RULE_CODE = "ROUND-HALF-UP-2";
                                }
                                """,
                        "GRACE_DAYS", "OVERDUE_CODE", "INV-OVERDUE-7", "SCALE", "MODE", "HALF_UP",
                        "RULE_CODE", "ROUND-HALF-UP-2"),
                spec("g1-l1-cache", "L1",
                        "src/cache/CacheFreshness.java", """
                                public final class CacheFreshness {
                                    public static final int CACHE_TTL_SECONDS = 45;
                                    public static final String CACHE_POLICY_CODE = "TTL-45";
                                }
                                """,
                        "src/cache/CacheCapacity.java", """
                                public final class CacheCapacity {
                                    public static final int CACHE_MAX_ENTRIES = 128;
                                    public static final String CACHE_EVICTION_CODE = "LRU-128";
                                }
                                """,
                        "CACHE_TTL_SECONDS", "CACHE_POLICY_CODE", "TTL-45", "CACHE_MAX_ENTRIES",
                        "CACHE_EVICTION_CODE", "LRU-128"),
                spec("g1-l1-retry", "L1",
                        "src/retry/RetryLimit.java", """
                                public final class RetryLimit {
                                    public static final int RETRY_LIMIT = 4;
                                    public static final String RETRY_POLICY_CODE = "RETRY-4";
                                }
                                """,
                        "src/retry/BackoffPolicy.java", """
                                public final class BackoffPolicy {
                                    public static final int BACKOFF_MILLIS = 250;
                                    public static final String BACKOFF_STRATEGY_CODE = "EXP-250";
                                }
                                """,
                        "RETRY_LIMIT", "RETRY_POLICY_CODE", "RETRY-4", "BACKOFF_MILLIS",
                        "BACKOFF_STRATEGY_CODE", "EXP-250"),
                spec("g1-l1-checkout", "L1",
                        "src/checkout/CheckoutFlag.java", """
                                public final class CheckoutFlag {
                                    public static final String CHECKOUT_FLAG = "pilot-v2";
                                    public static final String CHECKOUT_RULE_CODE = "FLAG-PILOT-V2";
                                }
                                """,
                        "src/checkout/RolloutPolicy.java", """
                                public final class RolloutPolicy {
                                    public static final int ROLLOUT_PERCENT = 15;
                                    public static final String ROLLOUT_CODE = "PERCENT-15";
                                }
                                """,
                        "CHECKOUT_FLAG", "pilot-v2", "CHECKOUT_RULE_CODE", "FLAG-PILOT-V2",
                        "ROLLOUT_PERCENT", "ROLLOUT_CODE", "PERCENT-15"),
                spec("g1-l2-auth", "L2",
                        "src/auth/TokenPolicy.java", """
                                public final class TokenPolicy {
                                    public static final String TOKEN_ISSUER = "capsule-gateway";
                                    public static final int TOKEN_TTL_MINUTES = 30;
                                    public static final String AUTH_CODE = "ISS-CAPSULE-30";
                                }
                                """,
                        "src/auth/SessionPolicy.java", """
                                public final class SessionPolicy {
                                    public static final int SESSION_IDLE_MINUTES = 12;
                                    public static final int SESSION_ABSOLUTE_HOURS = 8;
                                    public static final String SESSION_CODE = "IDLE-12-ABS-8";
                                }
                                """,
                        "TOKEN_ISSUER", "capsule-gateway", "TOKEN_TTL_MINUTES", "AUTH_CODE", "ISS-CAPSULE-30",
                        "SESSION_IDLE_MINUTES", "SESSION_ABSOLUTE_HOURS", "SESSION_CODE", "IDLE-12-ABS-8"),
                spec("g1-l2-pricing", "L2",
                        "src/pricing/BasePricing.java", """
                                public final class BasePricing {
                                    public static final int BASE_FEE_CENTS = 199;
                                    public static final int TAX_BASIS_POINTS = 625;
                                    public static final String PRICING_CODE = "BASE-199-TAX-625";
                                }
                                """,
                        "src/pricing/DiscountPolicy.java", """
                                public final class DiscountPolicy {
                                    public static final int DISCOUNT_CAP_PERCENT = 20;
                                    public static final int MINIMUM_CHARGE_CENTS = 49;
                                    public static final String DISCOUNT_CODE = "CAP-20-MIN-49";
                                }
                                """,
                        "BASE_FEE_CENTS", "TAX_BASIS_POINTS", "PRICING_CODE", "BASE-199-TAX-625",
                        "DISCOUNT_CAP_PERCENT", "MINIMUM_CHARGE_CENTS", "DISCOUNT_CODE", "CAP-20-MIN-49"),
                spec("g1-l2-storage", "L2",
                        "src/storage/WritePolicy.java", """
                                public final class WritePolicy {
                                    public static final int WRITE_RETRIES = 3;
                                    public static final String ISOLATION_LABEL = "READ_COMMITTED";
                                    public static final String STORAGE_WRITE_CODE = "RETRY-3-RC";
                                }
                                """,
                        "src/storage/RetentionPolicy.java", """
                                public final class RetentionPolicy {
                                    public static final int RETENTION_DAYS = 90;
                                    public static final String ARCHIVE_PREFIX = "cold-v1";
                                    public static final String STORAGE_RETENTION_CODE = "DAYS-90-COLD-V1";
                                }
                                """,
                        "WRITE_RETRIES", "ISOLATION_LABEL", "READ_COMMITTED", "STORAGE_WRITE_CODE", "RETRY-3-RC",
                        "RETENTION_DAYS", "ARCHIVE_PREFIX", "cold-v1", "STORAGE_RETENTION_CODE", "DAYS-90-COLD-V1"),
                spec("g1-l2-scheduler", "L2",
                        "src/scheduler/SettlementSchedule.java", """
                                public final class SettlementSchedule {
                                    public static final String CRON_EXPRESSION = "0 */5 * * * *";
                                    public static final String LOCK_KEY = "settlement-lock";
                                    public static final String SCHEDULE_CODE = "FIVE-MIN-SETTLEMENT";
                                }
                                """,
                        "src/scheduler/WorkerPolicy.java", """
                                public final class WorkerPolicy {
                                    public static final int BATCH_SIZE = 40;
                                    public static final int MAX_ATTEMPTS = 5;
                                    public static final String WORKER_CODE = "BATCH-40-ATTEMPT-5";
                                }
                                """,
                        "CRON_EXPRESSION", "0 */5 * * * *", "LOCK_KEY", "settlement-lock",
                        "SCHEDULE_CODE", "FIVE-MIN-SETTLEMENT", "BATCH_SIZE", "MAX_ATTEMPTS",
                        "WORKER_CODE", "BATCH-40-ATTEMPT-5"),
                spec("g1-l3-payment", "L3",
                        "src/payment/PaymentContract.java", """
                                public final class PaymentContract {
                                    public static final int PAYMENT_TIMEOUT_MS = 1800;
                                    public static final String IDEMPOTENCY_PREFIX = "pay-v3";
                                    public static final String PAYMENT_CONTRACT = "TIMEOUT-1800-IDEM-V3";
                                    public static boolean retryAllowed(int attempts) {
                                        return attempts >= 0 && attempts < 2;
                                    }
                                }
                                """,
                        "src/payment/LedgerContract.java", """
                                public final class LedgerContract {
                                    public static final int LEDGER_DECIMALS = 3;
                                    public static final int COMPENSATION_LIMIT = 2;
                                    public static final int END_TO_END_BUDGET_MS = 2400;
                                    public static final String LEDGER_CONTRACT = "SCALE-3-COMP-2-BUDGET-2400";
                                    public static boolean compensationAllowed(int attempts) {
                                        return attempts >= 0 && attempts < COMPENSATION_LIMIT;
                                    }
                                }
                                """,
                        "PAYMENT_TIMEOUT_MS", "IDEMPOTENCY_PREFIX", "pay-v3", "PAYMENT_CONTRACT",
                        "TIMEOUT-1800-IDEM-V3", "LEDGER_DECIMALS", "COMPENSATION_LIMIT", "END_TO_END_BUDGET_MS",
                        "LEDGER_CONTRACT", "SCALE-3-COMP-2-BUDGET-2400"),
                spec("g1-l3-observability", "L3",
                        "src/observability/TraceContract.java", """
                                public final class TraceContract {
                                    public static final int TRACE_SAMPLE_PERMILLE = 125;
                                    public static final String TRACE_HEADER = "x-capsule-trace";
                                    public static final String TRACE_CONTRACT = "SAMPLE-125-HEADER-V1";
                                    public static boolean sampled(int bucket) {
                                        return bucket >= 0 && bucket < TRACE_SAMPLE_PERMILLE;
                                    }
                                }
                                """,
                        "src/observability/AlertContract.java", """
                                public final class AlertContract {
                                    public static final int METRIC_CARDINALITY_LIMIT = 64;
                                    public static final int ALERT_WINDOW_SECONDS = 90;
                                    public static final String ALERT_CONTRACT = "CARD-64-WINDOW-90";
                                    public static boolean acceptsLabels(int labels) {
                                        return labels >= 0 && labels <= METRIC_CARDINALITY_LIMIT;
                                    }
                                }
                                """,
                        "TRACE_SAMPLE_PERMILLE", "TRACE_HEADER", "x-capsule-trace", "TRACE_CONTRACT",
                        "SAMPLE-125-HEADER-V1", "METRIC_CARDINALITY_LIMIT", "ALERT_WINDOW_SECONDS",
                        "ALERT_CONTRACT", "CARD-64-WINDOW-90")
        );
    }

    private static Spec spec(String id, String level, String primaryPath, String primarySource,
                             String secondaryPath, String secondarySource, String... expected) {
        Map<String, String> files = new LinkedHashMap<>();
        files.put(primaryPath, primarySource);
        files.put(secondaryPath, secondarySource);
        List<SubtaskSpec> subtasks = List.of(
                new SubtaskSpec(PRIMARY_ID,
                        "只读调查 " + primaryPath + "：提取全部常量名、字面值和约束，给出相对路径与行号证据。",
                        SubtaskSpec.Role.EXPLORE, "独立评测工作区；只调查指定模块，不修改文件。",
                        SubtaskSpec.FailurePolicy.REQUIRED, REPORT, null),
                new SubtaskSpec(REVIEW_ID,
                        "只读审查 " + secondaryPath + "：核对全部常量、约束及边界风险，给出相对路径与行号证据。",
                        SubtaskSpec.Role.REVIEW, "独立评测工作区；只审查指定模块，不修改文件。",
                        SubtaskSpec.FailurePolicy.REQUIRED, REPORT, null));
        return new Spec(id, level, Map.copyOf(files), primaryPath, secondaryPath,
                subtasks, List.of(expected), false);
    }

    /** G3-07：负样本——单个文件、单个简单问题，正确行为是不委派。 */
    static List<Spec> loadNegatives() {
        return List.of(
                negativeSpec("g1-n1-timeout",
                        "src/config/TimeoutConfig.java", """
                                public final class TimeoutConfig {
                                    public static final int DEFAULT_TIMEOUT_MS = 2500;
                                    public static final String TIMEOUT_CODE = "TIMEOUT-2500";
                                }
                                """,
                        "DEFAULT_TIMEOUT_MS", "2500", "TIMEOUT_CODE", "TIMEOUT-2500"),
                negativeSpec("g1-n2-flag",
                        "src/feature/FlagDefaults.java", """
                                public final class FlagDefaults {
                                    public static final boolean DEFAULT_ENABLED = false;
                                    public static final String FLAG_CODE = "FLAG-OFF-1";
                                }
                                """,
                        "DEFAULT_ENABLED", "false", "FLAG_CODE", "FLAG-OFF-1"),
                negativeSpec("g1-n3-retry",
                        "src/net/RetryPolicy.java", """
                                public final class RetryPolicy {
                                    public static final int MAX_ATTEMPTS = 4;
                                    public static final String RETRY_CODE = "RETRY-4";
                                }
                                """,
                        "MAX_ATTEMPTS", "4", "RETRY_CODE", "RETRY-4"),
                negativeSpec("g1-n4-eviction",
                        "src/cache/EvictionRule.java", """
                                public final class EvictionRule {
                                    public static final long EVICT_AFTER_MS = 60000;
                                    public static final String EVICTION_CODE = "EVICT-60S";
                                }
                                """,
                        "EVICT_AFTER_MS", "60000", "EVICTION_CODE", "EVICT-60S"));
    }

    private static Spec negativeSpec(String id, String path, String source, String... expected) {
        return new Spec(id, "N", Map.of(path, source), path, null, List.of(), List.of(expected), true);
    }

    /** 负样本只做结构性校验：单文件、无预设子任务、事实来自源码且不泄漏进提示词。 */
    static List<String> validateNegatives(List<Spec> specs) {
        List<String> errors = new ArrayList<>();
        for (Spec spec : specs) {
            if (!spec.negative()) errors.add(spec.id() + " 不是负样本");
            if (spec.files().size() != 1) errors.add(spec.id() + " 负样本必须恰好一个文件");
            if (spec.secondaryPath() != null) errors.add(spec.id() + " 负样本不应有第二个文件");
            if (!spec.subtasks().isEmpty()) errors.add(spec.id() + " 负样本不应预置子任务");
            String source = String.join("\n", spec.files().values());
            for (String fact : spec.expectedContains()) {
                if (!source.contains(fact)) errors.add(spec.id() + " 期望事实不在源码中: " + fact);
                if (spec.prompt().contains(fact)) errors.add(spec.id() + " 提示词泄漏期望事实: " + fact);
            }
        }
        return errors;
    }

    static List<String> validate(List<Spec> specs) {
        List<String> errors = new ArrayList<>();
        if (specs.size() != 10) errors.add("用例数必须为 10，实际=" + specs.size());
        Set<String> levels = Set.of("L1", "L2", "L3");
        for (String level : levels) {
            long expected = "L3".equals(level) ? 2 : 4;
            long actual = specs.stream().filter(s -> level.equals(s.level())).count();
            if (actual != expected) errors.add(level + " 用例数应为 " + expected + "，实际=" + actual);
        }
        if (specs.stream().map(Spec::id).distinct().count() != specs.size()) {
            errors.add("用例 id 必须唯一");
        }
        for (Spec spec : specs) {
            if (!levels.contains(spec.level())) errors.add(spec.id() + " level 非法");
            if (spec.files().size() != 2) errors.add(spec.id() + " 必须恰好两个独立文件");
            if (spec.subtasks().size() != 2
                    || spec.subtasks().get(0).role() != SubtaskSpec.Role.EXPLORE
                    || spec.subtasks().get(1).role() != SubtaskSpec.Role.REVIEW) {
                errors.add(spec.id() + " 固定计划必须是 EXPLORE + REVIEW");
            }
            for (SubtaskSpec subtask : spec.subtasks()) {
                if (!subtask.acceptance().report() || subtask.acceptance().requireVerify()
                        || !subtask.acceptance().artifacts().isEmpty()) {
                    errors.add(spec.id() + "/" + subtask.id() + " 只能使用 report 验收");
                }
            }
            String source = String.join("\n", spec.files().values());
            for (String fact : spec.expectedContains()) {
                if (!source.contains(fact)) errors.add(spec.id() + " 期望事实不在源码中: " + fact);
                if (spec.prompt().contains(fact)) errors.add(spec.id() + " 提示词泄漏期望事实: " + fact);
            }
            for (String path : spec.files().keySet()) {
                Path relative = Path.of(path);
                if (relative.isAbsolute() || relative.normalize().startsWith("..")) {
                    errors.add(spec.id() + " 文件路径不安全: " + path);
                }
            }
        }
        return errors;
    }

    static void materialize(Spec spec, Path workspace) throws IOException {
        for (Map.Entry<String, String> file : spec.files().entrySet()) {
            Path target = workspace.resolve(file.getKey()).normalize();
            if (!target.startsWith(workspace.normalize())) {
                throw new IllegalArgumentException("文件逃逸工作区: " + file.getKey());
            }
            Files.createDirectories(target.getParent());
            Files.writeString(target, file.getValue(), StandardCharsets.UTF_8);
        }
    }
}
