package com.capsule.agentkey.service.codegraph;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * M4b：从 TypeScript / JavaScript 源码抽取前端 HTTP 调用点。
 *
 * <p>只认字符串字面量；含 {@code ${...}} 的模板字符串不在静态阶段猜测，
 * 避免把动态路径误连到错误的后端接口。接收者限定为常见的 http/axios 客户端变量。</p>
 */
public final class FrontendRouteAnalyzer {

    public record CallSite(int line, String httpMethod, String path, String functionName) {
    }

    private static final Set<String> CLIENT_RECEIVERS = Set.of(
            "http", "axios", "api", "request", "client", "service"
    );

    private static final Pattern CLIENT_CALL = Pattern.compile(
            "\\b([A-Za-z_$][\\w$]*)\\s*\\.\\s*(get|post|put|delete|patch)\\s*"
                    + "(?:<[^()\\n]{0,200}>)?\\s*\\(\\s*(['\"`])([^'\"`$]+)\\3",
            Pattern.CASE_INSENSITIVE);

    private static final Pattern FETCH_CALL = Pattern.compile(
            "\\bfetch\\s*\\(\\s*(['\"`])([^'\"`$]+)\\1\\s*(?:,\\s*\\{([^}]*)\\})?");

    private static final Pattern FETCH_METHOD = Pattern.compile(
            "method\\s*:\\s*(['\"])([A-Za-z]+)\\1", Pattern.CASE_INSENSITIVE);

    private static final Pattern FUNCTION_DECL = Pattern.compile(
            "(?:export\\s+)?(?:async\\s+)?function\\s+([A-Za-z_$][\\w$]*)");

    private static final Pattern ARROW_DECL = Pattern.compile(
            "(?:export\\s+)?(?:const|let)\\s+([A-Za-z_$][\\w$]*)\\s*=\\s*(?:async\\s*)?");

    private FrontendRouteAnalyzer() {
    }

    public static List<CallSite> analyze(String content) {
        if (content == null || content.isEmpty()) {
            return List.of();
        }
        List<CallSite> calls = new ArrayList<>();
        Set<String> seen = new LinkedHashSet<>();

        Matcher client = CLIENT_CALL.matcher(content);
        while (client.find()) {
            String receiver = client.group(1);
            if (!CLIENT_RECEIVERS.contains(receiver.toLowerCase(Locale.ROOT))) {
                continue;
            }
            String path = client.group(4);
            if (!path.startsWith("/")) {
                continue;
            }
            int line = lineAt(content, client.start());
            String method = client.group(2).toUpperCase(Locale.ROOT);
            add(calls, seen, new CallSite(line, method, path, functionAt(content, client.start())));
        }

        Matcher fetch = FETCH_CALL.matcher(content);
        while (fetch.find()) {
            String path = fetch.group(2);
            if (!path.startsWith("/")) {
                continue;
            }
            String method = fetchMethod(fetch.group(3));
            if (method == null) {
                continue;
            }
            int line = lineAt(content, fetch.start());
            add(calls, seen, new CallSite(line, method, path, functionAt(content, fetch.start())));
        }

        calls.sort((a, b) -> Integer.compare(a.line(), b.line()));
        return List.copyOf(calls);
    }

    private static void add(List<CallSite> calls, Set<String> seen, CallSite call) {
        String key = call.line() + "|" + call.httpMethod() + "|" + call.path();
        if (seen.add(key)) {
            calls.add(call);
        }
    }

    private static String fetchMethod(String options) {
        if (options == null || options.isBlank()) {
            return "GET";
        }
        Matcher method = FETCH_METHOD.matcher(options);
        if (method.find()) {
            return method.group(2).toUpperCase(Locale.ROOT);
        }
        // 显式传了 method 但不是字面量时，不猜
        return options.matches("(?s).*\\bmethod\\s*:.*") ? null : "GET";
    }

    /** 向上找最近的函数/箭头函数声明，仅用于展示调用点名字 */
    private static String functionAt(String content, int matchStart) {
        String before = content.substring(0, matchStart);
        int from = Math.max(0, before.length() - 4000);
        String window = before.substring(from);
        String name = null;
        int nameAt = -1;

        Matcher function = FUNCTION_DECL.matcher(window);
        while (function.find()) {
            name = function.group(1);
            nameAt = function.start();
        }
        Matcher arrow = ARROW_DECL.matcher(window);
        while (arrow.find()) {
            if (arrow.start() > nameAt) {
                name = arrow.group(1);
                nameAt = arrow.start();
            }
        }
        return name;
    }

    private static int lineAt(String content, int offset) {
        int line = 1;
        for (int i = 0; i < offset && i < content.length(); i++) {
            if (content.charAt(i) == '\n') {
                line++;
            }
        }
        return line;
    }
}
