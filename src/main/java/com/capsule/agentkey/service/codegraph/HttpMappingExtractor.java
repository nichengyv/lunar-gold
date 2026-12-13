package com.capsule.agentkey.service.codegraph;

import lombok.extern.slf4j.Slf4j;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 从 Spring Controller 源码抽取指定的方法级 HTTP 映射。
 *
 * <p>M4b 路由桥接与 M6 业务链共用同一套规则：类级 {@code @RequestMapping}
 * 作为 base path，方法级 {@code @XxxMapping} 提供 HTTP 方法与子路径。</p>
 */
@Slf4j
public final class HttpMappingExtractor {

    public record HttpMapping(String method, String path) {
    }

    private static final Pattern CLASS_MAPPING = Pattern.compile(
            "@RequestMapping\\s*(?:\\(\\s*\"([^\"]*)\"\\s*\\)|\\(\\s*value\\s*=\\s*\"([^\"]*)\"\\s*\\)|\\(\\s*path\\s*=\\s*\"([^\"]*)\"\\s*\\))?"
    );

    private static final Pattern METHOD_MAPPING = Pattern.compile(
            "@(Get|Post|Put|Delete|Patch|Request)Mapping\\s*(?:\\(([^)]*)\\))?");

    private static final Pattern PATH_VALUE = Pattern.compile(
            "(?:value|path)\\s*=\\s*\"([^\"]*)\"");

    private static final Pattern REQUEST_METHOD = Pattern.compile(
            "RequestMethod\\.(GET|POST|PUT|DELETE|PATCH)");

    private HttpMappingExtractor() {
    }

    /**
     * 抽取指定方法行号上的 HTTP 映射；没有 mapping 注解时返回 null。
     */
    public static HttpMapping extract(Path controllerFile, int methodLine) {
        if (controllerFile == null || !Files.isRegularFile(controllerFile)) {
            return null;
        }
        try {
            List<String> lines = Files.readAllLines(controllerFile, StandardCharsets.UTF_8);
            if (lines.isEmpty()) {
                return null;
            }

            String basePath = "";
            int classLine = findClassLine(lines);
            if (classLine > 0) {
                basePath = extractClassBasePath(lines, classLine);
            }

            int zeroBased = Math.max(0, Math.min(methodLine - 1, lines.size() - 1));
            String methodHttp = null;
            String methodPath = "";
            for (int i = zeroBased; i >= 0 && i >= zeroBased - 20; i--) {
                String line = lines.get(i).trim();
                if (line.startsWith("public ") || line.startsWith("private ")
                        || line.startsWith("protected ") || line.contains(" class ")) {
                    break;
                }
                Matcher m = METHOD_MAPPING.matcher(line);
                if (m.find()) {
                    String annotation = m.group(1);
                    String args = m.group(2);
                    methodHttp = switch (annotation) {
                        case "Get" -> "GET";
                        case "Post" -> "POST";
                        case "Put" -> "PUT";
                        case "Delete" -> "DELETE";
                        case "Patch" -> "PATCH";
                        default -> inferMethodFromRequestMapping(args);
                    };
                    methodPath = extractPathFromArgs(args);
                    break;
                }
            }
            if (methodHttp == null) {
                return null;
            }

            String fullPath = joinPath(basePath, methodPath);
            return new HttpMapping(methodHttp, fullPath.isEmpty() ? "/" : fullPath);
        } catch (IOException e) {
            log.debug("读取 Controller 文件失败: {}", controllerFile, e);
            return null;
        }
    }

    private static int findClassLine(List<String> lines) {
        for (int i = 0; i < lines.size(); i++) {
            if (lines.get(i).contains(" class ") || lines.get(i).contains(" interface ")
                    || lines.get(i).matches("^\\s*public\\s+class\\s+.*")) {
                return i;
            }
        }
        return -1;
    }

    private static String extractClassBasePath(List<String> lines, int classLine) {
        for (int i = classLine - 1; i >= 0 && i >= classLine - 30; i--) {
            String line = lines.get(i).trim();
            Matcher m = CLASS_MAPPING.matcher(line);
            if (m.find()) {
                if (m.group(1) != null) return m.group(1);
                if (m.group(2) != null) return m.group(2);
                if (m.group(3) != null) return m.group(3);
            }
            if (line.startsWith("public ") || line.startsWith("class ") || line.startsWith("@")) {
                if (!line.startsWith("@") && !line.isEmpty()) {
                    break;
                }
            }
        }
        return "";
    }

    private static String extractPathFromArgs(String args) {
        if (args == null || args.isBlank()) {
            return "";
        }
        Matcher pv = PATH_VALUE.matcher(args);
        if (pv.find()) {
            return pv.group(1);
        }
        Matcher q = Pattern.compile("\"([^\"]*)\"").matcher(args);
        if (q.find()) {
            return q.group(1);
        }
        return "";
    }

    private static String inferMethodFromRequestMapping(String args) {
        if (args == null) {
            return null;
        }
        Matcher m = REQUEST_METHOD.matcher(args);
        if (m.find()) {
            return m.group(1);
        }
        return null;
    }

    private static String joinPath(String base, String method) {
        String b = base == null ? "" : base;
        String m = method == null ? "" : method;
        if (b.isEmpty()) {
            return m;
        }
        if (m.isEmpty()) {
            return b;
        }
        return b.replaceAll("/+$", "") + "/" + m.replaceAll("^/+", "");
    }
}
