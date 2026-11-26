package com.capsule.agentkey.controller;

import com.capsule.agentkey.exception.GlobalExceptionHandler;
import com.capsule.agentkey.service.desktop.LocalTokenService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.Mockito;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.RequestPostProcessor;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * R8e 回归：桌面端本地令牌接口的来源白名单与回环限制。
 *
 * <p>此前内置浏览器用 5174 端口访问时因 Origin 不在白名单拿到 403，
 * 前端表现为「没能连上助手」；这里把三种放行/拒绝路径固化成单测，避免回归。
 */
class DesktopTokenControllerOriginTest {

    private static final String WHITELIST =
            "http://localhost:5173,http://127.0.0.1:5173";
    private static final String TOKEN = "dev-token-123";

    private MockMvc mockMvc;

    @BeforeEach
    void setUp() {
        LocalTokenService tokenService = Mockito.mock(LocalTokenService.class);
        when(tokenService.token()).thenReturn(TOKEN);
        DesktopTokenController controller =
                new DesktopTokenController(tokenService, true, WHITELIST);
        mockMvc = MockMvcBuilders.standaloneSetup(controller)
                .setControllerAdvice(new GlobalExceptionHandler())
                .build();
    }

    private RequestPostProcessor remoteAddr(String addr) {
        return request -> {
            ((MockHttpServletRequest) request).setRemoteAddr(addr);
            return request;
        };
    }

    @Test
    void loopbackWithWhitelistedOriginReturnsToken() throws Exception {
        mockMvc.perform(get("/api/desktop/token")
                        .with(remoteAddr("127.0.0.1"))
                        .header("Origin", "http://localhost:5173"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.token").value(TOKEN));
    }

    @Test
    void loopbackWithoutOriginReturnsToken() throws Exception {
        mockMvc.perform(get("/api/desktop/token").with(remoteAddr("127.0.0.1")))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.token").value(TOKEN));
    }

    @Test
    void loopbackWithNonWhitelistedOriginIsForbidden() throws Exception {
        mockMvc.perform(get("/api/desktop/token")
                        .with(remoteAddr("127.0.0.1"))
                        .header("Origin", "http://localhost:5174"))
                .andExpect(status().isForbidden());
    }

    @Test
    void nonLoopbackRemoteAddressIsForbidden() throws Exception {
        mockMvc.perform(get("/api/desktop/token").with(remoteAddr("10.0.0.5")))
                .andExpect(status().isForbidden());
    }
}
