package com.capsule.agentkey.agent.context;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * R8c：确定性 token 估算。
 */
class TokenEstimatorTest {

    @Test
    void 空串与null为0() {
        assertEquals(0, TokenEstimator.estimate(null));
        assertEquals(0, TokenEstimator.estimate(""));
    }

    @Test
    void 中文与全角标点按一字一token() {
        assertEquals(2, TokenEstimator.estimate("中文"));
        assertEquals(1, TokenEstimator.estimate("，"));
        assertEquals(3, TokenEstimator.estimate("你好！"));
    }

    @Test
    void 非CJK按3点5字符一token向上取整() {
        assertEquals(1, TokenEstimator.estimate("a"));
        assertEquals(2, TokenEstimator.estimate("abcd"));
        assertEquals(3, TokenEstimator.estimate("abcdefgh"));
    }

    @Test
    void 中英混排分段累加() {
        assertEquals(2, TokenEstimator.estimate("中ab"));
    }

    @Test
    void 消息列表按content累加() {
        ObjectMapper mapper = new ObjectMapper();
        ObjectNode first = mapper.createObjectNode().put("role", "user").put("content", "中文");
        ObjectNode second = mapper.createObjectNode().put("role", "assistant").put("content", "abcd");

        assertEquals(4, TokenEstimator.estimateMessages(List.of(first, second)));
        assertEquals(0, TokenEstimator.estimateMessages(List.of()));
    }
}
