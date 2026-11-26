package com.capsule.agentkey.agent.context;

import com.capsule.agentkey.agent.run.PlanStep;
import com.capsule.agentkey.entity.ChatMessage;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

/**
 * R8b：从既有事实源投影出 {@link TaskState}。
 *
 * <p>输入只有三类：计划快照、Run 状态/停止原因、聊天历史里的 assistant trace。
 * 不做任何数据库写入，也不调用模型；所有解析失败都降级为「该条信息缺失」，
 * 不能让一段损坏的 trace 打断整轮推理。
 */
public final class TaskStateProjector {

    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final int MAX_OBJECTIVE_CHARS = 200;
    private static final int MAX_STEPS = 12;
    private static final int MAX_FILES = 10;
    private static final int MAX_DECISIONS = 6;
    private static final int MAX_QUESTIONS = 3;
    /** 只回放最近几条 assistant 的 trace，避免长会话扫描全表 */
    private static final int MAX_TRACE_MESSAGES = 5;
    private static final String COMPLETED = "completed";
    private static final String ASK_USER_QUESTION = "ask_user_question";

    private TaskStateProjector() {
    }

    /**
     * @param history       会话历史；可为 null
     * @param plan          计划快照；可为 null
     * @param state         Run 状态名；可为 null
     * @param stopReason    停止原因；可为 null
     * @param currentPrompt 本轮用户提问，历史为空时作为目标兜底
     */
    public static TaskState project(List<ChatMessage> history,
                                    List<PlanStep> plan,
                                    String state,
                                    String stopReason,
                                    String currentPrompt) {
        List<ChatMessage> messages = history == null ? List.of() : history;
        List<PlanStep> steps = plan == null ? List.of() : plan;
        List<JsonNode> traces = recentTraces(messages);
        return new TaskState(
                objective(messages, currentPrompt),
                status(state, stopReason),
                steps(steps),
                filesTouched(traces),
                decisions(steps),
                openQuestions(traces));
    }

    /**
     * 目标优先取本轮提问：换话题后不能把上一轮问题当成当前目标继续强调；
     * 本轮提问为空（如重放/续跑）时才回退到历史最后一条用户消息。
     */
    private static String objective(List<ChatMessage> history, String currentPrompt) {
        String current = normalize(currentPrompt);
        if (!current.isEmpty()) {
            return abbreviate(current, MAX_OBJECTIVE_CHARS);
        }
        for (int i = history.size() - 1; i >= 0; i--) {
            ChatMessage message = history.get(i);
            if (message.getRole() != ChatMessage.MessageRole.USER) {
                continue;
            }
            String content = normalize(message.getContent());
            if (!content.isEmpty()) {
                return abbreviate(content, MAX_OBJECTIVE_CHARS);
            }
        }
        return "未记录";
    }

    private static String status(String state, String stopReason) {
        if (state == null || state.isBlank()) {
            return "UNKNOWN";
        }
        String normalized = state.trim();
        if ("CANCELLED".equals(normalized) && stopReason != null && !stopReason.isBlank()) {
            return normalized + ":" + stopReason.trim();
        }
        return normalized;
    }

    private static List<TaskState.Step> steps(List<PlanStep> plan) {
        List<TaskState.Step> steps = new ArrayList<>();
        for (PlanStep step : plan) {
            if (step == null || step.title() == null || step.title().isBlank()) {
                continue;
            }
            steps.add(new TaskState.Step(step.title().trim(),
                    step.status() == null ? "pending" : step.status()));
            if (steps.size() >= MAX_STEPS) {
                break;
            }
        }
        return steps;
    }

    private static List<String> decisions(List<PlanStep> plan) {
        List<String> decisions = new ArrayList<>();
        for (PlanStep step : plan) {
            if (step == null || step.title() == null || step.title().isBlank()) {
                continue;
            }
            if (COMPLETED.equals(step.status())) {
                decisions.add("已完成：" + step.title().trim());
            }
            if (decisions.size() >= MAX_DECISIONS) {
                break;
            }
        }
        return decisions;
    }

    /** 最近若干条带 trace 的 assistant 消息，按时间正序返回，便于「按出现顺序」收集改动 */
    private static List<JsonNode> recentTraces(List<ChatMessage> history) {
        List<JsonNode> traces = new ArrayList<>();
        for (int i = history.size() - 1; i >= 0 && traces.size() < MAX_TRACE_MESSAGES; i--) {
            ChatMessage message = history.get(i);
            if (message.getRole() != ChatMessage.MessageRole.ASSISTANT) {
                continue;
            }
            JsonNode trace = parse(message.getTrace());
            if (trace != null && trace.isObject() && !trace.isEmpty()) {
                traces.add(trace);
            }
        }
        Collections.reverse(traces);
        return traces;
    }

    private static List<String> filesTouched(List<JsonNode> traces) {
        Set<String> files = new LinkedHashSet<>();
        for (JsonNode trace : traces) {
            JsonNode changes = trace.path("changes");
            if (!changes.isArray()) {
                continue;
            }
            for (JsonNode change : changes) {
                String path = normalize(change.path("path").asText(""));
                if (!path.isEmpty()) {
                    files.add(path);
                }
                if (files.size() >= MAX_FILES) {
                    return new ArrayList<>(files);
                }
            }
        }
        return new ArrayList<>(files);
    }

    private static List<String> openQuestions(List<JsonNode> traces) {
        Set<String> questions = new LinkedHashSet<>();
        for (int i = traces.size() - 1; i >= 0 && questions.size() < MAX_QUESTIONS; i--) {
            JsonNode tools = traces.get(i).path("tools");
            if (!tools.isArray()) {
                continue;
            }
            for (JsonNode tool : tools) {
                if (!ASK_USER_QUESTION.equals(tool.path("name").asText(""))
                        || !"running".equals(tool.path("status").asText(""))) {
                    continue;
                }
                String question = questionArgument(tool.path("args").asText(""));
                if (!question.isEmpty()) {
                    questions.add(abbreviate(question, MAX_OBJECTIVE_CHARS));
                }
                if (questions.size() >= MAX_QUESTIONS) {
                    break;
                }
            }
        }
        return new ArrayList<>(questions);
    }

    /** args 是 JSON 字符串；解析失败时退化为参数原文，仍能给出问题线索 */
    private static String questionArgument(String args) {
        String normalized = normalize(args);
        if (normalized.isEmpty()) {
            return "";
        }
        try {
            JsonNode node = MAPPER.readTree(normalized);
            String question = normalize(node.path("question").asText(""));
            return question.isEmpty() ? normalized : question;
        } catch (Exception e) {
            return normalized;
        }
    }

    private static JsonNode parse(String traceJson) {
        if (traceJson == null || traceJson.isBlank()) {
            return null;
        }
        try {
            return MAPPER.readTree(traceJson);
        } catch (Exception e) {
            // 历史 trace 结构变化或损坏时只丢这条消息的轨迹，不影响任务态主体
            return null;
        }
    }

    private static String normalize(String text) {
        return text == null ? "" : text.replaceAll("\\s+", " ").trim();
    }

    private static String abbreviate(String text, int max) {
        if (text.length() <= max) {
            return text;
        }
        return text.substring(0, max) + "…";
    }
}
