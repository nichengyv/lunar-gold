package com.capsule.agentkey.agent.subtask;

import com.capsule.agentkey.exception.TokenBudgetExceededException;

import java.util.concurrent.TimeoutException;

/**
 * G2-02：子 Run 失败分类的纯函数。
 *
 * <p>只回答“这次失败是什么形态”，不决定是否重试：重试策略（只读角色、次数上限、
 * checkpoint、取消与预算）由 {@link SubtaskRunCoordinator} 持有。抽成无状态工具，
 * 便于对 cause 链规则做独立单测，避免把判定散落在协调器里。
 */
public final class SubtaskFailureClassifier {

    /** G2-02：写入 child Run 的中断原因码；重试前必须命中它才会被允许 */
    public static final String CODE_PROVIDER_STALL_AFTER_PARTIAL =
            "CHILD_PROVIDER_STALL_AFTER_PARTIAL";

    public enum Kind {
        /** 已输出部分内容后供应商流中断（空闲超时），是唯一可考虑重试的形态 */
        PROVIDER_STALL_AFTER_PARTIAL,
        /** 还没产出任何正文就失败：重试大概率同样失败，不做恢复 */
        PROVIDER_ERROR_BEFORE_PARTIAL,
        /** 子 Run 自身预算超限：重试会立即再次超限 */
        CHILD_BUDGET_EXCEEDED,
        /** 其他异常（工具错误、持久化失败等） */
        OTHER
    }

    private SubtaskFailureClassifier() {
    }

    /**
     * @param error         子 Run 执行异常；null 视为 OTHER
     * @param partialOutput 子 Run 是否已经输出过非空正文
     */
    public static Kind classify(Throwable error, boolean partialOutput) {
        if (error == null) {
            return Kind.OTHER;
        }
        if (contains(error, TimeoutException.class)) {
            return partialOutput
                    ? Kind.PROVIDER_STALL_AFTER_PARTIAL
                    : Kind.PROVIDER_ERROR_BEFORE_PARTIAL;
        }
        if (contains(error, TokenBudgetExceededException.class)) {
            return Kind.CHILD_BUDGET_EXCEEDED;
        }
        return Kind.OTHER;
    }

    private static boolean contains(Throwable error, Class<? extends Throwable> type) {
        Throwable current = error;
        // 自引用 cause 会死循环；逐层检查即可，不做深拷贝
        for (int depth = 0; current != null && depth < 32; depth++) {
            if (type.isInstance(current)) {
                return true;
            }
            if (current.getCause() == current) {
                break;
            }
            current = current.getCause();
        }
        return false;
    }
}
