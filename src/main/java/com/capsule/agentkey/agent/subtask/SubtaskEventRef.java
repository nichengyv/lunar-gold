package com.capsule.agentkey.agent.subtask;

/**
 * 子 Run 事件的引用式摘要（SA-02）。
 *
 * <p>父 SSE 只传「子 Run 有新事件」这一条引用，携带 childRunId、child 自己的 seq 与事件类型；
 * 完整载荷仍以 child Run 的事件表为事实源，父 Run 与父事件表都不复制。前端据此知道
 * 详情有更新，展开时按 childRunId + seq 从现有 Run 事件接口增量补齐。
 *
 * @param parentRunId 父 Run id
 * @param childRunId  子 Run id，详情查询与归属都以它为准
 * @param subtaskId   子任务 id
 * @param seq         该事件在 child Run 事件流中的原始序号
 * @param eventType   child 事件类型（TOOL_CALL / TOOL_RESULT / PLAN_UPDATED / ...）
 * @param at          转发时间（毫秒），仅用于前端展示，不参与排序
 */
public record SubtaskEventRef(Long parentRunId,
                              Long childRunId,
                              String subtaskId,
                              int seq,
                              String eventType,
                              long at) {
}
