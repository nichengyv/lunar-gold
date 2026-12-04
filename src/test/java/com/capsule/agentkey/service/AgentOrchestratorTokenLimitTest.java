package com.capsule.agentkey.service;

import com.capsule.agentkey.agent.run.RunBudget;
import com.capsule.agentkey.agent.run.RunContext;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.junit.jupiter.api.Assertions.assertEquals;

/** G2-01：child 硬上限与共享预算的换算。 */
class AgentOrchestratorTokenLimitTest {

    @Test
    void child上限与共享预算剩余取较小值() {
        RunBudget budget = new RunBudget(100, 0);
        budget.addTokens(30);

        // 共享预算剩余 70，本轮已用 20 → 本轮上限 90；child 上限 200 不生效
        assertEquals(90, AgentOrchestrator.effectiveTokenLimit(budget, 0, 20, 0));
        assertEquals(90, AgentOrchestrator.effectiveTokenLimit(budget, 0, 20, 200));
        // child 上限更紧时以 child 上限为准
        assertEquals(50, AgentOrchestrator.effectiveTokenLimit(budget, 0, 20, 50));
    }

    @Test
    void 没有共享预算时child上限独立生效() {
        assertEquals(40000, AgentOrchestrator.effectiveTokenLimit(null, 0, 0, 40000));
        assertEquals(-1, AgentOrchestrator.effectiveTokenLimit(null, -1, 0, 0),
                "未设置 child 上限时保持旧的 pass-through 行为");
    }

    @Test
    void runContext对负值上限归零() {
        RunContext context = RunContext.create(1L, 2L, 3L, 4L, null,
                new AtomicBoolean(false), List.of(), null);

        context.setMaxToolRounds(-3);
        context.setMaxTokens(-1);
        context.setIdleTimeoutSeconds(-5);

        assertEquals(0, context.maxToolRounds());
        assertEquals(0L, context.maxTokens());
        assertEquals(0, context.idleTimeoutSeconds());
    }
}
