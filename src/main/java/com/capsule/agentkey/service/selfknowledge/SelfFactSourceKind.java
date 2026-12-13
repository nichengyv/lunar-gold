package com.capsule.agentkey.service.selfknowledge;

/**
 * 自我事实的来源类型。
 *
 * <p>用于区分结论到底来自源码、运行验证、人工决策还是文档线索，避免把历史文档
 * 或模型推测误当成当前实现事实。
 */
public enum SelfFactSourceKind {
    /** 当前代码或配置中可以直接定位的事实。 */
    CODE,
    /** 需要通过可复现命令、启动或测试验证的运行事实。 */
    RUNTIME,
    /** 人工确认的架构决策、产品边界或废弃方案，只解释动机与约束。 */
    DECISION,
    /** 文档中的线索，不能覆盖代码或运行反证。 */
    DOCUMENT
}
