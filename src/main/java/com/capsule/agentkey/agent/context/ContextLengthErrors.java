package com.capsule.agentkey.agent.context;

import java.util.List;
import java.util.Locale;

/**
 * A2-P1：判断一次模型调用失败是否属于「上下文超长」。
 *
 * <p>只有这一种错误值得压缩后重试；鉴权（401/403）、限流（429）、服务端（5xx）、
 * 网络中断与工具错误重试只会白烧一次调用。
 */
public final class ContextLengthErrors {

    /** 各 provider 的上下文超长特征串（小写匹配） */
    private static final List<String> SIGNATURES = List.of(
            "context_length_exceeded",
            "maximum context length",
            "context length",
            "context window",
            "prompt is too long",
            "too many tokens",
            "reduce the length of the messages");

    /** 命中这些特征时一律不重试：不是上下文问题 */
    private static final List<String> NON_RETRYABLE = List.of(
            "invalid api key",
            "unauthorized",
            "forbidden",
            "authentication",
            "rate limit",
            "too many requests",
            "insufficient quota",
            "overloaded",
            "bad gateway",
            "service unavailable",
            "gateway timeout");

    private ContextLengthErrors() {
    }

    /**
     * @param error 模型调用抛出的异常（会沿 cause 链逐层匹配）
     * @return true 表示属于上下文超长，可压缩后重试
     */
    public static boolean isContextLengthError(Throwable error) {
        return matches(error);
    }

    /** 供测试与日志复用的文本判定 */
    public static boolean matches(String message) {
        if (message == null || message.isBlank()) {
            return false;
        }
        String text = message.toLowerCase(Locale.ROOT);
        for (String blocked : NON_RETRYABLE) {
            if (text.contains(blocked)) {
                return false;
            }
        }
        for (String signature : SIGNATURES) {
            if (text.contains(signature)) {
                return true;
            }
        }
        return false;
    }

    private static boolean matches(Throwable error) {
        Throwable current = error;
        int depth = 0;
        while (current != null && depth < 6) {
            if (matches(current.getMessage())) {
                return true;
            }
            if (current.getCause() == current) {
                break;
            }
            current = current.getCause();
            depth++;
        }
        return false;
    }
}
