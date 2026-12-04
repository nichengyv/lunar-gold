package com.capsule.agentkey.agent.subtask;

import com.capsule.agentkey.agent.run.PlanAcceptanceParser;
import com.capsule.agentkey.agent.run.PlanStep;
import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.databind.JsonNode;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * 子任务规格（R7c / SA-01）。
 *
 * <p>与计划步骤共用同一套验收契约。SA-01 起每个子任务还声明：
 * <ul>
 *   <li>{@code role}：角色决定子任务的工具权限（Explore/Review 只读，Implement 继承
 *       父权限且不能提权）；</li>
 *   <li>{@code contextBrief}：父 Agent 精选的事实摘要，注入子提示词，不拷贝整段对话；</li>
 *   <li>{@code failurePolicy}：REQUIRED 失败阻断父任务完成，OPTIONAL 失败记错误、
 *       允许其他独立子任务继续。</li>
 * </ul>
 *
 * <p>角色与验收的一致性在解析时强制：只读角色只能用 {@code report} 验收（不能写工件、
 * 不能跑验证），Implement 角色不能用 report。只读强制的最后一道防线在工具分发层
 * （{@code ToolRegistry.executeTool}），不依赖提示词自觉。
 */
@JsonInclude(JsonInclude.Include.NON_NULL)
@JsonIgnoreProperties(ignoreUnknown = true)
public record SubtaskSpec(
        String id,
        String objective,
        Role role,
        String contextBrief,
        FailurePolicy failurePolicy,
        PlanStep.Acceptance acceptance,
        Integer maxRounds) {

    public static final String TOOL_NAME = "delegate_subtasks";
    /** 第一版单次委派硬上限；配置只能收紧不能突破 */
    public static final int MAX_SUBTASKS_PER_DELEGATION = 4;
    public static final int MAX_ID_LENGTH = 40;
    public static final int MAX_OBJECTIVE_LENGTH = 200;
    /** 上下文摘要长度上限：父 Agent 精选事实，不拷贝整段对话 */
    public static final int MAX_CONTEXT_BRIEF_LENGTH = 4000;
    /** per-subtask 显式指定的轮次上限的最大放大倍数：防止父 Agent 把上限开到失控 */
    public static final int MAX_ROUNDS_OVERRIDE_MULTIPLIER = 2;
    private static final Pattern ID_PATTERN = Pattern.compile("[A-Za-z0-9_-]+");

    /** 首批子任务角色。Explore/Review 只读；Implement 继承父权限且不能提权。 */
    public enum Role {
        EXPLORE, REVIEW, IMPLEMENT;

        public boolean isReadOnly() {
            return this == EXPLORE || this == REVIEW;
        }

        static Role resolve(String raw, Role fallback) {
            if (raw == null || raw.isBlank()) {
                return fallback;
            }
            try {
                return Role.valueOf(raw.trim().toUpperCase(Locale.ROOT));
            } catch (IllegalArgumentException ex) {
                throw new IllegalArgumentException("子任务 role 非法：" + raw
                        + "（允许：EXPLORE / REVIEW / IMPLEMENT）");
            }
        }
    }

    /** 失败策略：REQUIRED 失败阻断父任务完成；OPTIONAL 失败记错误、允许其他子任务继续。 */
    public enum FailurePolicy {
        REQUIRED, OPTIONAL;

        static FailurePolicy resolve(String raw) {
            if (raw == null || raw.isBlank()) {
                return REQUIRED;
            }
            try {
                return FailurePolicy.valueOf(raw.trim().toUpperCase(Locale.ROOT));
            } catch (IllegalArgumentException ex) {
                throw new IllegalArgumentException("子任务 failurePolicy 非法：" + raw
                        + "（允许：REQUIRED / OPTIONAL）");
            }
        }
    }

    public SubtaskSpec {
        // 旧断点反序列化或缺省时兜底，保证非空
        role = role == null ? Role.EXPLORE : role;
        failurePolicy = failurePolicy == null ? FailurePolicy.REQUIRED : failurePolicy;
        contextBrief = (contextBrief == null || contextBrief.isBlank()) ? null : contextBrief.trim();
        // maxRounds 为 null 或 <=0 表示沿用角色默认上限；正值在 Coordinator 侧再夹到安全顶
        maxRounds = (maxRounds != null && maxRounds > 0) ? maxRounds : null;
    }

    /** 向后兼容构造：未声明角色/失败策略/轮次上限时默认只读调查 + REQUIRED + 角色默认上限。 */
    public SubtaskSpec(String id, String objective, PlanStep.Acceptance acceptance) {
        this(id, objective, Role.EXPLORE, null, FailurePolicy.REQUIRED, acceptance, null);
    }

    /** 向后兼容构造：显式角色与上下文摘要，但未指定轮次上限（沿用角色默认上限）。 */
    public SubtaskSpec(String id, String objective, Role role, String contextBrief,
                       FailurePolicy failurePolicy, PlanStep.Acceptance acceptance) {
        this(id, objective, role, contextBrief, failurePolicy, acceptance, null);
    }

    /**
     * 解析 {@code delegate_subtasks} 的参数。
     *
     * @param arguments    {"subtasks":[{"id","objective","role","contextBrief",
     *                     "failurePolicy","acceptance"}]}
     * @param maxSubtasks 单次委派的子任务上限
     * @throws IllegalArgumentException 格式非法、id 重复、角色非法或缺少验收契约
     */
    public static List<SubtaskSpec> parse(JsonNode arguments, int maxSubtasks) {
        JsonNode subtasks = arguments == null ? null : arguments.path("subtasks");
        if (subtasks == null || !subtasks.isArray() || subtasks.isEmpty()) {
            throw new IllegalArgumentException("subtasks 必须是非空数组");
        }
        if (subtasks.size() > maxSubtasks) {
            throw new IllegalArgumentException("子任务过多：最多 " + maxSubtasks + " 个，当前 "
                    + subtasks.size() + " 个");
        }
        List<SubtaskSpec> specs = new ArrayList<>();
        Set<String> seen = new HashSet<>();
        for (int i = 0; i < subtasks.size(); i++) {
            JsonNode node = subtasks.get(i);
            String prefix = "第 " + (i + 1) + " 个子任务";
            if (node == null || !node.isObject()) {
                throw new IllegalArgumentException(prefix + "必须是对象");
            }
            String id = node.path("id").asText("").trim();
            if (id.isEmpty()) {
                throw new IllegalArgumentException(prefix + "缺少稳定的 id");
            }
            if (id.length() > MAX_ID_LENGTH || !ID_PATTERN.matcher(id).matches()) {
                throw new IllegalArgumentException(prefix + "的 id 只允许字母、数字、下划线和短横线，最长 "
                        + MAX_ID_LENGTH + " 个字符");
            }
            if (!seen.add(id)) {
                throw new IllegalArgumentException("子任务 id 重复：" + id);
            }
            String objective = node.path("objective").asText("").trim();
            if (objective.isEmpty()) {
                throw new IllegalArgumentException(prefix + "缺少 objective");
            }
            if (objective.length() > MAX_OBJECTIVE_LENGTH) {
                throw new IllegalArgumentException(prefix + "的 objective 超过 " + MAX_OBJECTIVE_LENGTH + " 字");
            }

            Role role = Role.resolve(node.path("role").asText(null), Role.EXPLORE);

            String contextBrief = node.path("contextBrief").asText(null);
            if (contextBrief != null && contextBrief.length() > MAX_CONTEXT_BRIEF_LENGTH) {
                throw new IllegalArgumentException(prefix + "的 contextBrief 超过 "
                        + MAX_CONTEXT_BRIEF_LENGTH + " 字");
            }

            FailurePolicy failurePolicy = FailurePolicy.resolve(node.path("failurePolicy").asText(null));

            // G2-01：per-subtask 可覆盖轮次上限；缺省或非正数表示沿用角色默认上限。
            // 安全夹取在 Coordinator 侧（不超过角色默认 * MAX_ROUNDS_OVERRIDE_MULTIPLIER），
            // 解析阶段只做基本的非空/正数校验，避免在这里耦合配置值。
            Integer maxRounds = null;
            JsonNode roundsNode = node.get("maxRounds");
            if (roundsNode != null && !roundsNode.isNull()) {
                if (!roundsNode.isNumber() || roundsNode.asInt() <= 0) {
                    throw new IllegalArgumentException(prefix + "的 maxRounds 必须是正整数");
                }
                maxRounds = roundsNode.asInt();
            }

            PlanStep.Acceptance acceptance = PlanAcceptanceParser.parse(node.get("acceptance"), prefix);
            if (acceptance == null) {
                throw new IllegalArgumentException(prefix
                        + "必须提供 acceptance：子任务不能只凭自然语言结论验收");
            }
            validateRoleAcceptance(role, acceptance, prefix);

            specs.add(new SubtaskSpec(id, objective, role, contextBrief, failurePolicy, acceptance,
                    maxRounds));
        }
        return specs;
    }

    /**
     * 角色与验收的一致性：只读角色只能用 report 验收（不能写工件、不能跑验证）；
     * Implement 角色不能用 report。在解析阶段拒绝，避免子任务跑到一半才发现权限不匹配。
     */
    private static void validateRoleAcceptance(Role role, PlanStep.Acceptance acceptance, String prefix) {
        if (role.isReadOnly()) {
            if (!acceptance.report() || !acceptance.artifacts().isEmpty() || acceptance.requireVerify()) {
                throw new IllegalArgumentException(prefix + " 只读角色 " + role
                        + " 的验收必须且只能是 report=true（不能声明 artifacts 或 requireVerify）");
            }
        } else if (acceptance.report()) {
            throw new IllegalArgumentException(prefix + " IMPLEMENT 角色不能使用 report 验收"
                    + "（改用 artifacts 或 requireVerify）");
        }
    }

    /** 渲染给子智能体的验收说明 */
    public String describeAcceptance() {
        StringBuilder sb = new StringBuilder();
        if (acceptance.report()) {
            sb.append("- 提交调查报告：给出结论摘要、关键证据（相对路径与行号）、未决问题与置信边界\n");
        }
        for (PlanStep.Artifact artifact : acceptance.artifacts()) {
            sb.append("- 文件 ").append(artifact.path()).append(" 必须包含：")
                    .append(String.join(" | ", artifact.expectedContains())).append('\n');
        }
        if (acceptance.requireVerify()) {
            sb.append("- 最新一次项目验证必须 PASSED，且覆盖最新文件变更\n");
        }
        return sb.toString();
    }
}
