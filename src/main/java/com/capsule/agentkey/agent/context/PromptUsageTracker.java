package com.capsule.agentkey.agent.context;

import com.fasterxml.jackson.databind.node.ObjectNode;

import java.util.List;

/**
 * P0（A2）：用 provider 上报的真实 prompt token 校正上下文占用估算。
 *
 * <p>本地 {@link TokenEstimator} 对压缩包、反编译产物、minified 代码、中文长句会明显低估，
 * 只看本地估算会在「还没到阈值、真实已超窗」的位置失败（Cline 在生产中踩过同类问题）。
 * 这里按 Pi / Cline 的做法：每次模型响应后用真实 {@code usage.promptTokens} 锚定，
 * 下一轮只对锚点之后新增的消息做增量估算。
 *
 * <p>压缩发生后旧锚点失效（历史被摘要或淘汰），必须调用 {@link #invalidate()} 退回本地估算，
 * 否则会拿压缩前的巨大值反复触发压缩。
 *
 * <p>只在 ReAct 主循环单线程内使用，方法加锁只为防御跨线程误用。
 */
public final class PromptUsageTracker {

    /** 没有可用锚点时 {@link #estimate(List)} 的返回值 */
    public static final int NO_ANCHOR = -1;

    /** 上一轮 provider 上报的真实 prompt tokens（含系统提示与工具 schema）；0 表示无锚点 */
    private long anchoredPromptTokens;
    /** 锚定那次调用时权威消息列表的条数；-1 表示无锚点 */
    private int anchoredMessageCount = -1;
    /** A2-P2：本 run 观测到的最大真实 prompt tokens */
    private long maxPromptTokens;

    /**
     * 模型调用前登记：本轮请求基于多少条权威消息。
     *
     * <p>必须与 {@link #noteUsage(long)} 配对使用——用量回来时只认最近一次登记，
     * 晚到的旧响应不会把锚点回退。
     */
    public synchronized void noteRequest(int authoritativeMessageCount) {
        this.anchoredMessageCount = Math.max(0, authoritativeMessageCount);
    }

    /** provider 上报真实 prompt tokens 后锚定；非正数视为无效上报，直接忽略 */
    public synchronized void noteUsage(long promptTokens) {
        if (promptTokens <= 0 || anchoredMessageCount < 0) {
            return;
        }
        this.anchoredPromptTokens = promptTokens;
        this.maxPromptTokens = Math.max(this.maxPromptTokens, promptTokens);
    }

    /** A2-P2：本 run 观测到的最大真实 prompt tokens；没有任何有效锚点时为 0 */
    public synchronized long maxPromptTokens() {
        return maxPromptTokens;
    }

    /** 压缩改变了发送内容：锚点失效，下一轮退回本地估算，等 provider 重新校准 */
    public synchronized void invalidate() {
        this.anchoredPromptTokens = 0;
        this.anchoredMessageCount = -1;
    }

    public synchronized boolean anchored() {
        return anchoredPromptTokens > 0 && anchoredMessageCount >= 0;
    }

    /**
     * 估算权威消息列表当前的 prompt tokens。
     *
     * @param authoritative 主循环持有的权威消息列表（不是压缩副本）
     * @return 有锚点时返回「锚点 + 锚点之后新增消息的本地估算」；没有锚点返回 {@link #NO_ANCHOR}
     */
    public synchronized int estimate(List<ObjectNode> authoritative) {
        int size = authoritative == null ? 0 : authoritative.size();
        if (anchoredPromptTokens <= 0 || anchoredMessageCount < 0) {
            return NO_ANCHOR;
        }
        if (anchoredMessageCount > size) {
            // 消息被外部裁剪过，锚点对应的前缀已经不存在，只能重新校准
            invalidate();
            return NO_ANCHOR;
        }
        int delta = ContextCondenser.estimateMessages(
                authoritative.subList(anchoredMessageCount, size));
        long total = anchoredPromptTokens + delta;
        return (int) Math.min(Integer.MAX_VALUE, total);
    }
}
