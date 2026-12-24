package com.capsule.agentkey.agent.stream;

import com.capsule.agentkey.agent.context.TokenEstimator;
import com.capsule.agentkey.client.AgentClient;
import com.capsule.agentkey.client.AgentStreamCallback;
import com.capsule.agentkey.client.ModelCallOptions;
import com.capsule.agentkey.exception.TokenBudgetExceededException;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.springframework.ai.tool.ToolCallback;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;

/**
 * 一轮模型流式调用的发布器（R4）。
 *
 * <p>重构前，主循环里两处 {@code streamChat} 各自维护 StringBuilder、tool_calls 累积、
 * usage 统计、错误与超预算判定，重复且容易漂移。本类只做一件事：
 * 发起一次流式调用，把 chunk/usage 原样转发给上层，同时聚合本轮文本、工具调用与 token。
 *
 * <p>行为保持：错误仍然在流结束后以 {@link RuntimeException} 抛出；
 * token 超预算仍然抛 {@link TokenBudgetExceededException}，触发时机与重构前一致。
 */
public final class StreamPublisher {

    /**
     * G2-03：单次模型调用的用量来源。
     * <ul>
     *   <li>{@code REPORTED}：provider 在流结束时返回了 usage，权威值；</li>
     *   <li>{@code ESTIMATED}：流中断未返回 usage，用 {@link TokenEstimator} 估算 prompt 与已输出 completion；</li>
     *   <li>{@code UNKNOWN}：无法估算（消息为空且无输出），按产品策略处理，不得静默当作 0。</li>
     * </ul>
     */
    public enum UsageStatus { REPORTED, ESTIMATED, UNKNOWN }

    /**
     * 一轮流式调用的聚合结果。
     *
     * @param text           本轮输出的完整文本（已逐片转发给上层）
     * @param toolCalls      本轮累积的工具调用
     * @param promptTokens   本轮 prompt token
     * @param completionTokens 本轮 completion token
     * @param usageStatus    本轮用量来源（G2-03）
     */
    public record Turn(String text, List<ObjectNode> toolCalls,
                       long promptTokens, long completionTokens,
                       UsageStatus usageStatus) {
    }

    public interface ChunkSink {
        void onChunk(String chunk);

        /** 推理内容增量（reasoning_content）；只关心正文的调用方无需实现 */
        default void onReasoning(String reasoning) {}
    }

    public interface UsageSink {
        /**
         * 一次模型调用的用量上报。
         *
         * @param status G2-03：用量来源——REPORTED（provider 权威值）或 ESTIMATED（流中断估算）。
         *               预算侧应对 REPORTED + ESTIMATED 一并扣减；报表侧可按 status 分列展示。
         */
        void onUsage(long promptTokens, long completionTokens, UsageStatus status);

        /**
         * A1-09：带缓存字段的用量上报。provider 未返回缓存信息时 cacheRead/cacheWrite 为 null，
         * 默认实现退化为 {@link #onUsage(long, long, UsageStatus)}。
         */
        default void onUsageDetail(long promptTokens, long completionTokens, UsageStatus status,
                                   Long cacheReadTokens, Long cacheWriteTokens) {
            onUsage(promptTokens, completionTokens, status);
        }
    }

    /**
     * 发起一次流式调用并返回聚合结果。
     *
     * @param promptTotal     本 run 累计 prompt token；由调用方持有，跨轮累加
     * @param completionTotal 本 run 累计 completion token
     * @param maxTokens       单 run token 预算；<=0 表示不限制
     */
    public Turn stream(AgentClient client, String apiKey, String model,
                       List<ObjectNode> messages, List<ToolCallback> tools, String memorySummary,
                       ChunkSink chunks, UsageSink usage,
                       AtomicLong promptTotal, AtomicLong completionTotal, long maxTokens) {
        return stream(client, apiKey, model, messages, tools, memorySummary, ModelCallOptions.none(),
                chunks, usage, promptTotal, completionTotal, maxTokens);
    }

    /**
     * 发起一次流式调用（带调用选项），由 RE-02 用于把推理强度透传到模型客户端。
     */
    public Turn stream(AgentClient client, String apiKey, String model,
                       List<ObjectNode> messages, List<ToolCallback> tools, String memorySummary,
                       ModelCallOptions options,
                       ChunkSink chunks, UsageSink usage,
                       AtomicLong promptTotal, AtomicLong completionTotal, long maxTokens) {
        StringBuilder text = new StringBuilder();
        List<ObjectNode> toolCalls = new ArrayList<>();
        AtomicReference<Throwable> streamError = new AtomicReference<>();
        AtomicLong overBudgetTokens = new AtomicLong();
        // G2-03：provider 是否返回过 usage；流中断未返回时用 TokenEstimator 估算，避免预算静默少算。
        AtomicBoolean usageReceived = new AtomicBoolean(false);
        AtomicReference<UsageStatus> usageStatus = new AtomicReference<>(UsageStatus.UNKNOWN);

        client.streamChat(apiKey, model, messages, tools, memorySummary, options,
                new AgentStreamCallback() {
                    @Override
                    public void onChunk(String chunk) {
                        text.append(chunk);
                        chunks.onChunk(chunk);
                    }

                    @Override
                    public void onReasoning(String reasoning) {
                        chunks.onReasoning(reasoning);
                    }

                    @Override
                    public void onToolCalls(List<ObjectNode> calls) {
                        toolCalls.addAll(calls);
                    }

                    @Override
                    public void onComplete() {
                        // 一轮结束由调用方决定：继续工具循环还是收尾
                    }

                    @Override
                    public void onUsage(long promptTokens, long completionTokens) {
                        usageReceived.set(true);
                        usageStatus.set(UsageStatus.REPORTED);
                        long total = promptTotal.addAndGet(promptTokens)
                                + completionTotal.addAndGet(completionTokens);
                        usage.onUsage(promptTokens, completionTokens, UsageStatus.REPORTED);
                        if (maxTokens > 0 && total > maxTokens) {
                            overBudgetTokens.set(total);
                        }
                    }

                    @Override
                    public void onUsageDetail(long promptTokens, long completionTokens,
                                              Long cacheRead, Long cacheWrite) {
                        usageReceived.set(true);
                        usageStatus.set(UsageStatus.REPORTED);
                        long total = promptTotal.addAndGet(promptTokens)
                                + completionTotal.addAndGet(completionTokens);
                        usage.onUsageDetail(promptTokens, completionTokens, UsageStatus.REPORTED,
                                cacheRead, cacheWrite);
                        if (maxTokens > 0 && total > maxTokens) {
                            overBudgetTokens.set(total);
                        }
                    }

                    @Override
                    public void onError(Throwable t) {
                        streamError.set(t);
                    }
                });

        // G2-03：流中断（或 provider 未返回 usage）时，用 TokenEstimator 估算已发送 prompt
        // 与已输出 completion，计入预算并标记 ESTIMATED；messages 与输出均为空时标 UNKNOWN，
        // 不静默当作 0。
        if (!usageReceived.get()) {
            int estimatedPrompt = TokenEstimator.estimateMessages(messages);
            int estimatedCompletion = TokenEstimator.estimate(text.toString());
            if (estimatedPrompt > 0 || estimatedCompletion > 0) {
                usageStatus.set(UsageStatus.ESTIMATED);
                long total = promptTotal.addAndGet(estimatedPrompt)
                        + completionTotal.addAndGet(estimatedCompletion);
                usage.onUsage(estimatedPrompt, estimatedCompletion, UsageStatus.ESTIMATED);
                if (maxTokens > 0 && total > maxTokens) {
                    overBudgetTokens.set(total);
                }
            } else {
                usageStatus.set(UsageStatus.UNKNOWN);
            }
        }

        if (streamError.get() != null) {
            throw new RuntimeException(streamError.get());
        }
        if (overBudgetTokens.get() > 0) {
            throw new TokenBudgetExceededException(overBudgetTokens.get(), maxTokens);
        }
        return new Turn(text.toString(), List.copyOf(toolCalls),
                promptTotal.get(), completionTotal.get(), usageStatus.get());
    }
}
