package com.capsule.agentkey.client;

import com.fasterxml.jackson.databind.node.ObjectNode;

import java.util.List;

/**
 * 流式对话回调（第四十九批从 DeepSeekAgentClient.Callback 抽成中立接口）。
 * ReAct 编排只面向本接口编程，不绑定任何具体模型客户端实现，
 * 之后更换模型接入层时编排逻辑零改动。
 */
public interface AgentStreamCallback {

    void onChunk(String chunk);//收到一小块文字，反复触发

    /**
     * 模型返回的推理内容增量（reasoning_content）。
     * 仅部分模型/网关返回；未返回时不触发，已有回调无需实现。
     */
    default void onReasoning(String reasoning) {}

    /**
     * 流式返回中累积完成的工具调用（已把分片拼成完整 JSON）。
     * 用 default 实现，只关心文本的调用方无需实现。
     */
    default void onToolCalls(List<ObjectNode> toolCalls) {}

    void onComplete();//流式全部结束

    void onError(Throwable t);//网络、解析、业务异常

    /**
     * P4-07：本次模型调用消耗的 token。
     * 部分 provider 只在最后一个分片返回 usage，因此可能一次都不触发；
     * 用 default 实现保证既有回调不受影响。
     */
    default void onUsage(long promptTokens, long completionTokens) {}

    /**
     * A1-09：带缓存字段的用量上报。provider 未返回缓存信息时 cacheRead/cacheWrite 为 null，
     * 默认实现退化为 {@link #onUsage(long, long)}，既有回调无需改动。
     */
    default void onUsageDetail(long promptTokens, long completionTokens,
                               Long cacheReadTokens, Long cacheWriteTokens) {
        onUsage(promptTokens, completionTokens);
    }
}
