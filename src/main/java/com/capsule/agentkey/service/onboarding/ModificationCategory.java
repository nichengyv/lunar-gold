package com.capsule.agentkey.service.onboarding;

/**
 * M6-03：修改范围分类。
 *
 * <p>把业务链上的节点按与修改意图的关系分类，输出修改范围表。</p>
 */
public enum ModificationCategory {

    /** 必须修改：直接承载本次修改意图的节点 */
    MUST_MODIFY("必须修改"),

    /** 只是经过：在链路中但不涉及本次修改 */
    PASS_THROUGH("仅经过"),

    /** 可复用的相似实现：与目标模式相似、可参考或复用的现有实现 */
    REUSABLE("可复用"),

    /** 需要补的测试：对应的测试节点需要新增或更新 */
    NEEDS_TEST("需补测试"),

    /** 可能影响的调用方：调用了必须修改节点、可能受接口变更影响的上游节点 */
    AFFECTS_CALLERS("影响调用方");

    private final String label;

    ModificationCategory(String label) {
        this.label = label;
    }

    public String label() {
        return label;
    }
}
