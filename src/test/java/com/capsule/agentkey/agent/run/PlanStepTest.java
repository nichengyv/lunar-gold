package com.capsule.agentkey.agent.run;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 步骤状态判定的唯一口径。
 *
 * <p>这条规则此前被抄在收口判定、任务态注入、计划收尾、变更归属四个地方，
 * 其中两处漏了 aborted，导致「计划 4/5 却报 COMPLETED」。这里锁住语义。
 */
class PlanStepTest {

    @Test
    void 未完成口径包含aborted但不包含completed() {
        assertTrue(PlanStep.isUnfinishedStatus("pending"));
        assertTrue(PlanStep.isUnfinishedStatus("in_progress"));
        assertTrue(PlanStep.isUnfinishedStatus("aborted"));
        assertFalse(PlanStep.isUnfinishedStatus("completed"));
        assertFalse(PlanStep.isUnfinishedStatus(null));
    }

    @Test
    void 推进中口径不包含aborted() {
        assertTrue(PlanStep.isActiveStatus("pending"));
        assertTrue(PlanStep.isActiveStatus("in_progress"));
        assertFalse(PlanStep.isActiveStatus("aborted"));
        assertFalse(PlanStep.isActiveStatus("completed"));
    }

    @Test
    void 派生判定不得写入计划JSON() throws Exception {
        // 计划 JSON 会被落库并跨版本读取，多出一个派生字段就会破坏历史格式
        String json = new ObjectMapper().writeValueAsString(new PlanStep("实现", "aborted", "s1", null));
        assertEquals("{\"title\":\"实现\",\"status\":\"aborted\",\"id\":\"s1\"}", json);
    }
}
