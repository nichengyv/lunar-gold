package com.capsule.agentkey.agent.context;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import java.util.List;

/**
 * R8b：把历史 assistant 消息里的工具轨迹压缩成「动作 + 结果摘要」。
 *
 * <p>历史表只保存 assistant 的最终文本与 trace；直接回放 trace 会塞入大量参数和结果。
 * 这里只保留「工具名（关键参数）→ 成功/失败」，让模型知道上一轮做过什么，
 * 又不把上下文预算重新撑大。
 */
public final class ToolTraceCompactor {

    /** 摘要标记；测试与可读性都依赖它 */
    public static final String MARKER = "（本轮工具动作：";
    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final int MAX_TOOLS = 8;
    private static final int MAX_SUMMARY_CHARS = 400;
    private static final int MAX_ARG_CHARS = 60;
    private static final int MAX_ERROR_CHARS = 60;
    private static final List<String> ARG_FIELDS =
            List.of("path", "file_path", "pattern", "query", "command", "dir");

    private ToolTraceCompactor() {
    }

    /**
     * @param content    assistant 原始文本；可为 null
     * @param traceJson  assistant 的 trace JSON；为空或结构不符时原样返回 content
     */
    public static String append(String content, String traceJson) {
        JsonNode tools = tools(traceJson);
        if (tools == null || tools.isEmpty()) {
            return content;
        }

        StringBuilder summary = new StringBuilder();
        int counted = 0;
        boolean truncated = false;
        for (JsonNode tool : tools) {
            if (counted >= MAX_TOOLS) {
                truncated = true;
                break;
            }
            String name = tool.path("name").asText("");
            if (name.isBlank()) {
                continue;
            }
            if (!summary.isEmpty()) {
                summary.append("；");
            }
            summary.append(name);
            String argument = keyArgument(tool.path("args").asText(""));
            if (!argument.isBlank()) {
                summary.append('(').append(argument).append(')');
            }
            String status = tool.path("status").asText("");
            summary.append(" → ").append(statusText(status));
            String error = tool.path("error").asText("");
            if ("error".equals(status) && !error.isBlank()) {
                summary.append("：").append(abbreviate(normalize(error), MAX_ERROR_CHARS));
            }
            counted++;
            if (summary.length() > MAX_SUMMARY_CHARS) {
                truncated = true;
                break;
            }
        }
        if (counted == 0) {
            return content;
        }

        String text = summary.toString();
        if (text.length() > MAX_SUMMARY_CHARS) {
            text = text.substring(0, MAX_SUMMARY_CHARS) + "…";
        }
        if (truncated) {
            text = text + "…（其余动作略）";
        }
        String prefix = content == null ? "" : content;
        return prefix + (prefix.isEmpty() ? "" : "\n\n") + MARKER + text + "）";
    }

    private static JsonNode tools(String traceJson) {
        if (traceJson == null || traceJson.isBlank()) {
            return null;
        }
        try {
            JsonNode trace = MAPPER.readTree(traceJson);
            JsonNode tools = trace.path("tools");
            return tools.isArray() ? tools : null;
        } catch (Exception e) {
            // 历史 trace 损坏时不影响正文回放
            return null;
        }
    }

    private static String keyArgument(String argsJson) {
        if (argsJson == null || argsJson.isBlank()) {
            return "";
        }
        try {
            JsonNode args = MAPPER.readTree(argsJson);
            for (String field : ARG_FIELDS) {
                String value = normalize(args.path(field).asText(""));
                if (!value.isEmpty()) {
                    return abbreviate(value, MAX_ARG_CHARS);
                }
            }
        } catch (Exception ignored) {
            // 非 JSON 参数按原文截断
        }
        return abbreviate(normalize(argsJson), MAX_ARG_CHARS);
    }

    private static String statusText(String status) {
        return switch (status == null ? "" : status) {
            case "success" -> "成功";
            case "error" -> "失败";
            case "running" -> "未完成";
            default -> status == null || status.isBlank() ? "未知" : status;
        };
    }

    private static String normalize(String text) {
        return text == null ? "" : text.replaceAll("\\s+", " ").trim();
    }

    private static String abbreviate(String text, int max) {
        return text.length() <= max ? text : text.substring(0, max) + "…";
    }
}
