package com.capsule.agentkey.controller;

import com.capsule.agentkey.config.Capability;
import com.capsule.agentkey.config.RequiresCapability;
import com.capsule.agentkey.dto.ApiResponse;
import com.capsule.agentkey.exception.BusinessException;
import com.capsule.agentkey.exception.ErrorCode;
import com.capsule.agentkey.mcp.McpGlobalSwitch;
import com.capsule.agentkey.mcp.McpHealthMonitor;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.web.bind.annotation.*;

import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import io.modelcontextprotocol.client.McpSyncClient;

/**
 * 第五十二批：MCP 健康状态接口。
 * 第六十七批扩展：加全局开关接口。
 *
 * GET /api/mcp/status —— 所有 MCP server 健康快照 + 全局开关状态
 * PUT /api/mcp/enabled —— 全局开关（逻辑层面：关掉后 MCP 工具不暴露给模型）
 *
 * <p>响应统一包装为 {@link ApiResponse}，与前端 api/mcp.ts 的 unwrap 协议保持一致；
 * status.enabled 直接反映用户全局开关，不再被「当前是否有静态 client」掩盖。</p>
 */
@RestController
@RequestMapping("/api/mcp")
@RequiredArgsConstructor
@Slf4j
public class McpController {

    private final McpHealthMonitor healthMonitor;
    private final McpGlobalSwitch globalSwitch;
    private final ObjectProvider<List<McpSyncClient>> clientsProvider;

    @GetMapping("/status")
    @RequiresCapability(Capability.MCP_READ)
    public ApiResponse<Map<String, Object>> status() {
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("enabled", globalSwitch.isEnabled());
        result.put("servers", healthMonitor.snapshot());
        result.put("timestamp", Instant.now());
        return ApiResponse.success(result);
    }

    /** 第六十七批：全局开关 */
    @PutMapping("/enabled")
    @RequiresCapability(Capability.MCP_WRITE)
    public ApiResponse<Map<String, Object>> setEnabled(@RequestBody(required = false) Map<String, Boolean> body) {
        Boolean enabled = body == null ? null : body.get("enabled");
        if (enabled == null) {
            throw new BusinessException(ErrorCode.PARAM_INVALID, "enabled 不能为空");
        }
        globalSwitch.setEnabled(enabled);
        Map<String, Object> resp = new LinkedHashMap<>();
        resp.put("enabled", globalSwitch.isEnabled());
        return ApiResponse.success(resp);
    }
}
