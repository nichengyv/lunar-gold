package com.capsule.agentkey.agent.run;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;

import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;

/**
 * 无进展检测与渐进式恢复（R4，落地 P7-08）。
 *
 * <p>重构前，重复调用、重复失败、重复诊断、重复验证失败、停滞轮次五组计数器
 * 直接散落在 ReAct 主循环里，且一到阈值就硬停止。本类把「计数 + 分级 nudge + 停止」
 * 收敛为纯状态机：
 *
 * <ul>
 *   <li>重复调用 / 重复失败：第 N-1 次软提示，第 N 次 CRITICAL，第 N+1 次才停止，
 *       给模型一轮自救窗口；</li>
 *   <li>重复诊断 / 重复验证 / 停滞轮次：在第 N 次停止前一轮插入 nudge，阈值语义不变；</li>
 *   <li>任何真实进展（新调用成功、计划推进、文件变化）都会清零对应计数。</li>
 * </ul>
 *
 * <p>本类不依赖 SSE 与工具实现，主循环只负责把 {@link Signal} 转成 user 消息或收尾。
 */
public final class LoopGuard {

    public enum Kind { NONE, NUDGE, STOP }

    /**
     * 一次检测结果。
     *
     * @param kind            NONE / NUDGE / STOP
     * @param reason          停止原因，与既有 NoProgress.reason 保持一致
     * @param toolName        相关工具名（停滞轮次时为 null）
     * @param count           当前连续计数
     * @param stagnantRounds  当前停滞轮次
     * @param message         给模型的 nudge 文本，或停止说明
     * @param firstOccurrence 本次调用签名是否为首次出现（供主循环判定是否有进展）
     */
    public record Signal(Kind kind, String reason, String toolName, int count,
                         int stagnantRounds, String message, boolean firstOccurrence) {

        static Signal none(boolean firstOccurrence) {
            return new Signal(Kind.NONE, null, null, 0, 0, null, firstOccurrence);
        }

        static Signal nudge(String reason, String toolName, int count, int stagnantRounds,
                            String message) {
            return new Signal(Kind.NUDGE, reason, toolName, count, stagnantRounds, message, false);
        }

        static Signal stop(String reason, String toolName, int count, int stagnantRounds,
                           String message) {
            return new Signal(Kind.STOP, reason, toolName, count, stagnantRounds, message, false);
        }

        public boolean isNudge() {
            return kind == Kind.NUDGE;
        }

        public boolean isStop() {
            return kind == Kind.STOP;
        }
    }

    private final int maxRepeats;
    private final int maxStagnantRounds;

    private String lastToolSignature;
    private int toolRepeatCount;
    private int toolNudgeLevel;
    /** 本轮 Run 内已出现过的调用签名；交替调用 A/B/A/B 不能算作新进展。 */
    private final Set<String> seenToolSignatures = new HashSet<>();

    private String lastFailureFingerprint;
    private int failureCount;
    private int failureNudgeLevel;

    private String lastDiagnosticsFingerprint;
    private int diagnosticsCount;
    private boolean diagnosticsNudged;

    private String lastVerifyFingerprint;
    private int verifyCount;
    private boolean verifyNudged;

    private int stagnantRounds;
    private boolean stagnantNudged;

    /**
     * 同一文件被 read_file 读取的累计次数（不限连续）。
     * read_file 的 offset/limit 不同会生成不同签名，连续重复检测抓不到；
     * 用 path 单独计数，避免 agent 反复翻页读同一文件耗尽轮次。
     */
    private final Map<String, Integer> readCountsByPath = new HashMap<>();
    private static final int READ_SOFT_AT = 3;
    private static final int READ_CRITICAL_AT = 5;
    private static final int READ_STOP_AT = 8;

    /**
     * 同一文件被 search_files 搜索的累计次数（不限连续）。
     * agent 可能在 read_file 翻页被打断后退化到 search_files，
     * 对同一个文件用 N 个不同 pattern 反复搜，同样耗尽轮次。
     * 只在 glob 指向具体文件时累计（通配符如 *.java 不算「同文件」）。
     */
    private final Map<String, Integer> searchCountsByFile = new HashMap<>();
    private static final int SEARCH_SOFT_AT = 8;
    private static final int SEARCH_CRITICAL_AT = 14;
    private static final int SEARCH_STOP_AT = 20;

    /**
     * A1：原文刚被压缩/截断移出模型可见窗口的 read_file 路径。
     * 这些文件的下一次重读属于重新取证、不是翻页试探，不计入同文件累计读数；
     * 宽恕只对「丢失后的下一次读取」生效——没有再次压缩丢失时，后续重复读仍按原阈值停止。
     */
    private final Set<String> compactedPathsAwaitingReread = new HashSet<>();

    /**
     * P0-A：每 run 全局搜索预算（search_files + find_references，不限文件与 pattern）。
     * 单文件累计抓不住「换文件、换 glob、换 pattern」的分散探索；全局计数在模型
     * 浪费大量轮次前给出收口信号，且只在连续多轮无生产性动作时才停止。
     */
    private int totalSearchCalls;
    private boolean globalSearchSoftNudged;
    private boolean globalSearchCriticalNudged;
    private int roundsSinceProductiveAction;
    private boolean productiveActionInRound;
    /** 已成功读取过的文件路径：首次成功读取新文件带来新信息，算进展；重复读同一文件不算。 */
    private final Set<String> successfullyReadPaths = new HashSet<>();
    private static final int SEARCH_BUDGET_SOFT_AT = 12;
    private static final int SEARCH_BUDGET_CRITICAL_AT = 25;
    private static final int SEARCH_BUDGET_STOP_AT = 40;
    private static final int SEARCH_BUDGET_IDLE_ROUNDS = 8;

    public LoopGuard(int maxRepeats, int maxStagnantRounds) {
        this.maxRepeats = maxRepeats;
        this.maxStagnantRounds = maxStagnantRounds;
    }

    /**
     * 记录一次工具调用意图。
     *
     * <p>maxRepeats=3 时的节奏：第 2 次软提示，第 3 次 CRITICAL，第 4 次停止。
     * 第 3 次仍执行工具，让模型能看到结果并自行调整；再重复才判定为无进展。
     */
    public Signal onToolCall(String toolName, String arguments) {
        if (isSearchTool(toolName)) {
            totalSearchCalls++;
        }
        // 第一关：连续重复检测（完全相同的调用反复出现）。
        // 这是最明确的"模型傻了"——参数一字不差地重试。
        // 同文件累计检测（下面第三关）不能拦截这条路径，否则会打断既有测试契约。
        String signature = normalizeToolCall(toolName, arguments);
        boolean firstOccurrence = seenToolSignatures.add(signature);
        boolean consecutiveNew = !signature.equals(lastToolSignature);
        lastToolSignature = signature;
        if ("read_file".equals(toolName)) {
            String pendingPath = extractPath(arguments);
            if (pendingPath != null && compactedPathsAwaitingReread.remove(pendingPath)) {
                // 原文刚被压缩丢失或截断：这次重读是重新取证，不累计同文件读数，
                // 也不延续上一次调用的连续重复计数（但下一次无压缩的重复读仍会正常计数）。
                readCountsByPath.remove(pendingPath);
                toolRepeatCount = 1;
                toolNudgeLevel = 0;
                Signal budgetSignal = checkGlobalSearchBudget(toolName);
                return budgetSignal.kind() != Kind.NONE ? budgetSignal : Signal.none(firstOccurrence);
            }
        }
        Signal signal;
        if (consecutiveNew) {
            toolRepeatCount = 1;
            toolNudgeLevel = 0;
            // 第一关通过后，走第三关：同文件累计检测
            signal = checkFileAccumulation(toolName, arguments, firstOccurrence);
        } else {
            toolRepeatCount++;
            signal = checkRepeatedToolCall(toolName);
        }
        if (signal.kind() != Kind.NONE) {
            return signal;
        }
        Signal budgetSignal = checkGlobalSearchBudget(toolName);
        return budgetSignal.kind() != Kind.NONE ? budgetSignal : signal;
    }

    private Signal checkRepeatedToolCall(String toolName) {
        if (maxRepeats > 0) {
            int softAt = Math.max(1, maxRepeats - 1);
            int criticalAt = maxRepeats;
            int stopAt = maxRepeats + 1; // 一轮自救窗口
            if (toolRepeatCount >= stopAt) {
                return Signal.stop("REPEATED_TOOL_CALL", toolName, toolRepeatCount, stagnantRounds,
                        "检测到连续 " + toolRepeatCount + " 次相同工具调用（" + toolName
                                + "），已停止以避免无进展循环。");
            }
            if (toolRepeatCount >= criticalAt && toolNudgeLevel < 2) {
                toolNudgeLevel = 2;
                return Signal.nudge("REPEATED_TOOL_CALL", toolName, toolRepeatCount, stagnantRounds,
                        "【重要】连续 " + toolRepeatCount + " 次相同调用 " + toolName
                                + " 没有带来新信息。请立即停止重试该调用，改用其他策略"
                                + "（使用已有结果、缩小范围，或调用 ask_user_question 询问用户）；"
                                + "下一轮仍无进展将安全停止。");
            }
            if (toolRepeatCount >= softAt && toolNudgeLevel < 1) {
                toolNudgeLevel = 1;
                return Signal.nudge("REPEATED_TOOL_CALL", toolName, toolRepeatCount, stagnantRounds,
                        "提示：已连续 " + toolRepeatCount + " 次以相同参数调用 " + toolName
                                + "。请先检查已有结果是否足够；如需更多信息，请调整参数或换一种工具，"
                                + "不要原样重复调用。");
            }
        }
        return Signal.none(false);
    }

    private static boolean isSearchTool(String toolName) {
        return "search_files".equals(toolName) || "find_references".equals(toolName);
    }

    /** 全局搜索预算的分级提示：12 次软提示、25 次强提示，各只提示一次。 */
    private Signal checkGlobalSearchBudget(String toolName) {
        if (maxRepeats <= 0) {
            return Signal.none(false);
        }
        if (totalSearchCalls >= SEARCH_BUDGET_SOFT_AT && !globalSearchSoftNudged) {
            globalSearchSoftNudged = true;
            return Signal.nudge("SEARCH_BUDGET", toolName, totalSearchCalls, stagnantRounds,
                    "提示：本任务已累计搜索 " + totalSearchCalls + " 次。若你已读过目标文件，"
                            + "请直接回看已读内容作答；若信息已足够，请收口给出答案。");
        }
        if (totalSearchCalls >= SEARCH_BUDGET_CRITICAL_AT && !globalSearchCriticalNudged) {
            globalSearchCriticalNudged = true;
            return Signal.nudge("SEARCH_BUDGET", toolName, totalSearchCalls, stagnantRounds,
                    "【重要】已累计搜索 " + totalSearchCalls + " 次，大部分轮次花在定位上。"
                            + "请基于已有结果直接作答，或改用 read_file 整读已定位文件，"
                            + "不要再换 pattern 搜同一主题。");
        }
        return Signal.none(false);
    }

    /**
     * 第三关：同文件累计检测。
     * 第一关（连续重复）没拦截时，检查 read_file / search_files 是否在同一文件上累计过多。
     * 这是用来捕获「换不同 offset/limit 翻页」和「换不同 pattern 搜同一文件」的退化行为。
     *
     * <p>注意：同一文件累计仍然在每次调用时都会累加计数（包括连续完全相同的调用），
     * 但只在第一关没 return 的情况下才会返回 nudge/stop——避免同文件累计与连续重复两个机制互相干扰。
     */
    private Signal checkFileAccumulation(String toolName, String arguments, boolean firstOccurrence) {
        if (maxRepeats <= 0) {
            // 与其他无进展检测一致：maxRepeats<=0 表示关闭检测。
            // 这里的累计计数只被本检测使用，跳过计数不影响其他路径（运行时评测用 maxRepeats=0 专测轮次上限）。
            return Signal.none(firstOccurrence);
        }
        if ("read_file".equals(toolName)) {
            String path = extractPath(arguments);
            if (path != null) {
                int count = readCountsByPath.merge(path, 1, Integer::sum);
                if (count >= READ_STOP_AT) {
                    return Signal.stop("REPEATED_FILE_READ", toolName, count, stagnantRounds,
                            "已对同一文件读取 " + count + " 次（" + path
                                    + "），仍未取得进展。请基于已读内容直接作答，不要继续翻页。");
                }
                if (count >= READ_CRITICAL_AT) {
                    return Signal.nudge("REPEATED_FILE_READ", toolName, count, stagnantRounds,
                            "【重要】已对同一文件读取 " + count + " 次（" + path
                                    + "）。反复翻页不会带来新信息，请直接基于已有内容回答。");
                }
                if (count >= READ_SOFT_AT) {
                    return Signal.nudge("REPEATED_FILE_READ", toolName, count, stagnantRounds,
                            "提示：已读取同一文件 " + count + " 次（" + path
                                    + "）。若内容未截断，整读一次即可，不要用小 limit 反复试探。");
                }
            }
        }
        if ("search_files".equals(toolName)) {
            String targetFile = extractSearchFile(arguments);
            if (targetFile != null) {
                int count = searchCountsByFile.merge(targetFile, 1, Integer::sum);
                if (count >= SEARCH_STOP_AT) {
                    return Signal.stop("REPEATED_FILE_SEARCH", toolName, count, stagnantRounds,
                            "已对同一文件搜索 " + count + " 次（" + targetFile
                                    + "），仍未取得进展。请基于已读内容直接作答，"
                                    + "或换一个文件搜索，不要在同一文件上反复换 pattern。");
                }
                if (count >= SEARCH_CRITICAL_AT) {
                    return Signal.nudge("REPEATED_FILE_SEARCH", toolName, count, stagnantRounds,
                            "【重要】已对同一文件搜索 " + count + " 次（" + targetFile
                                    + "）。换 pattern 不会带来新信息，请直接基于已有 search 结果和 read 内容回答。");
                }
                if (count >= SEARCH_SOFT_AT) {
                    return Signal.nudge("REPEATED_FILE_SEARCH", toolName, count, stagnantRounds,
                            "提示：已在同一文件上搜索 " + count + " 次（" + targetFile
                                    + "）。如果已有结果足够，请停止搜索并直接回答。");
                }
            }
        }
        return Signal.none(firstOccurrence);
    }

    /**
     * A1：上下文压缩（摘要/清理/截断/滑窗淘汰）把某些 read_file 的原文移出了模型可见窗口。
     * 下一次重读这些文件属于「重新取证」，不计入同文件累计读数；每丢失一次只宽恕下一次读取，
     * 中间没有再次丢失时的连续重读仍按 {@code READ_STOP_AT} 停止。
     */
    public void onCompactedReadPaths(Set<String> paths) {
        if (paths == null || paths.isEmpty()) {
            return;
        }
        for (String path : paths) {
            compactedPathsAwaitingReread.add(path);
            readCountsByPath.remove(path);
            // 原文已被移出窗口，重读成功应重新算作带来新信息
            successfullyReadPaths.remove(path);
        }
    }

    /** 工具成功：清空失败连击，避免一次成功之后仍被旧失败计数误伤 */
    public void onToolSuccess() {
        lastFailureFingerprint = null;
        failureCount = 0;
        failureNudgeLevel = 0;
    }

    /** 记录一次工具失败；节奏与重复调用一致（软提示 → CRITICAL → 停止） */
    public Signal onFailure(String toolName, String error) {
        String fingerprint = normalizeFailure(toolName, error);
        failureCount = fingerprint.equals(lastFailureFingerprint) ? failureCount + 1 : 1;
        lastFailureFingerprint = fingerprint;
        if (failureCount == 1) {
            return Signal.none(false);
        }
        if (maxRepeats <= 0) {
            return Signal.none(false);
        }
        int softAt = Math.max(1, maxRepeats - 1);
        int criticalAt = maxRepeats;
        int stopAt = maxRepeats + 1;

        if (failureCount >= stopAt) {
            return Signal.stop("REPEATED_FAILURE", toolName, failureCount, stagnantRounds,
                    "检测到连续 " + failureCount + " 次相同失败（" + toolName
                            + "），已停止以避免无效重试。");
        }
        if (failureCount >= criticalAt && failureNudgeLevel < 2) {
            failureNudgeLevel = 2;
            return Signal.nudge("REPEATED_FAILURE", toolName, failureCount, stagnantRounds,
                    "【重要】" + toolName + " 已连续 " + failureCount + " 次以相同方式失败。"
                            + "不要再原样重试：请先分析错误信息，检查路径、参数与权限，"
                            + "或改用其他工具；下一轮仍无进展将安全停止。");
        }
        if (failureCount >= softAt && failureNudgeLevel < 1) {
            failureNudgeLevel = 1;
            return Signal.nudge("REPEATED_FAILURE", toolName, failureCount, stagnantRounds,
                    "提示：" + toolName + " 连续 " + failureCount + " 次失败。"
                            + "请先分析错误原因再决定是否重试，不要原样重试。");
        }
        return Signal.none(false);
    }

    /** 相同诊断连击：停止阈值不变，只在停止前一轮插入 nudge；fingerprint 为 null 表示已无诊断 */
    public Signal onDiagnostics(String fingerprint, String description) {
        if (fingerprint == null) {
            lastDiagnosticsFingerprint = null;
            diagnosticsCount = 0;
            diagnosticsNudged = false;
            return Signal.none(false);
        }
        diagnosticsCount = fingerprint.equals(lastDiagnosticsFingerprint) ? diagnosticsCount + 1 : 1;
        lastDiagnosticsFingerprint = fingerprint;
        if (diagnosticsCount == 1) {
            diagnosticsNudged = false;
            return Signal.none(false);
        }
        if (maxRepeats <= 0) {
            return Signal.none(false);
        }
        if (diagnosticsCount >= maxRepeats) {
            return Signal.stop("REPEATED_DIAGNOSTICS", "diagnostics", diagnosticsCount,
                    stagnantRounds,
                    "连续 " + diagnosticsCount + " 次得到相同诊断（" + description
                            + "），已停止以避免在同一个编译错误上循环。");
        }
        if (diagnosticsCount >= maxRepeats - 1 && !diagnosticsNudged) {
            diagnosticsNudged = true;
            return Signal.nudge("REPEATED_DIAGNOSTICS", "diagnostics", diagnosticsCount,
                    stagnantRounds,
                    "提示：连续 " + diagnosticsCount + " 次得到相同诊断（" + description
                            + "）。请先修复这个错误再继续，避免在同一处反复编译。");
        }
        return Signal.none(false);
    }

    /** 相同验证失败：停止阈值不变，只在停止前一轮插入 nudge；fingerprint 为 null 表示验证恢复 */
    public Signal onVerifyFailure(String fingerprint, String description) {
        if (fingerprint == null) {
            lastVerifyFingerprint = null;
            verifyCount = 0;
            verifyNudged = false;
            return Signal.none(false);
        }
        verifyCount = fingerprint.equals(lastVerifyFingerprint) ? verifyCount + 1 : 1;
        lastVerifyFingerprint = fingerprint;
        if (verifyCount == 1) {
            verifyNudged = false;
            return Signal.none(false);
        }
        if (maxRepeats <= 0) {
            return Signal.none(false);
        }
        if (verifyCount >= maxRepeats) {
            return Signal.stop("REPEATED_VERIFY_FAILURE", "verify", verifyCount, stagnantRounds,
                    "连续 " + verifyCount + " 次得到相同验证失败（" + description
                            + "），已停止以避免无进展循环。");
        }
        if (verifyCount >= maxRepeats - 1 && !verifyNudged) {
            verifyNudged = true;
            return Signal.nudge("REPEATED_VERIFY_FAILURE", "verify", verifyCount, stagnantRounds,
                    "提示：连续 " + verifyCount + " 次得到相同验证失败（" + description
                            + "）。请先分析失败原因并修复，不要原样重跑验证。");
        }
        return Signal.none(false);
    }

    /**
     * P0-A：记录本轮发生了生产性动作（编辑/写入/执行命令/更新计划，且执行成功）。
     * 有生产性动作的轮次不会累计「连续无产出轮数」，因此有产出的任务不会触发搜索预算停止。
     */
    public void onProductiveAction() {
        productiveActionInRound = true;
    }

    /**
     * P0-A：read_file 成功时调用。首次成功读取一个新文件带来了新信息，算作进展；
     * 重复读取同一文件不算。避免纯阅读类任务（不编辑、不跑命令）被搜索预算误停。
     */
    public void onReadFileSuccess(String arguments) {
        String path = extractPath(arguments);
        if (path == null || path.isBlank()) {
            return;
        }
        if (successfullyReadPaths.add(path)) {
            productiveActionInRound = true;
        }
    }

    /**
     * 一轮结束：统计无进展轮次与连续无生产性动作轮数。
     * progress=true 表示本轮有新调用成功、计划推进或文件变化，计数清零。
     */
    public Signal onRoundEnd(boolean progress) {
        roundsSinceProductiveAction = productiveActionInRound ? 0 : roundsSinceProductiveAction + 1;
        productiveActionInRound = false;
        if (maxRepeats > 0 && totalSearchCalls >= SEARCH_BUDGET_STOP_AT
                && roundsSinceProductiveAction >= SEARCH_BUDGET_IDLE_ROUNDS) {
            return Signal.stop("SEARCH_BUDGET_EXCEEDED", "search_files", totalSearchCalls,
                    stagnantRounds,
                    "本任务已累计搜索 " + totalSearchCalls + " 次，且连续 "
                            + roundsSinceProductiveAction + " 轮没有文件修改、命令执行或计划更新等产出，"
                            + "已停止以避免持续空转。请基于已有信息作答，或重新规划缩小范围后再试。");
        }
        if (progress) {
            stagnantRounds = 0;
            stagnantNudged = false;
            return Signal.none(false);
        }
        stagnantRounds++;
        if (maxStagnantRounds <= 0) {
            return Signal.none(false);
        }
        if (stagnantRounds >= maxStagnantRounds) {
            return Signal.stop("STAGNANT_ROUNDS", null, 0, stagnantRounds,
                    "连续 " + stagnantRounds + " 轮没有新的有效结果、计划或文件变化，已安全停止。");
        }
        if (stagnantRounds >= maxStagnantRounds - 1 && !stagnantNudged) {
            stagnantNudged = true;
            return Signal.nudge("STAGNANT_ROUNDS", null, 0, stagnantRounds,
                    "提示：最近 " + stagnantRounds + " 轮没有新的工具结果、计划推进或文件变化。"
                            + "请停止重复探索，基于已有信息给出结论，或调用 ask_user_question 询问用户；"
                            + "否则将安全停止。");
        }
        return Signal.none(false);
    }

    public int stagnantRounds() {
        return stagnantRounds;
    }

    /** 参数 JSON 按 key 排序，避免语义相同的调用因字段顺序不同绕过重复检测。 */
    static String normalizeToolCall(String toolName, String arguments) {
        try {
            Object value = mapper().readValue(
                    arguments == null || arguments.isBlank() ? "{}" : arguments, Object.class);
            String canonical = mapper().writer()
                    .with(SerializationFeature.ORDER_MAP_ENTRIES_BY_KEYS)
                    .writeValueAsString(value);
            return toolName + ":" + canonical;
        } catch (Exception e) {
            return toolName + ":" + (arguments == null ? "" : arguments.trim());
        }
    }

    /** 从 read_file 参数中提取 path 字段；解析失败返回 null。 */
    static String extractPath(String arguments) {
        try {
            JsonNode node = mapper().readTree(
                    arguments == null || arguments.isBlank() ? "{}" : arguments);
            JsonNode path = node.get("path");
            return path != null && !path.isNull() ? path.asText() : null;
        } catch (Exception e) {
            return null;
        }
    }

    /**
     * 从 search_files 参数中提取「具体被搜索的文件」。
     * 优先读 glob（schema 定义的参数），agent 有时会混用 path 字段也一起识别。
     * 只在目标是单个文件时返回；通配符或目录不算「同一文件」。
     */
    static String extractSearchFile(String arguments) {
        try {
            JsonNode node = mapper().readTree(
                    arguments == null || arguments.isBlank() ? "{}" : arguments);
            String target = null;
            // 优先 glob（schema 正式字段），没有再看 path（agent 偶发混用）
            JsonNode glob = node.get("glob");
            if (glob != null && !glob.isNull()) target = glob.asText("").trim();
            if (target == null || target.isEmpty()) {
                JsonNode path = node.get("path");
                if (path != null && !path.isNull()) target = path.asText("").trim();
            }
            if (target == null || target.isEmpty()) return null;
            // 目录或通配符不算「同一文件」
            if (target.contains("*") || target.contains("?") || target.contains("{")) return null;
            if (target.endsWith("/") || target.endsWith("\\")) return null;
            // 路径里有多个目录分隔符 → 很可能是目录（如 src/main/java/com/xxx/service）
            // 但如果结尾是 .java/.md 等扩展名 → 仍是具体文件（如 src/main/java/Foo.java）
            int sep = target.replace('\\', '/').split("/").length;
            boolean looksLikeFile = target.contains(".");
            if (!looksLikeFile && sep >= 3) return null; // 纯目录路径
            return target;
        } catch (Exception e) {
            return null;
        }
    }

    static String normalizeFailure(String toolName, String error) {
        return toolName + ":" + (error == null ? "" : error.trim().replaceAll("\\s+", " "));
    }

    /** 规范化用的共享 ObjectMapper；方法引用避免静态可变字段 */
    private static ObjectMapper mapper() {
        return MapperHolder.INSTANCE;
    }

    private static final class MapperHolder {
        private static final ObjectMapper INSTANCE = new ObjectMapper();
    }
}
