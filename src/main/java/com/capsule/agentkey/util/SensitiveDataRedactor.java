package com.capsule.agentkey.util;

import java.util.List;
import java.util.regex.Pattern;

/**
 * P1-3：敏感信息脱敏器（纯函数）。
 *
 * <p>用于日志、SSE、事件摘要与命令输出边界，避免 token / API key / 密码 / 私有用户路径
 * 被原样展示或落盘。只做输出侧脱敏，不改变代码文件本身。</p>
 */
public final class SensitiveDataRedactor {

    private static final String MASK = "***";

    private record Rule(Pattern pattern, String replacement) {
    }

    /** 凭据类规则：token / API key / 密码；命令输出与展示边界都适用 */
    private static final List<Rule> SECRET_RULES = List.of(
            // Authorization: Bearer xxx
            new Rule(Pattern.compile("(?i)\\b(Bearer\\s+)[A-Za-z0-9._~+/=-]{6,}"), "$1" + MASK),
            // 常见供应商 token 前缀
            new Rule(Pattern.compile(
                    "\\b(?:sk-[A-Za-z0-9_-]{12,}|gh[pousr]_[A-Za-z0-9_]{10,}"
                            + "|github_pat_[A-Za-z0-9_]{20,}|AKIA[0-9A-Z]{16}"
                            + "|xox[baprs]-[A-Za-z0-9-]{10,})"), MASK),
            // JSON/引号形式：{"apiKey":"xxxx"}、"token": "xxxx"
            new Rule(Pattern.compile(
                    "(?i)(\"?(?:api[_-]?key|token|secret|password|passwd|access[_-]?key"
                            + "|secret[_-]?key|auth[_-]?token)\"?\\s*[:=]\\s*\")([^\"]{4,})(\")"),
                    "$1" + MASK + "$3"),
            // KEY=VALUE / key: value 形式
            new Rule(Pattern.compile(
                    // 允许 DB_PASSWORD / GITHUB_TOKEN 这类变量名前缀
                    "(?i)((?:[A-Za-z0-9_]*)(?:api[_-]?key|token|secret|password|passwd|access[_-]?key"
                            + "|secret[_-]?key|auth[_-]?token)\\s*[:=]\\s*['\"]?)([^\\s'\",;]{4,})"),
                    "$1" + MASK)
    );

    /** 私有路径规则：用于日志，避免用户名/主目录进入日志文件 */
    private static final List<Rule> PATH_RULES = List.of(
            // Windows 用户目录：C:\Users\alice\...
            new Rule(Pattern.compile("(?i)([A-Za-z]:\\\\Users\\\\)[^\\\\\\s\"']+"), "$1" + MASK),
            // POSIX 用户目录：/home/alice、/Users/alice
            new Rule(Pattern.compile("(/(?:home|Users)/)[^/\\s\"']+"), "$1" + MASK)
    );

    private SensitiveDataRedactor() {
    }

    /**
     * 完整脱敏（凭据 + 私有路径），用于日志等不应包含个人路径的文本。
     *
     * @param text 待输出文本
     * @return 脱敏后的文本
     */
    public static String redact(String text) {
        return apply(PATH_RULES, apply(SECRET_RULES, text));
    }

    /**
     * 仅脱敏凭据类敏感信息，保留文件/工作区路径，用于命令输出等需要保持路径可用的内容。
     *
     * @param text 待输出文本
     * @return 脱敏后的文本
     */
    public static String redactSecrets(String text) {
        return apply(SECRET_RULES, text);
    }

    private static String apply(List<Rule> rules, String text) {
        if (text == null || text.isEmpty()) {
            return text;
        }
        String result = text;
        for (Rule rule : rules) {
            result = rule.pattern().matcher(result).replaceAll(rule.replacement());
        }
        return result;
    }
}
