package com.capsule.agentkey.service.selfknowledge.extraction;

import com.capsule.agentkey.service.selfknowledge.SelfFactClaim;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 抽取 Java 后端组件事实：Controller、Service、Configuration 等。
 *
 * <p>只依赖类声明前的注解，不做完整 AST 解析，避免引入语言相关复杂度。
 */
public final class JavaComponentExtractor implements FileFactExtractor {

    private static final Pattern CLASS_DECLARATION = Pattern.compile(
            "(?m)^\\s*public\\s+(?:abstract\\s+|final\\s+)?class\\s+(\\w+)");
    private static final Pattern ANNOTATION = Pattern.compile("@(RestController|Controller|Service|Component|Configuration|Repository)");

    @Override
    public boolean supports(String relativePath) {
        return relativePath.toLowerCase(Locale.ROOT).endsWith(".java");
    }

    @Override
    public List<SelfFactClaim> extract(String relativePath, String content, String fileHash) {
        List<SelfFactClaim> claims = new ArrayList<>();
        Matcher classMatcher = CLASS_DECLARATION.matcher(content);
        if (!classMatcher.find()) {
            return claims;
        }
        String className = classMatcher.group(1);
        int classLine = lineOf(content, classMatcher.start());
        String prefix = content.substring(0, classMatcher.start());
        Matcher annotationMatcher = ANNOTATION.matcher(prefix);
        List<String> annotations = new ArrayList<>();
        while (annotationMatcher.find()) {
            annotations.add(annotationMatcher.group(1));
        }
        if (annotations.isEmpty()) {
            return claims;
        }
        String stereotype = annotations.contains("RestController") || annotations.contains("Controller")
                ? "HTTP Controller"
                : annotations.get(0);
        String id = "auto-java-component-" + className.toLowerCase(Locale.ROOT) + "-" + slug(relativePath);
        String claim = String.format(Locale.ROOT, "后端 %s 组件 %s 位于 %s。", stereotype, className, relativePath);
        claims.add(FactClaimFactory.codeFact(id, claim, relativePath, classLine, fileHash));
        return claims;
    }

    private static int lineOf(String content, int offset) {
        int line = 1;
        for (int i = 0; i < offset && i < content.length(); i++) {
            if (content.charAt(i) == '\n') {
                line++;
            }
        }
        return line;
    }

    private static String slug(String value) {
        return value.toLowerCase(Locale.ROOT).replaceAll("[^a-z0-9]+", "-").replaceAll("^-|-$", "");
    }
}
