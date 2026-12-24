package com.capsule.agentkey.client;

import com.capsule.agentkey.config.SpringAiChatModelConfig;
import com.capsule.agentkey.exception.BusinessException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import lombok.extern.slf4j.Slf4j;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.content.Media;
import org.springframework.ai.chat.messages.Message;
import org.springframework.ai.chat.messages.SystemMessage;
import org.springframework.ai.chat.messages.ToolResponseMessage;
import org.springframework.ai.chat.messages.UserMessage;
import org.springframework.ai.chat.model.ChatModel;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.chat.model.Generation;
import org.springframework.ai.chat.prompt.Prompt;
import org.springframework.ai.openai.OpenAiChatOptions;
import org.springframework.ai.tool.ToolCallback;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.core.io.ByteArrayResource;
import org.springframework.stereotype.Component;
import org.springframework.util.MimeType;

import java.time.Duration;
import java.util.ArrayList;
import java.util.Base64;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

/**
 * 对话客户端（第四十四批接入 Spring AI，第四十九批删旧后为唯一实现）。
 *
 * 流式签名与回调走中立接口 {@link AgentStreamCallback}，
 * ReAct 循环只换调用实现，不改编排逻辑、不改 SSE 事件协议。
 *
 * 行为约定：
 * - 文本按 delta 逐片回调 onChunk；
 * - 工具调用按分片累积成完整 JSON，结束后一次性回调 onToolCalls；
 * - 结束后回调 onComplete，异常回调 onError。
 */
@Component
@Slf4j
public class SpringAiAgentClient implements AgentClient {

    private final SpringAiChatModelConfig modelConfig;
    private final ProviderCircuitBreaker circuitBreaker;
    private final ModelCapabilityRegistry capabilityRegistry;

    /** 辅助调用（摘要/视觉）超时兜底：虚拟线程等待，避免阻塞请求线程 */
    private static final ExecutorService SYNC_EXECUTOR =
            Executors.newVirtualThreadPerTaskExecutor();

    /** Spring 注入用：带完整能力注册表（多构造器场景下显式标注，避免歧义） */
    @Autowired
    public SpringAiAgentClient(SpringAiChatModelConfig modelConfig,
                               ProviderCircuitBreaker circuitBreaker,
                               ModelCapabilityRegistry capabilityRegistry) {
        this.modelConfig = modelConfig;
        this.circuitBreaker = circuitBreaker;
        this.capabilityRegistry = capabilityRegistry;
    }

    /** 兼容旧构造（单测用）：使用内置默认能力，不带配置覆盖 */
    public SpringAiAgentClient(SpringAiChatModelConfig modelConfig,
                               ProviderCircuitBreaker circuitBreaker) {
        this(modelConfig, circuitBreaker, ModelCapabilityRegistry.defaults());
    }

    /**
     * P4-06：流式调用带超时、指数退避重试与 Provider 级熔断。
     *
     * <p>规则：
     * <ul>
     *   <li>已经输出过 chunk 的请求绝不重试——否则用户会看到重复内容；
     *   <li>只有瞬时错误（429/5xx/超时/连接中断）才重试，鉴权或参数错误直接换 fallback；
     *   <li>同一 Provider 连续失败达到阈值后熔断，窗口期内快速失败；
     *   <li>整条链路最终失败时只回调一次 {@code onError}，避免上层重复收尾。
     * </ul>
     */
    @Override
    public StreamResult streamChat(String apiKey, String model, List<ObjectNode> messages,
                           List<ToolCallback> toolCallbacks, String memorySummary,
                           ModelCallOptions options, AgentStreamCallback callback) {
        String provider = modelConfig.providerId(options == null ? null : options.baseUrl());
        List<String> candidates = new ArrayList<>();
        candidates.add(model);
        candidates.addAll(modelConfig.fallbackModelsFor(model));

        Throwable lastErr = null;
        for (int c = 0; c < candidates.size(); c++) {
            String candidate = candidates.get(c);
            for (int attempt = 1; attempt <= modelConfig.maxAttempts(); attempt++) {
                if (!circuitBreaker.allowRequest(provider)) {
                    // 保留上一次真实失败原因，只有从未调用过才用熔断提示兜底
                    if (lastErr == null) {
                        lastErr = new IllegalStateException("模型服务暂时不可用（熔断中），请稍后重试");
                    }
                    break;
                }
                if (attempt > 1 && !sleepBackoff(attempt - 1)) {
                    if (lastErr == null) {
                        lastErr = new IllegalStateException("模型调用重试被中断");
                    }
                    break;
                }
                StreamResult result = doStream(apiKey, candidate, messages, toolCallbacks,
                        memorySummary, options, callback);
                if (result.error() == null) {
                    circuitBreaker.recordSuccess(provider);
                    if (c != 0 || attempt > 1) {
                        log.info("模型 {} 调用成功（fallback 序号={}, 第 {} 次尝试）", candidate, c, attempt);
                    }
                    return result;
                }
                circuitBreaker.recordFailure(provider);
                lastErr = result.error();
                // 已经输出过内容：不重试，也不换模型，避免重复输出
                if (result.sentChunk()) {
                    callback.onError(lastErr);
                    return result;
                }
                if (!isRetryable(lastErr)) {
                    break;
                }
                log.warn("模型 {} 第 {} 次调用失败（{}），准备重试",
                        candidate, attempt, lastErr.getMessage());
            }
            if (lastErr != null && !isRetryable(lastErr)) {
                break;
            }
            if (circuitBreaker.isOpen(provider)) {
                break;
            }
        }

        Throwable failure = lastErr == null
                ? new IllegalStateException("没有可用的模型调用")
                : lastErr;
        callback.onError(failure);
        return new StreamResult(failure, false);
    }

    /** 指数退避；被中断时返回 false 让调用方停止重试 */
    private boolean sleepBackoff(int attempt) {
        long base = modelConfig.retryBackoffMs();
        long delay = Math.min(base << Math.min(attempt - 1, 4), 8000L);
        if (delay <= 0) return true;
        try {
            Thread.sleep(delay);
            return true;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return false;
        }
    }

    /**
     * 是否值得重试：限流、上游 5xx、连接中断、超时属于瞬时错误；
     * 401/403/400 这类是配置或参数问题，重试只会浪费配额。
     */
    static boolean isRetryable(Throwable error) {
        Throwable current = error;
        for (int depth = 0; current != null && depth < 5; depth++) {
            if (current instanceof TimeoutException
                    || current instanceof java.io.IOException
                    || current instanceof java.net.ConnectException) {
                return true;
            }
            String name = current.getClass().getSimpleName();
            if (name.contains("Transient") || name.contains("Timeout")) {
                return true;
            }
            String msg = String.valueOf(current.getMessage());
            if (msg.matches("(?s).*(\\b429\\b|\\b500\\b|\\b502\\b|\\b503\\b|\\b504\\b|timed out|timeout|"
                    + "rate limit|Too Many Requests|Connection reset|connection reset).*")) {
                return true;
            }
            current = current.getCause();
        }
        return false;
    }

    private StreamResult doStream(String apiKey, String model, List<ObjectNode> messages,
                                  List<ToolCallback> toolCallbacks, String memorySummary,
                                  ModelCallOptions options, AgentStreamCallback callback) {
        AtomicReference<Throwable> streamError = new AtomicReference<>();
        AtomicBoolean sentChunk = new AtomicBoolean(false);

        // Spring AI 的流式 chunk 里工具调用仍是分片（id/name 首片出现，arguments 多片），
        // 这里按 id 累积；id 缺失的后续分片归到最近一个调用上。
        Map<String, ObjectNode> toolCallAcc = new LinkedHashMap<>();
        // 部分模型把 reasoning_content 累计在每次 chunk 的 metadata 里，这里按已下发长度做后缀 diff
        AtomicReference<String> reasoningSent = new AtomicReference<>("");
        try {
            ChatModel chatModel = modelConfig.create(apiKey, model,
                    options == null ? null : options.baseUrl());
            Prompt prompt = new Prompt(toSpringAiMessages(messages),
                    buildOptions(model, toolCallbacks, options));
            // 包装 callback：onChunk 触发时标记 sentChunk
            AgentStreamCallback wrapped = new AgentStreamCallback() {
                @Override public void onChunk(String c) { sentChunk.set(true); callback.onChunk(c); }
                @Override public void onReasoning(String r) { callback.onReasoning(r); }
                @Override public void onToolCalls(List<ObjectNode> tc) { callback.onToolCalls(tc); }
                @Override public void onUsage(long promptTokens, long completionTokens) {
                    callback.onUsage(promptTokens, completionTokens);
                }
                @Override public void onUsageDetail(long promptTokens, long completionTokens,
                                                    Long cacheRead, Long cacheWrite) {
                    callback.onUsageDetail(promptTokens, completionTokens, cacheRead, cacheWrite);
                }
                @Override public void onComplete() { callback.onComplete(); }
                @Override public void onError(Throwable t) { callback.onError(t); }
            };
            // 摘要仍追加到 system 文本尾部（与会话记忆 Advisor 的语义一致），但直接走 ChatModel：
            // ChatClient 自带工具执行循环，会绕过 ToolRegistry.dispatch 直接调用 BaseTool.call，
            // 把「工具执行必须经由 ToolRegistry.dispatch」这个兜底错误当成工具结果喂回模型。
            if (memorySummary != null && !memorySummary.isBlank()) {
                prompt = prompt.augmentSystemMessage(
                        system -> new SystemMessage(system.getText() + SessionMemoryAdvisor.section(memorySummary)));
            }
            // G2-02：子 Run 可以按调用覆盖空闲超时；默认沿用全局配置，不盲目调大
            long idleSeconds = options != null && options.idleTimeoutSeconds() != null
                    && options.idleTimeoutSeconds() > 0
                    ? options.idleTimeoutSeconds() : modelConfig.idleTimeoutSeconds();
            Duration idleTimeout = Duration.ofSeconds(idleSeconds);
            chatModel.stream(prompt)
                    // P4-06：两个分片之间的最大空闲时间；模型卡住时尽快失败而不是无限等待
                    .timeout(idleTimeout)
                    .doOnNext(response -> handleResponse(response, wrapped, toolCallAcc, reasoningSent))
                    .doOnError(streamError::set)
                    .blockLast();

            if (streamError.get() != null) {
                return new StreamResult(streamError.get(), sentChunk.get());
            }
            emitToolCalls(toolCallAcc, wrapped);
            return new StreamResult(null, sentChunk.get());
        } catch (Exception e) {
            log.error("Spring AI 流式请求失败 (model={})", model, e);
            // 由 streamChat 统一回调 onError，避免重试过程中重复通知上层
            return new StreamResult(e, sentChunk.get());
        }
    }

    /**
     * 第四十八批：非流式文本调用，供会话摘要等辅助任务使用。
     * 失败直接抛出，由调用方沿用原有降级策略（摘要失败则跳过注入）。
     */
    @Override
    public String callSync(String apiKey, String model, List<ObjectNode> messages, ModelCallOptions options) {
        ChatModel chatModel = modelConfig.create(apiKey, model,
                options == null ? null : options.baseUrl());
        OpenAiChatOptions.Builder builder = optionsBuilder(model, options);
        applyEffort(builder, model, options);
        Prompt prompt = new Prompt(toSpringAiMessages(messages), builder.build());
        return withTimeout(() -> extractText(chatModel.call(prompt)));
    }

    /**
     * 第四十八批：多模态转写，图片以 data URL 传入（与自研客户端收到的格式一致）。
     * 转成 Spring AI 的 UserMessage + Media，由 OpenAI 协议适配层编码成 image_url。
     */
    @Override
    public String callVision(String apiKey, String model, String instruction,
                             List<String> imageDataUrls, ModelCallOptions options) {
        List<Media> media = new ArrayList<>();
        if (imageDataUrls != null) {
            for (String url : imageDataUrls) {
                Media item = parseDataUrl(url);
                if (item != null) {
                    media.add(item);
                }
            }
        }
        UserMessage userMessage = UserMessage.builder().text(instruction).media(media).build();
        ChatModel chatModel = modelConfig.create(apiKey, model,
                options == null ? null : options.baseUrl());
        OpenAiChatOptions.Builder builder = optionsBuilder(model, options);
        applyEffort(builder, model, options);
        Prompt prompt = new Prompt(List.of(userMessage), builder.build());
        return withTimeout(() -> extractText(chatModel.call(prompt)));
    }

    /**
     * 构造单次调用选项：模型名 + 目标 base-url。
     * Spring AI 合并 prompt 选项与模型默认选项时，未设置字段沿用默认值；
     * 这里显式带上 base-url，保证非流式辅助调用也打到用户配置的服务。
     */
    private OpenAiChatOptions.Builder optionsBuilder(String model, ModelCallOptions options) {
        OpenAiChatOptions.Builder builder = OpenAiChatOptions.builder().model(model);
        if (options != null && options.baseUrl() != null && !options.baseUrl().isBlank()) {
            builder.baseUrl(options.baseUrl().trim().replaceAll("/+$", ""));
        }
        return builder;
    }

    /**
     * 非流式调用没有分片可以用来判断「空闲」，只能按总时长兜底；
     * 用虚拟线程等待，超时后取消任务，避免把请求线程挂死。
     */
    private String withTimeout(Callable<String> task) {
        Future<String> future = SYNC_EXECUTOR.submit(task);
        try {
            return future.get(modelConfig.syncTimeoutSeconds(), TimeUnit.SECONDS);
        } catch (TimeoutException e) {
            future.cancel(true);
            throw new IllegalStateException("模型调用超时（>" + modelConfig.syncTimeoutSeconds() + "s）", e);
        } catch (InterruptedException e) {
            future.cancel(true);
            Thread.currentThread().interrupt();
            throw new IllegalStateException("模型调用被中断", e);
        } catch (ExecutionException e) {
            Throwable cause = e.getCause() == null ? e : e.getCause();
            throw new IllegalStateException("模型调用失败: " + cause.getMessage(), cause);
        }
    }

    private String extractText(ChatResponse response) {
        if (response == null || response.getResult() == null || response.getResult().getOutput() == null) {
            return "";
        }
        String text = response.getResult().getOutput().getText();
        return text == null ? "" : text;
    }

    /** 解析 data:image/png;base64,xxx，失败返回 null（跳过该图，其余图片照常转写） */
    private Media parseDataUrl(String dataUrl) {
        if (dataUrl == null || !dataUrl.startsWith("data:")) {
            log.warn("图片 data URL 格式不正确，已跳过");
            return null;
        }
        int comma = dataUrl.indexOf(',');
        if (comma < 0) {
            log.warn("图片 data URL 缺少 base64 内容，已跳过");
            return null;
        }
        String header = dataUrl.substring(5, comma);
        int semi = header.indexOf(';');
        String mime = semi >= 0 ? header.substring(0, semi) : header;
        try {
            byte[] bytes = Base64.getDecoder().decode(dataUrl.substring(comma + 1));
            return new Media(MimeType.valueOf(mime), new ByteArrayResource(bytes));
        } catch (Exception e) {
            log.warn("图片 data URL 解析失败，已跳过: {}", e.getMessage());
            return null;
        }
    }

    private void handleResponse(ChatResponse response, AgentStreamCallback callback,
                                Map<String, ObjectNode> toolCallAcc,
                                AtomicReference<String> reasoningSent) {
        if (response == null || response.getResults() == null) {
            return;
        }
        // P4-07：usage 通常只出现在最后一个分片，拿到就上报，由上层按 run 累加
        org.springframework.ai.chat.metadata.Usage usage =
                response.getMetadata() == null ? null : response.getMetadata().getUsage();
        if (usage != null) {
            Number prompt = usage.getPromptTokens();
            Number completion = usage.getCompletionTokens();
            long p = prompt == null ? 0L : prompt.longValue();
            long c = completion == null ? 0L : completion.longValue();
            // A1-09：缓存命中/写入由 provider 侧自动完成，这里只观测、不改变行为。
            // DeepSeek 返回 prompt_cache_hit_tokens，OpenAI 返回 prompt_tokens_details.cached_tokens；
            // Spring AI 2.x 统一暴露为 cacheRead/cacheWrite，未映射时为 null（用 debug 看 native 原文）。
            Long cacheRead = usage.getCacheReadInputTokens();
            Long cacheWrite = usage.getCacheWriteInputTokens();
            if (cacheRead != null || cacheWrite != null) {
                log.info("model usage cache: prompt={} completion={} cacheRead={} cacheWrite={}",
                        p, c, cacheRead, cacheWrite);
            } else if (log.isDebugEnabled()) {
                log.debug("model usage raw: prompt={} completion={} native={}", p, c, usage.getNativeUsage());
            }
            if (p > 0 || c > 0) {
                callback.onUsageDetail(p, c, cacheRead, cacheWrite);
            }
        }
        for (Generation generation : response.getResults()) {
            AssistantMessage output = generation.getOutput();
            if (output == null) {
                continue;
            }
            String text = output.getText();
            if (text != null && !text.isEmpty()) {
                callback.onChunk(text);
            }
            emitReasoning(output, callback, reasoningSent);
            if (output.hasToolCalls()) {
                accumulateToolCalls(output.getToolCalls(), toolCallAcc);
            }
        }
    }

    /**
     * 把 AssistantMessage metadata 里的 reasoning_content 按增量转发。
     *
     * <p>流式分片通常携带「累计推理文本」，因此按已下发长度取后缀；
     * 若上游给的是单次增量（与前缀不一致），按新内容整段下发，避免丢字。
     */
    private void emitReasoning(AssistantMessage output, AgentStreamCallback callback,
                               AtomicReference<String> reasoningSent) {
        Map<String, Object> metadata = output.getMetadata();
        if (metadata == null) {
            return;
        }
        Object value = metadata.get("reasoningContent");
        if (!(value instanceof String reasoning) || reasoning.isEmpty()) {
            return;
        }
        String sent = reasoningSent.get();
        if (reasoning.equals(sent)) {
            return;
        }
        String delta;
        if (reasoning.startsWith(sent)) {
            delta = reasoning.substring(sent.length());
        } else {
            delta = reasoning;
        }
        reasoningSent.set(reasoning);
        if (!delta.isEmpty()) {
            callback.onReasoning(delta);
        }
    }

    /**
     * 把 OpenAI 的流式工具调用分片拼回完整调用。
     * 首片带 id/name，后续分片只有 arguments，因此无 id 时挂到最近一个累加器。
     */
    private void accumulateToolCalls(List<AssistantMessage.ToolCall> fragments,
                                     Map<String, ObjectNode> acc) {
        String lastKey = acc.isEmpty() ? null : new ArrayList<>(acc.keySet()).get(acc.size() - 1);
        for (AssistantMessage.ToolCall fragment : fragments) {
            String id = fragment.id();
            ObjectNode target;
            if (id != null && !id.isEmpty()) {
                target = acc.computeIfAbsent(id, this::newToolCall);
                lastKey = id;
            } else if (lastKey != null) {
                target = acc.get(lastKey);
            } else {
                lastKey = "call_" + acc.size();
                target = newToolCall(lastKey);
                acc.put(lastKey, target);
            }

            ObjectNode function = (ObjectNode) target.get("function");
            if (fragment.name() != null && !fragment.name().isEmpty()
                    && function.path("name").asText("").isEmpty()) {
                function.put("name", fragment.name());
            }
            if (fragment.arguments() != null) {
                function.put("arguments", function.path("arguments").asText("") + fragment.arguments());
            }
        }
    }

    private ObjectNode newToolCall(String id) {
        ObjectNode call = com.fasterxml.jackson.databind.node.JsonNodeFactory.instance.objectNode();
        call.put("id", id);
        call.put("type", "function");
        ObjectNode function = call.putObject("function");
        function.put("name", "");
        function.put("arguments", "");
        return call;
    }

    private void emitToolCalls(Map<String, ObjectNode> acc, AgentStreamCallback callback) {
        if (!acc.isEmpty()) {
            callback.onToolCalls(new ArrayList<>(acc.values()));
        }
    }

    /**
     * 工具定义由 BaseTool.toToolCallback 提供（ToolRegistry 完成权限过滤），
     * Spring AI 2 只负责解析定义并转换为 OpenAI 协议，不执行工具；
     * 实际调用仍由自研 ReAct 循环和 ToolRegistry.dispatch 完成。
     */
    private OpenAiChatOptions buildOptions(String model, List<ToolCallback> toolCallbacks,
                                           ModelCallOptions options) {
        OpenAiChatOptions.Builder builder = optionsBuilder(model, options);
        if (toolCallbacks != null && !toolCallbacks.isEmpty()) {
            builder.toolCallbacks(toolCallbacks).toolChoice("auto");
        }
        applyEffort(builder, model, options);
        return builder.build();
    }

    /**
     * RE-02：按能力注册表把推理强度翻译成供应商原生参数。
     * <ul>
     *   <li>AUTO / 未指定 → 不发参数，完全交给模型默认；</li>
     *   <li>指定了且模型支持 → 写入 {@code extraBody} 原生字段透传；</li>
     *   <li>指定了但模型不支持（或该档位无映射）→ 显式抛错，绝不静默降级成 AUTO。</li>
     * </ul>
     */
    private void applyEffort(OpenAiChatOptions.Builder builder, String model, ModelCallOptions options) {
        if (options == null || !options.effortSpecified()) {
            return;
        }
        String level = options.effectiveEffort();
        ModelCapability capability = capabilityRegistry.lookup(model);
        if (!capability.supportsReasoningEffort()) {
            throw new BusinessException("当前模型「" + model + "」不支持指定推理强度「" + level
                    + "」，请改选「自动」或更换支持推理强度的模型");
        }
        String nativeValue = capability.nativeEffort(level).orElseThrow(() ->
                new BusinessException("当前模型「" + model + "」不支持推理强度档位「" + level
                        + "」，请改选「自动」或其他档位"));
        log.info("透传推理强度：model={} effort={} -> {}={}",
                model, level, capability.reasoningEffortParam(), nativeValue);
        Map<String, Object> extraBody = new LinkedHashMap<>();
        extraBody.put(capability.reasoningEffortParam(), nativeValue);
        builder.extraBody(extraBody);
    }

    /**
     * 把 ReAct 循环里的 OpenAI 线格式消息翻译成 Spring AI 消息对象。
     * 角色映射：system / user / assistant(+tool_calls) / tool(tool_call_id)。
     */
    private List<Message> toSpringAiMessages(List<ObjectNode> messages) {
        List<Message> result = new ArrayList<>();
        Map<String, String> toolNames = new HashMap<>();
        for (ObjectNode node : messages) {
            String role = node.path("role").asText("");
            switch (role) {
                case "system" -> result.add(new SystemMessage(node.path("content").asText("")));
                case "user" -> result.add(new UserMessage(node.path("content").asText("")));
                case "assistant" -> result.add(toAssistantMessage(node, toolNames));
                case "tool" -> result.add(toToolResponseMessage(node, toolNames));
                default -> log.debug("忽略未知角色消息: {}", role);
            }
        }
        return result;
    }

    private AssistantMessage toAssistantMessage(ObjectNode node, Map<String, String> toolNames) {
        String content = node.hasNonNull("content") ? node.get("content").asText() : "";
        List<AssistantMessage.ToolCall> toolCalls = new ArrayList<>();
        for (JsonNode toolCall : node.path("tool_calls")) {
            String id = toolCall.path("id").asText("");
            String name = toolCall.path("function").path("name").asText("");
            String arguments = toolCall.path("function").path("arguments").asText("");
            toolCalls.add(new AssistantMessage.ToolCall(id, "function", name, arguments));
            toolNames.put(id, name);
        }
        return AssistantMessage.builder().content(content).toolCalls(toolCalls).build();
    }

    private ToolResponseMessage toToolResponseMessage(ObjectNode node, Map<String, String> toolNames) {
        String id = node.path("tool_call_id").asText("");
        String name = toolNames.getOrDefault(id, "tool");
        return ToolResponseMessage.builder()
                .responses(List.of(new ToolResponseMessage.ToolResponse(
                        id, name, node.path("content").asText(""))))
                .build();
    }
}
