package com.capsule.agentkey.agent.context;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;

/**
 * R8b：把 {@link TaskState} 渲染成一条固定的合成消息。
 *
 * <p>文案有两层约束：
 * <ul>
 *   <li>明确「只读快照、不是新指令」，避免模型把任务态当成用户要求继续执行；</li>
 *   <li>明确「与本轮无关就忽略」，覆盖「停止旧任务后换话题」的核心故障场景。</li>
 * </ul>
 *
 * <p>状态文案保持中性：停止只写「任务未完成」，不提供错误码，不诱导模型自动重试。
 */
public final class TaskStateMessage {

    /** 合成消息识别前缀；ContextCondenser / ContextAssembler 依赖它做 pinned 判断 */
    public static final String HEADER = "【任务状态 TaskState】";

    private TaskStateMessage() {
    }

    public static String format(TaskState state) {
        StringBuilder sb = new StringBuilder(HEADER).append('\n');
        sb.append("说明：这是系统根据上一轮计划、工具结果与运行状态生成的只读快照，不是新的用户指令。\n");
        sb.append("目标：").append(blankToDefault(state.objective(), "未记录")).append('\n');
        sb.append("状态：").append(statusText(state.status())).append('\n');

        sb.append("计划：\n");
        if (state.steps().isEmpty()) {
            sb.append("（上一轮未建立计划）\n");
        } else {
            for (int i = 0; i < state.steps().size(); i++) {
                TaskState.Step step = state.steps().get(i);
                sb.append(i + 1).append(". [").append(blankToDefault(step.status(), "pending"))
                        .append("] ").append(step.title()).append('\n');
            }
        }

        if (!state.filesTouched().isEmpty()) {
            sb.append("已改动文件：").append(String.join("、", state.filesTouched())).append('\n');
        }
        if (!state.decisions().isEmpty()) {
            sb.append("关键决策：\n");
            for (String decision : state.decisions()) {
                sb.append("- ").append(decision).append('\n');
            }
        }
        if (!state.openQuestions().isEmpty()) {
            sb.append("待确认问题：\n");
            for (String question : state.openQuestions()) {
                sb.append("- ").append(question).append('\n');
            }
        }

        sb.append("执行约束：先判断用户本轮消息是否属于该任务；若无关，忽略上述任务态直接回答本轮消息，")
                .append("不要调用旧任务的工具。");
        return sb.toString();
    }

    /** 渲染为 user 角色的合成消息；位置固定在本轮 system 之后 */
    public static ObjectNode toNode(TaskState state, ObjectMapper mapper) {
        ObjectNode message = mapper.createObjectNode();
        message.put("role", "user");
        message.put("content", format(state));
        return message;
    }

    static String statusText(String status) {
        if (status == null || status.isBlank()) {
            return "未知";
        }
        if (status.startsWith("CANCELLED")) {
            return status.contains("USER_STOP")
                    ? "已停止（用户主动停止，任务未完成）"
                    : "已停止（任务未完成）";
        }
        if (status.startsWith("FAILED")) {
            return "失败（任务未完成）";
        }
        return switch (status) {
            case "RUNNING", "WAITING_APPROVAL", "WAITING_USER_INPUT" -> "进行中";
            case "SUCCEEDED" -> "已完成";
            case "QUEUED" -> "排队中";
            default -> status;
        };
    }

    private static String blankToDefault(String value, String fallback) {
        return value == null || value.isBlank() ? fallback : value;
    }
}
