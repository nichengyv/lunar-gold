package com.capsule.agentkey.service.codegraph;

import com.sun.source.tree.ClassTree;
import com.sun.source.tree.CompilationUnitTree;
import com.sun.source.tree.IdentifierTree;
import com.sun.source.tree.LineMap;
import com.sun.source.tree.MemberReferenceTree;
import com.sun.source.tree.MemberSelectTree;
import com.sun.source.tree.MethodTree;
import com.sun.source.tree.Tree;
import com.sun.source.tree.VariableTree;
import com.sun.source.util.JavacTask;
import com.sun.source.util.SourcePositions;
import com.sun.source.util.TreePath;
import com.sun.source.util.TreePathScanner;
import com.sun.source.util.Trees;

import javax.tools.JavaCompiler;
import javax.tools.JavaFileObject;
import javax.tools.SimpleJavaFileObject;
import javax.tools.StandardJavaFileManager;
import javax.tools.ToolProvider;
import java.io.IOException;
import java.io.Writer;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 单文件符号引用扫描：只做语法解析，不做 attribution。
 *
 * <p>与 {@link JavaMethodAnalyzer} 同一取舍：桌面端没有被测工程的 classpath，
 * 纯文本匹配会把注释、字符串和同名局部变量算进来；javac 语法树至少能区分
 * 「声明」与「出现」，并给出准确行号。这里只回答「某个名字在哪些行出现」，
 * 不判断具体绑定到哪个重载/字段。</p>
 */
final class JavaReferenceAnalyzer {

    /** 一处出现；declaration=true 表示声明位置（类/方法/字段/参数/局部变量） */
    record Occurrence(int line, boolean declaration, String detail) {
    }

    private JavaReferenceAnalyzer() {
    }

    /**
     * 在源码中查找某个标识符的声明与引用位置。
     *
     * @return 解析失败（或没有 javac）时返回空列表，由调用方回退到文本匹配
     */
    static List<Occurrence> find(String content, String symbol) {
        if (content == null || content.isBlank() || symbol == null || symbol.isBlank()) {
            return List.of();
        }
        JavaCompiler compiler = ToolProvider.getSystemJavaCompiler();
        if (compiler == null) {
            return List.of();
        }
        try (StandardJavaFileManager fileManager =
                     compiler.getStandardFileManager(null, null, StandardCharsets.UTF_8)) {
            JavacTask task = (JavacTask) compiler.getTask(
                    Writer.nullWriter(), fileManager, null,
                    List.of("-proc:none", "-classpath", ""), null,
                    List.of(new SourceUnit(content)));
            List<CompilationUnitTree> units = new ArrayList<>();
            for (CompilationUnitTree unit : task.parse()) {
                units.add(unit);
            }
            if (units.isEmpty()) {
                return List.of();
            }
            UnitScanner scanner = new UnitScanner(Trees.instance(task).getSourcePositions(), symbol);
            for (CompilationUnitTree unit : units) {
                scanner.scan(unit, null);
            }
            return scanner.result();
        } catch (IOException | RuntimeException e) {
            return List.of();
        }
    }

    /** 把源码文本包成 javac 编译单元，只需要 parse，不落盘 */
    private static final class SourceUnit extends SimpleJavaFileObject {

        private final String content;

        SourceUnit(String content) {
            super(URI.create("string:///Source.java"), Kind.SOURCE);
            this.content = content;
        }

        @Override
        public CharSequence getCharContent(boolean ignoreEncodingErrors) {
            return content;
        }
    }

    private static final class UnitScanner extends TreePathScanner<Void, Void> {

        private final SourcePositions positions;
        private final String symbol;
        private final Map<String, Occurrence> found = new LinkedHashMap<>();
        private CompilationUnitTree unit;
        private LineMap lineMap;

        UnitScanner(SourcePositions positions, String symbol) {
            this.positions = positions;
            this.symbol = symbol;
        }

        List<Occurrence> result() {
            return List.copyOf(found.values());
        }

        @Override
        public Void visitCompilationUnit(CompilationUnitTree node, Void unused) {
            unit = node;
            lineMap = node.getLineMap();
            return super.visitCompilationUnit(node, unused);
        }

        @Override
        public Void visitClass(ClassTree node, Void unused) {
            if (symbol.contentEquals(node.getSimpleName())) {
                add(node, true, classDetail(node.getKind()));
            }
            return super.visitClass(node, unused);
        }

        @Override
        public Void visitMethod(MethodTree node, Void unused) {
            if (symbol.contentEquals(node.getName())) {
                add(node, true, node.getReturnType() == null ? "构造器声明" : "方法声明");
            }
            return super.visitMethod(node, unused);
        }

        @Override
        public Void visitVariable(VariableTree node, Void unused) {
            if (symbol.contentEquals(node.getName())) {
                add(node, true, variableDetail());
            }
            return super.visitVariable(node, unused);
        }

        @Override
        public Void visitIdentifier(IdentifierTree node, Void unused) {
            if (symbol.contentEquals(node.getName())) {
                add(node, false, "引用");
            }
            return super.visitIdentifier(node, unused);
        }

        @Override
        public Void visitMemberSelect(MemberSelectTree node, Void unused) {
            if (symbol.contentEquals(node.getIdentifier())) {
                add(node, false, "引用");
            }
            return super.visitMemberSelect(node, unused);
        }

        @Override
        public Void visitMemberReference(MemberReferenceTree node, Void unused) {
            if (symbol.contentEquals(node.getName())) {
                add(node, false, "方法引用");
            }
            return super.visitMemberReference(node, unused);
        }

        private String variableDetail() {
            TreePath parent = getCurrentPath() == null ? null : getCurrentPath().getParentPath();
            Tree leaf = parent == null ? null : parent.getLeaf();
            if (leaf instanceof ClassTree) {
                return "字段声明";
            }
            if (leaf instanceof MethodTree method && method.getReturnType() == null) {
                return "参数声明";
            }
            if (leaf instanceof MethodTree) {
                return "参数/局部变量声明";
            }
            return "变量声明";
        }

        private void add(Tree node, boolean declaration, String detail) {
            if (lineMap == null) {
                return;
            }
            long position = positions.getStartPosition(unit, node);
            if (position < 0) {
                return;
            }
            int line = (int) lineMap.getLineNumber(position);
            String key = line + ":" + declaration;
            found.putIfAbsent(key, new Occurrence(line, declaration, detail));
        }
    }

    private static String classDetail(Tree.Kind kind) {
        return switch (kind) {
            case INTERFACE -> "接口声明";
            case ENUM -> "枚举声明";
            case RECORD -> "记录声明";
            case ANNOTATION_TYPE -> "注解声明";
            default -> "类声明";
        };
    }
}
