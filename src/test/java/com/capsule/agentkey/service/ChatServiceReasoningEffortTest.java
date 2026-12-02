package com.capsule.agentkey.service;

import com.capsule.agentkey.client.ModelCapabilityRegistry;
import com.capsule.agentkey.dto.ChatSessionStats;
import com.capsule.agentkey.entity.ChatSession;
import com.capsule.agentkey.repository.ChatMessageRepository;
import com.capsule.agentkey.repository.ChatSessionRepository;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;

import java.util.List;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * RE-03：会话诊断里的推理强度观测。
 *
 * <p>锁定的口径：请求值一定记录；只有模型真的支持且档位非自动时，
 * 才记录线路参数名与值；自动档或模型不支持时两个字段必须为 null，
 * 表示「确实没发参数」，不能伪造成已生效。
 */
class ChatServiceReasoningEffortTest {

    private static final long SESSION_ID = 7L;
    private static final long USER_ID = 1L;

    private ChatService serviceFor(ChatSession session) {
        ChatService service = new ChatService();
        ChatSessionRepository sessionRepo = mock(ChatSessionRepository.class);
        ChatMessageRepository messageRepo = mock(ChatMessageRepository.class);
        when(sessionRepo.findById(SESSION_ID)).thenReturn(Optional.of(session));
        when(messageRepo.findBySessionIdOrderByCreateTimeAsc(SESSION_ID)).thenReturn(List.of());
        ReflectionTestUtils.setField(service, "sessionRepo", sessionRepo);
        ReflectionTestUtils.setField(service, "messageRepo", messageRepo);
        ReflectionTestUtils.setField(service, "mapper", new ObjectMapper());
        ReflectionTestUtils.setField(service, "capabilityRegistry", new ModelCapabilityRegistry(null));
        return service;
    }

    private ChatSession session(String model, String effort) {
        ChatSession session = new ChatSession();
        session.setId(SESSION_ID);
        session.setUserId(USER_ID);
        session.setModel(model);
        session.setReasoningEffort(effort);
        return session;
    }

    @Test
    void 支持推理强度的模型记录请求值与实际线路参数() {
        ChatSessionStats stats = serviceFor(session("deepseek-chat", "HIGH")).aggregateStats(SESSION_ID, USER_ID);

        assertEquals("HIGH", stats.getOverview().getReasoningEffort());
        assertEquals("reasoning_effort", stats.getOverview().getReasoningWireParameter());
        assertEquals("high", stats.getOverview().getReasoningWireValue());
    }

    @Test
    void 自动档不记录线路参数() {
        ChatSessionStats stats = serviceFor(session("deepseek-chat", "AUTO")).aggregateStats(SESSION_ID, USER_ID);

        assertEquals("AUTO", stats.getOverview().getReasoningEffort());
        assertNull(stats.getOverview().getReasoningWireParameter());
        assertNull(stats.getOverview().getReasoningWireValue());
    }

    @Test
    void 不支持推理强度的模型不记录线路参数() {
        ChatSessionStats stats = serviceFor(session("third-party-model", "HIGH")).aggregateStats(SESSION_ID, USER_ID);

        assertEquals("HIGH", stats.getOverview().getReasoningEffort());
        assertNull(stats.getOverview().getReasoningWireParameter());
        assertNull(stats.getOverview().getReasoningWireValue());
    }

    @Test
    void 会话未存推理强度时按自动处理() {
        ChatSessionStats stats = serviceFor(session("deepseek-chat", null)).aggregateStats(SESSION_ID, USER_ID);

        assertEquals("AUTO", stats.getOverview().getReasoningEffort());
        assertNull(stats.getOverview().getReasoningWireParameter());
    }
}
