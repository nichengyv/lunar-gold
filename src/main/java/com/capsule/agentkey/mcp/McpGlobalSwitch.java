package com.capsule.agentkey.mcp;

import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.context.event.ApplicationStartedEvent;
import org.springframework.context.event.EventListener;
import org.springframework.stereotype.Component;

/**
 * MCP 全局开关（逻辑层面）。
 *
 * Spring AI MCP stdio 连接启动后没有官方 API 动态关闭——
 * 所以开关只控制「工具是否暴露给模型」：关掉后已注册的 MCP 工具仍然存在，
 * 但 McpToolBridge.invoke() 直接拒绝，ToolRegistry 返回失败给模型。
 *
 * <p>桌面端支持用户在设置页动态增删 MCP Server，不再依赖 Spring AI 静态自动配置
 * {@code spring.ai.mcp.client.enabled:false} 的旧默认值：默认启用，仅在显式配置关闭
 * （{@code agent.mcp.enabled=false} 或 {@code MCP_ENABLED=false}）时初始化为禁用。</p>
 */
@Component
@Slf4j
public class McpGlobalSwitch {

    @Value("${agent.mcp.enabled:${MCP_ENABLED:true}}")
    private boolean configuredEnabled = true;

    /** 默认启用；启动时再按显式配置覆盖 */
    private volatile boolean enabled = true;

    /** McpController / McpToolBridge 都能读 */
    public boolean isEnabled() {
        return enabled;
    }

    public void setEnabled(boolean enabled) {
        this.enabled = enabled;
        log.info("MCP 全局开关已 {}", enabled ? "启用" : "禁用");
    }

    /** 启动时按显式配置初始化，未配置时保持默认启用。 */
    @EventListener(ApplicationStartedEvent.class)
    public void init() {
        this.enabled = configuredEnabled;
        log.info("MCP 全局开关初始化：{}", enabled ? "启用" : "禁用");
    }
}
