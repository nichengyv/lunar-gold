package com.capsule.agentkey.agent.tool;

import com.capsule.agentkey.exception.BusinessException;
import com.capsule.agentkey.service.AgentPolicy;
import com.capsule.agentkey.service.ScopeConstraintService;
import com.capsule.agentkey.service.ShellCommandPolicy;
import com.capsule.agentkey.service.ToolApprovalRegistry;
import com.capsule.agentkey.tool.ToolRegistry;
import com.capsule.agentkey.tool.ToolResult;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/**
 * R3：审批与 scope 判定的唯一入口契约。
 *
 * <p>这些断言保证「哪些调用必须审批」不再散落在主循环分支里：
 * 只读不需要、写按档位、破坏性在自动档也要、MCP/fallback 强制、
 * 会话已允许时跳过；scope 校验失败时绝不 dispatch。
 */
@ExtendWith(MockitoExtension.class)
class ApprovalGateTest {

    @Mock ToolApprovalRegistry approvals;
    @Mock ToolRegistry registry;
    @Mock ScopeConstraintService scope;

    private ApprovalGate gate;

    @BeforeEach
    void setUp() {
        gate = new ApprovalGate(approvals, registry, scope);
    }

    @Test
    void 只读工具永远不需要审批() {
        ApprovalGate.Risk risk = gate.assess("read_file", "{\"path\":\"a.txt\"}",
                AgentPolicy.Permission.MANUAL, 1L);

        assertNull(risk.level());
        assertFalse(risk.requiresApproval());
        assertFalse(risk.isWriteLike());
    }

    @Test
    void 手动档写文件需要审批_完全权限不需要() {
        String args = "{\"path\":\"a.txt\",\"content\":\"x\"}";

        assertTrue(gate.assess("write_file", args, AgentPolicy.Permission.MANUAL, 1L)
                .requiresApproval());
        assertFalse(gate.assess("write_file", args, AgentPolicy.Permission.FULL, 1L)
                .requiresApproval());
    }

    @Test
    void 自动档下递归删除仍需要审批() {
        ApprovalGate.Risk risk = gate.assess("delete_file",
                "{\"path\":\"tmp\",\"recursive\":true}", AgentPolicy.Permission.AUTO, 1L);

        assertEquals("DESTRUCTIVE", risk.level());
        assertTrue(risk.requiresApproval());
        assertTrue(risk.isWriteLike());
    }

    @Test
    void 自动档下串联危险命令仍需审批而普通测试命令放行() {
        String normal = "{\"command\":\"mvn test\"}";
        assertFalse(gate.assess("run_command", normal, AgentPolicy.Permission.AUTO, 1L)
                .requiresApproval(), "普通测试命令不能增加审批打扰");
        String chained = "{\"command\":\"echo ok && rm -rf build\"}";
        assertTrue(gate.assess("run_command", chained, AgentPolicy.Permission.AUTO, 1L)
                .requiresApproval(), "串联的递归删除必须审批");
        String db = "{\"command\":\"psql -c 'drop table users'\"}";
        assertTrue(gate.assess("run_command", db, AgentPolicy.Permission.AUTO, 1L)
                .requiresApproval(), "数据库破坏操作必须审批");
        String forcePush = "{\"command\":\"git -C repo push -f origin main\"}";
        assertTrue(gate.assess("run_command", forcePush, AgentPolicy.Permission.AUTO, 1L)
                .requiresApproval(), "强推必须审批");
        assertFalse(gate.assess("run_command", "{\"command\":\"git status\"}",
                AgentPolicy.Permission.AUTO, 1L).requiresApproval());
    }

    private ApprovalGate shellGate() {
        return new ApprovalGate(approvals, registry, scope,
                (command, userId) -> ShellCommandPolicy.check(
                        command, ShellCommandPolicy.Rules.defaults()).verdict());
    }

    @Test
    void shell模式下未命中允许列表的命令在自动档强制审批_命中允许列表则放行() {
        ApprovalGate gate = shellGate();

        assertTrue(gate.assess("run_command", "{\"command\":\"echo hello\"}",
                AgentPolicy.Permission.AUTO, 1L, 7L).requiresApproval(),
                "未命中允许列表的命令在 AUTO 下也要弹审批");
        assertFalse(gate.assess("run_command", "{\"command\":\"git status\"}",
                AgentPolicy.Permission.AUTO, 1L, 7L).requiresApproval(),
                "命中允许列表的命令在 AUTO 下自动放行");
        assertFalse(gate.assess("run_command", "{\"command\":\"python -c \\\"print(1)\\\"\"}",
                AgentPolicy.Permission.AUTO, 1L, 7L).requiresApproval(),
                "命中 python * 的脚本在 AUTO 下自动放行");
        assertTrue(gate.assess("run_command", "{\"command\":\"curl https://example.com\"}",
                AgentPolicy.Permission.AUTO, 1L, 7L).requiresApproval(),
                "未在允许列表的 curl 在 AUTO 下弹审批");
        assertTrue(gate.assess("background_command",
                "{\"action\":\"start\",\"command\":\"echo hello\"}",
                AgentPolicy.Permission.AUTO, 1L, 7L).requiresApproval(),
                "后台启动未命中允许列表同样审批");
    }

    @Test
    void shell模式下ASK命令_手动档仍需审批_完全权限放行_会话允许跳过() {
        ApprovalGate gate = shellGate();
        String args = "{\"command\":\"echo hello\"}";

        assertTrue(gate.assess("run_command", args,
                AgentPolicy.Permission.MANUAL, 1L, 7L).requiresApproval());
        assertTrue(gate.assess("run_command", "{\"command\":\"git status\"}",
                AgentPolicy.Permission.MANUAL, 1L, 7L).requiresApproval(),
                "命中允许列表的命令在手动档仍需确认");
        assertFalse(gate.assess("run_command", args,
                AgentPolicy.Permission.FULL, 1L, 7L).requiresApproval(),
                "FULL 权限下普通命令放行");

        when(approvals.isSessionAllowed(1L, "run_command")).thenReturn(true);
        assertFalse(gate.assess("run_command", args,
                AgentPolicy.Permission.AUTO, 1L, 7L).requiresApproval(),
                "本会话总是允许后不再弹审批");
    }

    @Test
    void shell模式下DENY命令不弹审批卡由策略校验硬拒绝() {
        ApprovalGate.Risk risk = shellGate().assess("run_command",
                "{\"command\":\"git push --force origin main\"}",
                AgentPolicy.Permission.MANUAL, 1L, 7L);

        assertEquals("EXECUTE", risk.level());
        assertFalse(risk.requiresApproval(), "硬拒绝命令不弹审批卡，由 CommandService 抛错");
    }

    @Test
    void shell模式下后台只读action不因空命令被强制审批() {
        ApprovalGate gate = shellGate();
        assertFalse(gate.assess("background_command", "{\"action\":\"logs\",\"taskId\":\"t1\"}",
                AgentPolicy.Permission.AUTO, 1L, 7L).requiresApproval());
        assertNull(gate.assess("background_command", "{\"action\":\"logs\",\"taskId\":\"t1\"}",
                AgentPolicy.Permission.AUTO, 1L, 7L).level());
    }

    @Test
    void 普通删除在自动档不需要审批() {
        ApprovalGate.Risk risk = gate.assess("delete_file",
                "{\"path\":\"a.txt\"}", AgentPolicy.Permission.AUTO, 1L);

        assertEquals("WRITE", risk.level());
        assertFalse(risk.requiresApproval());
    }

    @Test
    void MCP写操作即使在完全权限下也强制审批() {
        ApprovalGate.Risk risk = gate.assess("mcp_filesystem_write_file",
                "{\"path\":\"a.txt\"}", AgentPolicy.Permission.FULL, 1L);

        assertEquals("WRITE", risk.level());
        assertTrue(risk.requiresApproval());
    }

    @Test
    void 内置写工具的MCP_fallback同样强制审批() {
        when(registry.hasFallback("write_file")).thenReturn(true);

        assertTrue(gate.assess("write_file", "{\"path\":\"a.txt\"}",
                AgentPolicy.Permission.FULL, 1L).requiresApproval());
    }

    @Test
    void 会话已允许该工具时跳过审批() {
        when(approvals.isSessionAllowed(9L, "write_file")).thenReturn(true);

        assertFalse(gate.assess("write_file", "{\"path\":\"a.txt\"}",
                AgentPolicy.Permission.MANUAL, 9L).requiresApproval());
    }

    @Test
    void scope校验失败时不执行工具只返回错误() {
        doThrow(new BusinessException("路径不在本轮范围内: secrets/"))
                .when(scope).checkToolCall(anyString(), any(), any());

        ToolResult result = gate.dispatch("write_file", "{\"path\":\"secrets/a.txt\"}",
                AgentPolicy.Permission.FULL);

        assertFalse(result.isSuccess());
        assertTrue(result.getError().contains("secrets/"));
        verify(registry, never()).dispatch(anyString(), anyString(), any());
    }

    @Test
    void scope通过后交给注册表执行() {
        when(registry.dispatch("read_file", "{\"path\":\"a.txt\"}", AgentPolicy.Permission.AUTO))
                .thenReturn(ToolResult.ok("content"));

        ToolResult result = gate.dispatch("read_file", "{\"path\":\"a.txt\"}",
                AgentPolicy.Permission.AUTO);

        assertTrue(result.isSuccess());
        assertEquals("content", result.getContent());
        verify(scope).checkToolCall(eq("read_file"), any(), isNull());
    }

    @Test
    void 非法JSON参数跳过scope解析仍交给工具自己报错() {
        when(registry.dispatch("read_file", "not-json", AgentPolicy.Permission.AUTO))
                .thenReturn(ToolResult.fail("参数不合法"));

        ToolResult result = gate.dispatch("read_file", "not-json", AgentPolicy.Permission.AUTO);

        assertFalse(result.isSuccess());
        verify(scope).checkToolCall(eq("read_file"), isNull(), isNull());
    }

    @Test
    void 拒绝文案按操作类型区分() {
        assertTrue(gate.rejection("run_command", "EXECUTE").getError().contains("执行命令"));
        assertTrue(gate.rejection("delete_file", "DESTRUCTIVE").getError().contains("递归删除目录"));
        assertTrue(gate.rejection("write_file", "WRITE").getError().contains("写入文件"));
    }
}
