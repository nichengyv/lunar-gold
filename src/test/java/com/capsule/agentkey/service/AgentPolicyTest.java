package com.capsule.agentkey.service;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class AgentPolicyTest {

    @Test
    void 默认策略使用标准推理与手动审批() {
        AgentPolicy policy = AgentPolicy.defaults("deepseek-chat");

        assertEquals("deepseek-chat", policy.model());
        assertEquals(AgentPolicy.Reasoning.STANDARD, policy.reasoning());
        assertEquals(AgentPolicy.Permission.MANUAL, policy.permission());
        assertEquals(AgentPolicy.ReasoningEffort.AUTO, policy.reasoningEffort());
        assertEquals(AgentPolicy.Permission.MANUAL, AgentPolicy.Permission.from("EXECUTE"));
        assertEquals(AgentPolicy.Permission.MANUAL, AgentPolicy.Permission.from("WRITE"));
        assertEquals(AgentPolicy.Permission.MANUAL, AgentPolicy.Permission.from("unknown"));
    }

    @Test
    void 推理强度只保留四个档位且大小写与空白可容错() {
        assertEquals(AgentPolicy.ReasoningEffort.AUTO, AgentPolicy.ReasoningEffort.from(null));
        assertEquals(AgentPolicy.ReasoningEffort.AUTO, AgentPolicy.ReasoningEffort.from(" "));
        assertEquals(AgentPolicy.ReasoningEffort.LOW, AgentPolicy.ReasoningEffort.from("low"));
        assertEquals(AgentPolicy.ReasoningEffort.MEDIUM, AgentPolicy.ReasoningEffort.from(" Medium "));
        assertEquals(AgentPolicy.ReasoningEffort.HIGH, AgentPolicy.ReasoningEffort.from("HIGH"));
        // 非法值不猜档位，回落到自动，避免把未知输入伪装成用户明确选择
        assertEquals(AgentPolicy.ReasoningEffort.AUTO, AgentPolicy.ReasoningEffort.from("ULTRA"));
    }

    @Test
    void 推理强度映射到内部执行预算() {
        assertEquals(null, AgentPolicy.ReasoningEffort.AUTO.executionProfile());
        assertEquals(AgentPolicy.Reasoning.FAST, AgentPolicy.ReasoningEffort.LOW.executionProfile());
        assertEquals(AgentPolicy.Reasoning.STANDARD, AgentPolicy.ReasoningEffort.MEDIUM.executionProfile());
        assertEquals(AgentPolicy.Reasoning.DEEP, AgentPolicy.ReasoningEffort.HIGH.executionProfile());
    }

    @Test
    void 未指定推理强度时使用标准执行预算() {
        AgentPolicyResolver resolver = new AgentPolicyResolver("deepseek-chat", "deepseek-chat,deepseek-reasoner");

        AgentPolicy policy = resolver.resolve("deepseek-chat", null, "MANUAL");

        assertEquals(AgentPolicy.ReasoningEffort.AUTO, policy.reasoningEffort());
        assertEquals(AgentPolicy.Reasoning.STANDARD, policy.reasoning());
    }

    @Test
    void 手动推理强度入口已下线_统一返回自动与标准预算() {
        AgentPolicyResolver resolver = new AgentPolicyResolver("deepseek-chat", "deepseek-chat,deepseek-reasoner");

        for (String effort : new String[]{"LOW", "MEDIUM", "HIGH", "AUTO", "ULTRA", null}) {
            AgentPolicy policy = resolver.resolve("deepseek-chat", effort, "MANUAL");
            assertEquals(AgentPolicy.ReasoningEffort.AUTO, policy.reasoningEffort(), "effort=" + effort);
            assertEquals(AgentPolicy.Reasoning.STANDARD, policy.reasoning(), "effort=" + effort);
        }
    }

    @Test
    void 显式自动档不继承旧执行档位而使用标准预算() {
        AgentPolicyResolver resolver = new AgentPolicyResolver("deepseek-chat", "deepseek-chat,deepseek-reasoner");

        AgentPolicy policy = resolver.resolve("deepseek-chat", "AUTO", "MANUAL");

        assertEquals(AgentPolicy.ReasoningEffort.AUTO, policy.reasoningEffort());
        assertEquals(AgentPolicy.Reasoning.STANDARD, policy.reasoning());
    }

    @Test
    void 默认模型为空时不再伪造占位模型名() {
        // 多厂商接入后无法预知模型名，硬编码占位名会让没有该模型的
        // provider 每次都触发「模型已失效」提示；空默认由前端按可用列表挑选
        AgentPolicyResolver resolver = new AgentPolicyResolver("", "");

        assertEquals("", resolver.resolve(null, null, null).model());
        assertEquals("deepseek-v4.1-flash",
                resolver.resolve("deepseek-v4.1-flash", null, null).model());
    }

    @Test
    void 非法推理强度回落到自动并保持可执行() {
        AgentPolicyResolver resolver = new AgentPolicyResolver("deepseek-chat", "deepseek-chat,deepseek-reasoner");

        AgentPolicy policy = resolver.resolve("unknown-model", "ULTRA", "AUTO");

        assertEquals(AgentPolicy.ReasoningEffort.AUTO, policy.reasoningEffort());
        assertEquals(AgentPolicy.Reasoning.STANDARD, policy.reasoning());
        assertEquals("deepseek-chat", policy.model());
        assertEquals(AgentPolicy.Permission.AUTO, policy.permission());
    }

    @Test
    void 推理档位解析与历史预算保持一致() {
        assertEquals(AgentPolicy.Reasoning.FAST, AgentPolicy.Reasoning.from("fast"));
        assertEquals(AgentPolicy.Reasoning.DEEP, AgentPolicy.Reasoning.from(" DEEP "));
        assertEquals(AgentPolicy.Reasoning.STANDARD, AgentPolicy.Reasoning.from(null));
        assertEquals(12, AgentPolicy.Reasoning.STANDARD.historyCount());
        assertEquals(8192, AgentPolicy.Reasoning.STANDARD.toolContentLimit("run_command"));
        assertEquals(8192, AgentPolicy.Reasoning.STANDARD.toolContentLimit("background_command"));
        assertEquals(4096, AgentPolicy.Reasoning.STANDARD.toolContentLimit("search_files"));
        assertEquals(4096, AgentPolicy.Reasoning.STANDARD.toolContentLimit("git_status"));
        assertEquals(4096, AgentPolicy.Reasoning.STANDARD.toolContentLimit("git_diff"));
        assertEquals(4096, AgentPolicy.Reasoning.STANDARD.toolContentLimit("git_log"));
        assertEquals(4096, AgentPolicy.Reasoning.STANDARD.toolContentLimit("mcp_fetch"));
        assertEquals(1000, AgentPolicy.Reasoning.STANDARD.toolContentLimit("write_file"));
    }

    @Test
    void 手动审批拦截所有已声明风险但不拦截普通工具() {
        AgentPolicy.Permission permission = AgentPolicy.Permission.MANUAL;

        assertTrue(permission.requiresApproval("WRITE", null));
        assertTrue(permission.requiresApproval("EXECUTE", "mvn test"));
        assertTrue(permission.requiresApproval("DESTRUCTIVE", null));
        assertFalse(permission.requiresApproval(null, null));
    }

    @Test
    void 自动审批只放行普通写入与普通命令() {
        AgentPolicy.Permission permission = AgentPolicy.Permission.AUTO;

        assertFalse(permission.requiresApproval("WRITE", null));
        assertFalse(permission.requiresApproval("EXECUTE", "mvn test"));
        assertTrue(permission.requiresApproval("EXECUTE", "git reset --hard HEAD~1"));
        assertTrue(permission.requiresApproval("DESTRUCTIVE", null));
    }

    @Test
    void 完全权限与旧只读档不触发审批但能力边界不同() {
        assertFalse(AgentPolicy.Permission.FULL.requiresApproval("DESTRUCTIVE", null));
        assertTrue(AgentPolicy.Permission.FULL.canWrite());
        assertTrue(AgentPolicy.Permission.FULL.canExecute());

        assertFalse(AgentPolicy.Permission.READ_ONLY.requiresApproval("WRITE", null));
        assertFalse(AgentPolicy.Permission.READ_ONLY.canWrite());
        assertFalse(AgentPolicy.Permission.READ_ONLY.canExecute());
    }
}
