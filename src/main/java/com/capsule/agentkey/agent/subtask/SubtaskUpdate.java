package com.capsule.agentkey.agent.subtask;

import java.util.List;
import java.util.Map;

/**
 * 子智能体状态更新（R7c）。
 *
 * <p>父 Run 的 SSE 只转发这一种轻量状态，不把子 Run 的原始 chunk/done/error 混进父流；
 * 子 Run 自己的完整事件仍写入 {@code agent_run_event}。审批与用户询问携带 childRunId，
 * 前端据此把卡片归属到正确的子任务，并保证父 Run 不被误置为等待审批/等待输入。
 *
 * <p>SA-02：状态载荷补充 {@code role}、{@code objective} 与起止时间，让前端状态条能显示
 * 「谁在做什么、做了多久」，不再只有 subtaskId。这些字段会随 SUBTASK 事件落库，
 * 断线重连后仍可恢复。
 */
public record SubtaskUpdate(String type,
                            Long parentRunId,
                            Long childRunId,
                            String subtaskId,
                            String status,
                            String message,
                            String approvalId,
                            String tool,
                            String questionId,
                            String question,
                            String header,
                            List<Map<String, Object>> options,
                            boolean multiSelect,
                            Object preview,
                            String risk,
                            long expiresAt,
                            String decision,
                            String source,
                            String batchId,
                            String role,
                            String objective,
                            long startedAt,
                            long finishedAt) {

    public static final String TYPE_STATUS = "status";
    public static final String TYPE_APPROVAL = "approval";
    public static final String TYPE_APPROVAL_RESOLVED = "approval_resolved";
    public static final String TYPE_QUESTION = "question";

    /** 兼容旧调用：不带角色 / 目标 / 计时 */
    public static SubtaskUpdate status(Long parentRunId, Long childRunId, String subtaskId,
                                       String status, String message) {
        return status(parentRunId, childRunId, null, subtaskId, status, message, 0L, 0L);
    }

    /** SA-02：状态更新携带角色、目标与起止时间，供状态条展示与断线恢复 */
    public static SubtaskUpdate status(Long parentRunId, Long childRunId, SubtaskSpec spec,
                                       String status, String message, long startedAt,
                                       long finishedAt) {
        return status(parentRunId, childRunId, spec, spec == null ? null : spec.id(), status,
                message, startedAt, finishedAt);
    }

    private static SubtaskUpdate status(Long parentRunId, Long childRunId, SubtaskSpec spec,
                                        String subtaskId, String status, String message,
                                        long startedAt, long finishedAt) {
        return new SubtaskUpdate(TYPE_STATUS, parentRunId, childRunId, subtaskId, status, message,
                null, null, null, null, null, null, false, null, null, 0L, null, null, null,
                roleOf(spec), spec == null ? null : spec.objective(), startedAt, finishedAt);
    }

    public static SubtaskUpdate approval(Long parentRunId, Long childRunId, String subtaskId,
                                         String approvalId, String tool, Object preview,
                                         String risk, long expiresAt) {
        return approval(parentRunId, childRunId, subtaskId, approvalId, tool, preview, risk,
                expiresAt, null, 0L);
    }

    /** SA-02：审批状态也带上角色/目标，避免前端替换状态行时丢失子任务元信息 */
    public static SubtaskUpdate approval(Long parentRunId, Long childRunId, String subtaskId,
                                         String approvalId, String tool, Object preview,
                                         String risk, long expiresAt, SubtaskSpec spec,
                                         long startedAt) {
        return new SubtaskUpdate(TYPE_APPROVAL, parentRunId, childRunId, subtaskId,
                "WAITING_APPROVAL", "子任务需要审批：" + tool, approvalId, tool, null, null, null,
                null, false, preview, risk, expiresAt, null, null, null,
                roleOf(spec), spec == null ? null : spec.objective(), startedAt, 0L);
    }

    public static SubtaskUpdate approvalResolved(Long parentRunId, Long childRunId, String subtaskId,
                                                 String approvalId, String decision, String source,
                                                 String batchId) {
        return approvalResolved(parentRunId, childRunId, subtaskId, approvalId, decision, source,
                batchId, null, 0L);
    }

    public static SubtaskUpdate approvalResolved(Long parentRunId, Long childRunId, String subtaskId,
                                                 String approvalId, String decision, String source,
                                                 String batchId, SubtaskSpec spec, long startedAt) {
        return new SubtaskUpdate(TYPE_APPROVAL_RESOLVED, parentRunId, childRunId, subtaskId,
                "RUNNING", "子任务审批已处理：" + decision, approvalId, null, null, null, null,
                null, false, null, null, 0L, decision, source, batchId,
                roleOf(spec), spec == null ? null : spec.objective(), startedAt, 0L);
    }

    public static SubtaskUpdate question(Long parentRunId, Long childRunId, String subtaskId,
                                         String questionId, String question, String header,
                                         List<Map<String, Object>> options, boolean multiSelect) {
        return question(parentRunId, childRunId, subtaskId, questionId, question, header, options,
                multiSelect, null, 0L);
    }

    public static SubtaskUpdate question(Long parentRunId, Long childRunId, String subtaskId,
                                         String questionId, String question, String header,
                                         List<Map<String, Object>> options, boolean multiSelect,
                                         SubtaskSpec spec, long startedAt) {
        return new SubtaskUpdate(TYPE_QUESTION, parentRunId, childRunId, subtaskId,
                "WAITING_USER_INPUT", "子任务需要用户回答", null, null, questionId, question, header,
                options, multiSelect, null, null, 0L, null, null, null,
                roleOf(spec), spec == null ? null : spec.objective(), startedAt, 0L);
    }

    private static String roleOf(SubtaskSpec spec) {
        return spec == null || spec.role() == null ? null : spec.role().name();
    }
}
