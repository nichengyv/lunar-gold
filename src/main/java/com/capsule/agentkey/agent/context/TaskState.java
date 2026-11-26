package com.capsule.agentkey.agent.context;

import java.util.List;

/**
 * R8b：会话任务态的只读投影。
 *
 * <p>它把分散在三处的信息收敛成一段模型可读的快照：
 * {@code agent_run.plan_json}（步骤）、历史 assistant 的 {@code trace}（改动文件、待确认问题）、
 * {@code agent_run.state + stop_reason}（是否已停止/失败）。
 *
 * <p><b>只读</b>：本类型不落库、不参与状态迁移；写入事实源仍然是 plan_json 与事件流。
 * 投影每次请求现算，避免出现第二份需要同步的任务状态。
 *
 * @param objective     最近一次用户任务目标；没有历史时用本轮提问兜底
 * @param status        运行状态机枚举名；取消时形如 {@code CANCELLED:USER_STOP}
 * @param steps         计划步骤（标题 + 状态）
 * @param filesTouched  最近几轮实际改动的文件路径（按出现顺序去重）
 * @param decisions     可机器确认的已完成决策（来自计划中 completed 的步骤）
 * @param openQuestions 仍挂起、等待用户回答的问题
 */
public record TaskState(String objective,
                        String status,
                        List<Step> steps,
                        List<String> filesTouched,
                        List<String> decisions,
                        List<String> openQuestions) {

    public TaskState {
        steps = steps == null ? List.of() : List.copyOf(steps);
        filesTouched = filesTouched == null ? List.of() : List.copyOf(filesTouched);
        decisions = decisions == null ? List.of() : List.copyOf(decisions);
        openQuestions = openQuestions == null ? List.of() : List.copyOf(openQuestions);
    }

    /** 计划中的一个步骤；只保留标题与状态，验收契约不进入模型上下文 */
    public record Step(String title, String status) {
    }

    /**
     * 是否值得注入上下文。
     *
     * <p>只有「确实还有未完成步骤」或「上一轮被停止/失败」时才注入：
     * 计划全部结束（completed/aborted）后旧任务不再影响新话题，避免每轮都重复强调上一个任务。
     *
     * <p>P0-2c：计划里存在 {@code aborted} 步骤也算未完成。收尾时系统会把没做完的步骤
     * 标成 aborted，若只看 pending/in_progress 就永远看不到这部分欠账，跨轮会整段漏做。
     */
    public boolean isWorthInjecting() {
        boolean hasActiveStep = steps.stream()
                .anyMatch(step -> "pending".equals(step.status()) || "in_progress".equals(step.status()));
        boolean hasAbortedStep = steps.stream().anyMatch(step -> "aborted".equals(step.status()));
        return hasActiveStep || hasAbortedStep || isUnfinished(status);
    }

    /** 状态是否是「任务未完成」的终态 */
    public static boolean isUnfinished(String status) {
        return status != null
                && (status.startsWith("CANCELLED") || status.startsWith("FAILED"));
    }
}
