package com.capsule.agentkey.agent.run;

import com.fasterxml.jackson.annotation.JsonInclude;

import java.util.List;

/**
 * 任务计划中的一个步骤：标题 + 状态。
 *
 * <p>状态取值：{@code pending} 待开始 / {@code in_progress} 进行中 /
 * {@code completed} 已完成 / {@code aborted} 已中止。
 *
 * <p>R1 起计划归属于 {@link RunContext}，不再是工具线程 ThreadLocal 的临时快照，
 * 因此跨 turn、断线重放和重启后都能从 {@code agent_run.plan_json} 恢复。
 *
 * <p>R7c：步骤可以有可选的稳定 {@code id} 和确定性验收契约 {@code acceptance}。
 * 旧的两字段计划（title/status）行为完全不变；{@code id}/{@code acceptance} 为空时
 * 序列化结果与旧格式一致（NON_NULL），保证历史计划 JSON 可继续读取。
 */
@JsonInclude(JsonInclude.Include.NON_NULL)
public record PlanStep(String title, String status, String id, Acceptance acceptance) {

    /** 兼容旧调用与旧 JSON：没有 id、没有验收契约 */
    public PlanStep(String title, String status) {
        this(title, status, null, null);
    }

    public PlanStep {
        id = id == null || id.isBlank() ? null : id;
        if (acceptance != null && acceptance.isEmpty()) {
            // 空契约等价于没有契约，避免「声明了 acceptance 却什么都不校验」
            acceptance = null;
        }
    }

    public boolean hasContract() {
        return acceptance != null;
    }

    /**
     * 是否「正在推进」：pending（待做）/ in_progress（在做）。
     *
     * <p>用在「还要不要继续处理这一步」的场景：收尾时决定是否降级并重新推送计划、
     * 文件变更归属到哪一步。aborted 是终态，不该再被推进，所以不在此列。
     */
    public static boolean isActiveStatus(String status) {
        return "pending".equals(status) || "in_progress".equals(status);
    }

    /**
     * 是否「还没完成」（欠账）：pending / in_progress / aborted。
     *
     * <p>用在「能不能宣称做完」的场景：Run 收口判定、任务态注入、欠账计数。
     * aborted 虽然不再推进，但确实没做完——若不算欠账，就会出现
     * 「计划 4/5 却报 COMPLETED」的自相矛盾。
     *
     * <p>与 {@link #isActiveStatus} 是两个问题，不要合并：
     * aborted 的回答是「没做完、但也不在做了」，一个布尔值表达不了。
     */
    public static boolean isUnfinishedStatus(String status) {
        return isActiveStatus(status) || "aborted".equals(status);
    }

    /** 实例版 {@link #isActiveStatus}：收尾时是否还要处理这一步 */
    @com.fasterxml.jackson.annotation.JsonIgnore
    public boolean isActive() {
        return isActiveStatus(status);
    }

    /** 实例版 {@link #isUnfinishedStatus}：是否仍算欠账 */
    @com.fasterxml.jackson.annotation.JsonIgnore
    public boolean isUnfinished() {
        return isUnfinishedStatus(status);
    }

    /**
     * 确定性验收契约：只描述可机器核对的事实，不涉及自然语言语义。
     *
     * <p>每一步至少包含一个工件断言、{@code requireVerify=true} 或 {@code report=true}；
     * 校验发生在 {@code update_plan} 提交 completed 时与 Run 最终收口时，不引入 LLM 裁判。
     *
     * <p>SA-01：{@code report} 表示「提交调查报告」验收，适用于只读调查类子任务
     * （Explore / Review）——正常完成且产出非空报告摘要即通过，不要求落文件、不等同
     * 于项目构建通过。
     */
    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record Acceptance(List<Artifact> artifacts, boolean requireVerify, boolean report) {

        /** 向后兼容：仅工件断言 + 验证，report 默认为 false */
        public Acceptance(List<Artifact> artifacts, boolean requireVerify) {
            this(artifacts, requireVerify, false);
        }

        public Acceptance {
            artifacts = artifacts == null ? List.of() : List.copyOf(artifacts);
        }

        @com.fasterxml.jackson.annotation.JsonIgnore
        public boolean isEmpty() {
            return artifacts.isEmpty() && !requireVerify && !report;
        }
    }

    /**
     * 工件断言：相对工作区根的安全路径，以及文件中必须出现的文本片段。
     *
     * <p>路径与文本在提交计划时做静态校验，读取时再做真实路径（符号链接）校验；
     * 任何读取失败、文件不存在或越界都按「证据不满足」处理，不会降级为通过。
     */
    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record Artifact(String path, List<String> expectedContains) {

        public Artifact {
            expectedContains = expectedContains == null ? List.of() : List.copyOf(expectedContains);
        }
    }
}
