package com.capsule.agentkey.agent.subtask;

import com.capsule.agentkey.agent.run.PlanStep;

import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * G4-01：委派工具「计划驱动暴露」的判定门控。
 *
 * <p>目标是把 {@code delegate_subtasks} 的常驻成本（每次模型调用约 1 441 prompt token）
 * 从简单请求上摘掉，同时不采用关键词式场景判定——关键词漏判会让工具<b>永久</b>不可见，
 * 而这里判定的是模型自己产出的计划：用户 prompt 与计划步骤标题里出现至少两个
 * <b>不同文件路径</b>，才认为任务具备「多文件 / 可并行调查」的结构。
 *
 * <p>误判是单向安全的：判成「该暴露」只多花 token；判成「不该暴露」时，
 * 调用方每轮都会重新判定，计划一旦补出第二个路径，工具在下一轮即被补入。
 *
 * <p>本类只做确定性文本计数：不调用模型、不读文件、不依赖工作区。
 */
public final class SubtaskExposureGate {

    /** 触发暴露所需的不同文件路径数。 */
    public static final int MIN_DISTINCT_PATHS = 2;

    /**
     * 常见源码 / 配置 / 文档扩展名白名单。
     * 只认扩展名，避免把「1.2.3」「v1.0」这类版本号或普通英文单词误判成文件路径。
     */
    private static final Pattern FILE_PATH = Pattern.compile(
            "(?i)(?<![\\w.@-])((?:[\\w.@-]+/)*[\\w.@-]+\\.(?:"
                    + "java|kt|kts|scala|groovy|py|go|rs|rb|php|cs|c|cc|cpp|h|hpp|m|mm|"
                    + "ts|tsx|js|jsx|mjs|cjs|vue|svelte|astro|"
                    + "html|htm|css|scss|sass|less|sql|xml|json|json5|ya?ml|toml|ini|"
                    + "properties|gradle|md|mdx|rst|txt|sh|bash|zsh|bat|cmd|ps1))");

    /** URL 里也可能出现 {@code /a.html} 这样的片段；先整体剔除，避免把链接算成两个路径。 */
    private static final Pattern URL = Pattern.compile("(?i)\\bhttps?://\\S+");

    private SubtaskExposureGate() {
    }

    /**
     * 是否应该向本轮模型暴露 {@code delegate_subtasks}。
     *
     * @param prompt    用户本轮输入
     * @param planSteps 当前计划步骤（可为 null / 空）；标题里的文件路径与 prompt 合并去重
     */
    public static boolean shouldExpose(String prompt, List<PlanStep> planSteps) {
        return distinctPathCount(prompt, planSteps) >= MIN_DISTINCT_PATHS;
    }

    /** 不同文件路径数（prompt + 计划标题合并去重），供日志与判定共用。 */
    public static int distinctPathCount(String prompt, List<PlanStep> planSteps) {
        Set<String> paths = new LinkedHashSet<>();
        collect(prompt, paths);
        if (planSteps != null) {
            for (PlanStep step : planSteps) {
                if (step != null && step.title() != null) {
                    collect(step.title(), paths);
                }
            }
        }
        return paths.size();
    }

    /** 提取并归一化路径，保持出现顺序；包级可见供单测直接断言。 */
    static Set<String> extractPaths(String text) {
        Set<String> paths = new LinkedHashSet<>();
        collect(text, paths);
        return paths;
    }

    private static void collect(String text, Set<String> into) {
        if (text == null || text.isBlank()) {
            return;
        }
        // Windows 风格的 \\ 分隔符先归一，否则模型在计划里写 SRC\\A\\B.java 时只能匹配到尾部文件名
        String normalized = URL.matcher(text.replace('\\', '/')).replaceAll(" ");
        Matcher matcher = FILE_PATH.matcher(normalized);
        while (matcher.find()) {
            into.add(normalize(matcher.group(1)));
        }
    }

    /** 统一分隔符、去掉 ./ 前缀与首尾包裹符号；大小写归一，避免同一路径被计两次。 */
    static String normalize(String path) {
        String value = path.replace('\\', '/');
        while (value.startsWith("./")) {
            value = value.substring(2);
        }
        while (!value.isEmpty() && "`'\".,;:、，。；：".indexOf(value.charAt(value.length() - 1)) >= 0) {
            value = value.substring(0, value.length() - 1);
        }
        while (value.startsWith("`") || value.startsWith("'") || value.startsWith("\"")) {
            value = value.substring(1);
        }
        return value.toLowerCase(Locale.ROOT);
    }
}
