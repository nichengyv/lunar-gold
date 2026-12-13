package com.capsule.agentkey.service.onboarding;

/**
 * M6-02：业务链上的一个节点。
 *
 * <p>{@code kind} 决定节点在链路中的角色：
 * {@code http}（HTTP 端点）、{@code controller}、{@code service}、
 * {@code repository}（DB/DAO 边界）、{@code test}（相关测试）。</p>
 *
 * <p>{@code confidence} 为 1.0 表示由调用图边确认；小于 1.0 表示仅名称匹配，
 * 属于“可能相关”，不能当作确定链路。</p>
 */
public record BusinessChainNode(
        String id,
        String kind,
        String name,
        String file,
        int line,
        double confidence,
        String detail
) {

    public static final String KIND_HTTP = "http";
    public static final String KIND_CONTROLLER = "controller";
    public static final String KIND_SERVICE = "service";
    public static final String KIND_REPOSITORY = "repository";
    public static final String KIND_TEST = "test";
    public static final String KIND_EXTERNAL = "external";

    /** 由调用图边确认的节点置信度 */
    public static final double CONFIDENCE_CONFIRMED = 1.0;

    /** 仅名称匹配、无调用图边的“可能相关”节点 */
    public static final double CONFIDENCE_POSSIBLE = 0.5;
}
