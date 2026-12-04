package com.capsule.agentkey.agent.run;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** G2-01：父 Run 委派专项预算的准入与切片计数。 */
class RunBudgetDelegationTest {

    @Test
    void 未配置配额时不限制委派且不产生准入记录() {
        RunBudget budget = new RunBudget(100, 60);

        assertTrue(budget.delegationAllowed());
        assertNull(budget.delegationAdmission());
        assertEquals(0L, budget.delegationUsedTokens());
        assertEquals(0L, budget.delegationElapsedMillis());
    }

    @Test
    void token配额耗尽后拒绝新委派() {
        RunBudget budget = new RunBudget(100, 60);
        budget.configureDelegation(10, 0);
        budget.beginDelegation();
        budget.addDelegationTokens(10);

        assertEquals("DELEGATED", budget.delegationAdmission());
        assertFalse(budget.delegationAllowed());
    }

    @Test
    void 委派切片不重复扣减共享账本() {
        RunBudget budget = new RunBudget(100, 60);
        budget.configureDelegation(0, 0);
        budget.beginDelegation();

        budget.addDelegationTokens(30);

        assertEquals(30L, budget.delegationUsedTokens());
        assertEquals(0L, budget.usedTokens(), "child 用量由 addTokens 唯一扣减，切片只做统计");
    }

    @Test
    void 拒绝原因映射到准入状态() {
        RunBudget budget = new RunBudget(100, 60);

        budget.markDelegationRejected("BUDGET");
        assertEquals("REJECTED_BUDGET", budget.delegationAdmission());

        budget.markDelegationRejected("POLICY");
        assertEquals("REJECTED_POLICY", budget.delegationAdmission());
    }

    @Test
    void 首次委派后开始计时且重复调用不重置起点() {
        RunBudget budget = new RunBudget(100, 60);
        budget.configureDelegation(0, 1);

        budget.beginDelegation();
        long first = budget.delegationElapsedMillis();
        budget.beginDelegation();

        assertTrue(budget.delegationElapsedMillis() >= first);
        assertTrue(budget.delegationAllowed(), "1 秒配额内仍允许委派");
    }
}
