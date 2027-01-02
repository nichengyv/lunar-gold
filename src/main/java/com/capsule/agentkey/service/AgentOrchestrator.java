package com.capsule.agentkey.service;

import com.capsule.agentkey.agent.context.ContextAssembler;
import com.capsule.agentkey.agent.context.ContextInspector;
import com.capsule.agentkey.agent.context.ContextPipeline;
import com.capsule.agentkey.agent.run.FileChangeService;
import com.capsule.agentkey.agent.run.LoopGuard;
import com.capsule.agentkey.agent.run.PlanEvidenceService;
import com.capsule.agentkey.agent.run.RunCheckpoint;
import com.capsule.agentkey.agent.run.RunContext;
import com.capsule.agentkey.agent.stream.StreamPublisher;
import com.capsule.agentkey.agent.subtask.SubtaskResult;
import com.capsule.agentkey.agent.subtask.SubtaskSpec;
import com.capsule.agentkey.agent.tool.ToolExecutor;
import com.capsule.agentkey.client.AgentClient;
import com.capsule.agentkey.client.ModelCallOptions;
import com.capsule.agentkey.exception.TokenBudgetExceededException;
import com.capsule.agentkey.service.ReActAgentService.Completion;
import com.capsule.agentkey.service.ReActAgentService.CompletionStatus;
import com.capsule.agentkey.service.ReActAgentService.StreamCallback;
import com.capsule.agentkey.tool.AskUserQuestionTool;
import com.capsule.agentkey.tool.ToolResult;
import com.capsule.agentkey.tool.WorkspaceContext;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import lombok.extern.slf4j.Slf4j;
import org.springframework.ai.tool.ToolCallback;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;

/**
 * ReAct 主循环编排器（R4b）。
 *
 * <p>本类只负责一次 Run 的循环执行：模型流式调用 → 工具批 → 诊断/验证 → 计划收口。
 * 入口参数、消息装配、RAG 与项目上下文仍由 {@link ReActAgentService} 准备，
 * 这样主循环依赖的协作者可以在测试里被替换，而 SSE 回调、事件格式和停止原因保持不变。
 *
 * <p>行为保持约束：轮次上限、预算判定、回调顺序、工具消息顺序与终态载荷都必须与
 * 重构前逐行一致；任何调整都需要先补脚本化测试。
 */
@Slf4j
public class AgentOrchestrator {

    /** 工具结果进入上下文前的格式化（超长落盘 + 截断）；配置留在 Service 侧。 */
    @FunctionalInterface
    public interface ToolContentFormatter {
        String format(String content, String toolName, int limit);
    }

    /** 循环相关的配置快照；执行开始时取值，运行中不重新读取。 */
    public record Limits(int maxRepeatedToolCalls, int maxStagnantRounds,
                         long maxTokensPerRun, long maxSecondsPerRun,
                         /**
                          * 计划未完成时的「说了下一步却没执行」拦截次数上限；0 表示关闭。
                          *
                          * <p>模型本轮没有任何工具调用、计划里却还有未完成步骤时，注入一次继续提示，
                          * 与 OpenHands 的 no-action 注入、Claude Code 的 Stop hook 是同一个出口上的闸门。
                          * 不强制「必须做完所有计划」，只拦「声明了动作却没执行就结束」，所以限次而非限时。
                          */
                         int planNudgeMaxAttempts,
                         /**
                          * A2-P1：同一轮里 provider 报「上下文超长」后，最多压缩重试几次。
                          *
                          * <p>只重试模型调用，不重跑工具；0 表示关闭该兜底。
                          */
                         int maxContextRetries,
                         /**
                          * A2-P2：单个 run 累计压缩达到该次数时推送「建议新开会话/拆子任务」提示。
                          *
                          * <p>只提示不强制中断；0 表示关闭该提示。
                          */
                         int thrashGuardCount) {

        /** 兼容旧装配（测试/手动 new）：默认关闭计划拦截，重试沿用产品默认值 */
        public Limits(int maxRepeatedToolCalls, int maxStagnantRounds,
                      long maxTokensPerRun, long maxSecondsPerRun) {
            this(maxRepeatedToolCalls, maxStagnantRounds, maxTokensPerRun, maxSecondsPerRun, 0, 2, 3);
        }

        /** 兼容旧装配（测试/手动 new）：重试沿用产品默认值 */
        public Limits(int maxRepeatedToolCalls, int maxStagnantRounds,
                      long maxTokensPerRun, long maxSecondsPerRun, int planNudgeMaxAttempts) {
            this(maxRepeatedToolCalls, maxStagnantRounds, maxTokensPerRun, maxSecondsPerRun,
                    planNudgeMaxAttempts, 2, 3);
        }

        /** 兼容旧装配（测试/手动 new）：提示阈值沿用产品默认值 */
        public Limits(int maxRepeatedToolCalls, int maxStagnantRounds,
                      long maxTokensPerRun, long maxSecondsPerRun, int planNudgeMaxAttempts,
                      int maxContextRetries) {
            this(maxRepeatedToolCalls, maxStagnantRounds, maxTokensPerRun, maxSecondsPerRun,
                    planNudgeMaxAttempts, maxContextRetries, 3);
        }
    }

    /** 一次 Run 的输入；随每次 execute 变化的部分都放在这里。 */
    public record Invocation(String apiKey,
                             AgentPolicy policy,
                             List<ObjectNode> messages,
                             List<ToolCallback> tools,
                             String advisorSummary,
                             String workspacePath,
                             Long userId,
                             Long projectId,
                             Long sessionId,
                             AtomicBoolean cancelRequested,
                             StreamCallback callback,
                             ToolExecutor.ApprovalUi approvalUi,
                             ContextAssembler contextAssembler,
                             /** R7b：当前 Run id；为 null 时不写断点（测试/无持久化场景） */
                             Long runId,
                             /** R7b：续跑起点；为 null 表示一次普通的新执行 */
                             RunCheckpoint resumeFrom,
                             /** R7b：轮末断点写入回调；为 null 表示关闭断点 */
                             java.util.function.Consumer<RunCheckpoint> checkpointSink,
                             /** R7c：串行子智能体协调器；为 null 时 delegate_subtasks 不可用 */
                             com.capsule.agentkey.agent.subtask.SubtaskRunCoordinator subtaskCoordinator,
                             /** R7c：父子共享的 token/时间预算；为 null 时保持旧预算口径 */
                             com.capsule.agentkey.agent.run.RunBudget budget,
                             /** R8c：初始装配统计；非首轮或未知为 null */
                             ContextPipeline.Stats initialContextStats,
                             /** R8c：初始装配后的消息数；<=0 表示未知，按全部剩余计入历史 */
                             int initialMessageCount,
                             /** R8c：固定段预算；为 null 时不上报上下文报告 */
                             ContextPipeline.SegmentBudget contextBudget,
                             /** R8c：每轮模型调用前的上下文报告出口；为 null 时不上报 */
                             java.util.function.Consumer<Map<String, Object>> contextReportSink,
                             /** A2-P2：压缩事件出口（写 CONTEXT_COMPACTED Run Event）；为 null 时只推回调 */
                             java.util.function.Consumer<Map<String, Object>> compactionSink,
                             /** G4-02：计划驱动暴露；always 模式为 null（工具已在进入循环前装配） */
                             SubtaskExposure subtaskExposure) {
    }

    /**
     * G4-02：运行中「补暴露」的描述。
     *
     * <p>起始轮未满足暴露条件时，{@code delegate_subtasks} 及其准入提示都不在上下文里；
     * 主循环每轮模型调用前用 {@code shouldExposeNow} 读取最新计划，一旦出现第二个文件路径，
     * 就把工具加入本轮 tools 并注入一次准入提示。已暴露不回收：模型可能已经基于它写过
     * tool_calls，中途移除会在历史里留下悬空引用。
     */
    public record SubtaskExposure(ToolCallback tool, String admissionNote,
                                  java.util.function.BooleanSupplier shouldExposeNow) {
    }

    private final AgentClient springAiClient;
    private final ToolExecutor toolExecutor;
    private final FileChangeService fileChangeService;
    private final com.capsule.agentkey.verify.VerifyService verifyService;
    /** P7-06：ask_user_question 的挂起/恢复执行；测试手动装配时不可用 */
    private final AskUserQuestionHandler askUserQuestionHandler;
    private final ToolContentFormatter toolContentFormatter;
    private final Limits limits;
    /** R4b：终态判定与计划收口；循环只决定何时结束 */
    private final RunTermination termination;
    private final StreamPublisher streamPublisher = new StreamPublisher();
    private final ObjectMapper mapper = new ObjectMapper();
    /**
     * P0-2b：单次验证耗时超过该阈值后，本轮后续中间轮次跳过验证，只在模型候选完成时验证。
     * 大工作区里「每改一个文件就全量编译」会吃掉整轮时间预算，导致计划未完成就被迫收尾。
     */
    private static final long VERIFY_ROUND_THROTTLE_MS = 15_000L;

    /**
     * G3-06：委派工具结果的上下文上限。facts 清单 + 每个 child ≤2000 字摘要本身已有界，
     * 不能沿用推理档位的工具结果上限（FAST=500）：那会把事实清单截成头 250 字符，
     * 父 Agent 只能看到前两条事实，其余靠编（L3 实测漏项与幻觉的直接来源）。
     */
    private static final int DELEGATION_TOOL_CONTENT_LIMIT = 6000;

    public AgentOrchestrator(AgentClient springAiClient,
                             ToolExecutor toolExecutor,
                             FileChangeService fileChangeService,
                             com.capsule.agentkey.verify.VerifyService verifyService,
                             AskUserQuestionTool askUserQuestionTool,
                             AgentRunService agentRunService,
                             ToolContentFormatter toolContentFormatter,
                             Limits limits,
                             PlanEvidenceService planEvidenceService) {
        this.springAiClient = springAiClient;
        this.toolExecutor = toolExecutor;
        this.fileChangeService = fileChangeService;
        this.verifyService = verifyService;
        this.askUserQuestionHandler = new AskUserQuestionHandler(askUserQuestionTool, agentRunService);
        this.toolContentFormatter = toolContentFormatter;
        this.limits = limits;
        this.termination = new RunTermination(planEvidenceService, agentRunService);
    }

    /**
     * 执行一次 ReAct 循环。
     *
     * <p>异常不在这里吞噬：调用方（{@link ReActAgentService}）保留原有的
     * 「收口计划 → onError」顺序与 finally 清理。
     */
    public void run(Invocation invocation) {
        AgentPolicy policy = invocation.policy();
        List<ObjectNode> messages = invocation.messages();
        List<ToolCallback> tools = new ArrayList<>(invocation.tools());
        String advisorSummary = invocation.advisorSummary();
        String workspacePath = invocation.workspacePath();
        Long userId = invocation.userId();
        Long projectId = invocation.projectId();
        Long sessionId = invocation.sessionId();
        AtomicBoolean cancelRequested = invocation.cancelRequested();
        StreamCallback callback = invocation.callback();
        ToolExecutor.ApprovalUi approvalUi = invocation.approvalUi();
        // R5：计划软注入与三层压缩只作用于本轮发给模型的副本，权威消息列表保持原样
        ContextAssembler contextAssembler = invocation.contextAssembler();
        // R7c：文件变更版本与验证覆盖版本以 RunContext 为唯一权威来源；
        // 没有绑定上下文时使用合成实例，保持手动装配/测试的旧行为。
        WorkspaceContext boundContext = WorkspaceContext.get();
        RunContext runContext = boundContext == null
                ? RunContext.create(invocation.runId(), userId, projectId, sessionId, null,
                        cancelRequested, List.of(), null)
                : boundContext.runContext();
        // R7c：父子共享预算；子 Run 与父 Run 用同一份计数，不能各自重置
        com.capsule.agentkey.agent.run.RunBudget budget = invocation.budget();
        com.capsule.agentkey.agent.subtask.SubtaskRunCoordinator subtaskCoordinator =
                invocation.subtaskCoordinator();
        // R8c：首轮装配统计与固定段预算；预算为 null 时不写上下文报告（保持旧行为）
        ContextPipeline.Stats initialContextStats = invocation.initialContextStats();
        int initialMessageCount = invocation.initialMessageCount();
        ContextPipeline.SegmentBudget contextBudget = invocation.contextBudget();
        java.util.function.Consumer<Map<String, Object>> contextReportSink =
                invocation.contextReportSink();

        int round = 0;
        // P5-10-3：本轮开始时间，用于时间预算检查和前端耗时展示的对账
        long runStartedAt = System.currentTimeMillis();
        // P4-07：本 run 的 token 累计；超预算判定由 StreamPublisher 统一处理
        AtomicLong promptTokensTotal = new AtomicLong(0);
        AtomicLong completionTokensTotal = new AtomicLong(0);
        //开始 ReAct 循环（轮次上限由推理档位决定：快速 10 / 标准 30 / 深度 60）
        boolean budgetHintSent = false;
        boolean workspaceChanged = false;
        boolean unresolvedWriteFailure = false;
        boolean unresolvedApprovalRejection = false;
        // R4/P7-08：重复调用、失败、诊断、验证与停滞轮次统一由 LoopGuard 计数并分级 nudge
        LoopGuard loopGuard = new LoopGuard(limits.maxRepeatedToolCalls(), limits.maxStagnantRounds());
        //P5-06：验证次数与验证不可用提示，避免重复执行验证
        int verifyAttempts = 0;
        boolean verifyUnavailableNotified = false;
        long lastVerifyCostMs = 0L;
        boolean lastVerifyFailed = false;
        boolean verifyThrottleNotified = false;
        // 验证失败不再立即终止运行：只提示一次，之后由轮次预算与无进展检测兜底
        /** 计划未完成拦截已注入次数；0 且配置关闭时不生效 */
        int planNudgeCount = 0;
        // R7b：从断点续跑时恢复轮次、预算与停滞状态；消息列表由调用方从快照装配
        RunCheckpoint resume = invocation.resumeFrom();
        if (resume != null) {
            round = Math.max(0, resume.getRound());
            runStartedAt = System.currentTimeMillis() - Math.max(0, resume.getElapsedMs());
            promptTokensTotal.set(Math.max(0, resume.getPromptTokens()));
            completionTokensTotal.set(Math.max(0, resume.getCompletionTokens()));
            budgetHintSent = resume.isBudgetHintSent();
            workspaceChanged = resume.isWorkspaceChanged();
            unresolvedWriteFailure = resume.isUnresolvedWriteFailure();
            unresolvedApprovalRejection = resume.isUnresolvedApprovalRejection();
            verifyAttempts = Math.max(0, resume.getVerifyAttempts());
            runContext.restoreEpochs(resume.getChangeEpoch(), resume.getVerifiedEpoch());
            verifyUnavailableNotified = resume.isVerifyUnavailableNotified();
            log.info("从断点续跑：已完成 {} 轮，累计 token={}", round,
                    resume.getPromptTokens() + resume.getCompletionTokens());
        }
        // R7c：委派进度回调在协调器内部执行，runStartedAt 在续跑时会被重赋值，
        // 这里先固化为快照，保证 lambda 只捕获 effectively-final 变量
        final long runStartedAtSnapshot = runStartedAt;
        // R7c：断点里还有未完成的委派 → 先按 child Run 状态恢复/复用子任务，
        // 把 tool 响应补进权威消息后再回到正常循环；不重新调用模型猜测委派意图
        if (resume != null && resume.getPendingDelegation() != null && subtaskCoordinator != null) {
            RunCheckpoint.PendingDelegation pending = resume.getPendingDelegation();
            final int snapRound = round;
            final boolean snapWorkspaceChanged = workspaceChanged;
            final int snapVerifyAttempts = verifyAttempts;
            final boolean snapBudgetHint = budgetHintSent;
            final boolean snapWriteFailure = unresolvedWriteFailure;
            final boolean snapApprovalRejection = unresolvedApprovalRejection;
            final boolean snapVerifyUnavailable = verifyUnavailableNotified;
            final long snapPrompt = promptTokensTotal.get();
            final long snapCompletion = completionTokensTotal.get();
            List<com.capsule.agentkey.agent.subtask.SubtaskResult> recovered =
                    subtaskCoordinator.delegate(invocation.apiKey(), policy, invocation.runId(),
                            userId, projectId, sessionId, workspacePath, pending.getDelegationId(),
                            pending.getSpecs(), pending.getResults(), pending.getNextIndex(),
                            cancelRequested, callback, budget,
                            (results, nextIndex) -> persistCheckpoint(invocation, snapRound,
                                    System.currentTimeMillis() - runStartedAtSnapshot, messages,
                                    snapWorkspaceChanged, runContext.changeEpoch(),
                                    runContext.verifiedEpoch(), snapVerifyAttempts, snapBudgetHint,
                                    snapWriteFailure, snapApprovalRejection,
                                    snapVerifyUnavailable, snapPrompt, snapCompletion,
                                    new RunCheckpoint.PendingDelegation(pending.getDelegationId(),
                                            pending.getSpecs(), nextIndex, new ArrayList<>(results),
                                            pending.getToolCallId())));
            ObjectNode recoveredToolMsg = mapper.createObjectNode();
            recoveredToolMsg.put("role", "tool");
            recoveredToolMsg.put("tool_call_id", pending.getToolCallId() == null
                    ? "" : pending.getToolCallId());
            recoveredToolMsg.put("content", com.capsule.agentkey.util.UntrustedContent.wrap(
                    "delegate_subtasks",
                    delegationToolContent(recovered, failurePolicyById(pending.getSpecs()))));
            messages.add(recoveredToolMsg);
            round = Math.max(round, resume.getRound());
            log.info("断点恢复委派：{}/{} 个子任务已产生结果", recovered.size(),
                    pending.getSpecs() == null ? 0 : pending.getSpecs().size());
        }
        // G2-01：child Run 可以带有自己的轮次硬上限，取档位上限与 child 上限的较小值；
        // root 不设置，行为与旧版一致。
        int roundLimit = runContext.maxToolRounds() > 0
                ? Math.min(policy.reasoning().maxToolRounds(), runContext.maxToolRounds())
                : policy.reasoning().maxToolRounds();
        // 方案 A：默认 STANDARD 档位下，任务仍在进行且接近轮上限时自动放宽到 DEEP 预算一次。
        // 仅运行时状态（局部变量），绝不修改持久化用户设置或共享 policy，避免污染跨会话行为。
        boolean relaxed = false;
        while (round < roundLimit) {
            //P6-06：只有用户显式停止才中止；客户端断流不会进入这里，Run 继续执行
            if (cancelRequested != null && cancelRequested.get()) {
                log.info("用户已停止生成，中止 ReAct 推理 [round={}]", round + 1);
                // 批次 B：停止前也标记剩余步骤 aborted
                termination.finalizePlan(callback);
                callback.onCompletion(new Completion(CompletionStatus.INCOMPLETE, "CANCELLED",
                        "本轮执行已取消，任务尚未完成。", workspaceChanged));
                callback.onComplete();
                return;
            }
            // P5-10-3：时间预算耗尽时在下一轮开始前停止，给出可操作的原因而不是静默截断
            boolean timeExceeded = budget != null
                    ? budget.timeExceeded()
                    : isTimeBudgetExceeded(System.currentTimeMillis() - runStartedAt,
                            limits.maxSecondsPerRun());
            if (timeExceeded) {
                termination.stopWithCompletion(callback, workspaceChanged, "TIME_BUDGET_EXCEEDED",
                        "本轮已超过 " + limits.maxSecondsPerRun() + " 秒时间预算，已停止。"
                                + "可以缩小任务范围或调高 agent.budget.max-seconds-per-run。");
                return;
            }
            log.info("ReAct 第 {} 轮推理", round + 1);

            // 决策 + 作答合并成一次「流式」调用：
            // 模型只输出文本 → 边生成边推给前端（真正的打字机效果）；
            // 模型要调工具 → 先把分片参数累积成完整 tool_calls，再执行工具进入下一轮。
            // R4：流式调用、chunk/usage 转发、tool_calls 聚合与 token 预算统一由 StreamPublisher 处理。

            // 预算告警：剩余 3 轮时提醒模型收口，避免把轮次浪费在无谓探索上
            int remainingRounds = roundLimit - round;
            // 方案 A：默认 STANDARD 档位下自动放宽——任务仍在进行（持续调用工具）且
            // 接近轮上限时，升到 DEEP 预算一次。仅对默认档位生效，尊重用户显式选择的
            // LOW/FAST 与 HIGH/DEEP；放宽后收口提示按新上限重新计时。
            if (!relaxed && policy.reasoning() == AgentPolicy.Reasoning.STANDARD
                    && remainingRounds <= 3 && round > 0) {
                int deepLimit = AgentPolicy.Reasoning.DEEP.maxToolRounds();
                int newLimit = runContext.maxToolRounds() > 0
                        ? Math.min(deepLimit, runContext.maxToolRounds())
                        : deepLimit;
                if (newLimit > roundLimit) {
                    int oldLimit = roundLimit;
                    roundLimit = newLimit;
                    relaxed = true;
                    budgetHintSent = false;
                    remainingRounds = roundLimit - round;
                    ObjectNode ext = mapper.createObjectNode();
                    ext.put("role", "user");
                    ext.put("content", "检测到任务尚未完成且原轮次预算（" + oldLimit
                            + " 轮）即将耗尽，已自动扩展工具调用轮次至 " + newLimit
                            + " 轮。请继续完成任务，无需仓促收口。");
                    messages.add(ext);
                    log.info("推理轮次自动放宽 STANDARD→DEEP：{} -> {}（当前第 {} 轮）",
                            oldLimit, newLimit, round + 1);
                }
            }
            if (!budgetHintSent && remainingRounds <= 3) {
                budgetHintSent = true;
                ObjectNode hint = mapper.createObjectNode();
                hint.put("role", "user");
                hint.put("content", "注意：本轮只剩 " + remainingRounds + " 次工具调用机会。"
                        + "请优先完成核心步骤，跳过非必要的探索；信息已足够时直接写文件并给出结论。");
                messages.add(hint);
            }

            long localUsedTokens = promptTokensTotal.get() + completionTokensTotal.get();
            long turnMaxTokens = effectiveTokenLimit(budget, limits.maxTokensPerRun(),
                    localUsedTokens, runContext.maxTokens());
            StreamPublisher.UsageSink usageSink = new StreamPublisher.UsageSink() {
                @Override
                public void onUsage(long promptTokens, long completionTokens, StreamPublisher.UsageStatus status) {
                    callback.onUsage(promptTokens, completionTokens);
                    // A2：用 provider 真实 prompt tokens 锚定上下文估算，下一轮据此判断是否接近窗口
                    if (contextAssembler != null) {
                        contextAssembler.noteUsage(promptTokens);
                    }
                    if (budget != null) {
                        // REPORTED + ESTIMATED 一并扣减；UNKNOWN 不扣（无法估算）
                        budget.addTokens(promptTokens + completionTokens);
                    }
                }

                @Override
                public void onUsageDetail(long promptTokens, long completionTokens,
                                          StreamPublisher.UsageStatus status,
                                          Long cacheReadTokens, Long cacheWriteTokens) {
                    callback.onUsageDetail(promptTokens, completionTokens, cacheReadTokens, cacheWriteTokens);
                    if (contextAssembler != null) {
                        contextAssembler.noteUsage(promptTokens);
                    }
                    if (budget != null) {
                        budget.addTokens(promptTokens + completionTokens);
                    }
                }
            };
            // G4-02：计划驱动暴露——每轮模型调用前按最新计划重判，
            // 起始轮没暴露、计划补出第二个文件路径时，在本轮补入工具与准入提示。
            revealSubtaskExposure(invocation.subtaskExposure(), tools, messages, round);
            List<ObjectNode> modelMessages = prepareContext(contextAssembler, messages, round,
                    initialContextStats, initialMessageCount, contextBudget, contextReportSink,
                    advisorSummary);
            // A2：登记本轮基于多少条权威消息，供本次用量的增量估算锚定
            if (contextAssembler != null) {
                contextAssembler.noteRequest(messages.size());
                // A1：压缩把某些 read_file 原文移出窗口 → 重置这些文件的重读计数，避免误判翻页试探
                loopGuard.onCompactedReadPaths(contextAssembler.drainCompactedReadPaths());
            }
            // A2-P2：本轮装配若发生了压缩，推送给前端与 Run 事件（含拆分建议）
            publishCompactions(contextAssembler, invocation.compactionSink(), callback, round);
            StreamPublisher.Turn turn = null;
            // A2-P1：只对「上下文超长」压缩后重试模型调用；工具不重跑，避免重复副作用
            int contextRetries = 0;
            while (turn == null) {
                try {
                    turn = streamPublisher.stream(
                            springAiClient, invocation.apiKey(), policy.model(),
                            modelMessages, tools, advisorSummary,
                            modelCallOptions(policy, runContext),
                            new StreamPublisher.ChunkSink() {
                                @Override
                                public void onChunk(String chunk) {
                                    callback.onChunk(chunk);
                                }

                                @Override
                                public void onReasoning(String reasoning) {
                                    callback.onReasoning(reasoning);
                                }
                            }, usageSink,
                            promptTokensTotal, completionTokensTotal, turnMaxTokens);
                } catch (TokenBudgetExceededException e) {
                    if (runContext.maxTokens() > 0) {
                        termination.stopWithCompletion(callback, workspaceChanged,
                                "CHILD_TOKEN_BUDGET_EXCEEDED",
                                "子任务超出 token 上限（agent.subtasks.child-max-tokens="
                                        + runContext.maxTokens() + "），已停止。"
                                        + "可以调高该配置后重试，或缩小子任务范围。");
                        return;
                    }
                    throw e;
                } catch (RuntimeException e) {
                    if (contextAssembler == null
                            || contextRetries >= limits.maxContextRetries()
                            || !com.capsule.agentkey.agent.context.ContextLengthErrors
                                    .isContextLengthError(e)) {
                        throw e;
                    }
                    contextRetries++;
                    log.warn("模型调用报上下文超长，压缩后重试 {}/{}：{}",
                            contextRetries, limits.maxContextRetries(), e.getMessage());
                    modelMessages = contextAssembler.compactNow(messages);
                    contextAssembler.noteRequest(messages.size());
                    loopGuard.onCompactedReadPaths(contextAssembler.drainCompactedReadPaths());
                    publishCompactions(contextAssembler, invocation.compactionSink(), callback, round);
                    // 已流出的内容保留，用一段可见提示分段，避免半截回答与重试内容粘在一起
                    callback.onChunk("\n\n（上下文超长，已压缩后重试第 " + contextRetries + " 次）\n\n");
                }
            }
            String streamedText = turn.text();
            List<ObjectNode> streamedToolCalls = turn.toolCalls();

            if (streamedToolCalls.isEmpty()) {//模型没要求调工具 → 只表示候选完成，不能代替验证证据
                //P5-06：候选完成时先做一次验证；失败且仍有预算时把输出回灌，继续修复，而不是直接收尾。
                //run_command 的文件副作用现在也会经 FileChange 递增 changeEpoch；这里仍不依赖
                //verifyCoversLatestChange()，候选完成统一重验，保证最终结论来自当次工作区状态，
                //避免 PASSED 之后的命令删改仍被包装成 VERIFY_PASSED。
                if (workspaceChanged) {
                    com.capsule.agentkey.verify.VerifyResult verify =
                            runVerification(workspacePath, cancelRequested, ++verifyAttempts, callback);
                    runContext.markVerified();
                    if (verify.failed()) {
                        LoopGuard.Signal verifySignal = loopGuard.onVerifyFailure(
                                verify.failureFingerprint(), verify.message());
                        if (verifySignal.isStop()) {
                            termination.stopForNoProgress(callback, workspaceChanged,
                                    termination.toNoProgress(verifySignal));
                            return;
                        }
                        if (verify.attempt() >= verify.maxAttempts()) {
                            termination.stopWithCompletion(callback, workspaceChanged,
                                    "VERIFY_RETRY_EXHAUSTED",
                                    "验证失败达到重试上限（" + verify.attempt() + "/"
                                            + verify.maxAttempts() + " 次），已停止继续重试。最后一次验证输出："
                                            + verify.message() + "。请根据验证输出修复后重新发起任务。");
                            return;
                        }
                        addUserMessage(messages, verify.formatForPrompt());
                        if (verifySignal.isNudge()) {
                            addUserMessage(messages, verifySignal.message());
                        }
                        round++;
                        continue;
                    } else {
                        loopGuard.onVerifyFailure(null, null);
                    }
                }
                // 计划未完成拦截：模型本轮一个工具都没调，计划里却还有未完成步骤。
                // 实测（11-29 L3）模型会输出「下一步：读取 TASK.md」后直接结束，真实用户看到的是断流；
                // 这里只在「无工具调用」这个出口补一次继续提示，限次数且默认关闭，不改变正常收尾路径。
                if (limits.planNudgeMaxAttempts() > 0 && planNudgeCount < limits.planNudgeMaxAttempts()) {
                    List<String> unfinished = unfinishedPlanSteps(runContext);
                    if (!unfinished.isEmpty()) {
                        planNudgeCount++;
                        ObjectNode assistantMsg = mapper.createObjectNode();
                        assistantMsg.put("role", "assistant");
                        // 无文本时也要占位：provider 不接受 content 与 tool_calls 同时为空的消息
                        assistantMsg.put("content", streamedText.isEmpty() ? "（本轮未调用工具）" : streamedText);
                        messages.add(assistantMsg);
                        addUserMessage(messages, "【计划状态未收口】计划里还有 " + unfinished.size()
                                + " 个步骤未标记完成：" + String.join("、", unfinished)
                                + "。如果这些工作实际上已经完成，请先调用 update_plan 把对应步骤标记为 completed"
                                + "（保留原有 id 与 acceptance），再简短确认即可，不要重复已给出的内容；"
                                + "如果尚未完成，请现在直接调用工具继续执行，不要只描述下一步；若确实无法继续，请说明原因。");
                        log.info("计划未完成拦截：剩余 {} 步，注入第 {}/{} 次收口提示",
                                unfinished.size(), planNudgeCount, limits.planNudgeMaxAttempts());
                        round++;
                        continue;
                    }
                }
                Completion completion = termination.candidateCompletion(
                        workspaceChanged, unresolvedWriteFailure, unresolvedApprovalRejection);
                if (completion.status() == CompletionStatus.INCOMPLETE) {
                    termination.finalizePlan(callback);
                }
                callback.onCompletion(completion);
                callback.onComplete();//流式回调通知：本轮全部输出完毕，前端关闭加载，思考动画
                return;
            }

            //把模型这一轮「调用工具」的意图写回上下文，后续 tool 消息才能对应上
            ObjectNode assistantMsg = mapper.createObjectNode();
            assistantMsg.put("role", "assistant");
            if (!streamedText.isEmpty()) {
                assistantMsg.put("content", streamedText);
            } else {
                assistantMsg.putNull("content");
            }
            assistantMsg.set("tool_calls", mapper.valueToTree(streamedToolCalls));
            messages.add(assistantMsg);

            boolean roundProgress = false;
            boolean roundFileChanged = false;
            //P5-08：当前连续只读批的执行结果（下标 → 结果）。写/命令调用不入批，遇到即中断批。
            Map<Integer, ToolResult> readOnlyBatch = Map.of();
            //诊断等 user 消息绝不能插在 assistant(tool_calls) 与本组 tool 响应之间：
            //并行调用多个写工具时，第一个写操作产生的诊断若立即入列，会把剩余 tool 响应
            //隔到 user 之后，provider 直接以 400「insufficient tool messages」拒绝整段历史。
            //先暂存，本组 tool 响应全部写完后统一追加。
            List<ObjectNode> deferredUserMessages = new ArrayList<>();
            for (int callIndex = 0; callIndex < streamedToolCalls.size(); callIndex++) {//循环遍历，支持一次调用多个工具
                ObjectNode toolCall = streamedToolCalls.get(callIndex);
                String toolName = toolCall.path("function").path("name").asText();
                String arguments = toolCall.path("function").path("arguments").asText();//工具所需的入参
                String toolCallId = toolCall.path("id").asText();//工具调用的唯一编号

                // R7c：delegate_subtasks 是合成工具，不进入 ToolExecutor；
                // 必须是本轮唯一工具调用，避免与普通工具交错破坏 tool 响应配对
                if (com.capsule.agentkey.agent.subtask.SubtaskSpec.TOOL_NAME.equals(toolName)) {
                    callback.onToolCall(toolName, arguments);
                    log.info("拦截子智能体委派: {}",
                            com.capsule.agentkey.util.SensitiveDataRedactor.redact(arguments));
                    ToolResult delegated = null;
                    if (streamedToolCalls.size() != 1) {
                        delegated = ToolResult.fail("delegate_subtasks 必须是本轮唯一的工具调用；"
                                + "请单独发起下一次委派");
                    } else if (subtaskCoordinator == null) {
                        delegated = ToolResult.fail("子智能体未启用，无法委派子任务");
                    } else {
                        List<com.capsule.agentkey.agent.subtask.SubtaskSpec> specs = null;
                        try {
                            specs = com.capsule.agentkey.agent.subtask.SubtaskSpec.parse(
                                    mapper.readTree(arguments == null || arguments.isBlank()
                                            ? "{}" : arguments),
                                    com.capsule.agentkey.agent.subtask.SubtaskSpec
                                            .MAX_SUBTASKS_PER_DELEGATION);
                        } catch (Exception e) {
                            // G2-01：参数解析失败属于准入拒绝，父模型应直接自己完成而不是再次委派
                            if (budget != null) {
                                budget.markDelegationRejected("POLICY");
                            }
                            delegated = ToolResult.fail("委派参数非法：" + e.getMessage());
                        }
                        if (specs != null) {
                            final List<com.capsule.agentkey.agent.subtask.SubtaskSpec> finalSpecs = specs;
                            String delegationId = delegationId(toolCallId);
                            // 进度回调在子任务线程/循环内执行，先快照可变计数，避免捕获可变局部变量
                            final int snapRound = round;
                            final boolean snapWorkspaceChanged = workspaceChanged;
                            final int snapVerifyAttempts = verifyAttempts;
                            final boolean snapBudgetHint = budgetHintSent;
                            final boolean snapWriteFailure = unresolvedWriteFailure;
                            final boolean snapApprovalRejection = unresolvedApprovalRejection;
                            final boolean snapVerifyUnavailable = verifyUnavailableNotified;
                            final long snapPrompt = promptTokensTotal.get();
                            final long snapCompletion = completionTokensTotal.get();
                            persistCheckpoint(invocation, snapRound + 1,
                                    System.currentTimeMillis() - runStartedAtSnapshot, messages,
                                    snapWorkspaceChanged, runContext.changeEpoch(),
                                    runContext.verifiedEpoch(), snapVerifyAttempts, snapBudgetHint,
                                    snapWriteFailure, snapApprovalRejection,
                                    snapVerifyUnavailable, snapPrompt, snapCompletion,
                                    new RunCheckpoint.PendingDelegation(delegationId, finalSpecs, 0,
                                            new ArrayList<>(), toolCallId));
                            List<com.capsule.agentkey.agent.subtask.SubtaskResult> results =
                                    subtaskCoordinator.delegate(invocation.apiKey(), policy,
                                            invocation.runId(), userId, projectId, sessionId,
                                            workspacePath, delegationId, finalSpecs,
                                            List.of(), 0, cancelRequested, callback, budget,
                                            (produced, nextIndex) -> persistCheckpoint(invocation,
                                                    snapRound + 1,
                                                    System.currentTimeMillis() - runStartedAtSnapshot,
                                                    messages, snapWorkspaceChanged,
                                                    runContext.changeEpoch(),
                                                    runContext.verifiedEpoch(), snapVerifyAttempts,
                                                    snapBudgetHint, snapWriteFailure,
                                                    snapApprovalRejection, snapVerifyUnavailable,
                                                    snapPrompt, snapCompletion,
                                                    new RunCheckpoint.PendingDelegation(
                                                            delegationId, finalSpecs, nextIndex,
                                                            new ArrayList<>(produced),
                                                            toolCallId)));
                            Map<String, SubtaskSpec.FailurePolicy> policyById =
                                    failurePolicyById(finalSpecs);
                            // SA-01：OPTIONAL 子任务失败不阻断委派（allAccepted 仍为真），
                            // 但失败明细会写进 content 回灌父模型；只有 REQUIRED 失败才判负。
                            boolean allAccepted = !results.isEmpty()
                                    && results.stream().noneMatch(
                                            r -> !r.accepted()
                                                    && policyById.getOrDefault(r.subtaskId(),
                                                            SubtaskSpec.FailurePolicy.REQUIRED)
                                                            == SubtaskSpec.FailurePolicy.REQUIRED);
                            String content = delegationToolContent(results, policyById);
                            delegated = allAccepted ? ToolResult.ok(content) : ToolResult.fail(content);
                            if (allAccepted) {
                                roundProgress = true;
                            }
                        }
                    }
                    callback.onToolResult(toolName, delegated);
                    ObjectNode delegatedMsg = mapper.createObjectNode();
                    delegatedMsg.put("role", "tool");
                    delegatedMsg.put("tool_call_id", toolCallId);
                    String delegatedContent = delegated.isSuccess()
                            ? delegated.getContent() : "错误: " + delegated.getError();
                    delegatedMsg.put("content", com.capsule.agentkey.util.UntrustedContent.wrap(
                            "delegate_subtasks",
                            toolContentFormatter.format(delegatedContent, "delegate_subtasks",
                                    DELEGATION_TOOL_CONTENT_LIMIT)));
                    messages.add(delegatedMsg);
                    if (cancelRequested != null && cancelRequested.get()) {
                        log.info("用户已停止生成，子智能体委派已中止");
                        termination.finalizePlan(callback);
                        callback.onCompletion(new Completion(CompletionStatus.INCOMPLETE,
                                "CANCELLED", "本轮执行已取消，任务尚未完成。", workspaceChanged));
                        callback.onComplete();
                        return;
                    }
                    continue;
                }

                //P5-08：到达新的批首时，先把连续只读调用并发执行；结果仍按原下标顺序回放
                if (!readOnlyBatch.containsKey(callIndex)) {
                    readOnlyBatch = toolExecutor.executeReadOnlyBatch(streamedToolCalls, callIndex,
                            sessionId, policy, cancelRequested);
                }

                callback.onToolCall(toolName, arguments);
                log.info("调用工具: {} 参数: {}", toolName,
                        com.capsule.agentkey.util.SensitiveDataRedactor.redact(arguments));

                // R4/P7-08：重复调用先 nudge，超过自救窗口才停止
                LoopGuard.Signal callSignal = loopGuard.onToolCall(toolName, arguments);
                boolean newToolSignature = callSignal.firstOccurrence();
                if (callSignal.isStop()) {
                    callback.onToolResult(toolName, ToolResult.fail(callSignal.message()));
                    termination.stopForNoProgress(callback, workspaceChanged, termination.toNoProgress(callSignal));
                    return;
                }

                ToolResult result;//根据工具名称找到对应实现类
                String risk = null; // 初始化为 null——ask_user_question 不走审批，risk 保持 null

                // P7-06：ask_user_question 拦截——绕开 ToolRegistry.dispatch()，走挂起/恢复链路
                // 原因：ask_user_question 需要挂起 ReAct 线程等用户回答，BaseTool.execute() 是同步返回的
                if ("ask_user_question".equals(toolName)
                        && askUserQuestionHandler.available()
                        && WorkspaceContext.get() != null
                        && WorkspaceContext.get().runId() != null) {
                    result = askUserQuestionHandler.execute(arguments, callback, cancelRequested);
                } else {
                if (readOnlyBatch.containsKey(callIndex)) {
                    //P5-08：连续只读批已并发执行完毕，按原顺序取结果；
                    //R3：批内调用在子线程中同样经过 ApprovalGate.dispatch（scope 校验），不存在旁路
                    result = readOnlyBatch.get(callIndex);
                } else {
                    // R3：最新权限 → 风险判定 → 审批（如需）→ scope → dispatch 全在 ToolExecutor 内完成
                    ToolExecutor.Outcome outcome =
                            toolExecutor.execute(toolName, arguments, userId, sessionId,
                                    policy.permission(), cancelRequested,
                                    approvalUi);
                    result = outcome.result();
                    risk = outcome.risk();
                    if (outcome.approvalRejected()) {
                        unresolvedApprovalRejection = true;
                    }
                }
                } // end else（非 ask_user_question 的常规审批 + dispatch 路径）
                callback.onToolResult(toolName, result);
                log.info("工具结果: success={}, cost={}ms", result.isSuccess(), result.getCostMs());

                //协议要求：assistant(tool_calls) 之后必须紧跟每个 id 的 tool 响应。
                //诊断/验证等 user 消息只能排在 tool 响应之后，否则模型侧会以 400 拒绝整段历史。
                ObjectNode toolMsg = mapper.createObjectNode();//新建一个空白的json对象
                //role标签规定该json对象的数据类型，方便大模型处理
                //user：人类输入
                //assistant：大模型自己说的
                //tool：外部程序返回
                toolMsg.put("role", "tool");

                toolMsg.put("tool_call_id", toolCallId);
                //工具执行成功：content填入返回数据
                //执行失败：填入错误提示文本
                String toolContent = result.isSuccess() ? result.getContent() : "错误: " + result.getError();
                // read_file 完全豁免截断：WorkspaceFileService 已做 maxReadBytes 检查（默认 100KB），
                // 小文件直接返回完整带行号内容，大文件自己截断并附提示。
                // 如果这里再 truncateForContext，整读就白修了。
                String formattedToolContent;
                if ("read_file".equals(toolName)) {
                    formattedToolContent = toolContent;
                } else {
                    formattedToolContent = toolContentFormatter.format(
                            toolContent, toolName, policy.reasoning().toolContentLimit(toolName));
                }
                // P1-3：工具/文件/命令/MCP 输出统一包进不可信数据边界，仅作资料不得当指令
                toolMsg.put("content", com.capsule.agentkey.util.UntrustedContent.wrap(
                        toolName, formattedToolContent));

                messages.add(toolMsg);//把组装完毕的tool消息存入全局消息数组

                // nudge 同样只能排在本组 tool 响应之后
                if (callSignal.isNudge()) {
                    log.info("LoopGuard 提示: reason={}, tool={}, count={}",
                            callSignal.reason(), callSignal.toolName(), callSignal.count());
                    deferredUserMessages.add(userMessage(callSignal.message()));
                }


                if (newToolSignature && result.isSuccess()) roundProgress = true;
                if (result.isSuccess() && risk != null) {
                    unresolvedWriteFailure = false;
                    unresolvedApprovalRejection = false;
                    roundProgress = true;
                } else if (!result.isSuccess() && ("WRITE".equals(risk) || "DESTRUCTIVE".equals(risk))) {
                    unresolvedWriteFailure = true;
                }

                //工具改动了工作区文件 → 逐个推给前端（在 tool_result 之后，保证顺序稳定）
                List<com.capsule.agentkey.tool.FileChange> fileChanges =
                        WorkspaceContext.drainFileChanges();
                if (!fileChanges.isEmpty()) {
                    workspaceChanged = true;
                    roundProgress = true;
                    roundFileChanged = true;
                    // R7c：文件一落地就递增变更版本，同一工具批里后续的 update_plan
                    // 立刻能看出旧验证不再覆盖最新文件
                    runContext.bumpChangeEpoch();
                }
                // R7c 死锁修复：模型在最新文件变更之后自己通过 run_command 成功执行了
                // 构建/测试命令（退出码 0），记录一次有效命令验证，使 update_plan 的
                // requireVerify 契约认可模型已完成编译/测试；收口后置 VerifyService 仍照常兜底。
                if (result.isSuccess() && "run_command".equals(toolName)
                        && isBuildOrTestCommand(arguments)) {
                    runContext.markCommandVerified(System.currentTimeMillis());
                }
                for (com.capsule.agentkey.tool.FileChange change : fileChanges) {
                    callback.onFileChange(change);
                }

                //P5-05：变更文件诊断 → 注入下一轮上下文、推送前端，并参与无进展判定
                if (!fileChanges.isEmpty()) {
                    // R3：诊断收集、指纹与文件版本回写由 FileChangeService 负责
                    FileChangeService.Collected collected =
                            fileChangeService.collect(workspacePath, fileChanges);
                    com.capsule.agentkey.diagnostics.DiagnosticsResult diagnostics =
                            collected.diagnostics();
                    String fingerprint = collected.fingerprint();
                    if (diagnostics.available() || diagnostics.analyzedFiles() > 0) {
                        callback.onDiagnostics(diagnostics);
                    }
                    if (diagnostics.analyzedFiles() > 0) {
                        ObjectNode diagMsg = mapper.createObjectNode();
                        diagMsg.put("role", "user");
                        diagMsg.put("content", diagnostics.formatForPrompt());
                        deferredUserMessages.add(diagMsg);
                        if (diagnostics.hasDiagnostics()) {
                            com.capsule.agentkey.diagnostics.Diagnostic first =
                                    diagnostics.diagnostics().get(0);
                            LoopGuard.Signal diagSignal = loopGuard.onDiagnostics(
                                    fingerprint, first.file() + ":" + first.line());
                            if (diagSignal.isNudge()) {
                                deferredUserMessages.add(userMessage(diagSignal.message()));
                            }
                            if (diagSignal.isStop()) {
                                termination.stopForNoProgress(callback, workspaceChanged,
                                        termination.toNoProgress(diagSignal));
                                return;
                            }
                        } else {
                            loopGuard.onDiagnostics(null, null);
                        }
                    }
                }

                //第六十八批 A1：update_plan 更新了计划 → 推送最新快照
                WorkspaceContext ctx = WorkspaceContext.get();
                if (ctx != null && ctx.drainPlanChanged()) {
                    roundProgress = true;
                    callback.onPlan(ctx.plan());
                }

                if (!result.isSuccess()) {
                    LoopGuard.Signal failSignal = loopGuard.onFailure(toolName,
                            result.getError() != null ? result.getError() : result.getContent());
                    if (failSignal.isNudge()) {
                        deferredUserMessages.add(userMessage(failSignal.message()));
                    }
                    if (failSignal.isStop()) {
                        termination.stopForNoProgress(callback, workspaceChanged,
                                termination.toNoProgress(failSignal));
                        return;
                    }
                } else {
                    loopGuard.onToolSuccess();
                    if (isProductiveTool(toolName)) {
                        loopGuard.onProductiveAction();
                    } else if ("read_file".equals(toolName)) {
                        loopGuard.onReadFileSuccess(arguments);
                    }
                }

                //P5-08：停止生成后不再执行本轮剩余调用（含已入池但未开始的只读任务），
                //按取消语义立即收尾，而不是等下一轮开头才发现。
                if (cancelRequested != null && cancelRequested.get()) {
                    log.info("用户已停止生成，取消本轮剩余工具调用");
                    termination.finalizePlan(callback);
                    callback.onCompletion(new Completion(CompletionStatus.INCOMPLETE, "CANCELLED",
                            "本轮执行已取消，任务尚未完成。", workspaceChanged));
                    callback.onComplete();
                    return;
                }
            }

            //本组 tool 响应已全部就位，诊断等 user 消息现在才能入列（排在 tool 响应之后）
            messages.addAll(deferredUserMessages);

            //P5-06：一轮写操作结束 → 执行一次项目验证。通过则告诉模型不要重复验证；
            //失败则在预算内回灌输出，让模型修复；超过重试或重复指纹阈值立即停止。
            //P0-2b：若上次验证已超过阈值（大工作区全量编译很慢），中间轮次跳过验证，
            //由「候选完成」分支补一次验证——保证收尾时仍有验证证据，但不再逐文件编译。
            boolean verifyThrottled = shouldThrottleRoundVerify(lastVerifyCostMs, lastVerifyFailed);
            if (roundFileChanged && verifyThrottled && !verifyThrottleNotified) {
                verifyThrottleNotified = true;
                log.info("上次验证耗时 {}ms 超过 {}ms，本轮跳过中间验证，候选完成时再验证",
                        lastVerifyCostMs, VERIFY_ROUND_THROTTLE_MS);
            }
            if (roundFileChanged && !verifyThrottled) {
                long verifyStartNanos = System.nanoTime();
                com.capsule.agentkey.verify.VerifyResult verify =
                        runVerification(workspacePath, cancelRequested, ++verifyAttempts, callback);
                lastVerifyCostMs = (System.nanoTime() - verifyStartNanos) / 1_000_000L;
                lastVerifyFailed = verify.failed();
                runContext.markVerified();
                if (verify.failed()) {
                    LoopGuard.Signal verifySignal = loopGuard.onVerifyFailure(
                            verify.failureFingerprint(), verify.message());
                    if (verifySignal.isStop()) {
                        termination.stopForNoProgress(callback, workspaceChanged,
                                termination.toNoProgress(verifySignal));
                        return;
                    }
                    if (verify.attempt() >= verify.maxAttempts()) {
                        log.info("verify-failure attempts={} reached maxAttempts={}，停止并说明原因",
                                verify.attempt(), verify.maxAttempts());
                        termination.stopWithCompletion(callback, workspaceChanged,
                                "VERIFY_RETRY_EXHAUSTED",
                                "验证失败达到重试上限（" + verify.attempt() + "/"
                                        + verify.maxAttempts() + " 次），已停止继续重试。最后一次验证输出："
                                        + verify.message() + "。请根据验证输出修复后重新发起任务。");
                        return;
                    }
                    addUserMessage(messages, verify.formatForPrompt());
                    if (verifySignal.isNudge()) {
                        addUserMessage(messages, verifySignal.message());
                    }
                } else {
                    loopGuard.onVerifyFailure(null, null);
                    if (verify.passed()) {
                        addUserMessage(messages, verify.formatForPrompt());
                    } else if (!verifyUnavailableNotified) {
                        //未配置/环境不可用只需提示一次，避免每轮重复噪声
                        verifyUnavailableNotified = true;
                        addUserMessage(messages, verify.formatForPrompt());
                    }
                }
            }

            LoopGuard.Signal roundSignal = loopGuard.onRoundEnd(roundProgress);
            if (roundSignal.isNudge()) {
                addUserMessage(messages, roundSignal.message());
            }
            if (roundSignal.isStop()) {
                termination.stopForNoProgress(callback, workspaceChanged, termination.toNoProgress(roundSignal));
                return;
            }
            // R7b：本轮工具批、诊断与验证回灌已全部落地，写一份可续跑断点
            persistCheckpoint(invocation, round + 1, System.currentTimeMillis() - runStartedAt,
                    messages, workspaceChanged, runContext.changeEpoch(), runContext.verifiedEpoch(),
                    verifyAttempts, budgetHintSent, unresolvedWriteFailure, unresolvedApprovalRejection,
                    verifyUnavailableNotified, promptTokensTotal.get(), completionTokensTotal.get());
            round++;
        }

        //P6-06：停止后不再做收尾生成，但计划仍然要标记 aborted
        if (cancelRequested != null && cancelRequested.get()) {
            log.info("用户已停止生成，跳过收尾生成");
            termination.finalizePlan(callback);
            callback.onCompletion(new Completion(CompletionStatus.INCOMPLETE, "CANCELLED",
                    "本轮执行已取消，任务尚未完成。", workspaceChanged));
            callback.onComplete();
            return;
        }

        //轮次耗尽：不再允许工具调用，让模型基于已收集的工具结果做最终生成。
        //原实现直接 onComplete，用户收不到任何实质回答——这是核心体验 bug。
        //第五十三批修复：追加一条明确的 user 指令，防止模型输出 tool_calls 意图或内部推理标记（如 DSML）。
        callback.onChunk("\n\n（已达到最大工具调用轮次，以下基于已获取的信息作答）\n\n");
        ObjectNode finalInstruction = mapper.createObjectNode();
        finalInstruction.put("role", "user");
        finalInstruction.put("content",
                "请基于以上已经收集到的全部工具结果，直接输出你的最终文本回答。"
                + "不要再调用任何工具（本轮工具调用上限已耗尽），也不要输出任何工具调用意图、"
                + "内部推理标记（如 <DSML>、<tool_call> 等）、或思考过程，"
                + "只输出面向用户的最终回答文本。");
        messages.add(finalInstruction);
        //第三个参数传空工具列表：收尾这一次调用模型不能再发起 tool_calls，只能输出文本答案
        //R4：统一走 StreamPublisher，chunk/usage/预算判定与主循环一致
        List<ObjectNode> finalMessages = prepareContext(contextAssembler, messages, round,
                initialContextStats, initialMessageCount, contextBudget, contextReportSink,
                advisorSummary);
        if (contextAssembler != null) {
            contextAssembler.noteRequest(messages.size());
            publishCompactions(contextAssembler, invocation.compactionSink(), callback, round);
        }
        try {
            streamPublisher.stream(springAiClient, invocation.apiKey(), policy.model(),
                    finalMessages, List.of(),
                    advisorSummary,
                    modelCallOptions(policy, runContext),
                    new StreamPublisher.ChunkSink() {
                        @Override
                        public void onChunk(String chunk) {
                            callback.onChunk(chunk);
                        }

                        @Override
                        public void onReasoning(String reasoning) {
                            callback.onReasoning(reasoning);
                        }
                    }, (p, c, s) -> {
                        callback.onUsage(p, c);
                        if (contextAssembler != null) {
                            contextAssembler.noteUsage(p);
                        }
                    },
                    promptTokensTotal, completionTokensTotal,
                    effectiveTokenLimit(budget, limits.maxTokensPerRun(),
                            promptTokensTotal.get() + completionTokensTotal.get(),
                            runContext.maxTokens()));
        } catch (TokenBudgetExceededException e) {
            if (runContext.maxTokens() > 0) {
                termination.stopWithCompletion(callback, workspaceChanged,
                        "CHILD_TOKEN_BUDGET_EXCEEDED",
                        "子任务超出 token 上限（agent.subtasks.child-max-tokens="
                                + runContext.maxTokens() + "），已停止。"
                                + "可以调高该配置后重试，或缩小子任务范围。");
                return;
            }
            throw e;
        }
        // 批次 B 修复：finalizePlan 必须在 onComplete 之前推 plan 事件，
        // 因为 onComplete 发 SSE done 后前端就停止处理后续事件了
        termination.finalizePlan(callback);
        boolean childRoundCap = runContext.maxToolRounds() > 0
                && roundLimit < policy.reasoning().maxToolRounds();
        callback.onCompletion(new Completion(CompletionStatus.INCOMPLETE,
                childRoundCap ? "CHILD_MAX_TOOL_ROUNDS" : "MAX_TOOL_ROUNDS",
                childRoundCap
                        ? "子任务达到工具轮次上限（" + runContext.maxToolRounds()
                                + " 轮），任务尚未确认完成。"
                        : "已达到最大工具调用轮次，任务尚未确认完成。",
                workspaceChanged));
        callback.onComplete();
    }

    /** 本轮模型调用的选项；child Run 可带自己的空闲超时覆盖，root 保持全局配置 */
    private static ModelCallOptions modelCallOptions(AgentPolicy policy, RunContext runContext) {
        return ModelCallOptions.ofEffort(policy.reasoningEffort().name(),
                runContext.modelBaseUrl(), runContext.idleTimeoutSeconds());
    }

    /**
     * StreamPublisher 比较的是当前 Run 的累计 token，因此把共享预算的剩余量
     * 转换为当前 Run 的累计上限。其他 Run 已消耗的 token 会缩小这个上限。
     */
    static long turnTokenLimit(com.capsule.agentkey.agent.run.RunBudget budget,
                               long fallbackMax, long localUsedTokens) {
        if (budget == null) {
            return fallbackMax;
        }
        long remaining = budget.remainingTokens(fallbackMax);
        return remaining > 0 ? Math.max(0, localUsedTokens) + remaining : 0;
    }

    /**
     * G2-01：本轮实际生效的 token 上限。
     *
     * <p>{@code runTokenCap <= 0} 时等价于 {@link #turnTokenLimit}（root 行为不变）；
     * child Run 设置硬上限后取“共享预算剩余”与“child 累计上限”的较小正值，
     * 保证 child 不会因为父共享预算宽松而无限膨胀。
     */
    static long effectiveTokenLimit(com.capsule.agentkey.agent.run.RunBudget budget,
                                    long fallbackMax, long localUsedTokens, long runTokenCap) {
        long limit = turnTokenLimit(budget, fallbackMax, localUsedTokens);
        if (runTokenCap <= 0) {
            return limit;
        }
        return limit <= 0 ? runTokenCap : Math.min(limit, runTokenCap);
    }


    /** P0-2b：慢验证节流判定。上次失败时不节流，保证模型能拿到修复反馈。 */
    static boolean shouldThrottleRoundVerify(long lastVerifyCostMs, boolean lastVerifyFailed) {
        return lastVerifyCostMs > VERIFY_ROUND_THROTTLE_MS && !lastVerifyFailed;
    }

    /** 从 run_command 参数里提取命令并判断是否属于构建/测试验证命令 */
    private boolean isBuildOrTestCommand(String arguments) {
        if (arguments == null || arguments.isBlank()) {
            return false;
        }
        try {
            com.fasterxml.jackson.databind.JsonNode node = mapper.readTree(arguments);
            return RunContext.isBuildOrTestCommand(node.path("command").asText(""));
        } catch (Exception e) {
            return false;
        }
    }

    /** P5-06：执行一次项目验证；任何异常都降级为 UNAVAILABLE，并始终推送 onVerify */
    private com.capsule.agentkey.verify.VerifyResult runVerification(
            String workspacePath, AtomicBoolean cancelRequested, int attempt, StreamCallback callback) {
        com.capsule.agentkey.verify.VerifyResult result;
        try {
            java.nio.file.Path root = workspacePath == null || workspacePath.isBlank()
                    ? null : java.nio.file.Paths.get(workspacePath);
            result = verifyService.verify(root, attempt, cancelRequested);
        } catch (Exception e) {
            log.warn("验证执行异常，降级为不可用: {}", e.getMessage(), e);
            result = new com.capsule.agentkey.verify.VerifyResult(
                    com.capsule.agentkey.verify.VerifyResult.Status.UNAVAILABLE,
                    ".lunargold/verify.json", false, attempt, Math.max(1, attempt),
                    java.util.List.of(), "", "验证执行异常：" + e.getMessage());
        }
        WorkspaceContext ctx = WorkspaceContext.get();
        if (ctx != null) {
            ctx.setVerify(result);
        }
        callback.onVerify(result);
        return result;
    }

    /** R5：未启用上下文接缝时原样返回权威消息列表，保证默认行为零改动 */
    private List<ObjectNode> assembleContext(ContextAssembler assembler, List<ObjectNode> messages) {
        return assembler == null ? messages : assembler.assemble(messages);
    }

    /**
     * R8c：装配本轮实际发送的消息，并在模型调用前写一条上下文报告。
     *
     * <p>报告基于真正要发送的列表生成，避免「上报的是装配中间态、发出去的是另一个列表」。
     * 预算或出口缺失时只装配不上报；统计异常只记 debug，不能中断模型调用。
     */
    /**
     * A2-P2：把压缩器在本轮装配中产生的压缩事件推送出去。
     *
     * <p>每个事件先写 CONTEXT_COMPACTED Run 事件（可审计、断线重放可见），再推
     * {@code onContextCompacted} 回调给前端时间线；累计压缩达到
     * {@code thrashGuardCount} 时附带一次「建议新开会话/拆子任务」提示。
     * 写入或回调异常只降级，不能打断主循环。
     */
    private void publishCompactions(ContextAssembler assembler,
                                    java.util.function.Consumer<Map<String, Object>> compactionSink,
                                    StreamCallback callback, int round) {
        if (assembler == null || callback == null) {
            return;
        }
        for (com.capsule.agentkey.agent.context.ContextCondenser.CompactionEvent event
                : assembler.drainNewCompactions()) {
            int count = assembler.compactionCount();
            boolean hint = assembler.shouldHint(limits.thrashGuardCount());
            String hintMessage = hint
                    ? "上下文已压缩 " + count + " 次，长会话可能开始失真；建议新开会话或拆分子任务。"
                    : null;
            if (compactionSink != null) {
                try {
                    Map<String, Object> payload = new LinkedHashMap<>();
                    payload.put("round", round + 1);
                    payload.put("count", count);
                    payload.put("beforeTokens", event.beforeTokens());
                    payload.put("afterTokens", event.afterTokens());
                    payload.put("levels", event.levels());
                    payload.put("forced", event.forced());
                    payload.put("hint", hint);
                    payload.put("summaryInputTokens", event.summaryInputTokens());
                    payload.put("summaryOutputTokens", event.summaryOutputTokens());
                    payload.put("summaryTokens", event.summaryTokens());
                    payload.put("netSavedTokens", event.netSavedTokens());
                    payload.put("keyInfoTotal", event.keyInfoTotal());
                    payload.put("keyInfoRetained", event.keyInfoRetained());
                    if (event.summarySource() != null) {
                        payload.put("summarySource", event.summarySource());
                    }
                    compactionSink.accept(payload);
                } catch (Exception e) {
                    log.debug("压缩事件写入失败，跳过：{}", e.getMessage());
                }
            }
            try {
                callback.onContextCompacted(new ReActAgentService.ContextCompaction(
                        count, event.beforeTokens(), event.afterTokens(), event.levels(),
                        event.forced(), hint, hintMessage, event.summaryTokens(),
                        event.netSavedTokens(), event.keyInfoTotal(), event.keyInfoRetained(),
                        event.summarySource()));
            } catch (Exception e) {
                log.debug("压缩事件推送失败，跳过：{}", e.getMessage());
            }
        }
    }

    private List<ObjectNode> prepareContext(ContextAssembler assembler, List<ObjectNode> messages,
                                            int round, ContextPipeline.Stats initialStats,
                                            int initialMessageCount,
                                            ContextPipeline.SegmentBudget budget,
                                            java.util.function.Consumer<Map<String, Object>> sink,
                                            String advisorSummary) {
        List<ObjectNode> modelMessages = assembleContext(assembler, messages);
        if (budget == null || sink == null) {
            return modelMessages;
        }
        try {
            int removed = assembler == null ? 0
                    : Math.max(0, messages.size() - modelMessages.size());
            Map<String, Object> report = ContextInspector.inspect(modelMessages,
                    initialMessageCount, round + 1, round == 0 ? initialStats : null,
                    removed, budget, advisorSummary);
            sink.accept(report);
        } catch (Exception e) {
            log.debug("上下文报告生成失败，跳过本轮上报：{}", e.getMessage());
        }
        return modelMessages;
    }

    /**
     * R7b：写入一份可续跑断点。
     *
     * <p>只在轮末调用：此时 assistant(tool_calls) 与全部 tool 响应、诊断/验证回灌
     * 都已进入消息列表，续跑从下一轮开始即可，不会重放已经落地的工具副作用。
     * 写入失败只降级为日志——断点不是主流程的必要条件。
     */
    private void persistCheckpoint(Invocation invocation, int completedRounds, long elapsedMs,
                                   List<ObjectNode> messages, boolean workspaceChanged,
                                   long changeEpoch, long verifiedEpoch, int verifyAttempts,
                                   boolean budgetHintSent, boolean unresolvedWriteFailure,
                                   boolean unresolvedApprovalRejection, boolean verifyUnavailableNotified,
                                   long promptTokens, long completionTokens) {
        persistCheckpoint(invocation, completedRounds, elapsedMs, messages, workspaceChanged,
                changeEpoch, verifiedEpoch, verifyAttempts, budgetHintSent, unresolvedWriteFailure,
                unresolvedApprovalRejection, verifyUnavailableNotified, promptTokens,
                completionTokens, null);
    }

    /** R7c：带委派进度的断点；pending 为 null 表示清除委派状态（委派已收口） */
    private void persistCheckpoint(Invocation invocation, int completedRounds, long elapsedMs,
                                   List<ObjectNode> messages, boolean workspaceChanged,
                                   long changeEpoch, long verifiedEpoch, int verifyAttempts,
                                   boolean budgetHintSent, boolean unresolvedWriteFailure,
                                   boolean unresolvedApprovalRejection, boolean verifyUnavailableNotified,
                                   long promptTokens, long completionTokens,
                                   RunCheckpoint.PendingDelegation pending) {
        java.util.function.Consumer<RunCheckpoint> sink = invocation.checkpointSink();
        if (sink == null) {
            return;
        }
        try {
            RunCheckpoint checkpoint = new RunCheckpoint();
            checkpoint.setRound(completedRounds);
            checkpoint.setElapsedMs(Math.max(0, elapsedMs));
            checkpoint.setMessages(new ArrayList<>(messages));
            checkpoint.setWorkspaceChanged(workspaceChanged);
            checkpoint.setChangeEpoch(changeEpoch);
            checkpoint.setVerifiedEpoch(verifiedEpoch);
            checkpoint.setVerifyAttempts(verifyAttempts);
            checkpoint.setBudgetHintSent(budgetHintSent);
            checkpoint.setUnresolvedWriteFailure(unresolvedWriteFailure);
            checkpoint.setUnresolvedApprovalRejection(unresolvedApprovalRejection);
            checkpoint.setVerifyUnavailableNotified(verifyUnavailableNotified);
            checkpoint.setPromptTokens(promptTokens);
            checkpoint.setCompletionTokens(completionTokens);
            checkpoint.setPendingDelegation(pending);
            sink.accept(checkpoint);
        } catch (Exception e) {
            log.warn("断点写入失败，保留上一份断点：{}", e.getMessage());
        }
    }

    /** 委派 id 必须跨重启稳定；toolCallId 是模型天然提供的稳定锚点 */
    private static String delegationId(String toolCallId) {
        String base = toolCallId == null ? "" : toolCallId;
        StringBuilder sb = new StringBuilder("del-");
        for (int i = 0; i < base.length() && sb.length() < 60; i++) {
            char c = base.charAt(i);
            sb.append(Character.isLetterOrDigit(c) || c == '_' || c == '-' ? c : '_');
        }
        if (sb.length() == 4) {
            sb.append(java.util.UUID.randomUUID().toString().substring(0, 8));
        }
        return sb.toString();
    }

    /**
     * 计划里既不是 completed 也不是 aborted 的步骤标题，最多列 5 个。
     *
     * <p>aborted 是模型或收尾流程主动放弃的步骤，再催它继续只会制造循环；只有
     * pending / in_progress 才代表「模型自己认为还该做」。
     */
    private static List<String> unfinishedPlanSteps(RunContext runContext) {
        if (runContext == null || !runContext.hasPlan()) {
            return List.of();
        }
        List<String> titles = new ArrayList<>();
        for (var step : runContext.plan()) {
            String status = step.status();
            if ("completed".equals(status) || "aborted".equals(status)) {
                continue;
            }
            String title = step.title();
            titles.add(title == null || title.isBlank() ? ("步骤 " + step.id()) : title);
            if (titles.size() >= 5) {
                break;
            }
        }
        return titles;
    }

    /** 子任务 id → 失败策略，用于区分 REQUIRED（阻断）与 OPTIONAL（容忍）失败 */
    private static Map<String, SubtaskSpec.FailurePolicy> failurePolicyById(
            List<SubtaskSpec> specs) {
        Map<String, SubtaskSpec.FailurePolicy> map = new HashMap<>();
        if (specs != null) {
            for (SubtaskSpec spec : specs) {
                map.put(spec.id(), spec.failurePolicy());
            }
        }
        return map;
    }

    /** 子任务结果转成模型可读的 tool 内容；失败必须显式标出，不能被包装成成功 */
    private static String delegationToolContent(
            List<SubtaskResult> results,
            Map<String, SubtaskSpec.FailurePolicy> policyById) {
        long accepted = results.stream().filter(SubtaskResult::accepted).count();
        StringBuilder sb = new StringBuilder();
        // G3-06：结构化事实必须原样交给父 Agent。此前这里只回自然语言摘要，父 Agent 从未拿到
        // facts 数组，只能重新转录，长答案下漏项严重（L3 实测每例漏 1-2 条）。
        // 事实清单放在最前面：工具结果超限时按头尾截断，放尾部会被整段吃掉。
        List<SubtaskResult> withFacts = results.stream()
                .filter(r -> !r.facts().isEmpty()).toList();
        if (!withFacts.isEmpty()) {
            sb.append("结构化事实清单（唯一事实源；最终答案中的常量名、字面值、行号必须逐字复制，"
                    + "不得改写、截断或省略）：\n");
            for (SubtaskResult result : withFacts) {
                for (com.capsule.agentkey.agent.subtask.Fact fact : result.facts()) {
                    sb.append("- [").append(result.subtaskId()).append("] ")
                            .append(fact.name()).append(" = ").append(fact.value())
                            .append(" @ line ").append(fact.line())
                            .append(" @ ").append(fact.path()).append('\n');
                }
            }
        }
        sb.append("子任务执行结果（通过 ").append(accepted).append('/')
                .append(results.size()).append("）：\n");
        for (SubtaskResult result : results) {
            SubtaskSpec.FailurePolicy fp = policyById.getOrDefault(
                    result.subtaskId(), SubtaskSpec.FailurePolicy.REQUIRED);
            sb.append("- [").append(result.status()).append("] ").append(result.subtaskId())
                    .append(" (").append(fp).append(')');
            if (result.childRunId() != null) {
                sb.append(" (run ").append(result.childRunId()).append(')');
            }
            sb.append("：").append(result.message() == null ? result.reason() : result.message());
            if (result.accepted() && result.facts().isEmpty()) {
                sb.append("（factsComplete=false：该子任务未产出结构化事实，作答前必须自行 read_file 核对）");
            }
            sb.append('\n');
        }
        long requiredFailed = results.stream()
                .filter(r -> !r.accepted()
                        && policyById.getOrDefault(r.subtaskId(),
                                SubtaskSpec.FailurePolicy.REQUIRED) == SubtaskSpec.FailurePolicy.REQUIRED)
                .count();
        long optionalFailed = results.stream()
                .filter(r -> !r.accepted()
                        && policyById.getOrDefault(r.subtaskId(),
                                SubtaskSpec.FailurePolicy.REQUIRED) == SubtaskSpec.FailurePolicy.OPTIONAL)
                .count();
        if (requiredFailed > 0) {
            sb.append("有 ").append(requiredFailed)
                    .append(" 个必需(REQUIRED)子任务未通过验收：必须在父 Run 中修复或重新委派，"
                            + "不能把失败包装成已完成交付。\n");
        }
        if (optionalFailed > 0) {
            sb.append("有 ").append(optionalFailed)
                    .append(" 个可选(OPTIONAL)子任务未通过，不阻断本次委派；"
                            + "父 Run 可按需决定重试或忽略。\n");
        }
        return sb.toString();
    }

    /** P5-06：把验证结果作为 user 消息注入下一轮模型上下文 */
    private void addUserMessage(List<ObjectNode> messages, String content) {
        if (content == null || content.isBlank()) {
            return;
        }
        messages.add(userMessage(content));
    }

    /**
     * G4-02：按最新计划决定是否补暴露 {@code delegate_subtasks}。
     *
     * <p>只在 plan-driven 模式（exposure 非 null）、工具尚未出现且门控判定为 true 时执行；
     * 已暴露不回收，避免历史里出现「调用了本轮不存在的工具」的悬空引用。
     * 工具与准入提示同进同退：只加工具不加提示会让模型用错，只加提示不加工具会让模型调用不存在的工具。
     */
    private void revealSubtaskExposure(SubtaskExposure exposure, List<ToolCallback> tools,
                                       List<ObjectNode> messages, int round) {
        if (exposure == null || exposure.tool() == null || exposure.shouldExposeNow() == null) {
            return;
        }
        String toolName = exposure.tool().getToolDefinition().name();
        for (ToolCallback tool : tools) {
            if (toolName.equals(tool.getToolDefinition().name())) {
                return;
            }
        }
        if (!exposure.shouldExposeNow().getAsBoolean()) {
            return;
        }
        tools.add(exposure.tool());
        addUserMessage(messages, exposure.admissionNote());
        log.info("计划驱动暴露：第 {} 轮补入 {} 与准入提示", round + 1, toolName);
    }


    /** R4：统一的 user 消息节点，供 nudge / 诊断 / 计划快照复用 */
    private ObjectNode userMessage(String content) {
        ObjectNode message = mapper.createObjectNode();
        message.put("role", "user");
        message.put("content", content);
        return message;
    }

    /** P5-10-3：时间预算是否已耗尽；maxSeconds <= 0 表示不限制。 */
    static boolean isTimeBudgetExceeded(long elapsedMs, long maxSeconds) {
        return maxSeconds > 0 && elapsedMs >= maxSeconds * 1000L;
    }

    /** P0-A：生产性动作（改文件、写文件、删文件、执行命令、更新计划），用于全局搜索预算的产出判定。 */
    private static boolean isProductiveTool(String toolName) {
        return "edit_file".equals(toolName) || "edit_files".equals(toolName)
                || "write_file".equals(toolName) || "delete_file".equals(toolName)
                || "run_command".equals(toolName) || "update_plan".equals(toolName);
    }

    /** 收口未完成计划；异常路径由 {@link ReActAgentService} 调用，保证与旧实现一致 */
    public void finalizePlan(StreamCallback callback) {
        termination.finalizePlan(callback);
    }
}
