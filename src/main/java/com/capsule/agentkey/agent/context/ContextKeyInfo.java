package com.capsule.agentkey.agent.context;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * M3 Phase 3：上下文压缩的确定性规则提取与关键信息保全校验。
 *
 * <p>从待压缩历史里提取五类关键信息：涉及文件、最近编辑、技术决策、未完成步骤、验证状态。
 * 规则足够完整时直接生成规则摘要（不调用模型，摘要 token 成本为 0）；规则不足时才调用模型，
 * 模型摘要产出后再对照同一份关键信息清单做校验，缺失项用规则提取补齐，不重读全文。</p>
 */
final class ContextKeyInfo {

    static final int MAX_FILES = 25;
    static final int MAX_DECISIONS = 8;
    static final int MAX_STEPS = 10;

    private static final Pattern DECISION_PATTERN = Pattern.compile(
            "决定|决策|选择|采用|放弃|改用|不要|不再|必须|不能|结论|方案|decided|decision|avoid|instead|must not|do not",
            Pattern.CASE_INSENSITIVE);
    private static final Pattern TASK_STEP_PATTERN = Pattern.compile(
            "^\\s*\\d+[.、)]\\s*\\[(pending|in_progress|completed|aborted)]\\s*(.+)$");
    private static final Pattern FREE_STEP_PATTERN = Pattern.compile(
            "^\\s*(?:[-*]|\\d+[.、)])\\s*(?:TODO|待办|未完成|下一步|pending)\\s*[:：\\]]?\\s*(.+)$",
            Pattern.CASE_INSENSITIVE);
    private static final Pattern VERIFY_FAILED = Pattern.compile(
            "FAILED|失败|ERROR|不通过|not\\s+passed", Pattern.CASE_INSENSITIVE);
    private static final Pattern VERIFY_PASSED = Pattern.compile(
            "PASSED|通过|SUCCESS|成功", Pattern.CASE_INSENSITIVE);

    private final LinkedHashSet<String> files = new LinkedHashSet<>();
    private final LinkedHashSet<String> modifiedFiles = new LinkedHashSet<>();
    private final LinkedHashSet<String> recentEdits = new LinkedHashSet<>();
    private final LinkedHashSet<String> decisions = new LinkedHashSet<>();
    private final LinkedHashMap<String, String> unfinishedSteps = new LinkedHashMap<>();
    private String verificationStatus = "";
    private String verificationDetail = "";

    private record ToolCall(String name, String arguments) {
    }

    private record CheckItem(String label, String needle) {
    }

    private ContextKeyInfo() {
    }

    static ContextKeyInfo extract(List<ObjectNode> messages, int from, int to) {
        ContextKeyInfo info = new ContextKeyInfo();
        if (messages == null || messages.isEmpty()) {
            return info;
        }
        ObjectMapper mapper = new ObjectMapper();
        Map<String, ToolCall> calls = new LinkedHashMap<>();
        int end = Math.min(Math.max(0, to), messages.size());
        for (int i = Math.max(0, from); i < end; i++) {
            ObjectNode message = messages.get(i);
            String role = message.path("role").asText("");
            if ("assistant".equals(role)) {
                JsonNode toolCalls = message.get("tool_calls");
                if (toolCalls != null && toolCalls.isArray()) {
                    for (JsonNode call : toolCalls) {
                        String id = call.path("id").asText("");
                        String name = call.path("function").path("name").asText("");
                        String arguments = call.path("function").path("arguments").asText("");
                        if (!name.isEmpty()) {
                            calls.put(id, new ToolCall(name, arguments));
                            info.collectToolCall(name, arguments, mapper);
                        }
                    }
                }
                info.collectText(message.path("content").asText(""));
            } else if ("user".equals(role)) {
                info.collectText(message.path("content").asText(""));
            } else if ("tool".equals(role)) {
                ToolCall call = calls.get(message.path("tool_call_id").asText(""));
                if (call != null && "verify".equals(call.name())) {
                    info.collectVerification(message.path("content").asText(""));
                }
            }
        }
        return info;
    }

    private void collectToolCall(String name, String arguments, ObjectMapper mapper) {
        JsonNode args;
        try {
            args = mapper.readTree(arguments == null || arguments.isBlank() ? "{}" : arguments);
        } catch (Exception e) {
            return;
        }
        switch (name) {
            case "read_file" -> addFile(text(args, "path"), false);
            case "write_file", "edit_file", "delete_file" -> addFile(text(args, "path"), true);
            case "edit_files" -> {
                JsonNode edits = args.path("edits");
                if (edits.isArray()) {
                    for (JsonNode edit : edits) {
                        addFile(text(edit, "path"), true);
                    }
                }
            }
            case "update_plan" -> {
                JsonNode steps = args.path("steps");
                if (steps.isArray()) {
                    for (JsonNode step : steps) {
                        String status = text(step, "status").toLowerCase(Locale.ROOT);
                        String title = text(step, "title");
                        if (!title.isBlank() && ("pending".equals(status) || "in_progress".equals(status))) {
                            addStep(title, status);
                        }
                    }
                }
            }
            default -> {
                // 其它工具不参与关键信息清单
            }
        }
    }

    private static String text(JsonNode node, String field) {
        return node == null ? "" : node.path(field).asText("").trim();
    }

    private void addFile(String path, boolean modified) {
        if (path == null || path.isBlank() || path.length() > 300 || files.size() >= MAX_FILES) {
            return;
        }
        if (path.startsWith("【") || path.contains("\n")) {
            return;
        }
        files.add(path);
        if (modified) {
            modifiedFiles.add(path);
            if (recentEdits.size() >= 8) {
                String oldest = recentEdits.iterator().next();
                if (!oldest.equals(path)) {
                    recentEdits.remove(oldest);
                }
            }
            recentEdits.remove(path);
            recentEdits.add(path);
        }
    }

    private void addDecision(String text) {
        String cleaned = cleanLine(text);
        if (cleaned.isBlank() || cleaned.length() < 4 || decisions.size() >= MAX_DECISIONS) {
            return;
        }
        if (cleaned.length() > 180) {
            cleaned = cleaned.substring(0, 180);
        }
        decisions.add(cleaned);
    }

    private void addStep(String title, String status) {
        String cleaned = cleanLine(title);
        if (cleaned.isBlank() || unfinishedSteps.size() >= MAX_STEPS) {
            return;
        }
        unfinishedSteps.put(cleaned.length() > 100 ? cleaned.substring(0, 100) : cleaned,
                status == null || status.isBlank() ? "pending" : status);
    }

    private void collectVerification(String content) {
        String trimmed = content == null ? "" : content.trim();
        if (trimmed.isEmpty()) {
            return;
        }
        String status;
        if (VERIFY_FAILED.matcher(trimmed).find()) {
            status = "FAILED";
        } else if (VERIFY_PASSED.matcher(trimmed).find()) {
            status = "PASSED";
        } else {
            return;
        }
        verificationStatus = status;
        String firstLine = trimmed.split("\\R", 2)[0].trim();
        verificationDetail = firstLine.length() > 140 ? firstLine.substring(0, 140) : firstLine;
    }

    private void collectText(String content) {
        if (content == null || content.isBlank()) {
            return;
        }
        boolean inDecisions = false;
        for (String rawLine : content.split("\\R")) {
            String line = rawLine.trim();
            if (line.isEmpty()) {
                continue;
            }
            if (line.startsWith(TaskStateMessage.HEADER)) {
                continue;
            }
            if (line.startsWith("已改动文件：") || line.startsWith("已改动文件:")) {
                String rest = line.substring(line.indexOf('：') >= 0 ? line.indexOf('：') + 1 : line.indexOf(':') + 1);
                for (String part : rest.split("[、,，]")) {
                    addFile(part.trim(), true);
                }
                continue;
            }
            if (line.startsWith("关键决策")) {
                inDecisions = true;
                continue;
            }
            if (line.startsWith("待确认问题") || line.startsWith("执行约束")
                    || line.startsWith("【")) {
                inDecisions = false;
            }
            if (inDecisions && line.startsWith("-")) {
                addDecision(line.substring(1));
                continue;
            }
            Matcher taskStep = TASK_STEP_PATTERN.matcher(line);
            if (taskStep.matches()) {
                String status = taskStep.group(1);
                if ("pending".equals(status) || "in_progress".equals(status)) {
                    addStep(taskStep.group(2), status);
                }
                continue;
            }
            Matcher freeStep = FREE_STEP_PATTERN.matcher(line);
            if (freeStep.matches()) {
                addStep(freeStep.group(1), "pending");
                continue;
            }
            if (line.length() <= 220 && DECISION_PATTERN.matcher(line).find()
                    && !line.startsWith("说明：") && !line.startsWith("涉及文件")
                    && !line.startsWith("最近编辑") && !line.startsWith("执行约束")
                    && !line.startsWith("待确认问题") && !line.startsWith("状态：")
                    && !line.startsWith("目标：") && !line.startsWith("计划：")) {
                addDecision(line.replaceFirst("^[-*•]\\s*", ""));
            }
        }
    }

    private static String cleanLine(String text) {
        if (text == null) {
            return "";
        }
        String cleaned = text.trim().replaceFirst("^[-*•]\\s*", "");
        return cleaned.replaceAll("\\s+", " ");
    }

    /** 规则提取是否足够完整，可直接作为压缩摘要而无需调用模型 */
    boolean sufficient() {
        return !files.isEmpty() && (!decisions.isEmpty() || !unfinishedSteps.isEmpty());
    }

    boolean isEmpty() {
        return files.isEmpty() && decisions.isEmpty() && unfinishedSteps.isEmpty()
                && verificationStatus.isEmpty();
    }

    private List<CheckItem> checklist() {
        List<CheckItem> items = new ArrayList<>();
        for (String file : files) {
            items.add(new CheckItem("文件 " + file, file));
        }
        for (String decision : decisions) {
            items.add(new CheckItem("技术决策 " + decision, decision));
        }
        for (String step : unfinishedSteps.keySet()) {
            items.add(new CheckItem("未完成步骤 " + step, step));
        }
        if (!verificationStatus.isEmpty()) {
            items.add(new CheckItem("验证状态 " + verificationStatus, verificationStatus));
        }
        return items;
    }

    int totalCount() {
        return checklist().size();
    }

    int retainedCount(String summary) {
        if (summary == null || summary.isBlank()) {
            return 0;
        }
        String normalized = summary.toLowerCase(Locale.ROOT);
        int retained = 0;
        for (CheckItem item : checklist()) {
            if (normalized.contains(item.needle().toLowerCase(Locale.ROOT))) {
                retained++;
            }
        }
        return retained;
    }

    String render() {
        if (isEmpty()) {
            return "";
        }
        StringBuilder sb = new StringBuilder("【规则提取关键信息】\n");
        if (!files.isEmpty()) {
            sb.append("涉及文件：");
            int index = 0;
            for (String file : files) {
                if (index++ > 0) {
                    sb.append("、");
                }
                sb.append(file).append(modifiedFiles.contains(file) ? "（修改）" : "（读取）");
            }
            sb.append('\n');
        }
        if (!recentEdits.isEmpty()) {
            sb.append("最近编辑：").append(String.join("、", recentEdits)).append('\n');
        }
        if (!decisions.isEmpty()) {
            sb.append("技术决策：\n");
            for (String decision : decisions) {
                sb.append("- ").append(decision).append('\n');
            }
        }
        if (!unfinishedSteps.isEmpty()) {
            sb.append("未完成步骤：\n");
            int index = 1;
            for (Map.Entry<String, String> entry : unfinishedSteps.entrySet()) {
                sb.append(index++).append(". [").append(entry.getValue()).append("] ")
                        .append(entry.getKey()).append('\n');
            }
        }
        if (!verificationStatus.isEmpty()) {
            sb.append("验证状态：").append(verificationStatus);
            if (!verificationDetail.isBlank()) {
                sb.append("（").append(verificationDetail).append("）");
            }
            sb.append('\n');
        }
        return sb.toString().trim();
    }

    /**
     * 对照关键信息清单检查摘要，返回仅含缺失项的规则补充段落；没有缺失返回空串。
     */
    String missingSupplement(String summary) {
        if (isEmpty()) {
            return "";
        }
        String normalized = summary == null ? "" : summary.toLowerCase(Locale.ROOT);
        Set<String> missingFiles = new LinkedHashSet<>();
        for (String file : files) {
            if (!normalized.contains(file.toLowerCase(Locale.ROOT))) {
                missingFiles.add(file);
            }
        }
        List<String> missingDecisions = new ArrayList<>();
        for (String decision : decisions) {
            if (!normalized.contains(decision.toLowerCase(Locale.ROOT))) {
                missingDecisions.add(decision);
            }
        }
        List<String> missingSteps = new ArrayList<>();
        for (Map.Entry<String, String> entry : unfinishedSteps.entrySet()) {
            if (!normalized.contains(entry.getKey().toLowerCase(Locale.ROOT))) {
                missingSteps.add("[" + entry.getValue() + "] " + entry.getKey());
            }
        }
        boolean missingVerify = !verificationStatus.isEmpty()
                && !normalized.contains(verificationStatus.toLowerCase(Locale.ROOT));
        if (missingFiles.isEmpty() && missingDecisions.isEmpty() && missingSteps.isEmpty() && !missingVerify) {
            return "";
        }
        StringBuilder sb = new StringBuilder("【规则提取补充（摘要缺失项）】\n");
        if (!missingFiles.isEmpty()) {
            sb.append("涉及文件：").append(String.join("、", missingFiles)).append('\n');
        }
        if (!missingDecisions.isEmpty()) {
            sb.append("技术决策：\n");
            for (String decision : missingDecisions) {
                sb.append("- ").append(decision).append('\n');
            }
        }
        if (!missingSteps.isEmpty()) {
            sb.append("未完成步骤：\n");
            int index = 1;
            for (String step : missingSteps) {
                sb.append(index++).append(". ").append(step).append('\n');
            }
        }
        if (missingVerify) {
            sb.append("验证状态：").append(verificationStatus).append('\n');
        }
        return sb.toString().trim();
    }
}
