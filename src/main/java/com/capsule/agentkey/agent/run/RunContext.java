package com.capsule.agentkey.agent.run;

import com.capsule.agentkey.diagnostics.DiagnosticsResult;
import com.capsule.agentkey.service.AgentPolicy;
import com.capsule.agentkey.verify.VerifyResult;
import lombok.extern.slf4j.Slf4j;

import java.nio.file.Paths;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;

/**
 * 一次 Run 的权威状态（R1 建立，R2 扩充）。
 *
 * <p>重构前，plan、scope、诊断、验证、工具统计、runId、取消标记分散在
 * {@code WorkspaceContext} 的 ThreadLocal 里，跨 turn、断线重放、线程切换后无法还原；
 * P7-04c 的「回滚后计划丢失」正是这个原因。现在这些状态统一收敛到 RunContext：
 *
 * <ul>
 *   <li>工具线程通过 {@code WorkspaceContext} 读写同一份 RunContext（薄视图，不再存状态）；</li>
 *   <li>计划更新通过 {@link #updatePlan(List)} 写入，并同步触发持久化回调，
 *       落 {@code agent_run.plan_json} + {@code PLAN_UPDATED} 事件；</li>
 *   <li>持久化失败只降级为日志，不能让一次计划更新中断 ReAct 主循环。</li>
 * </ul>
 *
 * <p>线程安全：计划用 {@link AtomicReference} 保存不可变快照；planChanged 用
 * {@link AtomicBoolean} 保证 drain 语义；工具统计用并发 Map，供并行只读工具的子线程累计。
 */
@Slf4j
public final class RunContext {

    private volatile Long runId;
    private final Long userId;
    private final Long projectId;
    private volatile Long sessionId;
    private volatile String turnId;
    private final AtomicBoolean cancelled;

    /** 计划持久化回调；无 runId 或测试场景为 null，此时只保留内存快照 */
    private final Consumer<List<PlanStep>> planPersister;

    private final AtomicReference<List<PlanStep>> plan;
    private final AtomicBoolean planChanged = new AtomicBoolean(false);

    /** D1: 用户消息声明的文件范围约束；空列表 = 不限制 */
    private volatile List<String> scope = List.of();

    /**
     * 任务规格预置的交付契约：归一化相对路径 → 该文件必须包含的文本片段。
     *
     * <p>与模型在 {@code update_plan} 里声明的 acceptance 不同，这一份来自任务规格本身，
     * 模型只能推进、不能改写。覆盖到的文件由工具把模型自拟的断言替换成规格文本，
     * 从根上避免「自写不可满足断言 → 契约冻结 → 整轮未完成」。
     * 没有任务规格来源时为空，行为与旧版完全一致。
     */
    private volatile Map<String, List<String>> taskContract = Map.of();

    /** P5-05：最近一批变更文件的诊断结果 */
    private volatile DiagnosticsResult diagnostics;
    /** P5-05：最近一批诊断指纹，用于识别连续相同诊断 */
    private volatile String diagnosticsFingerprint = "";
    /** P5-05：诊断对应的文件版本（mtime:size） */
    private volatile String diagnosticsFileVersion = "";
    /** P5-06：最近一次项目验证结果 */
    private volatile VerifyResult verify;

    /**
     * 多厂商路由：本轮模型调用的目标 base-url（OpenAI 兼容地址）。
     * 为 null 时沿用全局 {@code agent.spring-ai.base-url}；子 Run 从父上下文继承，避免落到别的厂商。
     */
    private volatile String modelBaseUrl;

    /** child Run 的工具权限上限；root 不设置，仍允许运行中按会话调整权限 */
    private volatile AgentPolicy.Permission permissionCeiling;

    /** G2-01：child Run 的轮次硬上限；<=0 表示不额外限制（沿用推理档位） */
    private volatile int maxToolRounds;
    /** G2-01：child Run 的 token 硬上限；<=0 表示不额外限制 */
    private volatile long maxTokens;

    /** G2-02：child Run 的单次模型空闲超时（秒）；<=0 表示沿用全局配置 */
    private volatile int idleTimeoutSeconds;

    /**
     * R7c：文件变更版本与验证覆盖版本。
     *
     * <p>此前它们是 {@code AgentOrchestrator} 的局部变量，工具层看不到；
     * 契约步骤在「同一工具批里先写文件、再 update_plan」时可能误用旧验证结果。
     * 现在权威值收敛到 RunContext：每次 drain 到文件变更立即递增变更版本，
     * 验证完成后把已验证版本追平，供计划证据与最终收口共同读取。
     */
    private final java.util.concurrent.atomic.AtomicLong changeEpoch =
            new java.util.concurrent.atomic.AtomicLong(0);
    private final java.util.concurrent.atomic.AtomicLong verifiedEpoch =
            new java.util.concurrent.atomic.AtomicLong(-1);
    /**
     * 模型在最新文件变更之后通过 run_command 成功执行构建/测试命令的版本与时间戳。
     * 用于打破 update_plan(requireVerify) 与收口后置 VerifyService 之间的死锁：
     * 模型已经自己编译/测试成功时，计划证据应认可该命令验证覆盖了最新变更；
     * 收口时的后置 VerifyService 仍照常执行兜底。
     */
    private final java.util.concurrent.atomic.AtomicLong commandVerifiedEpoch =
            new java.util.concurrent.atomic.AtomicLong(-1);
    private final java.util.concurrent.atomic.AtomicLong commandVerifiedAt =
            new java.util.concurrent.atomic.AtomicLong(0);

    /** 可识别的构建/测试命令：成功退出码 0 才算有效验证证据 */
    private static final java.util.regex.Pattern BUILD_OR_TEST_COMMAND =
            java.util.regex.Pattern.compile(
                    "(?i)(?:^|[;&|]\\s*)(?:\\./)?(?:"
                            + "(?:mvn|mvnw)(?:\\.cmd|\\.bat)?\\s+(?:[^;&|]*?\\s)?"
                            + "(?:compile|test-compile|test|package|verify|install|integration-test|surefire:test)\\b"
                            + "|(?:gradle|gradlew)(?:\\.bat|\\.cmd)?\\s+(?:[^;&|]*?\\s)?"
                            + "(?:build|test|check|assemble|compileJava|compileTestJava)\\b"
                            + "|(?:npm|pnpm|yarn|bun)\\s+(?:run\\s+)?(?:build|test|typecheck|type-check|compile|check|lint)\\b"
                            + "|npx\\s+(?:tsc|vitest|jest)\\b"
                            + "|tsc\\b"
                            + "|pytest\\b"
                            + "|python3?\\s+-m\\s+pytest\\b"
                            + "|go\\s+(?:test|build|vet)\\b"
                            + "|cargo\\s+(?:check|test|build|clippy)\\b"
                            + "|(?:vitest|jest)\\b"
                            + ")");

    /**
     * P5-08：本轮会话级工具统计（tool → [calls, success, fail]）。
     * 并行只读工具在子线程 dispatch 时仍累计到同一份统计。
     */
    private final Map<String, int[]> toolStats = new ConcurrentHashMap<>();

    /**
     * 曾经进入过 in_progress/completed 的契约步骤 id。
     *
     * <p>「声明期修正窗口」只对从未开始过的步骤开放；只看计划快照会被
     * 「in_progress → 退回 pending」绕过，所以把「开始过」记成不可回退的事实。
     * 计划 JSON 只存快照，续跑时用快照里非 pending 的步骤重新播种；崩溃前
     * 恰好退回 pending 的步骤会重新获得一次修正机会，属于可接受的边界。
     */
    private final java.util.Set<String> startedPlanStepIds = ConcurrentHashMap.newKeySet();

    private RunContext(Long runId, Long userId, Long projectId, Long sessionId, String turnId,
                       AtomicBoolean cancelled, List<PlanStep> initialPlan,
                       Consumer<List<PlanStep>> planPersister) {
        this.runId = runId;
        this.userId = userId;
        this.projectId = projectId;
        this.sessionId = sessionId;
        this.turnId = turnId;
        this.cancelled = cancelled;
        this.planPersister = planPersister;
        this.plan = new AtomicReference<>(
                initialPlan == null ? List.of() : List.copyOf(initialPlan));
        for (PlanStep step : this.plan.get()) {
            if (step.id() != null && !"pending".equals(step.status())) {
                startedPlanStepIds.add(step.id());
            }
        }
    }

    /** 标记契约步骤已经开始（进入 in_progress 或 completed），此后契约不再可修正 */
    public void markPlanStepStarted(String stepId) {
        if (stepId != null) {
            startedPlanStepIds.add(stepId);
        }
    }

    /** 该契约步骤是否曾经开始过 */
    public boolean hasPlanStepStarted(String stepId) {
        return stepId != null && startedPlanStepIds.contains(stepId);
    }

    /**
     * 创建一次 Run 的上下文。
     *
     * @param initialPlan 已持久化的计划快照（续跑/重放时恢复）；新 Run 传空
     * @param planPersister 计划变更后的落库回调，可为 null
     */
    public static RunContext create(Long runId, Long userId, Long projectId, Long sessionId,
                                    String turnId, AtomicBoolean cancelled,
                                    List<PlanStep> initialPlan,
                                    Consumer<List<PlanStep>> planPersister) {
        return new RunContext(runId, userId, projectId, sessionId, turnId, cancelled,
                initialPlan, planPersister);
    }

    public Long runId() { return runId; }
    public void setRunId(Long runId) { this.runId = runId; }
    public Long userId() { return userId; }
    public Long projectId() { return projectId; }
    public Long sessionId() { return sessionId; }
    public void setSessionId(Long sessionId) { this.sessionId = sessionId; }
    public String turnId() { return turnId; }
    public void setTurnId(String turnId) { this.turnId = turnId; }
    public AtomicBoolean cancelled() { return cancelled; }

    /** 当前计划快照；从未提交过时返回空列表 */
    public List<PlanStep> plan() {
        return plan.get();
    }

    public boolean hasPlan() {
        return !plan.get().isEmpty();
    }

    /**
     * 更新计划快照并标记「待推送」，随后触发持久化。
     * 回调异常在这里吞掉并记日志：计划落库失败不应影响工具调用结果。
     */
    public void updatePlan(List<PlanStep> steps) {
        List<PlanStep> snapshot = steps == null ? List.of() : List.copyOf(steps);
        plan.set(snapshot);
        planChanged.set(true);
        if (planPersister == null) {
            return;
        }
        try {
            planPersister.accept(snapshot);
        } catch (Exception e) {
            log.warn("计划持久化失败（内存快照已更新，不中断主循环）: {}", e.getMessage());
        }
    }

    /** 有无未推送的计划变化；返回 true 时同时清空标记 */
    public boolean drainPlanChanged() {
        return planChanged.getAndSet(false);
    }

    /** D1: 当前 scope 列表（文件范围约束），空列表 = 不限制 */
    public List<String> scope() { return scope; }

    /** D1: 设置 scope 列表；空/null = 不限制 */
    public void setScope(List<String> scope) {
        this.scope = scope == null ? List.of() : List.copyOf(scope);
    }

    /** 任务规格预置的交付契约；空 Map = 没有预置契约（旧行为） */
    public Map<String, List<String>> taskContract() { return taskContract; }

    public boolean hasTaskContract() { return !taskContract.isEmpty(); }

    /** 写入任务规格契约；路径在这里统一归一化，与工具侧比对口径保持一致 */
    public void setTaskContract(Map<String, List<String>> contract) {
        if (contract == null || contract.isEmpty()) {
            this.taskContract = Map.of();
            return;
        }
        Map<String, List<String>> normalized = new LinkedHashMap<>();
        for (Map.Entry<String, List<String>> entry : contract.entrySet()) {
            String path = normalizeContractPath(entry.getKey());
            List<String> expected = entry.getValue() == null ? List.of()
                    : entry.getValue().stream().filter(t -> t != null && !t.isBlank()).toList();
            if (path.isEmpty() || expected.isEmpty()) {
                continue;
            }
            normalized.put(path, List.copyOf(expected));
        }
        this.taskContract = Map.copyOf(normalized);
    }

    /** 任务契约与工具断言共用的路径归一化：去空白、消掉 ./ 与 ../、统一正斜杠 */
    public static String normalizeContractPath(String path) {
        String raw = path == null ? "" : path.trim();
        try {
            return Paths.get(raw).normalize().toString().replace('\\', '/');
        } catch (Exception e) {
            return raw.replace('\\', '/');
        }
    }

    public DiagnosticsResult diagnostics() { return diagnostics; }
    public void setDiagnostics(DiagnosticsResult diagnostics) { this.diagnostics = diagnostics; }

    public String diagnosticsFingerprint() { return diagnosticsFingerprint; }
    public void setDiagnosticsFingerprint(String fingerprint) {
        this.diagnosticsFingerprint = fingerprint == null ? "" : fingerprint;
    }

    public String diagnosticsFileVersion() { return diagnosticsFileVersion; }
    public void setDiagnosticsFileVersion(String version) {
        this.diagnosticsFileVersion = version == null ? "" : version;
    }

    public VerifyResult verify() { return verify; }
    public void setVerify(VerifyResult verify) { this.verify = verify; }

    /** 本轮模型调用的目标 base-url；null 表示用全局默认（单测/旧调用方） */
    public String modelBaseUrl() { return modelBaseUrl; }
    public void setModelBaseUrl(String modelBaseUrl) { this.modelBaseUrl = modelBaseUrl; }

    public AgentPolicy.Permission permissionCeiling() { return permissionCeiling; }
    public void setPermissionCeiling(AgentPolicy.Permission permissionCeiling) {
        this.permissionCeiling = permissionCeiling;
    }

    /** G2-01：child Run 轮次上限；<=0 表示未设置 */
    public int maxToolRounds() { return maxToolRounds; }
    public void setMaxToolRounds(int maxToolRounds) {
        this.maxToolRounds = Math.max(0, maxToolRounds);
    }

    /** G2-01：child Run token 上限；<=0 表示未设置 */
    public long maxTokens() { return maxTokens; }
    public void setMaxTokens(long maxTokens) {
        this.maxTokens = Math.max(0, maxTokens);
    }

    /** G2-02：child Run 空闲超时（秒）；<=0 表示沿用全局配置 */
    public int idleTimeoutSeconds() { return idleTimeoutSeconds; }
    public void setIdleTimeoutSeconds(int idleTimeoutSeconds) {
        this.idleTimeoutSeconds = Math.max(0, idleTimeoutSeconds);
    }

    /** 已发生的文件变更版本；从未变更时为 0 */
    public long changeEpoch() { return changeEpoch.get(); }

    /** 最近一次验证覆盖到的变更版本；从未验证时为 -1 */
    public long verifiedEpoch() { return verifiedEpoch.get(); }

    /** 有文件落地后立即递增变更版本，避免同一工具批里沿用旧验证 */
    public long bumpChangeEpoch() { return changeEpoch.incrementAndGet(); }

    /** 验证完成（无论通过/失败/不可用）后把已验证版本追平当前变更版本 */
    public void markVerified() { verifiedEpoch.set(changeEpoch.get()); }

    /** 续跑时从断点回写两个版本，保证不重复验证已覆盖的批次 */
    public void restoreEpochs(long change, long verified) {
        changeEpoch.set(Math.max(0, change));
        verifiedEpoch.set(verified);
        commandVerifiedEpoch.set(-1);
        commandVerifiedAt.set(0);
    }

    /** 最近一次有效命令验证覆盖到的变更版本；从未记录时为 -1 */
    public long commandVerifiedEpoch() { return commandVerifiedEpoch.get(); }

    /** 最近一次有效命令验证的时间戳（毫秒）；从未记录时为 0 */
    public long commandVerifiedAt() { return commandVerifiedAt.get(); }

    /** 记录模型在最新文件变更后成功执行构建/测试命令，覆盖到当前变更版本 */
    public void markCommandVerified(long atMillis) {
        commandVerifiedEpoch.set(changeEpoch.get());
        commandVerifiedAt.set(Math.max(0L, atMillis));
    }

    /** 有效命令验证是否覆盖最新一次文件变更 */
    public boolean commandVerifyCoversLatestChange() {
        return commandVerifiedEpoch.get() >= 0
                && commandVerifiedEpoch.get() >= changeEpoch.get();
    }

    /** 判断命令是否属于构建/测试验证类命令（mvn/gradle/npm/pytest/go/cargo/tsc 等） */
    public static boolean isBuildOrTestCommand(String command) {
        return command != null && !command.isBlank()
                && BUILD_OR_TEST_COMMAND.matcher(command).find();
    }

    /**
     * requireVerify 契约的判定条件：已通过的验证或有效命令验证必须覆盖最新一次文件变更。
     * 命令验证只认可模型在最新文件变更之后成功执行（退出码 0）的构建/测试命令。
     */
    public boolean verifyCoversLatestChange() {
        return (verifiedEpoch.get() >= 0 && verifiedEpoch.get() >= changeEpoch.get())
                || commandVerifyCoversLatestChange();
    }

    /** P5-08：会话级工具统计，并行只读工具共享同一份 */
    public Map<String, int[]> toolStats() { return toolStats; }
}
