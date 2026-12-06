package com.capsule.agentkey.service.sandbox;

/**
 * 项目级沙箱配置，对应工作区 `.lunargold/sandbox.json`。
 *
 * <p>所有字段可缺省；缺省（null）表示不覆盖全局 yml 配置，回退到
 * {@code workspace.command.sandbox.network} 的值。
 *
 * <p>目前只覆盖「是否允许联网」，后续可扩展档位等字段。
 */
public record ProjectSandboxConfig(Boolean network) {

    /** 项目级是否显式指定了 network（null 表示用全局值） */
    public boolean hasNetworkOverride() {
        return network != null;
    }

    /** network 的实际布尔值；未指定时抛异常，调用方应先检查 hasNetworkOverride */
    public boolean networkValue() {
        if (network == null) {
            throw new IllegalStateException("network 未指定，应回退全局值");
        }
        return network;
    }
}
