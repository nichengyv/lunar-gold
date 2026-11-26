package com.capsule.agentkey.agent.context;

import com.fasterxml.jackson.databind.node.ObjectNode;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * R8c：把实际发送给模型的消息列表拆成固定段并统计，生成 {@code CONTEXT_REPORT} payload。
 *
 * <p>只在模型调用前读取消息，不修改列表；不写消息正文，避免事件表膨胀与隐私外泄。
 * 分段的唯一依据是「装配位置 + 合成前缀」：system 永远在 0；TaskState 与计划紧随其后；
 * 初始装配的消息以 {@code initialMessageCount - 1} 为界，之后追加的 tool/提示归入 current。
 */
public final class ContextInspector {

    private static final String SUMMARY_MARKER = "【会话历史摘要】";
    private static final List<String> PLAN_PREFIXES = List.of(
            "【当前计划 Current plan】",
            "【本轮任务计划（来自 Run 的持久化快照）】");
    private static final List<String> SUMMARY_LABELS =
            List.of("目标：", "已完成：", "关键结论：", "待办：");

    private ContextInspector() {
    }

    /**
     * @param messages                 本轮实际发送的消息
     * @param initialMessageCount      初始装配后的消息数；0 表示未知（全部剩余归 history）
     * @param round                    第几轮模型调用，从 1 开始
     * @param initialStats             初始装配统计；非第 1 轮为 null
     * @param condensedRemovedMessages 本轮 condense 移除的消息数
     * @param budget                   固定段预算
     */
    public static Map<String, Object> inspect(List<ObjectNode> messages,
                                              int initialMessageCount,
                                              int round,
                                              ContextPipeline.Stats initialStats,
                                              int condensedRemovedMessages,
                                              ContextPipeline.SegmentBudget budget) {
        return inspect(messages, initialMessageCount, round, initialStats,
                condensedRemovedMessages, budget, null);
    }

    /**
     * @param advisorSummary 由 SessionMemoryAdvisor 在调用链注入的摘要；消息列表里没有时按它统计摘要段
     */
    public static Map<String, Object> inspect(List<ObjectNode> messages,
                                              int initialMessageCount,
                                              int round,
                                              ContextPipeline.Stats initialStats,
                                              int condensedRemovedMessages,
                                              ContextPipeline.SegmentBudget budget,
                                              String advisorSummary) {
        List<ObjectNode> safe = messages == null ? List.of() : messages;
        Segment system = new Segment();
        Segment summary = new Segment();
        Segment taskState = new Segment();
        Segment history = new Segment();
        Segment plan = new Segment();
        Segment current = new Segment();

        int index = 0;
        String summaryText = null;
        if (!safe.isEmpty() && "system".equals(role(safe.get(0)))) {
            String content = content(safe.get(0));
            int marker = content.indexOf(SUMMARY_MARKER);
            if (marker >= 0) {
                summaryText = content.substring(marker);
            } else if (advisorSummary != null && !advisorSummary.isBlank()) {
                // 摘要由 Advisor 在客户端调用前追加，这里按同一标记统计，避免漏掉 15% 预算段
                summaryText = SUMMARY_MARKER + "\n" + advisorSummary.trim();
            }
            if (summaryText != null) {
                summary.add(summaryText);
                summary.messages = 1;
            }
            system.add(marker >= 0 ? content.substring(0, marker) : content);
            system.messages++;
            index = 1;
        }

        while (index < safe.size() && content(safe.get(index)).startsWith(TaskStateMessage.HEADER)) {
            taskState.add(safe.get(index));
            index++;
        }

        int historyEnd = initialMessageCount <= 0
                ? safe.size()
                : Math.max(index, Math.min(safe.size(), initialMessageCount - 1));
        for (; index < historyEnd; index++) {
            addPositional(safe.get(index), plan, history);
        }
        for (; index < safe.size(); index++) {
            addPositional(safe.get(index), plan, current);
        }

        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("round", round);
        payload.put("estimate", "heuristic");
        payload.put("windowTokens", budget.windowTokens());
        List<Map<String, Object>> segments = new ArrayList<>();
        segments.add(system.toPayload("system", budget.system()));
        segments.add(taskState.toPayload("taskState", budget.taskState()));
        segments.add(summary.toPayload("summary", budget.summary()));
        segments.add(history.toPayload("history", budget.history()));
        segments.add(plan.toPayload("plan", budget.plan()));
        segments.add(current.toPayload("current", budget.current()));
        payload.put("segments", segments);
        payload.put("totalTokens", system.tokens + taskState.tokens + summary.tokens
                + history.tokens + plan.tokens + current.tokens);
        payload.put("historySelectedMessages", initialStats == null
                ? history.messages : initialStats.historySelectedMessages());
        payload.put("historyTrimmedTurns", initialStats == null ? 0 : initialStats.historyTrimmedTurns());
        payload.put("condensedRemovedMessages", Math.max(0, condensedRemovedMessages));
        payload.put("planInjected", plan.messages > 0);
        payload.put("taskStateInjected", taskState.messages > 0);
        payload.put("summaryShape", summaryShape(summaryText));
        return payload;
    }

    /** 计划可能出现在历史之前（每轮软注入）或之后（初始快照），按前缀归类，其余按位置归属 */
    private static void addPositional(ObjectNode message, Segment plan, Segment fallback) {
        if (isPlan(message)) {
            plan.add(message);
        } else {
            fallback.add(message);
        }
    }

    private static boolean isPlan(ObjectNode message) {
        String content = content(message);
        for (String prefix : PLAN_PREFIXES) {
            if (content.startsWith(prefix)) {
                return true;
            }
        }
        return false;
    }

    private static String summaryShape(String summaryText) {
        if (summaryText == null) {
            return "absent";
        }
        for (String label : SUMMARY_LABELS) {
            if (!summaryText.contains(label)) {
                return "unstructured";
            }
        }
        return "structured";
    }

    private static String role(ObjectNode message) {
        return message == null ? "" : message.path("role").asText("");
    }

    private static String content(ObjectNode message) {
        return message == null ? "" : message.path("content").asText("");
    }

    /** 单段累计器 */
    private static final class Segment {
        private int messages;
        private int chars;
        private int tokens;

        private void add(ObjectNode message) {
            add(content(message));
            messages++;
        }

        private void add(String text) {
            chars += text.length();
            tokens += TokenEstimator.estimate(text);
        }

        private Map<String, Object> toPayload(String name, int capTokens) {
            Map<String, Object> payload = new LinkedHashMap<>();
            payload.put("name", name);
            payload.put("messages", messages);
            payload.put("chars", chars);
            payload.put("tokens", tokens);
            payload.put("capTokens", capTokens);
            payload.put("overBudget", tokens > capTokens);
            return payload;
        }
    }
}
