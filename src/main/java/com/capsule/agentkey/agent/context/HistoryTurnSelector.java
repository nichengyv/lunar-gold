package com.capsule.agentkey.agent.context;

import com.capsule.agentkey.entity.ChatMessage;

import java.util.ArrayList;
import java.util.List;

/**
 * R8b：按 turn 整组裁剪历史。
 *
 * <p>原来的裁剪按「条数 + 字符」从末尾硬切，可能只留下某轮的 assistant 回答而丢掉它的
 * 用户问题，模型看到的任务因此是断头的。这里把「USER 开始、直到下一个 USER 之前」视为
 * 一个 turn，整组保留或整组丢弃。
 *
 * <p>数据库没有 {@code chat_message.turn_id}，但历史天然以 USER 消息分界；
 * 用结构分组得到的结果与 turn_id 等价，且不需要迁移和改所有保存路径。
 */
public final class HistoryTurnSelector {

    private HistoryTurnSelector() {
    }

    /**
     * @param history     按时间正序的历史消息
     * @param maxMessages 最多保留的消息条数；最新 turn 无条件保留
     * @param charBudget  字符预算；最新 turn 无条件保留
     * @return 可安全回放的历史子集，首条是一个 turn 的 USER（首个 USER 之前的 SYSTEM 例外）
     */
    public static List<ChatMessage> select(List<ChatMessage> history, int maxMessages, int charBudget) {
        if (history == null || history.isEmpty()) {
            return history == null ? List.of() : history;
        }
        return selectInternal(history, maxMessages, turn -> chars(turn), charBudget);
    }

    /**
     * R8c：按估算 token 的整组裁剪；最新 turn 无条件保留。
     *
     * <p>与字符版本共享分组与选择逻辑，只是预算口径换成 {@link TokenEstimator}，
     * 供统一管线在显式开启 token 预算时使用。
     */
    public static List<ChatMessage> selectByTokens(List<ChatMessage> history, int maxMessages, int tokenBudget) {
        if (history == null || history.isEmpty()) {
            return history == null ? List.of() : history;
        }
        return selectInternal(history, maxMessages, HistoryTurnSelector::tokens, tokenBudget);
    }

    /**
     * R8d：按模型上下文窗口比例裁剪（对齐 DSH 的 80% 触发 / 16% 保留）。
     *
     * <p>历史估算 token 未超过窗口 80% 时不做 token 裁剪，只保留条数上限；
     * 超过阈值时整组裁剪到窗口 16%，最新 turn 无条件保留。
     *
     * @param windowTokens 模型上下文窗口；<=0 时按不裁剪处理
     */
    public static List<ChatMessage> selectByWindow(List<ChatMessage> history, int maxMessages, int windowTokens) {
        if (history == null || history.isEmpty()) {
            return history == null ? List.of() : history;
        }
        if (windowTokens <= 0) {
            return select(history, maxMessages, Integer.MAX_VALUE);
        }
        int threshold = Math.max(1, windowTokens * 80 / 100);
        int retain = Math.max(1, windowTokens * 16 / 100);
        int total = 0;
        for (ChatMessage message : history) {
            total += TokenEstimator.estimate(message == null ? null : message.getContent());
        }
        int tokenBudget = total <= threshold ? Integer.MAX_VALUE : retain;
        return selectByTokens(history, maxMessages, tokenBudget);
    }

    private static List<ChatMessage> selectInternal(List<ChatMessage> history, int maxMessages,
                                                    java.util.function.ToIntFunction<List<ChatMessage>> cost,
                                                    int budget) {
        List<List<ChatMessage>> turns = group(history);
        int limit = Math.max(1, maxMessages);
        int maxBudget = Math.max(1, budget);

        int from = turns.size();
        int selectedMessages = 0;
        int selectedCost = 0;
        while (from > 0) {
            List<ChatMessage> turn = turns.get(from - 1);
            boolean newest = from == turns.size();
            int turnCost = cost.applyAsInt(turn);
            boolean exceedsBudget = selectedMessages + turn.size() > limit
                    || selectedCost + turnCost > maxBudget;
            if (!newest && exceedsBudget) {
                break;
            }
            selectedMessages += turn.size();
            selectedCost += turnCost;
            from--;
        }

        List<ChatMessage> result = new ArrayList<>(selectedMessages);
        for (int i = from; i < turns.size(); i++) {
            result.addAll(turns.get(i));
        }
        return result;
    }

    /** USER 消息开启新 turn；其余角色归入当前 turn；首个 USER 之前的 SYSTEM 自成一组 */
    static List<List<ChatMessage>> group(List<ChatMessage> history) {
        List<List<ChatMessage>> turns = new ArrayList<>();
        List<ChatMessage> current = null;
        for (ChatMessage message : history) {
            if (message == null) {
                continue;
            }
            if (message.getRole() == ChatMessage.MessageRole.USER) {
                current = new ArrayList<>();
                turns.add(current);
            } else if (current == null) {
                current = new ArrayList<>();
                turns.add(current);
            }
            current.add(message);
        }
        return turns;
    }

    private static int chars(List<ChatMessage> turn) {
        int total = 0;
        for (ChatMessage message : turn) {
            String content = message.getContent();
            total += content == null ? 0 : content.length();
        }
        return total;
    }

    private static int tokens(List<ChatMessage> turn) {
        int total = 0;
        for (ChatMessage message : turn) {
            total += TokenEstimator.estimate(message.getContent());
        }
        return total;
    }
}
