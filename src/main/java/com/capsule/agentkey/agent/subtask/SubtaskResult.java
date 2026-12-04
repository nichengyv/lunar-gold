package com.capsule.agentkey.agent.subtask;

import java.util.List;

/**
 * 单个子任务的执行结果（R7c）。
 *
 * <p>只有 {@link #SUCCEEDED} 代表子 Run 的验收契约已由证据核对通过；
 * 失败、取消与未启动都必须原样回传给父 Run，不能包装成成功。
 *
 * <p>G3-01：{@code facts} 是从 child 答案 FACTS 块解析出的结构化事实，
 * 父 Agent 的最终答案只允许逐字引用这些值；解析不到时为空列表（退回自然语言摘要）。
 */
public record SubtaskResult(String subtaskId,
                            Long childRunId,
                            String status,
                            String reason,
                            String message,
                            List<Fact> facts) {

    public static final String SUCCEEDED = "SUCCEEDED";
    public static final String FAILED = "FAILED";
    public static final String CANCELLED = "CANCELLED";
    public static final String SKIPPED = "SKIPPED";

    public SubtaskResult {
        facts = facts == null ? List.of() : List.copyOf(facts);
    }

    /** 兼容构造：没有结构化事实的结果（失败、取消、旧断点） */
    public SubtaskResult(String subtaskId, Long childRunId, String status, String reason,
                         String message) {
        this(subtaskId, childRunId, status, reason, message, List.of());
    }

    public boolean accepted() {
        return SUCCEEDED.equals(status);
    }

    /** 解析出至少 1 条事实；false 时父 Agent 必须自行核对，不能只凭摘要作答 */
    public boolean factsComplete() {
        return !facts.isEmpty();
    }
}
