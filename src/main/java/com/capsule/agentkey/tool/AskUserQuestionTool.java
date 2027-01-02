package com.capsule.agentkey.tool;

import com.capsule.agentkey.service.ReActAgentService.StreamCallback;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.function.BooleanSupplier;

/**
 * P7-06：ask_user_question —— 模型可调用的"停下来问用户" tool。
 *
 * <p>用法示例：模型在执行中发现需要用户选择方向或补充信息时调用：</p>
 * <pre>
 * ask_user_question({
 *   "questions": [{
 *     "id": "scope_choice",
 *     "header": "改动范围",
 *     "question": "这次改接口还是加 wrapper？",
 *     "options": [
 *       { "label": "改接口定义 (Recommended)", "description": "同步更新所有调用方" },
 *       { "label": "加 wrapper",              "description": "不侵入现有接口" }
 *     ],
 *     "multi_select": false
 *   }]
 * })
 * </pre>
 *
 * <p>tool 调用会：</p>
 * <ol>
 *   <li>通过 {@link StreamCallback#onUserQuestion} 推 SSE 事件，前端弹选项卡</li>
 *   <li>挂起 ReAct 循环，等待用户回答</li>
 *   <li>用户通过 {@code POST /api/agent/runs/{runId}/answer} 回答后恢复</li>
 * </ol>
 *
 * <p>提示词约束：提问务必精炼（问题不超过 2 句，选项标题不超过 15 字，选项说明不超过 1 句），
 * 避免打断用户阅读节奏和卡片过高。</p>
 *
 * <p>设计约束（和 DeepSeek Harness 同方向）：</p>
 * <ul>
 *   <li>不支持子 agent 调用——只由 root agent 使用</li>
 *   <li>默认不设等待上限：用户离开时卡片一直保留，只能靠停止/取消退出；等待期间按 500ms 分片响应取消</li>
 *   <li>如需上限，可用 {@code agent.ask-user-question.max-wait-seconds} 配置（超时返回错误让模型自行决策）</li>
 *   <li>一次只能问一个 question（简化实现）</li>
 * </ul>
 */
@Component
public final class AskUserQuestionTool {

    /** 等待上限（秒）；0 或负数表示不设上限，只由取消/停止退出 */
    private final long maxWaitSeconds;

    /** 分片等待粒度：每 500ms 检查一次取消标记，保证 /chat/stop 能被及时响应 */
    private static final long WAIT_SLICE_MS = 500L;

    private final Map<Long, Pending> pendingByRunId = new ConcurrentHashMap<>();

    public AskUserQuestionTool(
            @Value("${agent.ask-user-question.max-wait-seconds:0}") long maxWaitSeconds) {
        this.maxWaitSeconds = maxWaitSeconds;
    }

    /**
     * 给选项补 {@code recommended} 标记：模型在 label/description 里写 Recommended / 推荐 的即为推荐项；
     * 一个都没标时默认第一项，保证前端「不选直接提交」时总有一个默认答案。
     */
    static List<Map<String, Object>> markRecommended(List<Map<String, Object>> options) {
        if (options == null || options.isEmpty()) {
            return List.of();
        }
        boolean anyMarked = options.stream().anyMatch(AskUserQuestionTool::isRecommended);
        List<Map<String, Object>> result = new ArrayList<>(options.size());
        for (int i = 0; i < options.size(); i++) {
            Map<String, Object> copy = new LinkedHashMap<>(options.get(i));
            copy.put("recommended", anyMarked ? isRecommended(options.get(i)) : i == 0);
            result.add(copy);
        }
        return result;
    }

    private static boolean isRecommended(Map<String, Object> option) {
        String text = option.get("label") + " " + option.get("description");
        return text.toLowerCase(Locale.ROOT).contains("recommended") || text.contains("推荐");
    }

    /**
     * 执行 ask_user_question tool。
     *
     * @param runId           当前 Run id（用于 Controller 回传回答）
     * @param questionId      稳定 id，用户回答时回传
     * @param question        问题文本
     * @param header          可选小标题
     * @param options         可选选项列表 [{"label": "...", "description": "..."}]
     * @param multiSelect     是否允许多选
     * @param callback        用于推 SSE 事件
     * @param cancelRequested 外部取消信号（Run 停止时触发）
     * @return 用户回答的 JSON：{ "answers": [{ "id": "...", "selected": [...], "custom": "..." }] }
     */
    public String ask(Long runId, String questionId, String question, String header,
                      List<Map<String, Object>> options, boolean multiSelect,
                      StreamCallback callback, java.util.function.BooleanSupplier cancelRequested) {
        // 1. 注册 pending question
        CompletableFuture<UserAnswer> future = new CompletableFuture<>();
        pendingByRunId.put(runId, new Pending(questionId, future));

        // 2. 推 SSE 事件（触发 WAITING_USER_INPUT 状态迁移 + event:user_question）
        List<Map<String, Object>> effectiveOptions = markRecommended(options);
        callback.onUserQuestion(questionId, question, header, effectiveOptions, multiSelect);

        try {
            // 3. 等待用户回答：分片等待，保证 /chat/stop 置位取消标记后 500ms 内就能退出。
            //    默认不设总上限；配置了 maxWaitSeconds 时才按 deadline 超时。
            boolean hasLimit = maxWaitSeconds > 0;
            long deadlineNanos = hasLimit
                    ? System.nanoTime() + TimeUnit.SECONDS.toNanos(maxWaitSeconds)
                    : 0L;
            UserAnswer answer;
            while (true) {
                if (cancelRequested.getAsBoolean()) {
                    pendingByRunId.remove(runId);
                    return "{ \"error\": \"CANCELLED\", "
                            + "\"message\": \"Run 已被用户停止，放弃本次等待\" }";
                }
                long sliceMs = WAIT_SLICE_MS;
                if (hasLimit) {
                    long remainingMs = (deadlineNanos - System.nanoTime()) / 1_000_000L;
                    if (remainingMs <= 0) {
                        pendingByRunId.remove(runId);
                        return "{ \"error\": \"USER_INPUT_TIMEOUT\", "
                                + "\"message\": \"等待用户输入超过 " + maxWaitSeconds
                                + " 秒，请改用不需要用户确认的稳妥方案继续\" }";
                    }
                    sliceMs = Math.min(WAIT_SLICE_MS, remainingMs);
                }
                try {
                    answer = future.get(sliceMs, TimeUnit.MILLISECONDS);
                    break;
                } catch (TimeoutException sliceTimeout) {
                    // 继续下一片，检查取消标记与总超时
                }
            }

            // 4. 正常返回——按 DHS 格式返回：{ "answers": [{ "id": "...", "selected": [...], "custom": "..." }] }
            StringBuilder sb = new StringBuilder();
            sb.append("{ \"answers\": [{ ");
            sb.append("\"id\": \"").append(escapeJson(answer.questionId)).append("\", ");
            sb.append("\"selected\": [");
            if (answer.selected != null) {
                for (int i = 0; i < answer.selected.size(); i++) {
                    if (i > 0) sb.append(", ");
                    sb.append("\"").append(escapeJson(answer.selected.get(i))).append("\"");
                }
            }
            sb.append("]");
            if (answer.custom != null && !answer.custom.isBlank()) {
                sb.append(", \"custom\": \"").append(escapeJson(answer.custom)).append("\"");
            }
            sb.append(" }] }");
            return sb.toString();

        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return "{ \"error\": \"INTERRUPTED\", \"message\": \"等待用户输入时线程被中断\" }";
        } catch (java.util.concurrent.CancellationException e) {
            return "{ \"error\": \"CANCELLED\", \"message\": \"Run 已被取消，放弃本次等待\" }";
        } catch (Exception e) {
            return "{ \"error\": \"INTERNAL_ERROR\", \"message\": \"" + escapeJson(e.getMessage()) + "\" }";
        } finally {
            pendingByRunId.remove(runId);
        }
    }

    /**
     * Controller 端点调用：用户回答了某个 Run 的等待问题。
     */
    public boolean resolve(Long runId, UserAnswer answer) {
        Pending pending = pendingByRunId.get(runId);
        if (pending == null || !pending.questionId.equals(answer.questionId)) {
            return false;
        }
        pending.future.complete(answer);
        return true;
    }

    /** Run 被停止时清理 pending。 */
    public void cleanup(Long runId) {
        Pending p = pendingByRunId.remove(runId);
        if (p != null) {
            p.future.cancel(true);
        }
    }

    // ---------------------------------------------------------------
    // 内部数据结构
    // ---------------------------------------------------------------

    public record UserAnswer(String questionId, List<String> selected, String custom) {}

    private record Pending(String questionId, CompletableFuture<UserAnswer> future) {}

    private static String escapeJson(String s) {
        if (s == null) return "";
        return s.replace("\\", "\\\\")
                .replace("\"", "\\\"")
                .replace("\n", "\\n")
                .replace("\r", "\\r")
                .replace("\t", "\\t");
    }
}
