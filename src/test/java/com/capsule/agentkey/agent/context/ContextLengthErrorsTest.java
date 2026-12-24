package com.capsule.agentkey.agent.context;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * A2-P1：只有「上下文超长」才值得压缩重试。
 *
 * <p>误判的代价是一次白烧的模型调用与更长的等待，所以鉴权、限流、服务端错误必须排除。
 */
class ContextLengthErrorsTest {

    @Test
    void 识别OpenAI与Anthropic的超长错误() {
        assertTrue(ContextLengthErrors.matches(
                "400 Bad Request: This model's maximum context length is 128000 tokens. "
                        + "code=context_length_exceeded"));
        assertTrue(ContextLengthErrors.matches(
                "prompt is too long: 210000 tokens > 200000 maximum"));
        assertTrue(ContextLengthErrors.matches(
                "This request would exceed the context window of the model"));
        assertTrue(ContextLengthErrors.matches(
                "Error: too many tokens, please reduce the length of the messages"));
    }

    @Test
    void 鉴权限流与服务端错误不重试() {
        assertFalse(ContextLengthErrors.matches("401 Unauthorized: invalid api key"));
        assertFalse(ContextLengthErrors.matches("403 Forbidden: no permission"));
        assertFalse(ContextLengthErrors.matches("429 Too Many Requests: rate limit exceeded"));
        assertFalse(ContextLengthErrors.matches("503 Service Unavailable: overloaded"));
        assertFalse(ContextLengthErrors.matches("504 gateway timeout"));
        assertFalse(ContextLengthErrors.matches(""));
        assertFalse(ContextLengthErrors.matches(null));
    }

    @Test
    void 沿cause链识别包装后的错误() {
        Throwable wrapped = new RuntimeException("model call failed",
                new IllegalStateException("maximum context length exceeded"));

        assertTrue(ContextLengthErrors.isContextLengthError(wrapped));
        assertFalse(ContextLengthErrors.isContextLengthError(
                new RuntimeException("model call failed", new IllegalStateException("socket closed"))));
    }
}
