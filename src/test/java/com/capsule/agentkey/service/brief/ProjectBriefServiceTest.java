package com.capsule.agentkey.service.brief;

import com.capsule.agentkey.client.AgentClient;
import com.capsule.agentkey.exception.BusinessException;
import com.capsule.agentkey.service.AgentPolicyResolver;
import com.capsule.agentkey.service.ApiKeyService;
import com.capsule.agentkey.service.WorkspaceFileService;
import com.capsule.agentkey.tool.ToolResult;
import com.capsule.agentkey.tool.WebFetchTool;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.mockito.ArgumentCaptor;
import org.springframework.test.util.ReflectionTestUtils;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 定向简报的核心约束：
 * 1. 只根据目标素材生成卡片；
 * 2. 追问只带本卡片的短上下文与只读检索结果；
 * 3. 卡片按用户/项目隔离，失效后不再可问。
 */
class ProjectBriefServiceTest {

    @TempDir
    Path workspace;

    private AgentClient agentClient;
    private ApiKeyService apiKeyService;
    private WebFetchTool webFetchTool;
    private ProjectBriefService service;

    @BeforeEach
    void setUp() throws Exception {
        agentClient = mock(AgentClient.class);
        apiKeyService = mock(ApiKeyService.class);
        webFetchTool = mock(WebFetchTool.class);
        when(apiKeyService.resolveProvider(anyLong(), any())).thenReturn("DEEPSEEK");
        when(apiKeyService.getDecryptedKey(anyLong(), anyString())).thenReturn("test-key");
        when(apiKeyService.chatBaseUrl(anyLong(), anyString()))
                .thenReturn("https://api.deepseek.com/v1");
        when(agentClient.callSync(anyString(), anyString(), anyList(), any()))
                .thenReturn("## 一句话概览\n示例简报");
        WorkspaceFileService fileService = new WorkspaceFileService();
        // 单元测试直接 new，没有 Spring 注入；补上与默认配置一致的读取/搜索上限
        ReflectionTestUtils.setField(fileService, "maxReadBytes", 102400);
        ReflectionTestUtils.setField(fileService, "maxSearchResults", 50);
        ReflectionTestUtils.setField(fileService, "maxListDepth", 8);
        ReflectionTestUtils.setField(fileService, "maxWriteBytes", 200000);
        service = new ProjectBriefService(agentClient, apiKeyService,
                new AgentPolicyResolver("deepseek-chat", ""), fileService, webFetchTool);
    }

    @Test
    @SuppressWarnings("unchecked")
    void 生成文件简报并在追问时只带本卡片的短上下文() throws Exception {
        Files.writeString(workspace.resolve("AuthService.java"),
                "class AuthService { void login(String token) {} }");

        ProjectBriefService.BriefCard card = service.create(
                7L, 3L, workspace.toString(), "AuthService.java", null, null);

        assertEquals("file", card.kind());
        assertEquals("AuthService.java", card.target());
        assertEquals("## 一句话概览\n示例简报", card.brief());
        assertTrue(card.filePath().startsWith(".lunargold/briefs/"));
        assertTrue(Files.exists(workspace.resolve(card.filePath())), "简报应写入项目目录");
        String document = Files.readString(workspace.resolve(card.filePath()));
        assertTrue(document.contains("项目简报"));
        assertTrue(document.contains("## 一句话概览"));

        ArgumentCaptor<List<ObjectNode>> captor = ArgumentCaptor.forClass(List.class);
        verify(agentClient).callSync(anyString(), anyString(), captor.capture(), any());
        String createSystem = captor.getValue().get(0).path("content").asText();
        assertTrue(createSystem.contains("30 秒内知道"));
        assertTrue(createSystem.contains("标注「推断」"));
        String material = captor.getValue().get(1).path("content").asText();
        assertTrue(material.contains("class AuthService"), "简报素材应包含目标文件内容");

        when(agentClient.callSync(anyString(), anyString(), anyList(), any()))
                .thenReturn("鉴权逻辑在 AuthService.java:1，登录入口是 login(token)。");

        ProjectBriefService.BriefAnswer answer = service.ask(
                7L, 3L, card.cardId(), "AuthService 的鉴权逻辑在哪里");

        assertTrue(answer.answer().contains("AuthService.java"));
        String appended = Files.readString(workspace.resolve(card.filePath()));
        assertTrue(appended.contains("## 追问记录"));
        assertTrue(appended.contains("### AuthService 的鉴权逻辑在哪里"));
        assertTrue(appended.contains("鉴权逻辑在 AuthService.java:1"));
        ArgumentCaptor<List<ObjectNode>> askCaptor = ArgumentCaptor.forClass(List.class);
        verify(agentClient, times(2)).callSync(anyString(), anyString(), askCaptor.capture(), any());
        List<ObjectNode> askMessages = askCaptor.getAllValues().get(1);

        assertEquals("system", askMessages.get(0).path("role").asText());
        String system = askMessages.get(0).path("content").asText();
        assertTrue(system.contains("只围绕当前目标回答技术细节"));
        assertTrue(system.contains("示例简报"), "追问应带上当前卡片的简报");
        String user = askMessages.get(askMessages.size() - 1).path("content").asText();
        assertTrue(user.contains("鉴权逻辑在哪里"));
        assertTrue(user.contains("AuthService.java"), "本地检索应带回命中的文件");
        assertFalse(system.contains("30 秒内知道"),
                "追问不应复用简报生成提示词");
    }

    @Test
    @SuppressWarnings("unchecked")
    void 多轮追问只保留最近三轮并压缩更早记忆() throws Exception {
        Files.writeString(workspace.resolve("OrderController.java"), "class OrderController {}");
        ProjectBriefService.BriefCard card = service.create(
                7L, 3L, workspace.toString(), "OrderController.java", null, null);

        for (int i = 0; i < 5; i++) {
            service.ask(7L, 3L, card.cardId(), "第" + i + "个问题：订单下单链路在哪里");
        }

        ArgumentCaptor<List<ObjectNode>> captor = ArgumentCaptor.forClass(List.class);
        verify(agentClient, times(6)).callSync(anyString(), anyString(), captor.capture(), any());
        List<ObjectNode> lastAsk = captor.getAllValues().get(5);
        String system = lastAsk.get(0).path("content").asText();

        assertTrue(system.contains("更早追问的短记忆"), "超过三轮后应出现压缩记忆");
        assertEquals(1 + 3 * 2 + 1, lastAsk.size(),
                "上下文只保留 system + 最近三轮问答 + 本轮问题");
    }

    @Test
    void 网页目标不需要工作区也能生成卡片() {
        when(webFetchTool.execute(any()))
                .thenReturn(ToolResult.ok("【网页内容】\nURL: https://example.com/doc\n\n正文内容"));

        ProjectBriefService.BriefCard card = service.create(
                7L, 3L, workspace.toString(), "https://example.com/doc", null, null);

        assertEquals("url", card.kind());
        assertEquals("https://example.com/doc", card.target());
        assertTrue(Files.exists(workspace.resolve(card.filePath())));
    }

    @Test
    void 越界路径与失效卡片都被拒绝() throws Exception {
        Files.writeString(workspace.resolve("App.java"), "class App {}");
        ProjectBriefService.BriefCard card = service.create(
                7L, 3L, workspace.toString(), "App.java", null, null);

        assertThrows(BusinessException.class, () -> service.create(
                7L, 3L, workspace.toString(), "../secret.txt", null, null));
        assertThrows(BusinessException.class,
                () -> service.ask(8L, 3L, card.cardId(), "换个用户问"));

        service.release(7L, 3L, card.cardId());
        assertThrows(BusinessException.class,
                () -> service.ask(7L, 3L, card.cardId(), "释放后还能问吗"));
    }
}
