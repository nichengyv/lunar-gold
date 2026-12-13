package com.capsule.agentkey.service.selfknowledge.extraction;

import com.capsule.agentkey.service.selfknowledge.SelfFactClaim;
import com.capsule.agentkey.service.selfknowledge.SelfFactEvidence;
import com.capsule.agentkey.service.selfknowledge.SelfFactSourceKind;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * 从项目文档中抽取“代码/运行证据优先于历史文档”的冲突处理事实。
 */
public final class DocumentFactExtractor implements FileFactExtractor {

    @Override
    public boolean supports(String relativePath) {
        String lower = relativePath.toLowerCase(Locale.ROOT);
        return (lower.endsWith(".md") || lower.endsWith(".markdown")) && lower.contains("decisions");
    }

    @Override
    public List<SelfFactClaim> extract(String relativePath, String content, String fileHash) {
        List<SelfFactClaim> claims = new ArrayList<>();
        if (!content.contains("代码") || !containsAny(content, "运行", "文档", "STATUS", "handover")) {
            return claims;
        }
        int line = firstLineContaining(content, "代码");
        String id = "auto-doc-conflict-" + slug(relativePath);
        String claim = String.format("在 %s、STATUS、handover 等项目文档中，描述实际运行情况时以可复现运行证据为准，描述实现约束时以当前代码为准；历史文档不能推翻代码或运行反证。", relativePath);
        claims.add(new SelfFactClaim(
                id,
                claim,
                SelfFactSourceKind.DOCUMENT,
                new SelfFactEvidence(SelfFactSourceKind.DOCUMENT, relativePath, line <= 0 ? null : line + "-" + line, fileHash, null),
                "manual",
                0.8
        ));
        return claims;
    }

    private static boolean containsAny(String content, String... words) {
        for (String word : words) {
            if (content.contains(word)) {
                return true;
            }
        }
        return false;
    }

    private static int firstLineContaining(String content, String word) {
        String[] lines = content.split("\\R", -1);
        for (int i = 0; i < lines.length; i++) {
            if (lines[i].contains(word)) {
                return i + 1;
            }
        }
        return -1;
    }

    private static String slug(String value) {
        return value.toLowerCase(Locale.ROOT).replaceAll("[^a-z0-9]+", "-").replaceAll("^-|-$", "");
    }
}
