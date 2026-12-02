package com.capsule.agentkey.service.codegraph;

import java.util.ArrayList;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 从 Java 源码中提取依赖图所需的事实：包声明、import 与顶层类型声明。
 *
 * <p>沿用 {@code LightweightCodeIndexer} 的思路：零额外依赖、正则近似，
 * 只求「够用且确定」。已知取舍：</p>
 * <ul>
 *   <li>只认从第 0 列开始的类型声明，因此嵌套类不会被误当成顶层类型；</li>
 *   <li>跨行注解或声明前的块注释可能让某个类型声明漏抽，代价是少一条边，不产出错误边；</li>
 *   <li>泛型参数会被剥掉，父类型按原始类型名解析。</li>
 * </ul>
 */
final class JavaSourceAnalyzer {

    private static final Pattern PACKAGE =
            Pattern.compile("^\\s*package\\s+([\\w.]+)\\s*;", Pattern.MULTILINE);

    private static final Pattern IMPORT = Pattern.compile(
            "^\\s*import\\s+(static\\s+)?([\\w.$]+?)(\\.\\*)?\\s*;", Pattern.MULTILINE);

    private static final Pattern TYPE_DECL = Pattern.compile(
            "^(?:(?:@[\\w.]+(?:\\([^\\n]*\\))?)[ \\t]*\\r?\\n[ \\t]*)*"
                    + "(?:(?:public|protected|private|static|final|abstract|sealed|non-sealed|strictfp)\\s+)*"
                    + "(class|interface|enum|record|@interface)\\s+(\\w+)([^{;]*)\\{",
            Pattern.MULTILINE);

    private static final Pattern EXTENDS_CLAUSE =
            Pattern.compile("\\bextends\\s+([^\\n{]+?)(?=\\bimplements\\b|$)");

    private static final Pattern IMPLEMENTS_CLAUSE =
            Pattern.compile("\\bimplements\\s+([^\\n{]+)$");

    private JavaSourceAnalyzer() {
    }

    /** 单文件的抽取结果；{@code packageName} 为默认包时是空串 */
    record FileFacts(String packageName, List<ImportSpec> imports, List<TypeDecl> types) {

        static FileFacts empty() {
            return new FileFacts("", List.of(), List.of());
        }
    }

    /** import 声明；static + wildcard 组合也存在（静态成员通配） */
    record ImportSpec(String target, boolean wildcard, boolean isStatic) {
    }

    /** 顶层类型声明；kind 取 class / interface / enum / record / annotation */
    record TypeDecl(String name, String kind, List<String> extendsTypes, List<String> implementsTypes) {
    }

    static FileFacts analyze(String content) {
        if (content == null || content.isBlank()) {
            return FileFacts.empty();
        }
        String packageName = "";
        Matcher pkg = PACKAGE.matcher(content);
        if (pkg.find()) {
            packageName = pkg.group(1);
        }

        List<ImportSpec> imports = new ArrayList<>();
        Matcher importMatcher = IMPORT.matcher(content);
        while (importMatcher.find()) {
            imports.add(new ImportSpec(
                    importMatcher.group(2),
                    importMatcher.group(3) != null,
                    importMatcher.group(1) != null));
        }

        List<TypeDecl> types = new ArrayList<>();
        Matcher typeMatcher = TYPE_DECL.matcher(content);
        while (typeMatcher.find()) {
            String header = typeMatcher.group(3) == null ? "" : typeMatcher.group(3);
            types.add(new TypeDecl(
                    typeMatcher.group(2),
                    normalizeKind(typeMatcher.group(1)),
                    clauseTypes(EXTENDS_CLAUSE, header),
                    clauseTypes(IMPLEMENTS_CLAUSE, header)));
        }
        return new FileFacts(packageName, List.copyOf(imports), List.copyOf(types));
    }

    private static String normalizeKind(String keyword) {
        return "@interface".equals(keyword) ? "annotation" : keyword;
    }

    private static List<String> clauseTypes(Pattern clause, String header) {
        Matcher matcher = clause.matcher(header);
        if (!matcher.find()) {
            return List.of();
        }
        return splitTopLevel(matcher.group(1));
    }

    /** 按顶层的逗号切分父类型列表，泛型参数里的逗号不参与切分 */
    private static List<String> splitTopLevel(String clause) {
        List<String> names = new ArrayList<>();
        StringBuilder current = new StringBuilder();
        int depth = 0;
        for (int i = 0; i < clause.length(); i++) {
            char c = clause.charAt(i);
            if (c == '<') {
                depth++;
            } else if (c == '>') {
                depth = Math.max(0, depth - 1);
            } else if (c == ',' && depth == 0) {
                addTypeName(names, current.toString());
                current.setLength(0);
                continue;
            }
            current.append(c);
        }
        addTypeName(names, current.toString());
        return List.copyOf(names);
    }

    private static void addTypeName(List<String> names, String part) {
        String name = rawTypeName(part);
        if (!name.isEmpty()) {
            names.add(name);
        }
    }

    /** 去掉泛型参数与空白，保留点号限定的最外层类型名 */
    private static String rawTypeName(String part) {
        String trimmed = part.trim();
        StringBuilder sb = new StringBuilder();
        int depth = 0;
        for (int i = 0; i < trimmed.length(); i++) {
            char c = trimmed.charAt(i);
            if (c == '<') {
                depth++;
                continue;
            }
            if (c == '>') {
                depth = Math.max(0, depth - 1);
                continue;
            }
            if (depth > 0) {
                continue;
            }
            if (Character.isWhitespace(c)) {
                break;
            }
            sb.append(c);
        }
        return sb.toString();
    }
}
