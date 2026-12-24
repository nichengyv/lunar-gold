package com.capsule.agentkey.mcp;

import com.capsule.agentkey.service.ProjectService;
import com.capsule.agentkey.service.WorkspaceFileService;
import com.capsule.agentkey.tool.ToolRegistry;
import io.modelcontextprotocol.client.McpSyncClient;
import io.modelcontextprotocol.spec.McpSchema;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.mockito.ArgumentCaptor;
import org.springframework.ai.mcp.client.common.autoconfigure.properties.McpClientCommonProperties;
import org.springframework.beans.factory.ObjectProvider;

import java.nio.file.Path;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/** M1-MCP：用户自助 MCP 与内置 client 一样接收工作区 Root 注入。 */
class McpToolBridgeWorkspaceTest {

    @TempDir
    Path workspace;

    @Test
    void 绑定工作区同时注入YAML与用户MCP客户端() {
        McpSyncClient builtin = mock(McpSyncClient.class);
        McpSyncClient managed = mock(McpSyncClient.class);
        McpToolBridge bridge = bridge(List.of(builtin));
        bridge.attachManagedClient(managed);

        bridge.bindWorkspacePath(workspace.toString());

        assertRoot(builtin);
        assertRoot(managed);
    }

    @Test
    void 后连接的用户MCP客户端立即补发当前工作区Root() {
        McpToolBridge bridge = bridge(List.of());
        bridge.bindWorkspacePath(workspace.toString());
        McpSyncClient managed = mock(McpSyncClient.class);

        bridge.attachManagedClient(managed);

        assertRoot(managed);
    }

    @Test
    void 断开后的用户MCP客户端不再接收Root() {
        McpSyncClient managed = mock(McpSyncClient.class);
        McpToolBridge bridge = bridge(List.of());
        bridge.attachManagedClient(managed);
        bridge.detachManagedClient(managed);

        bridge.bindWorkspacePath(workspace.toString());

        verify(managed, never()).addRoot(any());
    }

    private void assertRoot(McpSyncClient client) {
        ArgumentCaptor<McpSchema.Root> captor = ArgumentCaptor.forClass(McpSchema.Root.class);
        verify(client, times(1)).addRoot(captor.capture());
        McpSchema.Root root = captor.getValue();
        String normalized = workspace.toAbsolutePath().normalize().toString();
        assertEquals("workspace-" + normalized.hashCode(), root.name());
        assertTrue(root.uri().contains(normalized.replace('\\', '/')), root.uri());
    }

    @SuppressWarnings("unchecked")
    private McpToolBridge bridge(List<McpSyncClient> clients) {
        ObjectProvider<List<McpSyncClient>> clientsProvider = mock(ObjectProvider.class);
        when(clientsProvider.getIfAvailable()).thenReturn(clients);
        ObjectProvider<McpClientCommonProperties> commonProvider = mock(ObjectProvider.class);
        return new McpToolBridge(clientsProvider, commonProvider, mock(ToolRegistry.class),
                mock(McpHealthMonitor.class), mock(McpGlobalSwitch.class),
                mock(ProjectService.class), mock(WorkspaceFileService.class), "", 8000);
    }
}
