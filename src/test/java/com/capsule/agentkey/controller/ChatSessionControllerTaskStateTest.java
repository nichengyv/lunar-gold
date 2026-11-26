package com.capsule.agentkey.controller;

import com.capsule.agentkey.agent.run.PlanStep;
import com.capsule.agentkey.entity.ChatMessage;
import com.capsule.agentkey.exception.GlobalExceptionHandler;
import com.capsule.agentkey.service.AgentRunService;
import com.capsule.agentkey.service.ChatService;
import com.capsule.agentkey.service.ProjectService;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import java.util.List;
import java.util.Optional;

import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * R8d：会话任务态接口。任务态只用于「上一任务未完成」提示与显式清除。
 */
class ChatSessionControllerTaskStateTest {

    private final ChatService chatService = mock(ChatService.class);
    private final ProjectService projectService = mock(ProjectService.class);
    private final AgentRunService agentRunService = mock(AgentRunService.class);
    private final MockMvc mockMvc = MockMvcBuilders
            .standaloneSetup(new ChatSessionController(chatService, projectService, agentRunService))
            .setControllerAdvice(new GlobalExceptionHandler())
            .build();

    @AfterEach
    void clearContext() {
        SecurityContextHolder.clearContext();
    }

    @Test
    void 存在未完成步骤时返回目标与步骤() throws Exception {
        login(7L);
        when(chatService.getHistory(3L, 7L)).thenReturn(List.of(user("把登录接口改完")));
        when(agentRunService.latestSessionTask(7L, 3L)).thenReturn(Optional.of(
                new AgentRunService.SessionTaskSnapshot("RUNNING", null,
                        List.of(new PlanStep("定位", "completed"), new PlanStep("修复", "in_progress")))));

        mockMvc.perform(get("/api/agent/sessions/3/task-state"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.objective").value("把登录接口改完"))
                .andExpect(jsonPath("$.data.status").value("RUNNING"))
                .andExpect(jsonPath("$.data.unfinished").value(false))
                .andExpect(jsonPath("$.data.steps[1].status").value("in_progress"));
    }

    @Test
    void 没有未完成任务时返回空数据() throws Exception {
        login(7L);
        when(chatService.getHistory(3L, 7L)).thenReturn(List.of());
        when(agentRunService.latestSessionTask(7L, 3L)).thenReturn(Optional.empty());

        mockMvc.perform(get("/api/agent/sessions/3/task-state"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data").doesNotExist());
    }

    @Test
    void 清除接口把归属用户与会话传给服务() throws Exception {
        login(7L);

        mockMvc.perform(delete("/api/agent/sessions/3/task-state"))
                .andExpect(status().isOk());

        verify(agentRunService).clearSessionTaskState(7L, 3L);
    }

    private void login(Long userId) {
        var auth = new UsernamePasswordAuthenticationToken(userId, null);
        auth.setDetails("local-token");
        SecurityContextHolder.getContext().setAuthentication(auth);
    }

    private ChatMessage user(String content) {
        ChatMessage message = new ChatMessage();
        message.setRole(ChatMessage.MessageRole.USER);
        message.setContent(content);
        return message;
    }
}
