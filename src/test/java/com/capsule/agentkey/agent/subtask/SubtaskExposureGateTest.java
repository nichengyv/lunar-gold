package com.capsule.agentkey.agent.subtask;

import com.capsule.agentkey.agent.run.PlanStep;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * G4-01：计划驱动暴露门控的离线判定。
 *
 * <p>覆盖两类信号：用户 prompt 里点名的文件，以及模型写入计划步骤标题的文件。
 * 判定只做确定性计数，因此这里不需要模型或工作区。
 */
class SubtaskExposureGateTest {

    @Test
    void exposesWhenPromptNamesTwoDistinctFiles() {
        String prompt = "请只读调查两个独立模块：\n模块 A：src/billing/InvoicePolicy.java\n"
                + "模块 B：src/billing/RoundingPolicy.java";
        assertTrue(SubtaskExposureGate.shouldExpose(prompt, List.of()));
        assertEquals(2, SubtaskExposureGate.distinctPathCount(prompt, List.of()));
    }

    @Test
    void hidesForSingleFileTask() {
        String prompt = "请读取工作区中的 src/config/TimeoutConfig.java，说明每个常量的名称、字面值和所在行号。";
        assertFalse(SubtaskExposureGate.shouldExpose(prompt, List.of()));
        assertEquals(1, SubtaskExposureGate.distinctPathCount(prompt, List.of()));
    }

    @Test
    void hidesWhenNoPathMentioned() {
        assertFalse(SubtaskExposureGate.shouldExpose("帮我看看这个项目是做什么的", List.of()));
        assertFalse(SubtaskExposureGate.shouldExpose(null, null));
        assertFalse(SubtaskExposureGate.shouldExpose("", List.of()));
    }

    @Test
    void repeatedSamePathCountsOnce() {
        String prompt = "src/config/TimeoutConfig.java 里有哪些常量？"
                + "只回答 src/config/TimeoutConfig.java，不要看别的文件。";
        assertEquals(1, SubtaskExposureGate.distinctPathCount(prompt, List.of()));
        assertFalse(SubtaskExposureGate.shouldExpose(prompt, List.of()));
    }

    @Test
    void planStepCanCompleteTheSecondPath() {
        String prompt = "请调查支付模块的两个契约类，不要修改文件。";
        assertFalse(SubtaskExposureGate.shouldExpose(prompt, List.of()));

        List<PlanStep> plan = List.of(
                new PlanStep("读取 src/payment/PaymentContract.java 的全部常量", "pending"),
                new PlanStep("读取 src/payment/LedgerContract.java 的全部常量", "pending"));
        assertTrue(SubtaskExposureGate.shouldExpose(prompt, plan));
    }

    @Test
    void planPathOverlappingPromptDoesNotDoubleCount() {
        String prompt = "请看 src/payment/PaymentContract.java";
        List<PlanStep> plan = List.of(
                new PlanStep("读取 ./src/payment/PaymentContract.java", "in_progress"),
                new PlanStep("整理结论", "pending"));
        assertEquals(1, SubtaskExposureGate.distinctPathCount(prompt, plan));
        assertFalse(SubtaskExposureGate.shouldExpose(prompt, plan));
    }

    @Test
    void handlesLineSuffixQuotesBackticksAndChinesePunctuation() {
        String prompt = "请核对 `src/auth/TokenPolicy.java`:12 与 \"src/auth/SessionPolicy.java\"，"
                + "以及（src/auth/TokenPolicy.java）里的常量。";
        assertEquals(2, SubtaskExposureGate.distinctPathCount(prompt, List.of()));
        assertTrue(SubtaskExposureGate.shouldExpose(prompt, List.of()));
    }

    @Test
    void ignoresUrlsAndVersionLikeTokens() {
        String prompt = "参考 https://example.com/docs/a.html 的说明，读取 src/config/app.yml 的配置。";
        assertEquals(1, SubtaskExposureGate.distinctPathCount(prompt, List.of()));
        assertFalse(SubtaskExposureGate.shouldExpose(prompt, List.of()));

        assertEquals(0, SubtaskExposureGate.distinctPathCount("升级到 1.2.3 版本并检查 v1.0 兼容性", List.of()));
    }

    @Test
    void extractPathsNormalizesSeparatorsAndCase() {
        assertEquals(List.of("src/a/b.java", "src/c/d.ts"),
                List.copyOf(SubtaskExposureGate.extractPaths("SRC\\A\\B.java 与 src/c/d.ts")));
    }
}
