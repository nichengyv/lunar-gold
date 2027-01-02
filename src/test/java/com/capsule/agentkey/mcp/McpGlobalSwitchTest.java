package com.capsule.agentkey.mcp;

import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class McpGlobalSwitchTest {

    @Test
    void 默认启用不依赖旧静态配置() {
        McpGlobalSwitch sw = new McpGlobalSwitch();

        assertTrue(sw.isEnabled());
        sw.init();
        assertTrue(sw.isEnabled());
    }

    @Test
    void 仅显式配置关闭时初始化为禁用() {
        McpGlobalSwitch sw = new McpGlobalSwitch();
        ReflectionTestUtils.setField(sw, "configuredEnabled", false);

        sw.init();

        assertFalse(sw.isEnabled());
    }
}
