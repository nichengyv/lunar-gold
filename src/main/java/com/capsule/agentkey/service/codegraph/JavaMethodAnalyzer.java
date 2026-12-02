package com.capsule.agentkey.service.codegraph;

import com.sun.source.tree.ClassTree;
import com.sun.source.tree.CompilationUnitTree;
import com.sun.source.tree.ExpressionTree;
import com.sun.source.tree.IdentifierTree;
import com.sun.source.tree.ImportTree;
import com.sun.source.tree.LambdaExpressionTree;
import com.sun.source.tree.MemberReferenceTree;
import com.sun.source.tree.MemberSelectTree;
import com.sun.source.tree.MethodInvocationTree;
import com.sun.source.tree.MethodTree;
import com.sun.source.tree.NewClassTree;
import com.sun.source.tree.ParenthesizedTree;
import com.sun.source.tree.Tree;
import com.sun.source.tree.TypeCastTree;
import com.sun.source.tree.VariableTree;
import com.sun.source.util.JavacTask;
import com.sun.source.util.SourcePositions;
import com.sun.source.util.TreePath;
import com.sun.source.util.TreePathScanner;
import com.sun.source.util.Trees;

import javax.lang.model.element.Modifier;
import javax.tools.Diagnostic;
import javax.tools.DiagnosticCollector;
import javax.tools.JavaCompiler;
import javax.tools.JavaFileObject;
import javax.tools.SimpleJavaFileObject;
import javax.tools.StandardJavaFileManager;
import javax.tools.ToolProvider;
import java.io.IOException;
import java.io.Writer;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.Deque;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;

/**
 * 方法级调用图的第一段：把单个 Java 源文件解析成「类型 / 方法 / 调用点」事实。
 *
 * <p>用 JDK 自带的 {@code com.sun.source}（{@link JavacTask#parse()}）只做语法解析、
 * 不做 attribution：桌面端没有被测工程的完整 classpath，强行解析符号会产生大量假边。
 * 因此这里只记录调用点「能看见的东西」——接收者表达式、方法名、实参个数、行号，
 * 接收者能否落到工程内类型由 {@link MethodCallGraphAssembler} 按 {@code §4.3} 的顺序解析。</p>
 *
 * <p>已知取舍（宁可少一条边，不猜）：</p>
 * <ul>
 *   <li>作用域表只覆盖方法参数、局部变量（含 {@code var}）、外层类型的字段，忽略块级作用域与遮蔽；</li>
 *   <li>匿名类、方法内的局部类不建立类型与方法节点，其方法体也不扫描；</li>
 *   <li>静态初始化块与字段初始化表达式没有方法载体，其中的调用点被丢弃；</li>
 *   <li>泛型参数、注解从类型名里剥掉，数组与变长参数保留为 {@code []} / {@code ...}。</li>
 * </ul>
 */
final class JavaMethodAnalyzer {

    private static final String DEFAULT_FILE_NAME = "Source.java";

    private JavaMethodAnalyzer() {
    }

    /** 单文件的抽取结果；{@code packageName} 为默认包时是空串 */
    record FileFacts(String packageName, List<ImportSpec> imports, List<TypeFacts> types, int parseErrors) {

        static FileFacts empty() {
            return new FileFacts("", List.of(), List.of(), 0);
        }

        /** 拉平所有类型（含嵌套类型） */
        List<TypeFacts> allTypes() {
            return types;
        }
    }

    /** import 声明；{@code target} 已去掉通配的 {@code .*} 后缀 */
    record ImportSpec(String target, boolean wildcard, boolean isStatic) {
    }

    /**
     * 类型声明。
     *
     * @param fqn          点号限定的全名，嵌套类型形如 {@code com.x.Outer.Inner}
     * @param enclosingFqn 外层类型全名，顶层类型为 null
     * @param kind         class / interface / enum / record / annotation
     * @param supertypes   父类与接口的原始写法（泛型已剥掉，顺序去重）
     */
    record TypeFacts(String name, String fqn, String enclosingFqn, String kind,
                     List<String> supertypes, List<FieldFacts> fields, List<MethodFacts> methods) {
    }

    record FieldFacts(String name, String type) {
    }

    /**
     * 方法声明。
     *
     * @param signature 面向展示的签名，形如 {@code Product find(String id)}
     * @param paramTypes 已去泛型与注解的形参类型，构造器记作 {@code <init>}
     * @param line       声明起始行（1 起）
     */
    record MethodFacts(String name, String signature, List<String> paramTypes, boolean varargs,
                       String returnType, int line, Set<String> modifiers,
                       List<CallSite> calls, boolean constructor) {
    }

    /** 接收者形态；决定调用目标按哪条规则解析 */
    enum ReceiverKind {
        /** 无接收者，如 {@code save(order)} */
        NONE,
        /** {@code this.foo()} */
        THIS,
        /** {@code super.foo()} */
        SUPER,
        /** 接收者是局部变量或参数，{@code hint} 是声明类型 */
        VARIABLE,
        /** 接收者是单个标识符，可能是字段也可能是类型名（静态调用） */
        SIMPLE,
        /** 接收者看起来是类型名，如 {@code OrderService.find()} / {@code java.util.List.of()} */
        TYPE,
        /** {@code this.field.foo()} */
        FIELD,
        /** 接收者是 {@code new Foo()}，{@code hint} 是类名 */
        NEW,
        /** 接收者是强制类型转换，{@code hint} 是转换后的类型 */
        CAST,
        /** 接收者类型无法静态确定（链式调用、数组、字面量等） */
        UNKNOWN
    }

    enum CallKind {
        METHOD, CONSTRUCTOR, REFERENCE
    }

    /**
     * 调用点。
     *
     * @param receiverText 接收者原始写法，无接收者时为 null
     * @param hint         供解析使用的类型/名称线索，含义随 {@code receiverKind} 变化
     * @param argCount     实参个数；方法引用无法确定个数，记 -1
     */
    record CallSite(String receiverText, ReceiverKind receiverKind, String hint, String name,
                    int argCount, int line, CallKind callKind) {
    }

    static FileFacts analyze(String content) {
        if (content == null || content.isBlank()) {
            return FileFacts.empty();
        }
        JavaCompiler compiler = ToolProvider.getSystemJavaCompiler();
        if (compiler == null) {
            return FileFacts.empty();
        }
        DiagnosticCollector<JavaFileObject> diagnostics = new DiagnosticCollector<>();
        try (StandardJavaFileManager fileManager =
                     compiler.getStandardFileManager(diagnostics, null, StandardCharsets.UTF_8)) {
            JavacTask task = (JavacTask) compiler.getTask(
                    Writer.nullWriter(), fileManager, diagnostics,
                    // 只 parse 不需要宿主应用 classpath；置空可避免每个文件都递归扫描全部依赖目录。
                    List.of("-proc:none", "-classpath", ""), null,
                    List.of(new SourceUnit(DEFAULT_FILE_NAME, content)));
            List<CompilationUnitTree> units = new ArrayList<>();
            for (CompilationUnitTree unit : task.parse()) {
                units.add(unit);
            }
            if (units.isEmpty()) {
                return FileFacts.empty();
            }
            UnitScanner scanner = new UnitScanner(Trees.instance(task).getSourcePositions());
            for (CompilationUnitTree unit : units) {
                scanner.scan(unit, null);
            }
            int errors = 0;
            for (Diagnostic<? extends JavaFileObject> diagnostic : diagnostics.getDiagnostics()) {
                if (diagnostic.getKind() == Diagnostic.Kind.ERROR) {
                    errors++;
                }
            }
            return scanner.toFacts(errors);
        } catch (IOException | RuntimeException e) {
            // 坏文件不该让整张图失败：返回空事实，由调用方计入 parseErrors
            return FileFacts.empty();
        }
    }

    /**
     * 去掉泛型参数与注解，压缩空白；数组后缀与 {@code ...} 保留，用于区分重载。
     * 形如 {@code Map.@NonNull Entry<String, List<Order>>} → {@code Map.Entry}。
     */
    static String rawTypeName(String text) {
        if (text == null || text.isBlank()) {
            return "";
        }
        StringBuilder out = new StringBuilder();
        int depth = 0;
        for (int i = 0; i < text.length(); i++) {
            char c = text.charAt(i);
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
            if (c == '@') {
                i = skipAnnotation(text, i);
                continue;
            }
            out.append(c);
        }
        return collapseSpaces(out.toString());
    }

    private static String collapseSpaces(String text) {
        StringBuilder out = new StringBuilder(text.length());
        boolean pendingSpace = false;
        for (int i = 0; i < text.length(); i++) {
            char c = text.charAt(i);
            if (Character.isWhitespace(c)) {
                pendingSpace = out.length() > 0;
                continue;
            }
            if (pendingSpace) {
                out.append(' ');
                pendingSpace = false;
            }
            out.append(c);
        }
        return out.toString().trim();
    }

    private static int skipAnnotation(String text, int start) {
        int i = start + 1;
        while (i < text.length() && (Character.isJavaIdentifierPart(text.charAt(i)) || text.charAt(i) == '.')) {
            i++;
        }
        if (i < text.length() && text.charAt(i) == '(') {
            int depth = 0;
            while (i < text.length()) {
                char c = text.charAt(i);
                if (c == '(') {
                    depth++;
                } else if (c == ')') {
                    depth--;
                    if (depth == 0) {
                        i++;
                        break;
                    }
                }
                i++;
            }
        }
        return i - 1;
    }

    /** 把源码文本包成 javac 的编译单元，只需要 parse，不落盘 */
    private static final class SourceUnit extends SimpleJavaFileObject {

        private final String content;

        SourceUnit(String fileName, String content) {
            super(URI.create("string:///" + sanitize(fileName)), Kind.SOURCE);
            this.content = content;
        }

        @Override
        public CharSequence getCharContent(boolean ignoreEncodingErrors) {
            return content;
        }

        /** URI 里不能出现空格等字符，统一替换掉；文件名只影响诊断信息 */
        private static String sanitize(String fileName) {
            StringBuilder out = new StringBuilder(fileName.length());
            for (int i = 0; i < fileName.length(); i++) {
                char c = fileName.charAt(i);
                out.append(Character.isLetterOrDigit(c) || c == '/' || c == '.' || c == '_' || c == '-'
                        ? c : '_');
            }
            return out.toString();
        }
    }

    private static final class UnitScanner extends TreePathScanner<Void, Void> {

        private final SourcePositions positions;
        private final Deque<TypeContext> typeStack = new ArrayDeque<>();
        private final Deque<MethodContext> methodStack = new ArrayDeque<>();
        private final Deque<Map<String, String>> localScopes = new ArrayDeque<>();
        private final List<TypeFacts> types = new ArrayList<>();
        private final List<ImportSpec> imports = new ArrayList<>();
        private CompilationUnitTree unit;
        private String packageName = "";

        UnitScanner(SourcePositions positions) {
            this.positions = positions;
        }

        @Override
        public Void visitCompilationUnit(CompilationUnitTree node, Void unused) {
            unit = node;
            Tree packageTree = node.getPackageName();
            packageName = packageTree == null ? "" : packageTree.toString().trim();
            for (ImportTree importTree : node.getImports()) {
                String text = importTree.getQualifiedIdentifier().toString().trim();
                boolean wildcard = text.endsWith(".*");
                imports.add(new ImportSpec(
                        wildcard ? text.substring(0, text.length() - 2) : text,
                        wildcard,
                        importTree.isStatic()));
            }
            return super.visitCompilationUnit(node, unused);
        }

        @Override
        public Void visitClass(ClassTree node, Void unused) {
            if (isLocalOrAnonymous()) {
                // 匿名类与局部类的 fqn 不稳定，不建节点，也不扫描其方法体
                return null;
            }
            String name = node.getSimpleName().toString();
            if (name.isEmpty()) {
                return null;
            }
            TypeContext parent = typeStack.peek();
            String fqn = parent == null
                    ? (packageName.isEmpty() ? name : packageName + "." + name)
                    : parent.fqn + "." + name;
            TypeContext context = new TypeContext(name, fqn, parent == null ? null : parent.fqn, kind(node));
            for (Tree supertype : supertypes(node)) {
                context.supertypes.add(supertype.toString());
            }
            typeStack.push(context);
            super.visitClass(node, unused);
            typeStack.pop();
            types.add(context.toFacts());
            return null;
        }

        @Override
        public Void visitMethod(MethodTree node, Void unused) {
            TypeContext type = typeStack.peek();
            if (type == null) {
                return null;
            }
            boolean constructor = node.getReturnType() == null;
            String name = constructor ? "<init>" : node.getName().toString();
            List<String> paramTypes = new ArrayList<>();
            List<String> paramTexts = new ArrayList<>();
            boolean varargs = false;
            for (VariableTree parameter : node.getParameters()) {
                String declared = parameter.getType() == null ? "" : parameter.getType().toString();
                String text = parameter.toString().trim();
                if (text.contains("...")) {
                    varargs = true;
                }
                paramTypes.add(rawTypeName(declared));
                paramTexts.add(text.isEmpty() ? rawTypeName(declared) : text);
            }
            String returnType = node.getReturnType() == null ? "" : rawTypeName(node.getReturnType().toString());
            String signature = constructor
                    ? type.name + "(" + String.join(", ", paramTexts) + ")"
                    : (returnType.isEmpty() ? name : returnType + " " + name)
                            + "(" + String.join(", ", paramTexts) + ")";
            MethodContext context = new MethodContext(name, signature, paramTypes, varargs,
                    returnType, line(node), modifiers(node), constructor);
            methodStack.push(context);
            localScopes.push(new LinkedHashMap<>());
            if (node.getBody() != null) {
                super.visitMethod(node, unused);
            }
            localScopes.pop();
            methodStack.pop();
            type.methods.add(context);
            return null;
        }

        @Override
        public Void visitVariable(VariableTree node, Void unused) {
            if (!methodStack.isEmpty()) {
                String name = node.getName().toString();
                String declared = declaredType(node);
                if (!name.isEmpty() && !declared.isBlank()) {
                    localScopes.peek().put(name, declared);
                }
            } else if (!typeStack.isEmpty() && parentLeaf() instanceof ClassTree) {
                String declared = declaredType(node);
                if (!declared.isBlank()) {
                    typeStack.peek().fields.add(new FieldFacts(node.getName().toString(), declared));
                }
            }
            return super.visitVariable(node, unused);
        }

        @Override
        public Void visitMethodInvocation(MethodInvocationTree node, Void unused) {
            MethodContext method = methodStack.peek();
            if (method != null) {
                method.calls.add(invocationCall(node));
            }
            return super.visitMethodInvocation(node, unused);
        }

        @Override
        public Void visitNewClass(NewClassTree node, Void unused) {
            MethodContext method = methodStack.peek();
            if (method != null) {
                String typeName = node.getIdentifier().toString();
                method.calls.add(new CallSite(typeName, ReceiverKind.NEW, typeName, "<init>",
                        node.getArguments().size(), line(node), CallKind.CONSTRUCTOR));
            }
            // 只扫描实参：匿名类体里的方法没有稳定的方法 id
            for (ExpressionTree argument : node.getArguments()) {
                scan(argument, unused);
            }
            ExpressionTree enclosing = node.getEnclosingExpression();
            if (enclosing != null) {
                scan(enclosing, unused);
            }
            return null;
        }

        @Override
        public Void visitMemberReference(MemberReferenceTree node, Void unused) {
            MethodContext method = methodStack.peek();
            if (method != null) {
                boolean constructor = node.getMode() == MemberReferenceTree.ReferenceMode.NEW;
                Receiver receiver = classify(node.getQualifierExpression());
                method.calls.add(new CallSite(receiver.text, receiver.kind, receiver.hint,
                        constructor ? "<init>" : node.getName().toString(), -1, line(node),
                        constructor ? CallKind.CONSTRUCTOR : CallKind.REFERENCE));
            }
            return super.visitMemberReference(node, unused);
        }

        FileFacts toFacts(int parseErrors) {
            List<TypeFacts> sorted = new ArrayList<>(types);
            sorted.sort(Comparator.comparing(TypeFacts::fqn));
            return new FileFacts(packageName, List.copyOf(imports), List.copyOf(sorted), parseErrors);
        }

        // ==================== 调用点与接收者 ====================

        private CallSite invocationCall(MethodInvocationTree node) {
            ExpressionTree select = node.getMethodSelect();
            int argCount = node.getArguments().size();
            // 用方法名所在行：链式调用的起始位置在整条表达式开头，对定位没意义
            int line = nameLine(select, node);
            if (select instanceof IdentifierTree identifier) {
                String name = identifier.getName().toString();
                if ("this".equals(name) || "super".equals(name)) {
                    // 显式构造器调用 this(...) / super(...)
                    return new CallSite(null, "this".equals(name) ? ReceiverKind.THIS : ReceiverKind.SUPER,
                            null, "<init>", argCount, line, CallKind.CONSTRUCTOR);
                }
                return new CallSite(null, ReceiverKind.NONE, null, name, argCount, line, CallKind.METHOD);
            }
            if (select instanceof MemberSelectTree memberSelect) {
                Receiver receiver = classify(memberSelect.getExpression());
                return new CallSite(receiver.text, receiver.kind, receiver.hint,
                        memberSelect.getIdentifier().toString(), argCount, line, CallKind.METHOD);
            }
            return new CallSite(null, ReceiverKind.UNKNOWN, null, "", argCount, line, CallKind.METHOD);
        }

        private Receiver classify(ExpressionTree expression) {
            if (expression == null) {
                return Receiver.UNKNOWN;
            }
            if (expression instanceof ParenthesizedTree parenthesized) {
                // 解析树里括号是独立节点，去掉再判断形态
                return classify(parenthesized.getExpression());
            }
            if (expression instanceof IdentifierTree identifier) {
                String name = identifier.getName().toString();
                if ("this".equals(name)) {
                    return new Receiver(ReceiverKind.THIS, null, "this");
                }
                if ("super".equals(name)) {
                    return new Receiver(ReceiverKind.SUPER, null, "super");
                }
                String localType = localScopes.isEmpty() ? null : localScopes.peek().get(name);
                if (localType != null) {
                    return new Receiver(ReceiverKind.VARIABLE, localType, name);
                }
                return new Receiver(ReceiverKind.SIMPLE, name, name);
            }
            if (expression instanceof NewClassTree newClass) {
                String typeName = newClass.getIdentifier().toString();
                return new Receiver(ReceiverKind.NEW, typeName, typeName);
            }
            if (expression instanceof TypeCastTree cast) {
                String typeName = cast.getType().toString();
                return new Receiver(ReceiverKind.CAST, typeName, typeName);
            }
            if (expression instanceof MemberSelectTree select) {
                String text = select.toString();
                if (select.getExpression() instanceof IdentifierTree root
                        && "this".equals(root.getName().toString())) {
                    return new Receiver(ReceiverKind.FIELD, select.getIdentifier().toString(), text);
                }
                if (looksLikeType(text)) {
                    return new Receiver(ReceiverKind.TYPE, text, text);
                }
                return new Receiver(ReceiverKind.UNKNOWN, null, text);
            }
            return new Receiver(ReceiverKind.UNKNOWN, null, expression.toString());
        }

        private static boolean looksLikeType(String text) {
            if (text == null || text.isEmpty()) {
                return false;
            }
            int dot = text.indexOf('.');
            String head = dot < 0 ? text : text.substring(0, dot);
            int lastDot = text.lastIndexOf('.');
            String tail = lastDot < 0 ? text : text.substring(lastDot + 1);
            // 首段大写覆盖 System.out / Collections.emptyList，
            // 末段大写覆盖 java.util.Arrays / com.demo.Foo 这类全限定写法
            return (!head.isEmpty() && Character.isUpperCase(head.charAt(0)))
                    || (!tail.isEmpty() && Character.isUpperCase(tail.charAt(0)));
        }

        private String declaredType(VariableTree node) {
            String declared = node.getType() == null ? "" : node.getType().toString().trim();
            if (!declared.isEmpty() && !"var".equals(declared)) {
                return declared;
            }
            ExpressionTree initializer = node.getInitializer();
            if (initializer instanceof NewClassTree newClass) {
                return newClass.getIdentifier().toString();
            }
            if (initializer instanceof TypeCastTree cast) {
                return cast.getType().toString();
            }
            return "";
        }

        // ==================== 通用小工具 ====================

        private boolean isLocalOrAnonymous() {
            Tree parent = parentLeaf();
            return parent instanceof MethodTree
                    || parent instanceof NewClassTree
                    || parent instanceof LambdaExpressionTree;
        }

        private Tree parentLeaf() {
            TreePath path = getCurrentPath();
            TreePath parent = path == null ? null : path.getParentPath();
            return parent == null ? null : parent.getLeaf();
        }

        private int line(Tree tree) {
            if (unit == null || unit.getLineMap() == null) {
                return 0;
            }
            long position = positions == null ? -1 : positions.getStartPosition(unit, tree);
            return position < 0 ? 0 : (int) unit.getLineMap().getLineNumber(position);
        }

        /** 取表达式结尾所在行，用于把 {@code a.b().c()} 的 {@code c} 定位到真正的那一行 */
        private int nameLine(Tree select, Tree fallback) {
            if (unit == null || unit.getLineMap() == null || positions == null) {
                return 0;
            }
            long end = positions.getEndPosition(unit, select);
            if (end <= 0) {
                return line(fallback);
            }
            return (int) unit.getLineMap().getLineNumber(end - 1);
        }

        private static List<Tree> supertypes(ClassTree node) {
            List<Tree> result = new ArrayList<>();
            if (node.getExtendsClause() != null) {
                result.add(node.getExtendsClause());
            }
            result.addAll(node.getImplementsClause());
            return result;
        }

        private static String kind(ClassTree node) {
            String kind = node.getKind().toString().toLowerCase(java.util.Locale.ROOT);
            return "annotation_type".equals(kind) ? "annotation" : kind;
        }

        private static Set<String> modifiers(MethodTree node) {
            Set<String> flags = new TreeSet<>();
            for (Modifier modifier : node.getModifiers().getFlags()) {
                flags.add(modifier.toString());
            }
            return Set.copyOf(flags);
        }

        private record Receiver(ReceiverKind kind, String hint, String text) {

            static final Receiver UNKNOWN = new Receiver(ReceiverKind.UNKNOWN, null, "");
        }

        private static final class TypeContext {

            private final String name;
            private final String fqn;
            private final String enclosingFqn;
            private final String kind;
            private final Set<String> supertypes = new LinkedHashSet<>();
            private final List<FieldFacts> fields = new ArrayList<>();
            private final List<MethodContext> methods = new ArrayList<>();

            TypeContext(String name, String fqn, String enclosingFqn, String kind) {
                this.name = name;
                this.fqn = fqn;
                this.enclosingFqn = enclosingFqn;
                this.kind = kind;
            }

            TypeFacts toFacts() {
                List<MethodFacts> methodFacts = new ArrayList<>(methods.size());
                for (MethodContext method : methods) {
                    methodFacts.add(method.toFacts());
                }
                return new TypeFacts(name, fqn, enclosingFqn, kind,
                        List.copyOf(supertypes), List.copyOf(fields), List.copyOf(methodFacts));
            }
        }

        private static final class MethodContext {

            private final String name;
            private final String signature;
            private final List<String> paramTypes;
            private final boolean varargs;
            private final String returnType;
            private final int line;
            private final Set<String> modifiers;
            private final boolean constructor;
            private final List<CallSite> calls = new ArrayList<>();

            MethodContext(String name, String signature, List<String> paramTypes, boolean varargs,
                          String returnType, int line, Set<String> modifiers, boolean constructor) {
                this.name = name;
                this.signature = signature;
                this.paramTypes = paramTypes;
                this.varargs = varargs;
                this.returnType = returnType;
                this.line = line;
                this.modifiers = modifiers;
                this.constructor = constructor;
            }

            MethodFacts toFacts() {
                return new MethodFacts(name, signature, List.copyOf(paramTypes), varargs,
                        returnType, line, modifiers, List.copyOf(calls), constructor);
            }
        }
    }
}
