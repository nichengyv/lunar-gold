package com.capsule.agentkey.agent.subtask;

import com.capsule.agentkey.exception.TokenBudgetExceededException;
import org.junit.jupiter.api.Test;

import java.util.concurrent.TimeoutException;

import static org.junit.jupiter.api.Assertions.assertEquals;

/** G2-02：失败分类的 cause 链规则。 */
class SubtaskFailureClassifierTest {

    @Test
    void 部分输出后的空闲超时判为可重试中断() {
        RuntimeException wrapped = new RuntimeException("stream failed",
                new TimeoutException("Did not observe any item within 60s"));

        assertEquals(SubtaskFailureClassifier.Kind.PROVIDER_STALL_AFTER_PARTIAL,
                SubtaskFailureClassifier.classify(wrapped, true));
    }

    @Test
    void 没有部分输出的超时不判为可重试() {
        assertEquals(SubtaskFailureClassifier.Kind.PROVIDER_ERROR_BEFORE_PARTIAL,
                SubtaskFailureClassifier.classify(new TimeoutException("idle"), false));
    }

    @Test
    void token超限归类为预算超限() {
        assertEquals(SubtaskFailureClassifier.Kind.CHILD_BUDGET_EXCEEDED,
                SubtaskFailureClassifier.classify(
                        new TokenBudgetExceededException(120, 100), true));
    }

    @Test
    void 普通异常与空异常归为其他() {
        assertEquals(SubtaskFailureClassifier.Kind.OTHER,
                SubtaskFailureClassifier.classify(new IllegalStateException("工具不可用"), true));
        assertEquals(SubtaskFailureClassifier.Kind.OTHER,
                SubtaskFailureClassifier.classify(null, true));
    }

    @Test
    void 自引用cause不会死循环() {
        RuntimeException selfReferencing = new RuntimeException("自引用") {
            @Override
            public synchronized Throwable getCause() {
                return this;
            }
        };

        assertEquals(SubtaskFailureClassifier.Kind.OTHER,
                SubtaskFailureClassifier.classify(selfReferencing, true));
    }
}
