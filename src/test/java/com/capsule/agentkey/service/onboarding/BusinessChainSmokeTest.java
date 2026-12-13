package com.capsule.agentkey.service.onboarding;

import com.capsule.agentkey.service.codegraph.MethodCallGraphService;
import com.capsule.agentkey.service.index.CodeIndexService;
import com.capsule.agentkey.service.index.LightweightCodeIndexer;
import org.junit.jupiter.api.Test;

import java.nio.file.Path;

/**
 * 真实仓库冒烟验证：对金月自身跑业务链理解，确认端到端可用。
 * 不做硬断言（仓库结构会变），只打印链路供人工核对。
 */
class BusinessChainSmokeTest {

    private final BusinessChainService service = new BusinessChainService(
            new MethodCallGraphService(new CodeIndexService(new LightweightCodeIndexer())));

    @Test
    void analyzeCurrentRepositoryChatChain() {
        Path root = Path.of("").toAbsolutePath().normalize();
        BusinessChain chain = service.analyze(root, "chat");

        long httpCount = chain.nodes().stream().filter(n -> "http".equals(n.kind())).count();
        long controllerCount = chain.nodes().stream().filter(n -> "controller".equals(n.kind())).count();
        long serviceCount = chain.nodes().stream().filter(n -> "service".equals(n.kind())).count();
        long repoCount = chain.nodes().stream().filter(n -> "repository".equals(n.kind())).count();
        long testCount = chain.nodes().stream().filter(n -> "test".equals(n.kind())).count();

        System.out.println("=== feature=chat ===");
        System.out.printf("nodes=%d (http=%d, controller=%d, service=%d, repository=%d, test=%d), edges=%d%n",
                chain.nodes().size(), httpCount, controllerCount, serviceCount, repoCount, testCount,
                chain.edges().size());

        System.out.println("--- HTTP endpoints ---");
        chain.nodes().stream().filter(n -> "http".equals(n.kind()))
                .forEach(n -> System.out.println("  " + n.name() + " @ " + n.file() + ":" + n.line()));

        System.out.println("--- Repository boundary ---");
        chain.nodes().stream().filter(n -> "repository".equals(n.kind()))
                .forEach(n -> System.out.println("  " + n.name() + " @ " + n.file() + ":" + n.line()));

        if (!chain.unknowns().isEmpty()) {
            System.out.println("--- unknowns ---");
            chain.unknowns().forEach(u -> System.out.println("  - " + u));
        }
    }
}
