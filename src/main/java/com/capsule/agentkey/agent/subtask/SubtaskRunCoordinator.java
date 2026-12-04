package com.capsule.agentkey.agent.subtask;

import com.capsule.agentkey.agent.run.PlanEvidenceService;
import com.capsule.agentkey.agent.run.PlanStep;
import com.capsule.agentkey.agent.run.RunBudget;
import com.capsule.agentkey.agent.run.RunCheckpoint;
import com.capsule.agentkey.agent.run.RunContext;
import com.capsule.agentkey.entity.AgentRun;
import com.capsule.agentkey.entity.AgentRun.RunState;
import com.capsule.agentkey.service.AgentPolicy;
import com.capsule.agentkey.service.AgentRunService;
import com.capsule.agentkey.service.ReActAgentService;
import com.capsule.agentkey.tool.WorkspaceContext;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import lombok.extern.slf4j.Slf4j;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Future;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 子智能体协调器（R7c / P8-03 / SA-03）。
 *
 * <p>连续的 Explore / Review 只读子任务以有界 fan-out / join 执行，默认最多 2 路；
 * Implement 与其前后批次保持串行。父 Agent 等当前只读批全部终态后，仍按 spec
 * 声明顺序汇总结果与推进断点。REQUIRED 失败不取消已并入当前批的其他只读任务，
 * 但会阻止后续批次启动；OPTIONAL 失败始终隔离。
 *
 * <p>隔离边界：
 * <ul>
 *   <li>每个子任务一个独立 child Run（{@code parent_run_id + delegation_id} 唯一）；</li>
 *   <li>子 Run 的 plan / checkpoint / state / usage / event 都写 child runId；</li>
 *   <li>父 Run 只通过 {@link SubtaskUpdate} 看到子任务状态；</li>
 *   <li>父子共享取消标记、{@link RunBudget} 与根 deadline，子 Run 不能重置父预算。</li>
 * </ul>
 */
@Slf4j
public final class SubtaskRunCoordinator {

    /** 子 Run 的实际执行入口；由 ReActAgentService 提供，测试可替换为脚本化 runner。 */
    @FunctionalInterface
    public interface Runner {
        Execution run(Request request);
    }

    /** 一次子任务执行的输入。 */
    public record Request(String apiKey,
                          AgentPolicy policy,
                          SubtaskSpec spec,
                          Long parentRunId,
                          Long childRunId,
                          Long userId,
                          Long projectId,
                          Long sessionId,
                          String workspacePath,
                          AtomicBoolean cancelRequested,
                          ReActAgentService.StreamCallback parentCallback,
                          SubtaskStreamCallback childCallback,
                          String modelBaseUrl,
                          RunBudget budget,
                          RunCheckpoint resumeFrom,
                          /** G2-01：child 轮次硬上限；<=0 表示沿用推理档位 */
                          int maxToolRounds,
                          /** G2-01：child token 硬上限；<=0 表示不额外限制 */
                          long maxTokens,
                          /** G2-02：第几次尝试；首跑为 1 */
                          int attempt) {
    }

    /** 子任务执行结果：RunContext 用于父侧再次核对证据，error 表示执行异常。 */
    public record Execution(RunContext runContext, String summary, Throwable error) {
    }

    /** 每个子任务终结后保存父委派断点的回调。 */
    @FunctionalInterface
    public interface ProgressSink {
        void onProgress(List<SubtaskResult> results, int nextIndex);
    }

    private static final int MAX_DELEGATION_ID_LENGTH = 80;
    /**
     * 子任务结果回灌父上下文时的最大字符数。
     * G1 实测 child summary 通常 800-1500 字符（常量列表+值+行号+约束分析），
     * 600 会截断关键事实导致父 agent 编造答案；2000 覆盖绝大多数调查结果且不会撑爆上下文。
     */
    private static final int RESULT_SUMMARY_MAX_CHARS = 2000;
    /** G3-01：只读 child 答案末尾的结构化事实块标记 */
    static final String FACTS_MARKER = "FACTS:";
    /** G3-01：事实行格式 {@code <name> = <value> @ line <N> @ <path>}，坏行跳过 */
    private static final Pattern FACT_LINE =
            Pattern.compile("^(- )?(.+?) = (.+) @ line (\\d+) @ (\\S+)$");
    private static final int MAX_READ_ONLY_PARALLELISM = 2;

    private final AgentRunService runService;
    private final PlanEvidenceService evidenceService;
    private final Runner runner;
    private final int maxSubtasks;
    private final int readOnlyParallelism;
    /** G2-01：只读 child（EXPLORE/REVIEW）轮次硬上限；<=0 表示沿用推理档位 */
    private final int childMaxRoundsReadonly;
    /** G2-01：可写 child（IMPLEMENT）轮次硬上限；<=0 表示沿用推理档位 */
    private final int childMaxRoundsImplement;
    /** G2-01：child Run token 硬上限；<=0 表示不额外限制 */
    private final long childMaxTokens;
    /** G2-02：只读 child 中断后的最大重试次数；夹在 0..2 */
    private final int readOnlyStallRetry;
    private final ObjectMapper mapper = new ObjectMapper();

    public SubtaskRunCoordinator(AgentRunService runService,
                                 PlanEvidenceService evidenceService,
                                 Runner runner,
                                 int maxSubtasks,
                                 int readOnlyParallelism) {
        this(runService, evidenceService, runner, maxSubtasks, readOnlyParallelism,
                0, 0L, 0, 0);
    }

    /** G2-01：带 child 轮次/token 硬上限的装配；兼容旧测试的 7 参构造器（implement 默认同 readonly） */
    public SubtaskRunCoordinator(AgentRunService runService,
                                 PlanEvidenceService evidenceService,
                                 Runner runner,
                                 int maxSubtasks,
                                 int readOnlyParallelism,
                                 int childMaxRounds,
                                 long childMaxTokens) {
        this(runService, evidenceService, runner, maxSubtasks, readOnlyParallelism,
                childMaxRounds, childMaxTokens, 0, childMaxRounds);
    }

    /** G2-01 + G2-02：带 child 硬上限与只读中断重试次数的装配（implement 默认同 readonly） */
    public SubtaskRunCoordinator(AgentRunService runService,
                                 PlanEvidenceService evidenceService,
                                 Runner runner,
                                 int maxSubtasks,
                                 int readOnlyParallelism,
                                 int childMaxRounds,
                                 long childMaxTokens,
                                 int readOnlyStallRetry) {
        this(runService, evidenceService, runner, maxSubtasks, readOnlyParallelism,
                childMaxRounds, childMaxTokens, readOnlyStallRetry, childMaxRounds);
    }

    /** G2-01 + G2-02：完整装配，按角色区分轮次上限 */
    public SubtaskRunCoordinator(AgentRunService runService,
                                 PlanEvidenceService evidenceService,
                                 Runner runner,
                                 int maxSubtasks,
                                 int readOnlyParallelism,
                                 int childMaxRoundsReadonly,
                                 long childMaxTokens,
                                 int readOnlyStallRetry,
                                 int childMaxRoundsImplement) {
        this.runService = runService;
        this.evidenceService = evidenceService == null
                ? PlanEvidenceService.withoutWorkspace() : evidenceService;
        this.runner = runner;
        this.maxSubtasks = Math.max(1, maxSubtasks);
        this.readOnlyParallelism = Math.max(1,
                Math.min(MAX_READ_ONLY_PARALLELISM, readOnlyParallelism));
        this.childMaxRoundsReadonly = Math.max(0, childMaxRoundsReadonly);
        this.childMaxRoundsImplement = Math.max(0, childMaxRoundsImplement);
        this.childMaxTokens = Math.max(0, childMaxTokens);
        this.readOnlyStallRetry = Math.max(0, Math.min(2, readOnlyStallRetry));
    }

    /**
     * 执行一次委派：连续只读段有界并行，其余任务保持串行。
     *
     * @param priorResults 续跑时已经完成的子任务结果（按声明顺序前缀）
     * @param startIndex   从第几个子任务继续（0 表示全新委派）
     * @return 与 specs 前缀一致的结果列表；失败时长度可能小于 specs
     */
    public List<SubtaskResult> delegate(String apiKey, AgentPolicy policy, Long parentRunId,
                                        Long userId, Long projectId, Long sessionId,
                                        String workspacePath, String delegationId,
                                        List<SubtaskSpec> specs, List<SubtaskResult> priorResults,
                                        int startIndex, AtomicBoolean cancelRequested,
                                        ReActAgentService.StreamCallback parentCallback,
                                        RunBudget budget, ProgressSink progressSink) {
        List<SubtaskResult> results = new ArrayList<>();
        if (priorResults != null) {
            int keep = Math.min(Math.max(0, startIndex), priorResults.size());
            results.addAll(priorResults.subList(0, keep));
        }
        if (specs == null || specs.isEmpty()) {
            return results;
        }
        int baseSize = results.size();
        int from = Math.min(Math.max(0, startIndex), specs.size());
        if (specs.size() > maxSubtasks) {
            if (budget != null) {
                budget.markDelegationRejected("POLICY");
            }
            results.add(new SubtaskResult(specs.get(0).id(), null, SubtaskResult.FAILED,
                    "TOO_MANY_SUBTASKS", "单次委派最多 " + maxSubtasks + " 个子任务"));
            return results;
        }
        // G2-01：委派专项配额耗尽时不再启动任何 child，直接回退单 Agent；
        // 父模型会从 tool 结果看到原因，自己完成剩余工作。
        if (from < specs.size() && budget != null && !budget.delegationAllowed()) {
            budget.markDelegationRejected("BUDGET");
            for (int k = from; k < specs.size(); k++) {
                SubtaskSpec spec = specs.get(k);
                results.add(new SubtaskResult(spec.id(), null, SubtaskResult.FAILED,
                        "DELEGATION_BUDGET_EXCEEDED", "委派预算已用尽，回退单 Agent 处理"));
                notifyStatus(parentCallback, parentRunId, null, spec, "SKIPPED",
                        "委派预算已用尽，回退单 Agent 处理", 0L, 0L);
                notifyProgress(progressSink, results, k + 1);
            }
            log.info("委派被拒绝: reason=BUDGET, parentRunId={}, specs={}", parentRunId, specs.size());
            return results;
        }
        if (budget != null) {
            budget.beginDelegation();
        }
        // 工作线程没有父 ThreadLocal；路由配置必须在父线程显式快照后随 Request 传递。
        WorkspaceContext parentContext = WorkspaceContext.get();
        String modelBaseUrl = parentContext == null
                ? null : parentContext.runContext().modelBaseUrl();
        int i = from;
        while (i < specs.size()) {
            SubtaskSpec spec = specs.get(i);
            if (cancelRequested != null && cancelRequested.get()) {
                results.add(new SubtaskResult(spec.id(), null, SubtaskResult.CANCELLED,
                        "PARENT_CANCELLED", "父 Run 已取消，未启动该子任务"));
                notifyStatus(parentCallback, parentRunId, null, spec, "CANCELLED",
                        "父 Run 已取消，未启动该子任务", 0L, 0L);
                notifyProgress(progressSink, results, i + 1);
                break;
            }
            if (budget != null && budget.timeExceeded()) {
                results.add(new SubtaskResult(spec.id(), null, SubtaskResult.FAILED,
                        "TIME_BUDGET_EXCEEDED", "父子共享时间预算已耗尽，未启动该子任务"));
                notifyStatus(parentCallback, parentRunId, null, spec, "SKIPPED",
                        "父子共享时间预算已耗尽，未启动该子任务", 0L, 0L);
                notifyProgress(progressSink, results, i + 1);
                break;
            }

            int end = i + 1;
            if (readOnlyParallelism > 1 && spec.role().isReadOnly()) {
                while (end < specs.size() && specs.get(end).role().isReadOnly()) {
                    end++;
                }
            }
            if (end - i >= 2) {
                List<SubtaskSpec> batchSpecs = specs.subList(i, end);
                List<SubtaskResult> batch = executeReadOnlyBatch(apiKey, policy, parentRunId,
                        userId, projectId, sessionId, workspacePath, delegationId, batchSpecs,
                        cancelRequested, parentCallback, modelBaseUrl, budget);
                boolean requiredFailed = false;
                for (int j = 0; j < batch.size(); j++) {
                    SubtaskResult result = batch.get(j);
                    results.add(result);
                    notifyProgress(progressSink, results, i + j + 1);
                    if (!result.accepted() && batchSpecs.get(j).failurePolicy()
                            == SubtaskSpec.FailurePolicy.REQUIRED) {
                        requiredFailed = true;
                    }
                }
                i = end;
                if (requiredFailed) {
                    log.info("必需只读子任务失败：同批已全部收口，停止后续委派批次 [parentRunId={}]",
                            parentRunId);
                    break;
                }
                continue;
            }

            SubtaskResult result = executeOne(apiKey, policy, parentRunId, userId, projectId,
                    sessionId, workspacePath, delegationId, spec, cancelRequested,
                    parentCallback, modelBaseUrl, budget);
            results.add(result);
            notifyProgress(progressSink, results, i + 1);
            i++;
            // SA-01：OPTIONAL 子任务失败只记录、不阻断后续；REQUIRED 失败即停。
            if (!result.accepted()
                    && spec.failurePolicy() == SubtaskSpec.FailurePolicy.REQUIRED) {
                break;
            }
        }
        // G2-01：委派结束输出成本切片；父 Run 的总账仍由共享 RunBudget 持有
        // G3-01：同时输出 FACT 解析效果，用于判断结构化回灌是否真的生效
        int factsParsed = 0;
        int factsParseFailures = 0;
        Map<String, SubtaskSpec> specById = new LinkedHashMap<>();
        for (SubtaskSpec spec : specs) {
            specById.put(spec.id(), spec);
        }
        for (int idx = baseSize; idx < results.size(); idx++) {
            SubtaskResult result = results.get(idx);
            factsParsed += result.facts().size();
            SubtaskSpec spec = specById.get(result.subtaskId());
            if (spec != null && spec.role().isReadOnly() && result.accepted()
                    && result.message() != null && !result.message().isBlank()
                    && !result.factsComplete()) {
                factsParseFailures++;
            }
        }
        if (budget != null && "DELEGATED".equals(budget.delegationAdmission())) {
            log.info("委派成本切片: delegationAdmission={}, delegationChildTokens={}, "
                            + "delegationElapsedMs={}, sharedUsedTokens={}, "
                            + "factsParsed={}, factsParseFailures={}",
                    budget.delegationAdmission(), budget.delegationUsedTokens(),
                    budget.delegationElapsedMillis(), budget.usedTokens(),
                    factsParsed, factsParseFailures);
        }
        return results;
    }

    /** 当前连续只读批 fan-out / join；结果数组始终与 batchSpecs 同序。 */
    private List<SubtaskResult> executeReadOnlyBatch(String apiKey, AgentPolicy policy,
                                                      Long parentRunId, Long userId, Long projectId,
                                                      Long sessionId, String workspacePath,
                                                      String delegationId, List<SubtaskSpec> batchSpecs,
                                                      AtomicBoolean cancelRequested,
                                                      ReActAgentService.StreamCallback parentCallback,
                                                      String modelBaseUrl, RunBudget budget) {
        int size = batchSpecs.size();
        AtomicInteger threadSeq = new AtomicInteger();
        ExecutorService executor = new ThreadPoolExecutor(readOnlyParallelism, readOnlyParallelism,
                0L, TimeUnit.MILLISECONDS, new ArrayBlockingQueue<>(size), runnable -> {
            Thread thread = new Thread(runnable,
                    "subtask-readonly-" + parentRunId + "-" + threadSeq.incrementAndGet());
            thread.setDaemon(true);
            return thread;
        });
        List<Future<SubtaskResult>> futures = new ArrayList<>(size);
        boolean interrupted = false;
        log.info("SA-03 只读子任务批并发执行: {} 个任务，并发上限 {}", size, readOnlyParallelism);
        try {
            for (SubtaskSpec spec : batchSpecs) {
                futures.add(executor.submit(() -> executeOne(apiKey, policy, parentRunId,
                        userId, projectId, sessionId, workspacePath, delegationId, spec,
                        cancelRequested, parentCallback, modelBaseUrl, budget)));
            }
            List<SubtaskResult> batch = new ArrayList<>(size);
            for (int i = 0; i < size; i++) {
                Future<SubtaskResult> future = futures.get(i);
                while (true) {
                    try {
                        batch.add(future.get());
                        break;
                    } catch (InterruptedException e) {
                        // join 期间被中断也要先等本批 child 全部终态，最后恢复中断标记。
                        interrupted = true;
                    } catch (ExecutionException e) {
                        Throwable cause = e.getCause();
                        String detail = cause == null ? e.getMessage() : cause.getMessage();
                        String message = "子任务执行异常：" + (detail == null ? "未知错误" : detail);
                        SubtaskSpec spec = batchSpecs.get(i);
                        notifyStatus(parentCallback, parentRunId, null, spec, "FAILED", message,
                                System.currentTimeMillis(), System.currentTimeMillis());
                        batch.add(new SubtaskResult(spec.id(), null, SubtaskResult.FAILED,
                                "SUBTASK_EXECUTION_FAILED", message));
                        break;
                    }
                }
            }
            return batch;
        } finally {
            executor.shutdown();
            if (interrupted) {
                Thread.currentThread().interrupt();
            }
        }
    }

    private SubtaskResult executeOne(String apiKey, AgentPolicy policy, Long parentRunId,
                                     Long userId, Long projectId, Long sessionId,
                                     String workspacePath, String delegationId, SubtaskSpec spec,
                                     AtomicBoolean cancelRequested,
                                     ReActAgentService.StreamCallback parentCallback,
                                     String modelBaseUrl, RunBudget budget) {
        long startedAt = System.currentTimeMillis();
        // 排队任务取得执行槽位后先检查共享信号，取消/超时不得再创建 child Run。
        if (cancelRequested != null && cancelRequested.get()) {
            String message = "父 Run 已取消，未启动该子任务";
            notifyStatus(parentCallback, parentRunId, null, spec, "CANCELLED", message,
                    startedAt, System.currentTimeMillis());
            return new SubtaskResult(spec.id(), null, SubtaskResult.CANCELLED,
                    "PARENT_CANCELLED", message);
        }
        if (budget != null && budget.timeExceeded()) {
            String message = "父子共享时间预算已耗尽，未启动该子任务";
            notifyStatus(parentCallback, parentRunId, null, spec, "SKIPPED", message,
                    startedAt, System.currentTimeMillis());
            return new SubtaskResult(spec.id(), null, SubtaskResult.FAILED,
                    "TIME_BUDGET_EXCEEDED", message);
        }
        if (isPermissionEscalation(policy, spec)) {
            if (budget != null) {
                budget.markDelegationRejected("POLICY");
            }
            String message = "子任务角色 " + spec.role() + " 需要写权限，但父任务权限为 "
                    + policy.permission().label() + "，子任务不能提权";
            notifyStatus(parentCallback, parentRunId, null, spec, "FAILED", message,
                    startedAt, System.currentTimeMillis());
            return new SubtaskResult(spec.id(), null, SubtaskResult.FAILED,
                    "SUBTASK_PERMISSION_ESCALATION", message);
        }
        AgentPolicy childPolicy = childPolicy(policy, spec);
        AgentRun child;
        String childDelegationId = childDelegationId(delegationId, spec.id());
        try {
            child = runService.createSubtask(parentRunId, userId, sessionId, projectId,
                    childDelegationId, requestJson(spec)).run();
        } catch (Exception e) {
            log.warn("创建子 Run 失败 [parentRunId={}, subtask={}]: {}",
                    parentRunId, spec.id(), e.getMessage());
            return new SubtaskResult(spec.id(), null, SubtaskResult.FAILED,
                    "SUBTASK_CREATE_FAILED", "创建子任务失败：" + e.getMessage());
        }
        Long childRunId = child.getId();

        RunCheckpoint resumeFrom = null;
        try {
            switch (child.getState()) {
                case SUCCEEDED -> {
                    return reusedSuccess(child, spec);
                }
                case CANCELLED -> {
                    return new SubtaskResult(spec.id(), childRunId, SubtaskResult.CANCELLED,
                            "PREVIOUSLY_CANCELLED", "子任务此前已取消");
                }
                case FAILED -> {
                    if (!AgentRunService.isResumable(child)) {
                        return new SubtaskResult(spec.id(), childRunId, SubtaskResult.FAILED,
                                "PREVIOUS_FAILURE", "子任务此前已失败：" + child.getErrorMessage());
                    }
                    resumeFrom = runService.loadCheckpoint(childRunId).orElse(null);
                    if (resumeFrom == null
                            || resumeFrom.getMessages() == null
                            || resumeFrom.getMessages().isEmpty()) {
                        return new SubtaskResult(spec.id(), childRunId, SubtaskResult.FAILED,
                                "SUBTASK_NO_CHECKPOINT", "子任务缺少可续跑断点，不能猜测重放");
                    }
                    runService.resumeInterrupted(childRunId);
                }
                case QUEUED -> runService.start(childRunId);
                default -> {
                    // RUNNING / WAITING_*：正常情况下进程重启后已统一标为 FAILED，不应出现
                    runService.failIfActive(childRunId, "SUBTASK_STATE_CONFLICT",
                            "子任务处于不可恢复状态：" + child.getState());
                    return new SubtaskResult(spec.id(), childRunId, SubtaskResult.FAILED,
                            "SUBTASK_STATE_CONFLICT", "子任务处于不可恢复状态：" + child.getState());
                }
            }
        } catch (Exception e) {
            failQuietly(childRunId, "SUBTASK_START_FAILED", e.getMessage());
            return new SubtaskResult(spec.id(), childRunId, SubtaskResult.FAILED,
                    "SUBTASK_START_FAILED", "启动子任务失败：" + e.getMessage());
        }

        SubtaskResult cancelled = cancelIfRequested(parentCallback, parentRunId, childRunId, spec,
                cancelRequested, startedAt, budget);
        if (cancelled != null) {
            return cancelled;
        }
        if (parentCallback != null) {
            parentCallback.onSubtask(SubtaskUpdate.status(parentRunId, childRunId, spec,
                    "RUNNING", "子任务开始执行：" + spec.objective(), startedAt, 0L));
        }

        int roleDefault = spec.role().isReadOnly() ? childMaxRoundsReadonly : childMaxRoundsImplement;
        int maxRounds;
        if (spec.maxRounds() != null) {
            // per-subtask 显式覆盖，但不超过角色默认的 MAX_ROUNDS_OVERRIDE_MULTIPLIER 倍，
            // 防止父 Agent 把单个 child 的上限开到失控。
            int cap = roleDefault * SubtaskSpec.MAX_ROUNDS_OVERRIDE_MULTIPLIER;
            maxRounds = Math.min(spec.maxRounds(), cap);
        } else {
            maxRounds = roleDefault;
        }
        int maxAttempts = maxAttempts(spec);
        for (int attempt = 1; attempt <= maxAttempts; attempt++) {
            SubtaskStreamCallback childCallback = new SubtaskStreamCallback(
                    parentRunId, childRunId, spec.id(), spec, startedAt, attempt,
                    runService, parentCallback);
            Execution execution;
            try {
                execution = runner.run(new Request(apiKey, childPolicy, spec, parentRunId, childRunId,
                        userId, projectId, sessionId, workspacePath, cancelRequested,
                        parentCallback, childCallback, modelBaseUrl, budget, resumeFrom,
                        maxRounds, childMaxTokens, attempt));
            } catch (Exception e) {
                log.warn("子任务执行异常 [childRunId={}]: {}", childRunId, e.getMessage(), e);
                // 统一并入下面的错误分类：脚本化 runner 直接抛异常与 ReAct 入口
                // 返回 Execution.error 两种形态走同一套终态/重试判定。
                execution = new Execution(null, "", e);
            }

        cancelled = cancelIfRequested(parentCallback, parentRunId, childRunId, spec,
                cancelRequested, startedAt, budget);
        if (cancelled != null) {
            return cancelled;
        }
        if (execution != null && execution.error() != null) {
            Throwable error = execution.error();
            boolean partialOutput = childCallback.summary() != null
                    && !childCallback.summary().isBlank();
            SubtaskFailureClassifier.Kind kind =
                    SubtaskFailureClassifier.classify(error, partialOutput);
            boolean stall = kind == SubtaskFailureClassifier.Kind.PROVIDER_STALL_AFTER_PARTIAL;
            // G2-02：只读 child 在已输出部分内容后中断，最多重试 maxAttempts-1 次；
            // 写 child、无部分输出、预算耗尽、取消都不走这里。
            if (stall && attempt < maxAttempts
                    && !(budget != null && budget.timeExceeded())) {
                String stallMessage = "只读子任务在已输出部分内容后中断：" + messageOf(error);
                failQuietly(childRunId, SubtaskFailureClassifier.CODE_PROVIDER_STALL_AFTER_PARTIAL,
                        stallMessage);
                if (runService.prepareStallRetry(childRunId)) {
                    resumeFrom = runService.loadCheckpoint(childRunId).orElse(null);
                    log.info("只读子任务中断重试: parentRunId={}, subtask={}, nextAttempt={}",
                            parentRunId, spec.id(), attempt + 1);
                    notifyStatus(parentCallback, parentRunId, childRunId, spec, "RETRYING",
                            "子任务中断后重试（第 " + (attempt + 1) + " 次）", startedAt, 0L);
                    continue;
                }
                log.info("只读子任务中断但缺少可复用断点，不重试 [childRunId={}]", childRunId);
            }
            String reason;
            String message;
            if (stall) {
                reason = SubtaskFailureClassifier.CODE_PROVIDER_STALL_AFTER_PARTIAL;
                message = "子任务在已输出部分内容后中断（未重试）：" + messageOf(error);
            } else if (kind == SubtaskFailureClassifier.Kind.CHILD_BUDGET_EXCEEDED) {
                reason = "CHILD_TOKEN_BUDGET_EXCEEDED";
                message = "子任务超出 token 上限（agent.subtasks.child-max-tokens），已停止";
            } else {
                reason = "SUBTASK_EXECUTION_FAILED";
                message = "子任务执行异常：" + messageOf(error);
            }
            failQuietly(childRunId, reason, message);
            recordChildUsage(parentRunId, childRunId, budget);
            notifyStatus(parentCallback, parentRunId, childRunId, spec, "FAILED", message,
                    startedAt, System.currentTimeMillis());
            return new SubtaskResult(spec.id(), childRunId, SubtaskResult.FAILED, reason, message);
        }

        // FR-4：child 正常返回但完成判定已超限时，优先透传可读原因，
        // 不再统一退化为 SUBTASK_EVIDENCE_MISSING。
        SubtaskResult capFailure = childLimitFailure(parentCallback, parentRunId, childRunId,
                spec, childCallback, startedAt);
        if (capFailure != null) {
            recordChildUsage(parentRunId, childRunId, budget);
            return capFailure;
        }

        List<PlanEvidenceService.Issue> issues = checkEvidence(execution, spec);
        if (!issues.isEmpty()) {
            String detail = describeIssues(issues);
            failQuietly(childRunId, "SUBTASK_EVIDENCE_MISSING", detail);
            recordChildUsage(parentRunId, childRunId, budget);
            notifyStatus(parentCallback, parentRunId, childRunId, spec, "FAILED",
                    "子任务验收未通过：" + detail, startedAt, System.currentTimeMillis());
            return new SubtaskResult(spec.id(), childRunId, SubtaskResult.FAILED,
                    "SUBTASK_EVIDENCE_MISSING", "子任务验收未通过：" + detail);
        }

        // SA-01：report 类验收 = 子 Run 正常完成 + 非空报告摘要。只读调查类子任务
        // （Explore / Review）不落文件、不要求构建通过，因此不走 artifact/verify 核对；
        // 但必须产出非空摘要，否则视为未完成调查报告。
        if (spec.acceptance() != null && spec.acceptance().report()) {
            String reportSummary = execution == null ? "" : execution.summary();
            if (reportSummary == null || reportSummary.isBlank()) {
                failQuietly(childRunId, "SUBTASK_REPORT_EMPTY", "report 验收要求非空报告摘要");
                recordChildUsage(parentRunId, childRunId, budget);
                notifyStatus(parentCallback, parentRunId, childRunId, spec, "FAILED",
                        "子任务验收未通过：report 验收要求非空报告摘要，但子 Run 未产出摘要",
                        startedAt, System.currentTimeMillis());
                return new SubtaskResult(spec.id(), childRunId, SubtaskResult.FAILED,
                        "SUBTASK_REPORT_EMPTY",
                        "子任务验收未通过：report 验收要求非空报告摘要，但子 Run 未产出摘要");
            }
        }

        String summary = execution == null ? "" : execution.summary();
        List<Fact> facts = parseFacts(summary);
        // 结果落盘前再检查一次，取消不得被迟到的成功终态覆盖。
        cancelled = cancelIfRequested(parentCallback, parentRunId, childRunId, spec,
                cancelRequested, startedAt, budget);
        if (cancelled != null) {
            return cancelled;
        }
        try {
            runService.succeedIfActive(childRunId, resultJson(spec, summary, facts));
        } catch (Exception e) {
            log.warn("标记子 Run 成功失败 [childRunId={}]: {}", childRunId, e.getMessage());
            failQuietly(childRunId, "SUBTASK_PERSISTENCE_FAILED", e.getMessage());
            recordChildUsage(parentRunId, childRunId, budget);
            notifyStatus(parentCallback, parentRunId, childRunId, spec, "FAILED",
                    "子任务结果保存失败：" + e.getMessage(), startedAt, System.currentTimeMillis());
            return new SubtaskResult(spec.id(), childRunId, SubtaskResult.FAILED,
                    "SUBTASK_PERSISTENCE_FAILED", "子任务结果保存失败：" + e.getMessage());
        }
        recordChildUsage(parentRunId, childRunId, budget);
        notifyStatus(parentCallback, parentRunId, childRunId, spec, "SUCCEEDED",
                "子任务验收通过", startedAt, System.currentTimeMillis());
        return new SubtaskResult(spec.id(), childRunId, SubtaskResult.SUCCEEDED,
                "ACCEPTED", summary == null || summary.isBlank() ? "子任务验收通过" : summary, facts);
        }
        return new SubtaskResult(spec.id(), childRunId, SubtaskResult.FAILED,
                "SUBTASK_EXECUTION_FAILED", "子任务重试次数已用尽");
    }

    /** G2-02：只有只读 child 允许在部分输出后中断重试一次；写 child 一律 1 次 */
    private int maxAttempts(SubtaskSpec spec) {
        if (!spec.role().isReadOnly() || readOnlyStallRetry <= 0) {
            return 1;
        }
        return 1 + readOnlyStallRetry;
    }

    /**
     * FR-4：child 正常返回但完成判定为超限时，返回带可读原因的结果；
     * 其他 INCOMPLETE（如 MAX_TOOL_ROUNDS）保持原有证据核对路径。
     */
    private SubtaskResult childLimitFailure(ReActAgentService.StreamCallback parentCallback,
                                            Long parentRunId, Long childRunId, SubtaskSpec spec,
                                            SubtaskStreamCallback childCallback, long startedAt) {
        ReActAgentService.Completion completion = childCallback == null
                ? null : childCallback.completion();
        if (completion == null
                || completion.status() != ReActAgentService.CompletionStatus.INCOMPLETE) {
            return null;
        }
        String reason = completion.reason();
        if (!"CHILD_MAX_TOOL_ROUNDS".equals(reason)
                && !"CHILD_TOKEN_BUDGET_EXCEEDED".equals(reason)) {
            return null;
        }
        String message = completion.message() == null || completion.message().isBlank()
                ? "子任务达到配置上限：" + reason : completion.message();
        failQuietly(childRunId, reason, message);
        notifyStatus(parentCallback, parentRunId, childRunId, spec, "FAILED", message,
                startedAt, System.currentTimeMillis());
        return new SubtaskResult(spec.id(), childRunId, SubtaskResult.FAILED, reason, message);
    }

    private static String messageOf(Throwable error) {
        if (error == null) {
            return "未知错误";
        }
        String message = error.getMessage();
        return message == null || message.isBlank() ? error.getClass().getSimpleName() : message;
    }


    private SubtaskResult reusedSuccess(AgentRun child, SubtaskSpec spec) {
        try {
            var json = child.getResultJson() == null ? null : mapper.readTree(child.getResultJson());
            if (json != null
                    && spec.id().equals(json.path("subtaskId").asText())
                    && SubtaskResult.SUCCEEDED.equals(json.path("status").asText())
                    && json.has("summary")) {
                String summary = json.path("summary").asText("");
                return new SubtaskResult(spec.id(), child.getId(), SubtaskResult.SUCCEEDED,
                        "REUSED", summary.isBlank() ? "子任务此前已验收通过" : summary,
                        factsFromJson(json));
            }
        } catch (Exception e) {
            log.warn("读取成功子 Run 结果失败 [childRunId={}]: {}", child.getId(), e.getMessage());
        }
        return new SubtaskResult(spec.id(), child.getId(), SubtaskResult.FAILED,
                "SUBTASK_RESULT_MISSING", "成功子 Run 缺少可恢复的结果，不能重复执行已完成的副作用");
    }

    /** G3-01：续跑复用已落盘结果时恢复结构化事实，避免父 Agent 只能看到摘要 */
    private static List<Fact> factsFromJson(JsonNode json) {
        JsonNode facts = json.path("facts");
        if (!facts.isArray()) {
            return List.of();
        }
        List<Fact> parsed = new ArrayList<>(facts.size());
        for (JsonNode node : facts) {
            String name = node.path("name").asText("");
            String value = node.path("value").asText("");
            if (name.isBlank() || value.isBlank()) {
                continue;
            }
            parsed.add(new Fact(name, value, node.path("line").asInt(),
                    node.path("path").asText("")));
        }
        return parsed;
    }

    private List<PlanEvidenceService.Issue> checkEvidence(Execution execution, SubtaskSpec spec) {
        if (execution == null || execution.runContext() == null) {
            return List.of(new PlanEvidenceService.Issue(spec.id(),
                    PlanEvidenceService.ISSUE_MISSING, "子任务未产生可核对的执行上下文"));
        }
        PlanStep completed = new PlanStep(spec.objective(), "completed", spec.id(), spec.acceptance());
        return evidenceService.checkCompleted(execution.runContext(), List.of(completed));
    }

    private SubtaskResult cancelIfRequested(ReActAgentService.StreamCallback parentCallback,
                                            Long parentRunId, Long childRunId, SubtaskSpec spec,
                                            AtomicBoolean cancelRequested, long startedAt,
                                            RunBudget budget) {
        if (cancelRequested == null || !cancelRequested.get()) {
            return null;
        }
        cancelQuietly(childRunId, "parent cancelled");
        recordChildUsage(parentRunId, childRunId, budget);
        String message = "父 Run 已取消，子任务中止";
        notifyStatus(parentCallback, parentRunId, childRunId, spec, "CANCELLED", message,
                startedAt, System.currentTimeMillis());
        return new SubtaskResult(spec.id(), childRunId, SubtaskResult.CANCELLED,
                "PARENT_CANCELLED", message);
    }

    private void notifyStatus(ReActAgentService.StreamCallback parentCallback, Long parentRunId,
                              Long childRunId, SubtaskSpec spec, String status, String message,
                              long startedAt, long finishedAt) {
        if (parentCallback != null) {
            parentCallback.onSubtask(SubtaskUpdate.status(parentRunId, childRunId, spec, status,
                    message, startedAt, finishedAt));
        }
    }

    private void notifyProgress(ProgressSink sink, List<SubtaskResult> results, int nextIndex) {
        if (sink == null) {
            return;
        }
        try {
            sink.onProgress(List.copyOf(results), nextIndex);
        } catch (Exception e) {
            log.debug("保存子任务进度失败: {}", e.getMessage());
        }
    }

    private void failQuietly(Long runId, String code, String message) {
        try {
            runService.failIfActive(runId, code, message);
        } catch (Exception e) {
            log.warn("标记子 Run 失败失败 [runId={}]: {}", runId, e.getMessage());
        }
    }

    /**
     * 子 Run 到达终态后把它的用量汇总进父 Run，并把本次汇总值累加到委派切片；
     * 复用的已完成子 Run 不再重复累计。
     */
    private synchronized void recordChildUsage(Long parentRunId, Long childRunId, RunBudget budget) {
        try {
            long tokens = runService.addSubtaskUsageToParent(parentRunId, childRunId);
            if (budget != null) {
                budget.addDelegationTokens(tokens);
            }
        } catch (Exception e) {
            log.warn("汇总子 Run 用量失败 [parentRunId={}, childRunId={}]: {}",
                    parentRunId, childRunId, e.getMessage());
        }
    }

    private void cancelQuietly(Long runId, String reason) {
        try {
            runService.cancelIfActive(runId, reason);
        } catch (Exception e) {
            log.warn("取消子 Run 失败 [runId={}]: {}", runId, e.getMessage());
        }
    }

    /**
     * SA-01：按角色派生 child policy。Explore/Review 降为只读；Implement 继承父权限。
     * 调用方须先用 {@link #isPermissionEscalation} 排除提权。
     */
    private static AgentPolicy childPolicy(AgentPolicy parent, SubtaskSpec spec) {
        if (spec.role().isReadOnly()) {
            return new AgentPolicy(parent.model(), parent.reasoning(),
                    AgentPolicy.Permission.READ_ONLY, parent.reasoningEffort());
        }
        return parent;
    }

    /** SA-01：Implement 角色要求写权限；父任务为只读时构成提权，必须拒绝。 */
    private static boolean isPermissionEscalation(AgentPolicy parent, SubtaskSpec spec) {
        return spec.role() == SubtaskSpec.Role.IMPLEMENT && !parent.permission().canWrite();
    }

    private String requestJson(SubtaskSpec spec) {
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("subtaskId", spec.id());
        payload.put("role", spec.role().name());
        payload.put("failurePolicy", spec.failurePolicy().name());
        payload.put("objective", spec.objective());
        payload.put("acceptance", spec.acceptance());
        try {
            return mapper.writeValueAsString(payload);
        } catch (Exception e) {
            return "{\"subtaskId\":\"" + spec.id() + "\"}";
        }
    }

    private String resultJson(SubtaskSpec spec, String summary, List<Fact> facts) {
        List<Fact> safeFacts = facts == null ? List.of() : facts;
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("subtaskId", spec.id());
        payload.put("status", SubtaskResult.SUCCEEDED);
        // G3-01：facts 是唯一事实源，父 Agent 只允许逐字引用；summary 保留分析性叙述。
        payload.put("facts", safeFacts);
        payload.put("factsComplete", !safeFacts.isEmpty());
        // FACTS 块已结构化进 facts，从摘要中移除，避免父子出现两份互相矛盾的副本。
        payload.put("summary", truncate(stripFactsBlock(summary)));
        try {
            return mapper.writeValueAsString(payload);
        } catch (Exception e) {
            return null;
        }
    }

    /**
     * G3-01：从最后一个 {@code FACTS:} 标记开始截取到文末并逐行解析事实。
     *
     * <p>确定性解析，不引入第二次模型调用：坏行跳过不抛异常，{@code - NONE} 视为无事实。
     * 解析不到时返回空列表，回灌行为退化为自然语言摘要（向后兼容）。
     */
    static List<Fact> parseFacts(String summary) {
        if (summary == null || summary.isBlank()) {
            return List.of();
        }
        int marker = summary.lastIndexOf(FACTS_MARKER);
        if (marker < 0) {
            return List.of();
        }
        List<Fact> facts = new ArrayList<>();
        String tail = summary.substring(marker + FACTS_MARKER.length());
        for (String rawLine : tail.split("\\R")) {
            String line = rawLine.trim();
            if (line.isEmpty() || "- NONE".equals(line) || "NONE".equals(line)) {
                continue;
            }
            Matcher matcher = FACT_LINE.matcher(line);
            if (!matcher.matches()) {
                continue;
            }
            try {
                facts.add(new Fact(matcher.group(2).trim(), matcher.group(3).trim(),
                        Integer.parseInt(matcher.group(4)), matcher.group(5)));
            } catch (NumberFormatException ignored) {
                // 行号超出 int 范围属于坏行，跳过即可
            }
        }
        return facts;
    }

    /** G3-01：移除 FACTS 块（含标记行），facts 字段承担该部分信息 */
    static String stripFactsBlock(String summary) {
        if (summary == null) {
            return null;
        }
        int marker = summary.lastIndexOf(FACTS_MARKER);
        if (marker < 0) {
            return summary;
        }
        return summary.substring(0, marker).stripTrailing();
    }

    private static String describeIssues(List<PlanEvidenceService.Issue> issues) {
        StringBuilder sb = new StringBuilder();
        int limit = Math.min(2, issues.size());
        for (int i = 0; i < limit; i++) {
            if (i > 0) {
                sb.append("；");
            }
            sb.append(issues.get(i).message());
        }
        if (issues.size() > limit) {
            sb.append("；另有 ").append(issues.size() - limit).append(" 条证据问题");
        }
        return sb.toString();
    }

    private static String truncate(String text) {
        if (text == null || text.length() <= RESULT_SUMMARY_MAX_CHARS) {
            return text;
        }
        return text.substring(0, RESULT_SUMMARY_MAX_CHARS) + "…";
    }

    static String childDelegationId(String delegationId, String subtaskId) {
        String value = (delegationId == null ? "delegation" : delegationId) + ":" + subtaskId;
        if (value.length() > MAX_DELEGATION_ID_LENGTH) {
            value = value.substring(0, MAX_DELEGATION_ID_LENGTH);
        }
        return value;
    }
}
