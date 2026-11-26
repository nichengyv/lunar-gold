package com.capsule.agentkey.tool;

import com.capsule.agentkey.service.WebSearchSettingsService;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import java.util.concurrent.atomic.AtomicBoolean;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * web_search：Key 由用户设置解析，缺 Key 时给出可操作提示。
 */
class SearchToolTest {

    private static final long USER_ID = 9L;
    private final ObjectMapper mapper = new ObjectMapper();

    @AfterEach
    void tearDown() {
        WorkspaceContext.clear();
    }

    @Test
    void 缺少Key时返回设置引导而不是发起搜索() {
        WebSearchSettingsService settings = mock(WebSearchSettingsService.class);
        when(settings.resolveKey(USER_ID)).thenReturn("");
        WorkspaceContext.set(USER_ID, 1L, new AtomicBoolean(false));

        ToolResult result = new SearchTool(settings).execute(arguments("最新新闻"));

        assertFalse(result.isSuccess());
        assertTrue(result.getError().contains("Tavily Key"));
        verify(settings).resolveKey(USER_ID);
    }

    @Test
    void 无用户上下文时按配置Key解析() {
        WebSearchSettingsService settings = mock(WebSearchSettingsService.class);
        when(settings.resolveKey(null)).thenReturn("");
        WorkspaceContext.clear();

        ToolResult result = new SearchTool(settings).execute(arguments("测试"));

        assertFalse(result.isSuccess());
        verify(settings).resolveKey(null);
    }

    @Test
    void isAvailable只反映是否配置Key() {
        WebSearchSettingsService settings = mock(WebSearchSettingsService.class);
        WorkspaceContext.set(USER_ID, 1L, new AtomicBoolean(false));
        SearchTool tool = new SearchTool(settings);

        when(settings.state(USER_ID)).thenReturn(new WebSearchSettingsService.State(false, false, false));
        assertFalse(tool.isAvailable());

        when(settings.state(USER_ID)).thenReturn(new WebSearchSettingsService.State(false, true, false));
        assertTrue(tool.isAvailable());
    }

    private ObjectNode arguments(String query) {
        return mapper.createObjectNode().put("query", query).put("max_results", 3);
    }
}
