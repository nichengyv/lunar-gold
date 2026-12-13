package com.capsule.agentkey.service.selfknowledge;

import com.fasterxml.jackson.annotation.JsonProperty;

/**
 * 金月自我事实模型 v1 的单条结论。
 *
 * <p>每条 claim 都必须能回到证据来源。运行事实不能外推到全部平台与配置；
 * 决策事实只解释“为什么”，不能覆盖当前代码或运行反证。
 *
 * @param id           稳定唯一标识
 * @param claim        面向用户或模型的结论文本
 * @param sourceKind   结论来源类型
 * @param evidence     证据定位
 * @param verification 验证方式，例如 {@code static}、{@code runtime}、{@code manual}
 * @param confidence   0 到 1 之间的可信度
 */
public record SelfFactClaim(
        @JsonProperty("id") String id,
        @JsonProperty("claim") String claim,
        @JsonProperty("sourceKind") SelfFactSourceKind sourceKind,
        @JsonProperty("evidence") SelfFactEvidence evidence,
        @JsonProperty("verification") String verification,
        @JsonProperty("confidence") double confidence
) {
}
