package com.capsule.agentkey.tool;

import com.capsule.agentkey.config.Capability;
import com.capsule.agentkey.service.AgentPolicy;
import com.capsule.agentkey.service.CapabilityService;
import com.fasterxml.jackson.databind.JsonNode;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.Test;
import org.springframework.context.ApplicationContext;
import org.springframework.mock.env.MockEnvironment;

import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;

class ToolRegistryTest {

    @Test
    void 云端跳过本地命令和MCP工具但保留通用工具() {
        ToolRegistry registry = registry("cloud");

        assertFalse(registry.register(tool("read_file", Capability.LOCAL_WORKSPACE)));
        assertFalse(registry.register(tool("run_command", Capability.COMMAND_EXEC)));
        assertFalse(registry.register(tool("mcp_filesystem_read_file", Capability.MCP_READ)));
        assertFalse(registry.register(tool("mcp_filesystem_write_file", Capability.MCP_WRITE)));
        assertTrue(registry.register(tool("web_search", null)));

        assertFalse(registry.hasTool("read_file"));
        assertFalse(registry.hasTool("run_command"));
        assertFalse(registry.hasTool("mcp_filesystem_read_file"));
        assertFalse(registry.hasTool("mcp_filesystem_write_file"));
        assertTrue(registry.hasTool("web_search"));

        ToolResult result = registry.dispatch("read_file", "{}", null);
        assertFalse(result.isSuccess());
        assertEquals("未知工具: read_file", result.getError());
    }

    @Test
    void 桌面端注册本地命令和MCP工具() {
        ToolRegistry registry = registry("desktop");

        assertTrue(registry.register(tool("read_file", Capability.LOCAL_WORKSPACE)));
        assertTrue(registry.register(tool("run_command", Capability.COMMAND_EXEC)));
        assertTrue(registry.register(tool("mcp_filesystem_read_file", Capability.MCP_READ)));
        assertTrue(registry.register(tool("mcp_filesystem_write_file", Capability.MCP_WRITE)));
        assertTrue(registry.register(tool("web_search", null)));

        assertEquals(5, registry.getAllTools().size());
    }

    @Test
    void 只读工具可并行_MCP与fallback按串行处理() {
        ToolRegistry registry = registry("desktop");
        registry.register(tool("read_file", Capability.LOCAL_WORKSPACE, true, "builtin", false));
        registry.register(tool("mcp_read", Capability.MCP_READ, true, "mcp", false));
        registry.register(tool("read_fallback", null, true, "builtin", true));
        registry.register(tool("write_file", null, false, "builtin", false));

        assertTrue(registry.isReadOnly("read_file"));
        assertFalse(registry.isReadOnly("mcp_read"), "MCP 工具副作用不可判定，按串行处理");
        assertFalse(registry.isReadOnly("read_fallback"), "fallback 工具按串行处理");
        assertFalse(registry.isReadOnly("write_file"));
        assertFalse(registry.isReadOnly("missing_tool"));
    }

    @Test
    void 注销工具时同步清理fallback映射() {
        ToolRegistry registry = registry("desktop");
        registry.register(tool("read_file", Capability.LOCAL_WORKSPACE));
        registry.register(tool("mcp_demo_read", Capability.MCP_READ, true, "mcp", true));
        registry.addFallback("read_file", "mcp_demo_read");
        assertTrue(registry.hasFallback("read_file"));

        assertTrue(registry.unregister("mcp_demo_read"));

        assertFalse(registry.hasTool("mcp_demo_read"));
        assertFalse(registry.hasFallback("read_file"), "已关闭的 fallback 不能留在 dispatch 链里");
        assertFalse(registry.unregister("mcp_demo_read"), "重复注销返回 false");
    }

    @Test
    void 编程会话不向模型暴露生活类工具() {
        ToolRegistry registry = registry("desktop");
        registry.register(tool("read_file", Capability.LOCAL_WORKSPACE));
        registry.register(tool("write_file", null));
        registry.register(tool("web_search", null));
        registry.register(tool("get_current_weather", null));
        registry.register(tool("get_current_time", null));
        registry.register(tool("calculator", null));

        var callbackNames = registry.buildToolCallbacks(AgentPolicy.Permission.FULL).stream()
                .map(cb -> cb.getToolDefinition().name()).toList();
        assertTrue(callbackNames.contains("read_file"));
        assertTrue(callbackNames.contains("write_file"));
        assertFalse(callbackNames.contains("get_current_weather"));
        assertFalse(callbackNames.contains("get_current_time"));
        assertFalse(callbackNames.contains("calculator"));

        var rankedNames = registry.buildRankedToolCallbacks("写一个 Java 工具类", AgentPolicy.Permission.FULL).stream()
                .map(cb -> cb.getToolDefinition().name()).toList();
        assertTrue(rankedNames.contains("read_file"));
        assertFalse(rankedNames.contains("get_current_weather"));
        assertFalse(rankedNames.contains("get_current_time"));
        assertFalse(rankedNames.contains("calculator"));
    }

    private ToolRegistry registry(String profile) {
        MockEnvironment environment = new MockEnvironment();
        environment.setActiveProfiles(profile);
        return new ToolRegistry(mock(ApplicationContext.class), new SimpleMeterRegistry(),
                new CapabilityService(environment));
    }

    private BaseTool tool(String name, Capability requiredCapability) {
        return tool(name, requiredCapability, false, "builtin", false);
    }

    private BaseTool tool(String name, Capability requiredCapability, boolean readOnly,
                          String source, boolean fallback) {
        return new BaseTool() {
            @Override
            public String getName() {
                return name;
            }

            @Override
            public String getDescription() {
                return name;
            }

            @Override
            public Map<String, Object> getParametersSchema() {
                return Map.of("type", "object");
            }

            @Override
            public ToolResult execute(JsonNode arguments) {
                return ToolResult.ok("ok");
            }

            @Override
            public Capability requiredCapability() {
                return requiredCapability;
            }

            @Override
            public boolean readOnly() {
                return readOnly;
            }

            @Override
            public String source() {
                return source;
            }

            @Override
            public boolean isFallback() {
                return fallback;
            }
        };
    }
}
