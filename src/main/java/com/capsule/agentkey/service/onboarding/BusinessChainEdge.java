package com.capsule.agentkey.service.onboarding;

/**
 * M6-02：业务链上的一条边。
 *
 * <p>{@code kind} 取值：{@code maps_to}（HTTP 端点映射到 Controller 方法）、
 * {@code calls}（方法调用）、{@code tests}（测试覆盖某节点）。</p>
 */
public record BusinessChainEdge(String from, String to, String kind, double confidence) {

    public static final String KIND_MAPS_TO = "maps_to";
    public static final String KIND_CALLS = "calls";
    public static final String KIND_TESTS = "tests";
}
