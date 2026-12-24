package com.capsule.agentkey.agent.context;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import lombok.extern.slf4j.Slf4j;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * 长会话上下文压缩器（R5 / P7-09，A2 分级压缩）。
 *
 * <p>分层依次执行，任何一层失败都只降级、不抛异常：
 * <ol>
 *   <li><b>L0 语义裁剪</b>：同一个文件的多次读取只保留最近一次，旧窗口折叠成一行占位；</li>
 *   <li><b>L1 按龄清理</b>（A2-P2）：最近保护窗口之外的旧工具输出替换为短占位符，
 *       保留 tool_calls 调用记录，协议配对不受影响；</li>
 *   <li><b>L2 LLM 摘要</b>：占用达到阈值时，把 system 与最近消息之间的历史摘要成一条 user 消息；</li>
 *   <li><b>L3 滑窗兜底</b>：仍超预算时从最早的消息 FIFO 淘汰，保留首条 system，
 *       淘汰 assistant(tool_calls) 时连带丢弃整组 tool 响应，不留下孤儿 tool 消息。</li>
 * </ol>
 *
 * <p>只处理传给模型的副本；{@code agent_run_event}、数据库聊天历史与前端事件均不受影响。
 * 摘要按 run 缓存（{@link #cachedSummary}），同一段历史不会被重复摘要。
 * 每次实际生效的压缩都会记录一条 {@link CompactionEvent} 供上层上报（A2-P2 可观测）。
 */
@Slf4j
public final class ContextCondenser {

    /** 可折叠的“读取型”工具：写/编辑/命令的结果不折叠，避免误丢关键改动证据 */
    private static final Set<String> FOLDABLE_TOOLS = Set.of("read_file", "list_dir", "search_files");
    /** 小于该长度的读取结果不值得折叠（占位文字本身也有成本） */
    private static final int MIN_FOLD_CHARS = 200;
    /** A2-P2：小于该长度的工具输出不值得按龄清理（占位符本身也有成本） */
    private static final int MIN_CLEAR_CHARS = 200;
    /** A2-P2：按龄清理后的占位符前缀；已是占位符的输出不再重复处理 */
    private static final String CLEARED_PREFIX = "【旧工具输出已清理】";
    /** L0 折叠占位符前缀：早前的重复读取被后续读取覆盖 */
    private static final String FOLD_PREFIX = "【历史读取窗口已折叠】";
    /** L3 截断占位符前缀：最近窗口里的大文件读取超出预算时保留首尾片段，而不是整条丢弃让模型失忆重读 */
    private static final String TRUNCATED_PREFIX = "【大文件读取已按窗口预算截断】";
    /** 超过该长度的 read_file 结果才值得在预算紧张时截断（保留占位文字本身也有成本） */
    private static final int TRUNCATE_TRIGGER_CHARS = 6_000;
    /** 截断时保留的开头字符数 */
    private static final int TRUNCATE_KEEP_HEAD = 2_500;
    /** 截断时保留的结尾字符数 */
    private static final int TRUNCATE_KEEP_TAIL = 1_200;
    /** 摘要输入上限：避免摘要请求本身把上下文再次撑爆 */
    private static final int MAX_TRANSCRIPT_CHARS = 40_000;
    /** 单条消息进入摘要时的最大保留长度 */
    private static final int MAX_MESSAGE_CHARS = 4_000;
    /** R8b：紧贴 system、不允许被摘要或滑窗淘汰的合成段（目前只有任务态） */
    private static final List<String> PINNED_PREFIXES = List.of(TaskStateMessage.HEADER);
    /** A2：摘要合成消息的前缀；滑窗必须保护它，否则「压完立刻丢掉摘要」 */
    private static final String SUMMARY_PREFIX = "【较早上下文摘要】";
    /** A2：真实用量相对本地估算的最大放大倍数，避免个别极端差异把水位推到离谱位置 */
    private static final double MAX_ESTIMATE_SCALE = 3.0;

    /**
     * 压缩参数。
     *
     * @param windowChars        字符模式下的滑窗硬上限
     * @param summarizeAtChars   字符模式下的摘要触发阈值
     * @param keepRecentMessages 末尾保留的消息条数（工具调用组会向前扩展）
     * @param maxTokens          token 模式下的滑窗硬上限；>0 时优先于 windowChars
     * @param summarizeAtTokens  token 模式下的摘要触发阈值
     * @param targetTokens       token 模式下一次压缩的目标水位；0 表示压到触发线为止
     * @param clearAtLeastTokens 单次主动压缩至少要回收的 token 数；回收不足时放弃本次压缩，
     *                           避免「压一次只省 2%」反而白丢 KV cache
     */
    public record Settings(int windowChars, int summarizeAtChars, int keepRecentMessages,
                           int maxTokens, int summarizeAtTokens,
                           int targetTokens, int clearAtLeastTokens) {

        public Settings(int windowChars, int summarizeAtChars, int keepRecentMessages) {
            this(windowChars, summarizeAtChars, keepRecentMessages, 0, 0, 0, 0);
        }

        public Settings(int windowChars, int summarizeAtChars, int keepRecentMessages,
                        int maxTokens, int summarizeAtTokens) {
            this(windowChars, summarizeAtChars, keepRecentMessages, maxTokens, summarizeAtTokens, 0, 0);
        }

        public Settings {
            if (windowChars <= 0) {
                throw new IllegalArgumentException("windowChars 必须为正数");
            }
            if (summarizeAtChars <= 0 || summarizeAtChars > windowChars) {
                // 摘要阈值高于硬上限时永远不会触发，直接钳到上限
                summarizeAtChars = windowChars;
            }
            if (keepRecentMessages <= 0) {
                keepRecentMessages = 6;
            }
            if (maxTokens < 0) {
                maxTokens = 0;
            }
            if (maxTokens > 0 && (summarizeAtTokens <= 0 || summarizeAtTokens > maxTokens)) {
                summarizeAtTokens = maxTokens;
            } else if (maxTokens == 0) {
                summarizeAtTokens = 0;
            }
            if (maxTokens == 0) {
                targetTokens = 0;
                clearAtLeastTokens = 0;
            } else {
                // 未显式配置时退回旧行为：压到触发线即可，最少回收按硬上限的 20%
                if (targetTokens <= 0 || targetTokens > summarizeAtTokens) {
                    targetTokens = summarizeAtTokens;
                }
                if (clearAtLeastTokens <= 0) {
                    clearAtLeastTokens = (int) Math.round(maxTokens * 0.2);
                }
            }
        }

        /** token 模式按模型窗口触发；字符模式保留给旧配置与单元测试 */
        public boolean tokenMode() {
            return maxTokens > 0;
        }

        public static Settings defaults() {
            return new Settings(120_000, 84_000, 6);
        }
    }

    /** 摘要器；实现方可以调用模型，也可以返回固定文本用于测试 */
    @FunctionalInterface
    public interface Summarizer {
        String summarize(String transcript);
    }

    /**
     * A2-P2：一次压缩的可观测记录；tokens 为本地估算口径（真实用量只参与触发判断）。
     *
     * @param beforeTokens 压缩前整份发送副本的估算 tokens
     * @param afterTokens  压缩后的估算 tokens
     * @param foldedCount  L0 折叠的重复读取条数
     * @param clearedCount L1 按龄清理的旧工具输出条数
     * @param evictedCount L3 滑窗淘汰的消息条数
     * @param levels       实际生效的层级，如 {@code L1}、{@code L0+L2+L3}
     * @param forced       是否由 provider 超限报错触发的强制压缩
     * @param at           事件时间戳
     */
    public record CompactionEvent(int beforeTokens, int afterTokens, int foldedCount,
                                  int clearedCount, int evictedCount, String levels,
                                  boolean forced, long at, int summaryInputTokens,
                                  int summaryOutputTokens, int netSavedTokens,
                                  int keyInfoTotal, int keyInfoRetained,
                                  String summarySource) {

        /** 摘要调用总 token 成本（规则摘要为 0） */
        public int summaryTokens() {
            return summaryInputTokens + summaryOutputTokens;
        }
    }

    /** 一次新生成摘要的来源、token 成本与关键信息保留统计 */
    private record SummaryResult(boolean applied, boolean generated, int inputTokens,
                                 int outputTokens, String source, int keyInfoTotal,
                                 int keyInfoRetained) {
        static final SummaryResult NOT_APPLIED =
                new SummaryResult(false, false, 0, 0, null, 0, 0);
    }

    private record ToolCallRef(String name, String key, String foldKey) {
    }

    private record BudgetResult(int evicted, int trimmed) {
    }

    private final Settings settings;
    private final Summarizer summarizer;
    private final ObjectMapper mapper = new ObjectMapper();

    /** 本 run 已生成的摘要，跨轮复用，避免重复压缩 */
    private String cachedSummary;
    /** cachedSummary 覆盖的原始消息下标终点（不含） */
    private int summaryEnd = 1;
    /** A2-P2：尚未被上层取走的压缩事件 */
    private final List<CompactionEvent> pendingEvents = new ArrayList<>();
    /** A1：本 run 因压缩而丢失原文的 read_file 文件路径（供 LoopGuard 重置重读计数） */
    private final Set<String> pendingCompactedReadPaths = new LinkedHashSet<>();
    /** A2-P2：本 run 累计压缩次数（含强制压缩） */
    private int totalCompactions;
    /** A2-P2：本 run 观测到的最大本地估算 tokens（真实用量锚点见 {@link PromptUsageTracker}） */
    private int maxEstimatedTokens;
    /** M3 Phase 3：本 run 摘要调用累计 token 成本与净节省 */
    private int totalSummaryInputTokens;
    private int totalSummaryOutputTokens;
    private int totalNetSavedTokens;

    public ContextCondenser(Settings settings, Summarizer summarizer) {
        this.settings = settings == null ? Settings.defaults() : settings;
        this.summarizer = summarizer;
    }

    /**
     * 压缩消息副本（不启用真实用量锚点）。
     *
     * @param messages 权威消息列表（不会被修改）
     * @return 压缩后的新列表；无需压缩时返回浅拷贝
     */
    public List<ObjectNode> condense(List<ObjectNode> messages) {
        return condense(messages, PromptUsageTracker.NO_ANCHOR);
    }

    /**
     * 压缩消息副本。
     *
     * <p>A2：优先用 provider 上报的真实 prompt tokens 判断是否接近窗口——本地估算对
     * 压缩包、反编译、minified 代码与中文会低估；没有锚点时退回本地估算。
     *
     * @param messages             权威消息列表（不会被修改）
     * @param anchoredPromptTokens 上一轮真实 prompt tokens（含系统提示与工具 schema）；
     *                             {@link PromptUsageTracker#NO_ANCHOR} 表示没有可用锚点
     * @return 压缩后的新列表；无需压缩时返回浅拷贝
     */
    public List<ObjectNode> condense(List<ObjectNode> messages, int anchoredPromptTokens) {
        return compress(messages, anchoredPromptTokens, false);
    }

    /**
     * A2-P1：provider 已经报「上下文超长」时的强制压缩。
     *
     * <p>与主动压缩的区别：跳过触发线与 {@code clear_at_least} 判断——真实请求已经失败，
     * 此时「回收不够多」不再是放弃压缩的理由。
     *
     * @param messages 权威消息列表（不会被修改）
     * @return 压缩后的新列表
     */
    public List<ObjectNode> compactForced(List<ObjectNode> messages) {
        return compress(messages, PromptUsageTracker.NO_ANCHOR, true);
    }

    private List<ObjectNode> compress(List<ObjectNode> messages, int anchoredPromptTokens,
                                      boolean forced) {
        List<ObjectNode> working = new ArrayList<>(messages == null ? List.of() : messages);
        if (working.isEmpty()) {
            return working;
        }
        int beforeChars = chars(working);
        int beforeTokens = estimateMessages(working);
        // A1：先记下压缩前每条 read_file 工具结果的路径，压缩后再对比哪些原文被移出了窗口
        Map<String, String> readPathsBefore = captureReadFilePaths(working);
        int folded = foldSupersededToolResults(working);
        int localTokens = estimateMessages(working);
        // 真实用量口径比本地大时按比例放大；只在接近窗口时使用，避免把固定开销当内容密度
        double scale = estimateScale(localTokens, anchoredPromptTokens);
        int effective = (int) Math.round(localTokens * scale);
        maxEstimatedTokens = Math.max(maxEstimatedTokens, effective);
        int evicted = 0;
        int trimmed = 0;
        int cleared = 0;
        boolean summaryGenerated = false;
        SummaryResult summaryResult = SummaryResult.NOT_APPLIED;
        StringBuilder levels = new StringBuilder();
        if (folded > 0) {
            levels.append("L0");
        }
        int sizeNow = settings.tokenMode() ? effective : chars(working);
        if (forced || sizeNow >= summarizeThreshold()) {
            int pinnedEnd = pinnedEnd(working);
            int protectedStart = Math.max(pinnedEnd, protectedStart(working));
            int reclaimable = settings.tokenMode()
                    ? (int) Math.round(estimateMessages(
                            working.subList(pinnedEnd, protectedStart)) * scale)
                    : chars(working.subList(pinnedEnd, protectedStart));
            if (!forced && settings.tokenMode() && effective < settings.maxTokens()
                    && reclaimable < settings.clearAtLeastTokens()) {
                // 主动压缩的负收益保护：回收不足以抵消一次摘要 + KV cache 失效
                log.info("上下文压缩跳过：可回收约 {} tokens 低于 clear_at_least {}（当前约 {} tokens）",
                        reclaimable, settings.clearAtLeastTokens(), effective);
            } else {
                if (forced) {
                    log.warn("provider 报上下文超长，强制压缩（本地估算约 {} tokens）", effective);
                }
                // 2026-12-17 修复：先摘要原文、再清理，摘要必须基于清理前的原文生成。
                // 旧顺序是 L1 先清旧工具输出→低于触发线就跳过 L2，被清内容没有任何摘要兜底，
                // 且占位符诱导模型重新调用 → 每轮重读同一批文件 → 压缩抖动（thrash）。
                summaryResult = applySummaryIfNeeded(working, scale);
                boolean summaryApplied = summaryResult.applied();
                summaryGenerated = summaryApplied && summaryResult.generated();
                if (summaryApplied) {
                    if (levels.length() > 0) {
                        levels.append('+');
                    }
                    levels.append("L2");
                } else {
                    // 摘要不可用或失败时才退回 L1 零成本清理
                    cleared = clearOldToolOutputs(working, pinnedEnd, protectedStart);
                    if (cleared > 0) {
                        if (levels.length() > 0) {
                            levels.append('+');
                        }
                        levels.append("L1");
                    }
                }
                localTokens = estimateMessages(working);
                effective = (int) Math.round(localTokens * scale);
                maxEstimatedTokens = Math.max(maxEstimatedTokens, effective);
                // 触发后一次压到目标水位（targetRatio 55%），不再被"已低于触发线"的门控跳过，
                // 避免上下文卡在触发线附近每轮重复触发。
                if (settings.tokenMode()) {
                    BudgetResult budgetResult = applyTokenBudget(working, scale);
                    evicted = budgetResult.evicted();
                    trimmed = budgetResult.trimmed();
                } else {
                    evicted = applyWindow(working, settings.windowChars(), 0);
                }
                if (evicted > 0 || trimmed > 0) {
                    if (levels.length() > 0) {
                        levels.append('+');
                    }
                    levels.append("L3");
                }
            }
        }
        recordDroppedReadPaths(working, readPathsBefore);
        int afterChars = chars(working);
        int afterTokens = estimateMessages(working);
        // L0（折叠重复工具结果）是零成本去重，不视为「压缩」上报给用户，
        // 避免反复读同一文件时每轮都弹一条「上下文压缩」造成困扰。
        boolean realCompression = cleared > 0 || evicted > 0 || trimmed > 0 || summaryGenerated;
        if (folded > 0 || realCompression) {
            log.info("上下文压缩：{} → {} 字符（约 {} → {} tokens，折叠 {}，清旧工具输出 {}，截断 {}，淘汰 {}）",
                    beforeChars, afterChars, beforeTokens, afterTokens, folded, cleared, trimmed, evicted);
        }
        if (realCompression) {
            int summaryIn = summaryGenerated ? summaryResult.inputTokens() : 0;
            int summaryOut = summaryGenerated ? summaryResult.outputTokens() : 0;
            int netSaved = beforeTokens - afterTokens - summaryIn - summaryOut;
            pendingEvents.add(new CompactionEvent(beforeTokens, afterTokens, folded, cleared,
                    evicted, levels.length() == 0 ? "L0" : levels.toString(),
                    forced, System.currentTimeMillis(), summaryIn, summaryOut, netSaved,
                    summaryGenerated ? summaryResult.keyInfoTotal() : 0,
                    summaryGenerated ? summaryResult.keyInfoRetained() : 0,
                    summaryResult.source()));
            totalCompactions++;
            totalSummaryInputTokens += summaryIn;
            totalSummaryOutputTokens += summaryOut;
            totalNetSavedTokens += netSaved;
            if (netSaved <= 0) {
                log.warn("本次压缩净节省 token 为 {}（摘要成本 {}），需关注频繁压缩导致成本反升",
                        netSaved, summaryIn + summaryOut);
            }
        }
        return working;
    }

    /**
     * A2-P2：取走本 run 新产生的压缩事件（跨轮累计、每条只上报一次）。
     */
    public List<CompactionEvent> drainNewCompactions() {
        if (pendingEvents.isEmpty()) {
            return List.of();
        }
        List<CompactionEvent> drained = new ArrayList<>(pendingEvents);
        pendingEvents.clear();
        return drained;
    }

    /**
     * A1：取走本 run 因压缩（摘要/清理/滑窗淘汰）而丢失原文的 read_file 文件路径。
     * 上层据此重置 LoopGuard 的同文件读计数：内容已被移出模型可见窗口，
     * 重读属于重新取证，不应再按「翻页试探」计数停止。
     */
    public Set<String> drainCompactedReadPaths() {
        if (pendingCompactedReadPaths.isEmpty()) {
            return Set.of();
        }
        Set<String> drained = Set.copyOf(pendingCompactedReadPaths);
        pendingCompactedReadPaths.clear();
        return drained;
    }

    /** 压缩前抓取 read_file tool_call_id → 文件路径映射 */
    private Map<String, String> captureReadFilePaths(List<ObjectNode> working) {
        Map<String, ToolCallRef> refs = collectToolCalls(working);
        Map<String, String> paths = new HashMap<>();
        if (refs.isEmpty()) {
            return paths;
        }
        for (ObjectNode message : working) {
            if (!"tool".equals(role(message))) {
                continue;
            }
            String id = message.path("tool_call_id").asText("");
            ToolCallRef ref = refs.get(id);
            if (!id.isEmpty() && ref != null && "read_file".equals(ref.name())) {
                paths.put(id, ref.key());
            }
        }
        return paths;
    }

    /**
     * 对比压缩前后：原文已不在窗口内的 read_file 路径记入待上报集合。
     * 同一路径只要有任意一次读取结果仍保留原文（不是占位符/折叠文本）就不算丢失。
     */
    private void recordDroppedReadPaths(List<ObjectNode> working, Map<String, String> readPathsBefore) {
        if (readPathsBefore.isEmpty()) {
            return;
        }
        Set<String> retainedPaths = new HashSet<>();
        for (ObjectNode message : working) {
            if (!"tool".equals(role(message))) {
                continue;
            }
            String path = readPathsBefore.get(message.path("tool_call_id").asText(""));
            if (path == null) {
                continue;
            }
            String content = message.path("content").asText("");
            if (!isCompressedToolPlaceholder(content)) {
                retainedPaths.add(path);
            }
        }
        for (String path : readPathsBefore.values()) {
            if (!retainedPaths.contains(path)) {
                pendingCompactedReadPaths.add(path);
            }
        }
    }

    /** A2-P2：本 run 累计压缩次数（含强制压缩与已上报的事件） */
    public int compactionCount() {
        return totalCompactions;
    }

    /** A2-P2：本 run 观测到的最大本地估算 tokens；真实用量口径由 {@link PromptUsageTracker} 记录 */
    public int maxEstimatedTokens() {
        return maxEstimatedTokens;
    }

    /** M3 Phase 3：本 run 累计摘要输入 token（本地估算口径） */
    public int totalSummaryInputTokens() {
        return totalSummaryInputTokens;
    }

    /** M3 Phase 3：本 run 累计摘要输出 token（本地估算口径） */
    public int totalSummaryOutputTokens() {
        return totalSummaryOutputTokens;
    }

    /** M3 Phase 3：本 run 累计净节省 token = 压缩前后差 - 摘要调用成本 */
    public int totalNetSavedTokens() {
        return totalNetSavedTokens;
    }

    /**
     * A2-P2 L1：按龄清理最近保护窗口之外的旧工具输出。
     *
     * <p>只替换 tool 消息的 content 为短占位符，role、tool_call_id 与消息位置不动——
     * assistant 的 tool_calls 调用记录（含参数）保留在原消息里，协议配对不受影响，
     * 模型需要细节时可凭参数重新调用。所有工具类型统一按龄清理：改动证据在文件与
     * 调用参数里，旧的大段输出只占预算。
     *
     * @return 清理掉的工具输出条数
     */
    private int clearOldToolOutputs(List<ObjectNode> working, int pinnedEnd, int protectedStart) {
        if (protectedStart <= pinnedEnd) {
            return 0;
        }
        Map<String, ToolCallRef> refs = collectToolCalls(working);
        int cleared = 0;
        for (int i = pinnedEnd; i < protectedStart; i++) {
            ObjectNode message = working.get(i);
            if (!"tool".equals(role(message))) {
                continue;
            }
            String content = message.path("content").asText("");
            if (content.length() < MIN_CLEAR_CHARS || content.startsWith(CLEARED_PREFIX)) {
                continue;
            }
            ToolCallRef ref = refs.get(message.path("tool_call_id").asText(""));
            String toolName = ref == null ? "工具" : ref.name();
            ObjectNode copy = message.deepCopy();
            copy.put("content", CLEARED_PREFIX + "此处原为 " + toolName
                    + " 的输出（约 " + estimateText(content) + " tokens），已按龄清理以释放上下文；"
                    + "调用参数保留在上方 assistant 消息中。若上下文已有【较早上下文摘要】或【历史检索记忆】，请以摘要为准；"
                    + "仅当确需原文细节时才用 offset/limit 定向重读指定区间。");
            working.set(i, copy);
            cleared++;
        }
        if (cleared > 0) {
            log.info("按龄清理 {} 条旧工具输出（最近 {} 条保护区内不清理）",
                    cleared, settings.keepRecentMessages());
        }
        return cleared;
    }

    /**
     * token 模式的两段式回收：先压到目标水位但不动最近窗口，仍超硬上限才继续淘汰。
     *
     * @param scale 真实用量相对本地估算的放大倍数；目标水位要换算回本地口径再比较
     */
    private BudgetResult applyTokenBudget(List<ObjectNode> working, double scale) {
        int targetLimit = localLimit(settings.targetTokens(), scale);
        // 预算紧张时先把最近窗口里超大的 read_file 结果截断成“路径 + 首尾片段 + 补读提示”，
        // 而不是让滑窗整条淘汰掉刚读的内容——否则模型下一轮失忆重读，形成压缩抖动。
        int trimmed = shrinkOversizedRecentReads(working, targetLimit);
        int evicted = applyWindow(working, targetLimit, protectedStart(working));
        int hardLimit = localLimit(settings.maxTokens(), scale);
        if (size(working) > hardLimit) {
            evicted += applyWindow(working, hardLimit, 0);
        }
        return new BudgetResult(evicted, trimmed);
    }

    /**
     * 预算超目标水位时，按从旧到新的顺序截断最近保护区里超大的 read_file 结果，
     * 直到总量回到预算内或没有可截断项；尽量保留最新一次读取的完整内容。
     */
    private int shrinkOversizedRecentReads(List<ObjectNode> working, int targetLimit) {
        if (size(working) <= targetLimit) {
            return 0;
        }
        Map<String, ToolCallRef> refs = collectToolCalls(working);
        int protectedStart = protectedStart(working);
        int trimmed = 0;
        for (int i = protectedStart; i < working.size() && size(working) > targetLimit; i++) {
            ObjectNode message = working.get(i);
            if (!"tool".equals(role(message))) {
                continue;
            }
            ToolCallRef ref = refs.get(message.path("tool_call_id").asText(""));
            if (ref == null || !"read_file".equals(ref.name())) {
                continue;
            }
            String content = message.path("content").asText("");
            if (content.length() <= TRUNCATE_TRIGGER_CHARS || isCompressedToolPlaceholder(content)) {
                continue;
            }
            ObjectNode copy = message.deepCopy();
            copy.put("content", truncatedReadContent(ref.key(), content));
            working.set(i, copy);
            trimmed++;
        }
        if (trimmed > 0) {
            log.info("按窗口预算截断 {} 条最近的大文件读取结果（保留路径与首尾片段）", trimmed);
        }
        return trimmed;
    }

    private static String truncatedReadContent(String path, String content) {
        int headLen = Math.min(TRUNCATE_KEEP_HEAD, content.length());
        int tailLen = Math.min(TRUNCATE_KEEP_TAIL, Math.max(0, content.length() - headLen));
        String head = content.substring(0, headLen);
        String tail = tailLen > 0 ? content.substring(content.length() - tailLen) : "";
        int omitted = content.length() - head.length() - tail.length();
        return TRUNCATED_PREFIX + "文件 " + path + " 原约 " + content.length()
                + " 字符，超出上下文预算，已保留首尾片段（中间约 " + omitted + " 字符省略）；"
                + "需要省略部分请用 read_file 带 offset/limit 定向补读，不要整文件重读。\n"
                + "--- 开头 ---\n" + head
                + "\n...（中间约 " + omitted + " 字符已省略）...\n--- 结尾 ---\n" + tail;
    }

    private static boolean isCompressedToolPlaceholder(String content) {
        return content.startsWith(CLEARED_PREFIX)
                || content.startsWith(FOLD_PREFIX)
                || content.startsWith(TRUNCATED_PREFIX);
    }

    /** 把真实用量口径的 token 预算换算成本地估算口径 */
    private static int localLimit(int tokens, double scale) {
        if (tokens <= 0) {
            return 1;
        }
        return Math.max(1, (int) Math.round(tokens / Math.max(1.0, scale)));
    }

    /**
     * 真实用量 / 本地估算的比例，只在真实用量更大时生效（宁可早一点压，也不能低估超窗）。
     * 没有锚点或本地估算为 0 时返回 1。
     */
    private static double estimateScale(int localTokens, int anchoredPromptTokens) {
        if (anchoredPromptTokens <= 0 || localTokens <= 0) {
            return 1.0;
        }
        double ratio = (double) anchoredPromptTokens / localTokens;
        return Math.max(1.0, Math.min(MAX_ESTIMATE_SCALE, ratio));
    }

    // ------------------------------------------------------------------
    // 第一层：语义裁剪
    // ------------------------------------------------------------------

    /**
     * 同一 (工具, 路径/关键词) 的多次读取结果只保留最后一次；
     * 旧结果替换为占位文本，tool_call_id 与消息位置保持不变，协议不受影响。
     */
    private int foldSupersededToolResults(List<ObjectNode> working) {
        Map<String, ToolCallRef> refs = collectToolCalls(working);
        if (refs.isEmpty()) {
            return 0;
        }
        Map<String, Integer> lastIndexByKey = new HashMap<>();
        Map<Integer, String> keyByIndex = new HashMap<>();
        for (int i = 0; i < working.size(); i++) {
            ObjectNode message = working.get(i);
            if (!"tool".equals(role(message))) {
                continue;
            }
            ToolCallRef ref = refs.get(message.path("tool_call_id").asText(""));
            if (ref == null || !FOLDABLE_TOOLS.contains(ref.name())) {
                continue;
            }
            String content = message.path("content").asText("");
            if (isCompressedToolPlaceholder(content)) {
                continue;
            }
            // read_file 整读按路径去重；带 offset/limit 的区间读取按区间去重（见 foldKey），
            // 避免不同区间的分段读取互相折叠、或小片段覆盖整读
            String key = ref.name() + "|" + ref.foldKey();
            lastIndexByKey.put(key, i);
            keyByIndex.put(i, key);
        }
        int folded = 0;
        for (int i = 0; i < working.size(); i++) {
            String key = keyByIndex.get(i);
            if (key == null || lastIndexByKey.get(key) == i) {
                continue;
            }
            ObjectNode original = working.get(i);
            String content = original.path("content").asText("");
            if (content.length() < MIN_FOLD_CHARS) {
                continue;
            }
            ObjectNode copy = original.deepCopy();
            copy.put("content", FOLD_PREFIX + "早前读取 " + key.replace('|', ' ')
                    + " 的结果（" + content.length() + " 字符）已被后续读取覆盖，以最近一次读取为准。");
            working.set(i, copy);
            folded++;
        }
        return folded;
    }

    /** 从 assistant 的 tool_calls 建立 id → (工具名, 去重键) 映射 */
    private Map<String, ToolCallRef> collectToolCalls(List<ObjectNode> messages) {
        Map<String, ToolCallRef> refs = new HashMap<>();
        for (ObjectNode message : messages) {
            if (!"assistant".equals(role(message))) {
                continue;
            }
            JsonNode calls = message.get("tool_calls");
            if (calls == null || !calls.isArray()) {
                continue;
            }
            for (JsonNode call : calls) {
                String id = call.path("id").asText("");
                String name = call.path("function").path("name").asText("");
                String arguments = call.path("function").path("arguments").asText("");
                if (!id.isEmpty() && !name.isEmpty()) {
                    refs.put(id, new ToolCallRef(name, dedupeKey(arguments), foldKey(name, arguments)));
                }
            }
        }
        return refs;
    }

    /**
     * 折叠去重键：read_file 带 offset/limit 时按区间区分，避免分段读取互相折叠、或小片段覆盖整读。
     * 其余工具与无区间参数的读取沿用 {@link #dedupeKey(String)}。
     */
    private String foldKey(String name, String arguments) {
        String base = dedupeKey(arguments);
        if (!"read_file".equals(name) || arguments == null || arguments.isBlank()) {
            return base;
        }
        try {
            JsonNode args = mapper.readTree(arguments);
            String offset = args.path("offset").asText("");
            String limit = args.path("limit").asText("");
            if (!offset.isBlank() || !limit.isBlank()) {
                return base + "|offset=" + offset + "|limit=" + limit;
            }
        } catch (Exception ignored) {
            // 非法 JSON 退化为路径键
        }
        return base;
    }

    /** 用 path/pattern 等代表性参数做去重键；解析失败退化为参数原文 */
    private String dedupeKey(String arguments) {
        if (arguments == null || arguments.isBlank()) {
            return "";
        }
        try {
            JsonNode args = mapper.readTree(arguments);
            for (String field : List.of("path", "file_path", "pattern", "query", "dir")) {
                String value = args.path(field).asText("");
                if (!value.isBlank()) {
                    return value;
                }
            }
        } catch (Exception ignored) {
            // 非法 JSON 不是压缩该处理的问题，直接用原文做键
        }
        return arguments;
    }

    // ------------------------------------------------------------------
    // 第二层：LLM 摘要
    // ------------------------------------------------------------------

    /**
     * 把较早历史替换为摘要；返回是否已应用摘要（新生成或复用缓存）。
     * 返回 false 时由调用方降级为 L1 按龄清理 / L3 滑窗。
     *
     * <p>复用缓存摘要前必须确认「替换旧历史后整份发送副本仍能落在目标水位内」：
     * 只比较新增历史与触发线会漏判——L0 折叠会把旧的大读取压成占位符，使新增历史
     * 看起来很小，但未折叠的中间消息随后会被 L3 整批淘汰。复用仍超目标水位时，
     * 改为把「旧摘要 + 新增历史」重新摘要，而不是让滑窗丢掉刚获得的内容。
     */
    private SummaryResult applySummaryIfNeeded(List<ObjectNode> working, double scale) {
        if (working.size() < 3) {
            return SummaryResult.NOT_APPLIED;
        }
        int pinnedEnd = pinnedEnd(working);
        int protectedStart = Math.max(pinnedEnd, protectedStart(working));
        if (protectedStart <= pinnedEnd) {
            return SummaryResult.NOT_APPLIED;
        }

        if (cachedSummary != null && summaryEnd <= protectedStart) {
            int coveredEnd = Math.max(pinnedEnd, summaryEnd);
            int projectedAfterReuse = projectedReuseSize(working, pinnedEnd, coveredEnd, protectedStart);
            int reuseLimit = settings.tokenMode()
                    ? localLimit(settings.targetTokens(), scale)
                    : settings.windowChars();
            if (projectedAfterReuse <= reuseLimit || summaryEnd >= protectedStart) {
                // 复用已有摘要：只替换它覆盖的那段历史，新增消息原样保留
                replaceRange(working, pinnedEnd, coveredEnd,
                        summaryMessage(cachedSummary, coveredEnd - pinnedEnd));
                return new SummaryResult(true, false, 0, 0, "cache", 0, 0);
            }
            log.info("复用摘要后仍超出目标水位（预计约 {} > {} tokens），重新摘要新增历史",
                    projectedAfterReuse, reuseLimit);
        }
        // 是否该压缩由 condense() 统一判定（字符阈值或 provider 真实用量），这里不再自检
        // M3 Phase 3：先从完整待压缩历史做确定性规则提取；规则足够时直接生成规则摘要（0 模型 token）
        ContextKeyInfo keyInfo = ContextKeyInfo.extract(working, pinnedEnd, protectedStart);
        String ruleSummary = keyInfo.render();
        if (keyInfo.sufficient() && !ruleSummary.isBlank()) {
            return applySummaryText(working, pinnedEnd, protectedStart, ruleSummary,
                    0, 0, "rules", keyInfo, "规则提取");
        }
        if (summarizer == null) {
            // 规则足够时已在上面直接应用；规则不足且无模型摘要器时沿用 L1/L3 兜底
            return SummaryResult.NOT_APPLIED;
        }

        // 二次摘要只取上次覆盖点之后的新增历史，避免与已有摘要重复计入
        int transcriptStart = cachedSummary == null ? pinnedEnd : Math.max(pinnedEnd, summaryEnd);
        String transcript = transcript(working, transcriptStart, protectedStart);
        String input = cachedSummary == null ? transcript : cachedSummary + "\n" + transcript;
        int inputTokens = estimateText(input);
        try {
            String raw = summarizer.summarize(input);
            if (raw == null || raw.isBlank()) {
                if (!ruleSummary.isBlank()) {
                    return applySummaryText(working, pinnedEnd, protectedStart, ruleSummary,
                            0, 0, "rules-fallback", keyInfo, "规则提取兜底");
                }
                return SummaryResult.NOT_APPLIED;
            }
            String modelSummary = raw.trim();
            int outputTokens = estimateText(modelSummary);
            String supplement = keyInfo.missingSupplement(modelSummary);
            String finalSummary = supplement.isBlank() ? modelSummary : modelSummary + "\n" + supplement;
            if (!supplement.isBlank()) {
                log.info("模型摘要关键信息缺失，已用规则提取补齐 {} 项", keyInfo.totalCount() - keyInfo.retainedCount(modelSummary));
            }
            return applySummaryText(working, pinnedEnd, protectedStart, finalSummary,
                    inputTokens, outputTokens, "model", keyInfo, "模型摘要");
        } catch (Exception e) {
            // 摘要失败优先规则摘要兜底，否则继续走 L1/L3 兜底，不影响本轮调用
            if (!ruleSummary.isBlank()) {
                log.warn("模型摘要失败，使用规则提取摘要兜底：{}", e.getMessage());
                return applySummaryText(working, pinnedEnd, protectedStart, ruleSummary,
                        0, 0, "rules-fallback", keyInfo, "规则提取兜底");
            }
            log.warn("上下文摘要失败，降级为滑窗裁剪：{}", e.getMessage());
            return SummaryResult.NOT_APPLIED;
        }
    }

    private SummaryResult applySummaryText(List<ObjectNode> working, int pinnedEnd, int protectedStart,
                                           String summary, int inputTokens, int outputTokens,
                                           String source, ContextKeyInfo keyInfo, String label) {
        cachedSummary = summary;
        summaryEnd = protectedStart;
        replaceRange(working, pinnedEnd, protectedStart,
                summaryMessage(summary, protectedStart - pinnedEnd));
        int total = keyInfo.totalCount();
        int retained = keyInfo.retainedCount(summary);
        log.info("上下文摘要已生成（{}）：覆盖 {} 条历史消息，摘要成本 {} tokens，关键信息保留 {}/{}",
                label, protectedStart - pinnedEnd, inputTokens + outputTokens, retained, total);
        return new SummaryResult(true, true, inputTokens, outputTokens, source, total, retained);
    }

    /**
     * 复用缓存摘要后的预计大小：替换旧覆盖段为摘要，并扣除最近保护区里
     * 稍后会被截断的超大 read_file 结果的回收量（与 shrinkOversizedRecentReads 同口径）。
     */
    private int projectedReuseSize(List<ObjectNode> working, int pinnedEnd, int coveredEnd,
                                   int protectedStart) {
        ObjectNode summary = summaryMessage(cachedSummary, coveredEnd - pinnedEnd);
        int projected = size(working)
                - size(working.subList(pinnedEnd, coveredEnd))
                + measureMessage(summary);
        Map<String, ToolCallRef> refs = collectToolCalls(working);
        for (int i = protectedStart; i < working.size(); i++) {
            ObjectNode message = working.get(i);
            if (!"tool".equals(role(message))) {
                continue;
            }
            ToolCallRef ref = refs.get(message.path("tool_call_id").asText(""));
            if (ref == null || !"read_file".equals(ref.name())) {
                continue;
            }
            String content = message.path("content").asText("");
            if (content.length() <= TRUNCATE_TRIGGER_CHARS || isCompressedToolPlaceholder(content)) {
                continue;
            }
            projected -= measureText(content) - measureText(truncatedReadContent(ref.key(), content));
        }
        return Math.max(1, projected);
    }

    /** 按当前压缩口径（token 或字符）度量单条消息 */
    private int measureMessage(ObjectNode message) {
        return settings.tokenMode() ? estimateMessage(message) : chars(message);
    }

    /** 按当前压缩口径（token 或字符）度量文本 */
    private int measureText(String text) {
        return settings.tokenMode() ? estimateText(text) : (text == null ? 0 : text.length());
    }

    /** R8b：system 之后连续 pinned 合成段的终点；没有 pinned 段时恒为 1 */
    private int pinnedEnd(List<ObjectNode> messages) {
        int end = 1;
        while (end < messages.size() && isPinned(messages.get(end))) {
            end++;
        }
        return end;
    }

    private static boolean isPinned(ObjectNode message) {
        String content = message.path("content").asText("");
        for (String prefix : PINNED_PREFIXES) {
            if (content.startsWith(prefix)) {
                return true;
            }
        }
        return false;
    }

    /** 末尾保留区起点；遇到 tool 消息时向前扩展，避免把 tool_calls 组切开 */
    private int protectedStart(List<ObjectNode> messages) {
        int start = Math.max(1, messages.size() - settings.keepRecentMessages());
        while (start > 1 && "tool".equals(role(messages.get(start)))) {
            start--;
        }
        return start;
    }

    private ObjectNode summaryMessage(String summary, int coveredMessages) {
        ObjectNode message = mapper.createObjectNode();
        message.put("role", "user");
        message.put("content", SUMMARY_PREFIX + "以下内容由前 " + Math.max(0, coveredMessages)
                + " 条历史消息压缩而来，保留关键决策、约束、已读取/修改过的文件清单与未完成事项；"
                + "优先依据摘要继续，只有确需原文细节时才重读指定文件：\n" + summary);
        return message;
    }

    /** 是否是本压缩器生成的摘要合成消息（滑窗必须保护它） */
    private static boolean isSummaryMessage(ObjectNode message) {
        return message.path("content").asText("").startsWith(SUMMARY_PREFIX);
    }

    private String transcript(List<ObjectNode> messages, int from, int to) {
        Map<String, ToolCallRef> refs = collectToolCalls(messages);
        StringBuilder sb = new StringBuilder();
        for (int i = from; i < to; i++) {
            ObjectNode message = messages.get(i);
            String content = message.path("content").asText("").trim();
            if (content.isEmpty() && message.has("tool_calls")) {
                content = "调用工具：" + toolCallsWithArgs(message);
            } else if ("tool".equals(role(message))) {
                ToolCallRef ref = refs.get(message.path("tool_call_id").asText(""));
                if (ref != null) {
                    content = "【" + ref.name() + " " + abbreviate(ref.key(), 160) + " 的结果】" + content;
                }
            }
            if (content.isEmpty()) {
                continue;
            }
            sb.append(role(message)).append(": ").append(abbreviate(content, MAX_MESSAGE_CHARS)).append('\n');
        }
        return abbreviate(sb.toString(), MAX_TRANSCRIPT_CHARS);
    }

    /** 摘要输入保留工具调用参数（主要是读取/搜索的路径与关键词），像只读分析这类没有改动的任务也能留下文件清单 */
    private String toolCallsWithArgs(ObjectNode message) {
        StringBuilder names = new StringBuilder();
        JsonNode calls = message.get("tool_calls");
        if (calls != null && calls.isArray()) {
            for (JsonNode call : calls) {
                if (!names.isEmpty()) {
                    names.append(", ");
                }
                names.append(call.path("function").path("name").asText(""))
                        .append("(")
                        .append(abbreviate(call.path("function").path("arguments").asText(""), 200))
                        .append(")");
            }
        }
        return names.toString();
    }

    // ------------------------------------------------------------------
    // 第三层：token 滑窗兜底
    // ------------------------------------------------------------------

    /**
     * 从最早的历史开始淘汰，直到保留下来的部分满足预算。
     *
     * @param limit    保留内容的预算（token 模式为 token，字符模式为字符）
     * @param floorIdx 允许淘汰到的最大下标（不含）；用于「压到目标水位但不动最近窗口」，
     *                 传入 {@code 0} 表示可以一直淘汰到摘要/任务态之后
     */
    private int applyWindow(List<ObjectNode> working, int limit, int floorIdx) {
        boolean tokenMode = settings.tokenMode();
        if (size(working) <= limit) {
            return 0;
        }
        int pinnedEnd = pinnedEnd(working);
        int evictFrom = pinnedEnd;
        if (evictFrom < working.size() && isSummaryMessage(working.get(evictFrom))) {
            // 摘要就是压缩后的历史本身，淘汰它等于把前面的工作全部丢掉
            evictFrom++;
        }
        int floor = Math.max(evictFrom, Math.min(floorIdx, working.size()));
        int sizeBefore = working.size();
        int cut = working.size();
        int kept = 0;
        while (cut > floor) {
            int len = tokenMode
                    ? estimateMessage(working.get(cut - 1))
                    : chars(working.get(cut - 1));
            if (kept + len > limit) {
                break;
            }
            kept += len;
            cut--;
        }
        // 首条保留消息是 tool 时，说明切开了 tool_calls 组：整组一起淘汰
        // cut == size 说明连最后一条都放不下，此时没有“组尾”可回溯
        while (cut > floor && cut < working.size() && "tool".equals(role(working.get(cut)))) {
            cut--;
        }
        if (cut > evictFrom) {
            working.subList(evictFrom, cut).clear();
        }
        int removed = sizeBefore - working.size();
        removed += removeOrphanToolMessages(working);
        if (removed > 0) {
            log.warn("上下文滑动窗口淘汰 {} 条最早消息（保留首条 system 与最近消息）", removed);
        }
        return removed;
    }

    /** 防御性清理：assistant 已被淘汰但 tool 响应仍在时，provider 会因“孤儿 tool”拒绝整段请求 */
    private int removeOrphanToolMessages(List<ObjectNode> working) {
        Set<String> knownIds = new HashSet<>();
        for (ObjectNode message : working) {
            if (!"assistant".equals(role(message))) {
                continue;
            }
            JsonNode calls = message.get("tool_calls");
            if (calls == null || !calls.isArray()) {
                continue;
            }
            for (JsonNode call : calls) {
                knownIds.add(call.path("id").asText(""));
            }
        }
        int removed = 0;
        for (int i = working.size() - 1; i >= 1; i--) {
            ObjectNode message = working.get(i);
            if ("tool".equals(role(message))
                    && !knownIds.contains(message.path("tool_call_id").asText(""))) {
                working.remove(i);
                removed++;
            }
        }
        return removed;
    }

    // ------------------------------------------------------------------
    // 工具方法
    // ------------------------------------------------------------------

    private void replaceRange(List<ObjectNode> working, int from, int to, ObjectNode replacement) {
        if (from >= to || from < 0 || to > working.size()) {
            return;
        }
        working.subList(from, to).clear();
        working.add(from, replacement);
    }

    private static int chars(List<ObjectNode> messages) {
        int total = 0;
        for (ObjectNode message : messages) {
            total += chars(message);
        }
        return total;
    }

    private static int chars(ObjectNode message) {
        int total = message.path("content").asText("").length();
        JsonNode calls = message.get("tool_calls");
        if (calls != null) {
            total += calls.toString().length();
        }
        return total;
    }

    /** token 模式按模型窗口估算；字符模式保留旧口径，避免改动已有配置行为 */
    private int size(List<ObjectNode> messages) {
        return settings.tokenMode() ? estimateMessages(messages) : chars(messages);
    }

    private int summarizeThreshold() {
        return settings.tokenMode() ? settings.summarizeAtTokens() : settings.summarizeAtChars();
    }

    /** 同时统计 content 与 tool_calls 参数，避免 edit_files 这类大参数被低估 */
    static int estimateMessages(List<ObjectNode> messages) {
        int total = 0;
        for (ObjectNode message : messages) {
            total += estimateMessage(message);
        }
        return total;
    }

    private static int estimateMessage(ObjectNode message) {
        int total = TokenEstimator.estimate(message.path("content").asText(""));
        JsonNode calls = message.get("tool_calls");
        if (calls != null) {
            total += TokenEstimator.estimate(calls.toString());
        }
        return total;
    }

    private static int estimateText(String text) {
        return TokenEstimator.estimate(text);
    }

    private static String role(ObjectNode message) {
        return message.path("role").asText("");
    }

    private static String abbreviate(String text, int max) {
        if (text == null || text.length() <= max) {
            return text == null ? "" : text;
        }
        int half = max / 2;
        return text.substring(0, half) + "\n…（中间省略）…\n" + text.substring(text.length() - half);
    }

    /** 测试与日志用：当前缓存的摘要是否已生成 */
    public boolean hasCachedSummary() {
        return cachedSummary != null;
    }

    /** 仅用于诊断：当前缓存摘要是 null 时返回空串 */
    public String cachedSummary() {
        return cachedSummary == null ? "" : cachedSummary;
    }

    /** 仅用于诊断：已覆盖的原始消息下标终点 */
    public int summaryEnd() {
        return summaryEnd;
    }
}
