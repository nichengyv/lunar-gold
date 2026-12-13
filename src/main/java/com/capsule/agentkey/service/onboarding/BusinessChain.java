package com.capsule.agentkey.service.onboarding;

import java.time.Instant;
import java.util.List;

/**
 * M6-02：业务链理解结果。
 *
 * <p>给定一个功能名，返回从 HTTP 端点到 Controller → Service → Repository/外部依赖
 * → 相关测试的可点击链路。每个节点都带源码路径与行号；无法确认的内容进入
 * {@code unknowns}，不伪装成已验证。</p>
 */
public record BusinessChain(
        String feature,
        String repoRoot,
        List<BusinessChainNode> nodes,
        List<BusinessChainEdge> edges,
        List<String> unknowns,
        Instant generatedAt
) {
}
