package com.capsule.agentkey.agent.context;

import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;

/**
 * A2-P3：本地模型上下文窗口目录，替代长期依赖静态 128k 配置。
 *
 * <p>来源：各厂商公开文档的上下文窗口（tokens）。按「精确模型名 → 最长前缀」匹配，
 * 大小写与首尾空白不敏感。匹配不到时返回空，由调用方回落到默认窗口；
 * 估错方向的兜底由 A2-P1 的超限兜底（强制压缩 + 重试）承担，不会中断对话。</p>
 *
 * <p>与 Cline / Claude Code 的 known-context-window 表同构：不联网、确定性、可单测。
 * 优先级：显式配置 &gt; provider 模型元数据（如 /models 返回的 context_length，由
 * {@code ApiKeyService} 拉取模型列表时写入）&gt; 本地目录 &gt; 默认 128k。</p>
 */
public final class ModelWindowCatalog {

    /** 未知模型的默认窗口，与历史静态配置一致（128k） */
    public static final int DEFAULT_MODEL_WINDOW_TOKENS = 128_000;

    /** 输出预留下限：目录无该模型输出上限、或上限小于该值时，按该值预留（A2-P4） */
    public static final int OUTPUT_RESERVE_FLOOR_TOKENS = 16_000;

    /** 目录未收录时的保守输出上限；实际预留由下限 16k 兜底 */
    public static final int DEFAULT_MAX_OUTPUT_TOKENS = 8_192;

    /** 精确模型名 → 窗口 tokens；优先于前缀规则 */
    private static final Map<String, Integer> EXACT = Map.of(
            "deepseek-chat", 128_000,
            "deepseek-reasoner", 128_000
    );

    /**
     * 模型族前缀 → 窗口 tokens（按前缀长度降序匹配，取最长命中）。
     * 只收录有公开文档且数值稳定的模型族：deepseek V3/V3.1/R1 128k；
     * Claude 3.5/3.7/4 系列 200k；Gemini 2.0/2.5 系列 1M；
     * GPT-4o 系列 128k；GPT-4.1 系列 1M；o3/o4-mini 200k。
     */
    private static final Map<String, Integer> PREFIXES = new LinkedHashMap<>();

    static {
        PREFIXES.put("gemini-2.5", 1_000_000);
        PREFIXES.put("gemini-2.0", 1_000_000);
        PREFIXES.put("gpt-4.1", 1_000_000);
        PREFIXES.put("deepseek", 128_000);
        PREFIXES.put("gpt-4o", 128_000);
        PREFIXES.put("o4-mini", 200_000);
        PREFIXES.put("o3", 200_000);
        PREFIXES.put("claude", 200_000);
    }

    /**
     * 模型族最大输出 tokens（长前缀在前）。只影响预留下限之上的数值：
     * 输出上限 ≤ 16k 的模型族（deepseek/gpt-4o/claude 3.x/gemini 2.0）按 16k 下限预留，
     * 收录它们只为语义完整；真正影响可用预算的是大于 16k 的族。
     */
    private static final Map<String, Integer> MAX_OUTPUT_PREFIXES = new LinkedHashMap<>();

    static {
        MAX_OUTPUT_PREFIXES.put("gemini-2.5", 65_536);
        MAX_OUTPUT_PREFIXES.put("gpt-4.1", 32_768);
        MAX_OUTPUT_PREFIXES.put("o4-mini", 100_000);
        MAX_OUTPUT_PREFIXES.put("claude-sonnet-4", 64_000);
        MAX_OUTPUT_PREFIXES.put("claude-opus-4", 32_000);
        MAX_OUTPUT_PREFIXES.put("o3", 100_000);
        MAX_OUTPUT_PREFIXES.put("deepseek", 8_192);
        MAX_OUTPUT_PREFIXES.put("gpt-4o", 16_384);
        MAX_OUTPUT_PREFIXES.put("claude", 8_192);
        MAX_OUTPUT_PREFIXES.put("gemini", 8_192);
    }

    /**
     * provider /models 响应里发现的上下文窗口（模型 id 归一化 → tokens）。
     * 按模型自身配置读取，比静态目录更贴近当前账号实际开通的模型。
     */
    private static final Map<String, Integer> PROVIDER_WINDOWS = new ConcurrentHashMap<>();

    private ModelWindowCatalog() {
    }

    /** 记录 provider 返回的模型窗口；非法值（&lt;=0）忽略 */
    public static void registerProviderWindow(String model, Integer windowTokens) {
        if (model == null || model.isBlank() || windowTokens == null || windowTokens <= 0) {
            return;
        }
        PROVIDER_WINDOWS.put(normalizeKey(model), windowTokens);
    }

    /** 查询 provider 模型元数据里的窗口；没有返回 empty */
    public static Optional<Integer> lookupProviderWindow(String model) {
        if (model == null || model.isBlank()) {
            return Optional.empty();
        }
        return Optional.ofNullable(PROVIDER_WINDOWS.get(normalizeKey(model)));
    }

    /** 测试隔离用：清空已发现的 provider 窗口 */
    public static void clearProviderWindows() {
        PROVIDER_WINDOWS.clear();
    }

    private static String normalizeKey(String model) {
        return model.trim().toLowerCase(Locale.ROOT);
    }

    /**
     * 按模型名查窗口；精确名优先，其次最长前缀匹配。
     *
     * @return 窗口 tokens；模型不在目录内返回 empty（由调用方决定回落值）
     */
    public static Optional<Integer> lookup(String model) {
        if (model == null || model.isBlank()) {
            return Optional.empty();
        }
        String id = model.trim().toLowerCase();
        Integer exact = EXACT.get(id);
        if (exact != null) {
            return Optional.of(exact);
        }
        return PREFIXES.entrySet().stream()
                .filter(e -> id.startsWith(e.getKey()))
                .map(Map.Entry::getValue)
                .findFirst();
    }

    /**
     * 解析生效窗口：显式配置（&gt;0，验收或人工覆盖）优先，其次 provider 模型元数据，
     * 再次本地目录，最后默认值。
     *
     * @param configured 配置的窗口 tokens；0 表示自动（跟随模型配置/目录/默认值）
     */
    public static int resolve(String model, int configured, int fallback) {
        if (configured > 0) {
            return configured;
        }
        return lookupProviderWindow(model).or(() -> lookup(model)).orElse(fallback);
    }

    /** 当前窗口来源描述，供日志观测：显式配置 / 模型元数据 / 模型目录 / 默认窗口 */
    public static String resolveSource(String model, int configured) {
        if (configured > 0) {
            return "显式配置";
        }
        if (lookupProviderWindow(model).isPresent()) {
            return "模型元数据";
        }
        return lookup(model).isPresent() ? "模型目录" : "默认窗口";
    }

    /**
     * 查模型族最大输出 tokens（精确名暂无必要，族前缀足够）；
     * 未收录返回 {@link #DEFAULT_MAX_OUTPUT_TOKENS}。
     */
    public static int maxOutputTokens(String model) {
        if (model == null || model.isBlank()) {
            return DEFAULT_MAX_OUTPUT_TOKENS;
        }
        String id = model.trim().toLowerCase();
        return MAX_OUTPUT_PREFIXES.entrySet().stream()
                .filter(e -> id.startsWith(e.getKey()))
                .map(Map.Entry::getValue)
                .findFirst()
                .orElse(DEFAULT_MAX_OUTPUT_TOKENS);
    }

    /**
     * A2-P4：解析输出预留——显式配置（&gt;0）优先；自动模式取
     * max(模型输出上限, {@link #OUTPUT_RESERVE_FLOOR_TOKENS})，
     * 避免「输入压线 + 大输出预算」仍超窗，也不为 8k 输出的模型浪费预算。
     */
    public static int resolveOutputReserve(String model, int configured) {
        if (configured > 0) {
            return configured;
        }
        return Math.max(maxOutputTokens(model), OUTPUT_RESERVE_FLOOR_TOKENS);
    }
}
