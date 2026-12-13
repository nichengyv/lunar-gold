package com.capsule.agentkey.agent.subtask;

import com.capsule.agentkey.agent.run.PlanStep;
import com.capsule.agentkey.diagnostics.DiagnosticsResult;
import com.capsule.agentkey.dto.ApprovalPreview;
import com.capsule.agentkey.entity.AgentRunEvent;
import com.capsule.agentkey.service.AgentRunService;
import com.capsule.agentkey.service.ReActAgentService;
import com.capsule.agentkey.tool.ToolResult;
import com.capsule.agentkey.verify.VerifyResult;
import lombok.extern.slf4j.Slf4j;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 子 Run 的流式回调（R7c）。
 *
 * <p>职责边界：子 Run 的模型 chunk、工具、计划、诊断、验证与用量只写入
 * <b>child runId</b> 的事件流；父 Run 只收到 {@link SubtaskUpdate} 轻量状态。
 *
 * <p>关键约束：绝不调用父回调的 {@code onComplete/onError}，也绝不保存父聊天消息、
 * 关闭父 SSE——子 Run 的终态由协调器根据验收证据决定。审批与用户询问携带
 * childRunId，前端据此把卡片归属到正确的子任务。
 */
@Slf4j
public final class SubtaskStreamCallback implements ReActAgentService.StreamCallback {

    /**
     * 子 Run 正文摘要上限。FACTS 块按契约位于答案末尾，若此处上限过小会先截掉尾部事实，
     * 导致父 Agent 拿到残缺 facts（G3 实测 L3 长答案丢 1-2 条）。回灌父上下文时另有
     * RESULT_SUMMARY_MAX_CHARS=2000 的截断，这里只保证 facts 能被完整解析。
     */
    private static final int SUMMARY_MAX_CHARS = 6000;

    private final Long parentRunId;
    private final Long childRunId;
    private final String subtaskId;
    private final SubtaskSpec spec;
    private final long startedAt;
    /** G2-02：第几次尝试；1 表示首跑，>1 表示中断后的有界重试 */
    private final int attempt;
    private final AgentRunService runService;
    private final ReActAgentService.StreamCallback parentCallback;

    private final StringBuilder summary = new StringBuilder();
    private volatile ReActAgentService.Completion completion;

    public SubtaskStreamCallback(Long parentRunId, Long childRunId, String subtaskId,
                                 AgentRunService runService,
                                 ReActAgentService.StreamCallback parentCallback) {
        this(parentRunId, childRunId, subtaskId, null, 0L, 1, runService, parentCallback);
    }

    public SubtaskStreamCallback(Long parentRunId, Long childRunId, String subtaskId,
                                 SubtaskSpec spec, long startedAt, AgentRunService runService,
                                 ReActAgentService.StreamCallback parentCallback) {
        this(parentRunId, childRunId, subtaskId, spec, startedAt, 1, runService, parentCallback);
    }

    public SubtaskStreamCallback(Long parentRunId, Long childRunId, String subtaskId,
                                 SubtaskSpec spec, long startedAt, int attempt,
                                 AgentRunService runService,
                                 ReActAgentService.StreamCallback parentCallback) {
        this.parentRunId = parentRunId;
        this.childRunId = childRunId;
        this.subtaskId = subtaskId;
        this.spec = spec;
        this.startedAt = startedAt;
        this.attempt = Math.max(1, attempt);
        this.runService = runService;
        this.parentCallback = parentCallback;
    }

    /** 当前尝试序号；首跑为 1 */
    public int attempt() {
        return attempt;
    }

    /** 子 Run 最近一次完成判定；未被调用时为 null */
    public ReActAgentService.Completion completion() {
        return completion;
    }

    /** 子 Run 已生成正文的有限长度摘要，供父 Run 汇总 */
    public String summary() {
        return summary.toString();
    }

    @Override
    public void onThinking(String thought) {
        // 子 Run 的思考内容只属于子事件流；第一版不落库，避免事件表被长思考撑大
    }

    @Override
    public void onToolCall(String toolName, String arguments) {
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("tool", toolName);
        payload.put("args", truncate(arguments, 500));
        appendEvent(AgentRunEvent.EventType.TOOL_CALL, payload);
    }

    @Override
    public void onToolResult(String toolName, ToolResult result) {
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("tool", toolName);
        payload.put("success", result.isSuccess());
        payload.put("content", truncate(result.getContent(), 500));
        payload.put("error", truncate(result.getError(), 300));
        payload.put("costMs", result.getCostMs());
        payload.put("sideEffectNotice", result.getSideEffectNotice());
        appendEvent(AgentRunEvent.EventType.TOOL_RESULT, payload);
    }

    @Override
    public void onPlan(List<PlanStep> steps) {
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("steps", steps == null ? List.of() : steps);
        appendEvent(AgentRunEvent.EventType.PLAN_UPDATED, payload);
    }

    @Override
    public void onUsage(long promptTokens, long completionTokens) {
        if (runService != null) {
            try {
                runService.recordUsage(childRunId, promptTokens, completionTokens);
            } catch (Exception e) {
                log.warn("记录子 Run 用量失败 [runId={}]: {}", childRunId, e.getMessage());
            }
        }
    }

    @Override
    public void onChunk(String chunk) {
        int remaining = SUMMARY_MAX_CHARS - summary.length();
        if (remaining <= 0 || chunk == null || chunk.isEmpty()) {
            return;
        }
        summary.append(chunk, 0, Math.min(remaining, chunk.length()));
    }

    @Override
    public void onCompletion(ReActAgentService.Completion completion) {
        this.completion = completion;
    }

    @Override
    public void onDiagnostics(DiagnosticsResult diagnostics) {
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("available", diagnostics.available());
        payload.put("analyzedFiles", diagnostics.analyzedFiles());
        payload.put("totalCount", diagnostics.totalCount());
        appendEvent(AgentRunEvent.EventType.DIAGNOSTICS, payload);
    }

    @Override
    public void onVerify(VerifyResult verify) {
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("status", verify.status().name());
        payload.put("message", truncate(verify.message(), 500));
        payload.put("attempt", verify.attempt());
        payload.put("maxAttempts", verify.maxAttempts());
        appendEvent(AgentRunEvent.EventType.VERIFY, payload);
    }

    @Override
    public void onApprovalRequired(String approvalId, String tool, ApprovalPreview preview,
                                   String risk, long expiresAt) {
        if (runService != null) {
            try {
                runService.pauseForApproval(childRunId, approvalId, tool);
            } catch (Exception e) {
                log.warn("子 Run 进入等待审批失败 [runId={}]: {}", childRunId, e.getMessage());
            }
        }
        if (parentCallback != null) {
            parentCallback.onSubtask(SubtaskUpdate.approval(parentRunId, childRunId, subtaskId,
                    approvalId, tool, preview, risk, expiresAt, spec, startedAt));
        }
    }

    @Override
    public void onApprovalResolved(String approvalId, String decision, String source, String batchId) {
        if (runService != null) {
            try {
                runService.resumeAfterApproval(childRunId, decision, source, batchId);
            } catch (Exception e) {
                log.warn("子 Run 结束等待审批失败 [runId={}]: {}", childRunId, e.getMessage());
            }
        }
        if (parentCallback != null) {
            parentCallback.onSubtask(SubtaskUpdate.approvalResolved(parentRunId, childRunId,
                    subtaskId, approvalId, decision, source, batchId, spec, startedAt));
        }
    }

    @Override
    public void onUserQuestion(String questionId, String question, String header,
                               List<Map<String, Object>> options, boolean multiSelect) {
        if (runService != null) {
            try {
                runService.pauseForUserInput(childRunId, questionId, question, header, options, multiSelect);
            } catch (Exception e) {
                log.warn("子 Run 进入等待用户输入失败 [runId={}]: {}", childRunId, e.getMessage());
            }
        }
        if (parentCallback != null) {
            parentCallback.onSubtask(SubtaskUpdate.question(parentRunId, childRunId, subtaskId,
                    questionId, question, header, options, multiSelect, spec, startedAt));
        }
    }

    @Override
    public void onComplete() {
        // 子 Run 结束不关闭父 SSE，也不向父流发送 done
    }

    @Override
    public void onError(Throwable t) {
        // 异常由协调器按子 Run 终态处理，不能污染父 Run
    }

    private void appendEvent(AgentRunEvent.EventType type, Map<String, Object> payload) {
        if (runService == null || childRunId == null) {
            return;
        }
        // G2-02：只有重试轮次才带 attempt，首跑事件载荷保持原样
        if (attempt > 1) {
            payload.put("attempt", attempt);
        }
        try {
            int seq = runService.appendEvent(childRunId, type, payload);
            // SA-02：只把「有新事件」的引用转给父流，完整载荷留在 child 事件表
            if (parentCallback != null && seq > 0) {
                parentCallback.onSubtaskEvent(new SubtaskEventRef(parentRunId, childRunId,
                        subtaskId, seq, type.name(), System.currentTimeMillis()));
            }
        } catch (Exception e) {
            log.debug("写入子 Run 事件失败 [runId={}, type={}]: {}", childRunId, type, e.getMessage());
        }
    }

    private static String truncate(String text, int max) {
        if (text == null || text.length() <= max) {
            return text;
        }
        return text.substring(0, max) + "…";
    }
}
