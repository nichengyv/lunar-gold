package com.capsule.agentkey.agent.context;

import com.capsule.agentkey.entity.ChatMessage;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.util.ArrayList;
import java.util.List;

/**
 * R8c：上下文装配的唯一入口。
 *
 * <p>固定顺序：system → TaskState → 历史 → 计划快照 → 本轮消息。
 * 各段预算比例固定；历史按推理档位传入的条数/字符预算选择，显式开启 token 预算后才按估算
 * token 收紧。这样默认行为与 R8b 一致，管线只负责统一与统计，便于开关回滚。
 */
public final class ContextPipeline {

    private final ObjectMapper mapper = new ObjectMapper();

    /**
     * 固定段预算；以历史字符预算 H 为基准，window = 2H。
     * 比例合计 100%：system 10 / taskState 5 / summary 15 / plan 5 / history 55 / current 10。
     */
    public record SegmentBudget(int windowTokens, int system, int taskState, int summary,
                                int plan, int history, int current) {

        public static SegmentBudget of(int historyCharBudget) {
            int h = Math.max(1_000, historyCharBudget);
            int window = h * 2;
            return new SegmentBudget(window,
                    percent(window, 10), percent(window, 5), percent(window, 15),
                    percent(window, 5), percent(window, 55), percent(window, 10));
        }

        private static int percent(int window, int ratio) {
            return Math.max(1, window * ratio / 100);
        }
    }

    /**
     * 首轮装配统计；供 CONTEXT_REPORT 第 1 轮使用。
     *
     * @param historySelectedMessages 实际进入上下文的历史消息数
     * @param historyTrimmedTurns     被整组丢弃的历史 turn 数
     * @param historyTokens           历史段估算 token
     * @param totalTokens             全部消息估算 token
     * @param historyOverBudget       历史段是否超过预算（仅告警，不强制裁剪）
     */
    public record Stats(int historySelectedMessages, int historyTrimmedTurns,
                        int historyTokens, int totalTokens, boolean historyOverBudget) {
        public static Stats empty() {
            return new Stats(0, 0, 0, 0, false);
        }
    }

    public record Assembly(List<ObjectNode> messages, Stats stats) {
    }

    /**
     * @param systemContent       system 提示词（摘要由 Advisor 在调用前追加，这里不计入）
     * @param taskState           任务态投影；null 或无需注入时跳过
     * @param history             会话历史；可为 null
     * @param historyCountLimit   历史消息条数上限
     * @param historyCharBudget   历史字符预算（同时作为 token 预算基准）
     * @param planMessages        计划快照消息；可为 null
     * @param currentMessages     本轮用户消息（含附件/引用等）；可为 null
     * @param enforceTokenBudget  是否按估算 token 收紧历史
     */
    public Assembly assemble(String systemContent,
                             TaskState taskState,
                             List<ChatMessage> history,
                             int historyCountLimit,
                             int historyCharBudget,
                             List<ObjectNode> planMessages,
                             List<ObjectNode> currentMessages,
                             boolean enforceTokenBudget) {
        return assemble(systemContent, taskState, history, historyCountLimit, historyCharBudget,
                planMessages, currentMessages, enforceTokenBudget, 0);
    }

    /**
     * R8d：带模型窗口的重载。
     *
     * @param windowTokens 模型上下文窗口；>0 且开启 token 强制时按 80% 触发、16% 保留整组裁剪；
     *                     0 表示沿用条数 + 字符预算
     */
    public Assembly assemble(String systemContent,
                             TaskState taskState,
                             List<ChatMessage> history,
                             int historyCountLimit,
                             int historyCharBudget,
                             List<ObjectNode> planMessages,
                             List<ObjectNode> currentMessages,
                             boolean enforceTokenBudget,
                             int windowTokens) {
        SegmentBudget budget = SegmentBudget.of(historyCharBudget);
        List<ObjectNode> messages = new ArrayList<>();

        ObjectNode system = mapper.createObjectNode();
        system.put("role", "system");
        system.put("content", systemContent == null ? "" : systemContent);
        messages.add(system);

        if (taskState != null && taskState.isWorthInjecting()) {
            messages.add(TaskStateMessage.toNode(taskState, mapper));
        }

        List<ChatMessage> rawHistory = history == null ? List.of() : history;
        List<ChatMessage> selected;
        if (enforceTokenBudget && windowTokens > 0) {
            selected = HistoryTurnSelector.selectByWindow(rawHistory, historyCountLimit, windowTokens);
        } else if (enforceTokenBudget) {
            selected = HistoryTurnSelector.selectByTokens(rawHistory, historyCountLimit, budget.history());
        } else {
            selected = HistoryTurnSelector.select(rawHistory, historyCountLimit, historyCharBudget);
        }

        int historyTokens = 0;
        for (ChatMessage message : selected) {
            ObjectNode node = historyNode(message);
            historyTokens += TokenEstimator.estimate(node.path("content").asText(""));
            messages.add(node);
        }

        if (planMessages != null && !planMessages.isEmpty()) {
            messages.addAll(planMessages);
        }
        if (currentMessages != null && !currentMessages.isEmpty()) {
            messages.addAll(currentMessages);
        }

        int rawTurns = HistoryTurnSelector.group(rawHistory).size();
        int selectedTurns = HistoryTurnSelector.group(selected).size();
        Stats stats = new Stats(selected.size(),
                Math.max(0, rawTurns - selectedTurns),
                historyTokens,
                TokenEstimator.estimateMessages(messages),
                historyTokens > budget.history());
        return new Assembly(List.copyOf(messages), stats);
    }

    /** R8b 的历史回放规则保持不变：中断标记 + 工具轨迹压缩 */
    private ObjectNode historyNode(ChatMessage message) {
        ObjectNode node = mapper.createObjectNode();
        node.put("role", message.getRole().name().toLowerCase());

        String content = message.getContent();
        if (message.isCancelled()) {
            content = (content == null ? "" : content) + "\n（该轮已由用户中断）";
        }
        if (message.getRole() == ChatMessage.MessageRole.ASSISTANT) {
            content = ToolTraceCompactor.append(content, message.getTrace());
        }
        node.put("content", content);
        return node;
    }
}
