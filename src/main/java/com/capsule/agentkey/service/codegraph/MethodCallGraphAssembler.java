package com.capsule.agentkey.service.codegraph;

import com.capsule.agentkey.service.codegraph.JavaMethodAnalyzer.CallKind;
import com.capsule.agentkey.service.codegraph.JavaMethodAnalyzer.CallSite;
import com.capsule.agentkey.service.codegraph.JavaMethodAnalyzer.FieldFacts;
import com.capsule.agentkey.service.codegraph.JavaMethodAnalyzer.FileFacts;
import com.capsule.agentkey.service.codegraph.JavaMethodAnalyzer.ImportSpec;
import com.capsule.agentkey.service.codegraph.JavaMethodAnalyzer.MethodFacts;
import com.capsule.agentkey.service.codegraph.JavaMethodAnalyzer.TypeFacts;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.Deque;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;

/**
 * 方法级调用图的第二段：把各文件的 {@link FileFacts} 解析成工程内的方法调用边。
 *
 * <p>目标解析顺序按设计文档 {@code docs/architecture/11-method-call-graph.md} §4.3：
 * 同类/外层类（含无接收者、{@code this}）→ 作用域内变量与字段 → 工程内类型（静态调用）→
 * 同包 → 显式 import → 单命中通配 import → 父类/接口（confidence 0.8）。</p>
 *
 * <p>重载只按实参个数做第一层过滤；同个数多候选且无法静态确定类型时**不建边**，
 * 计入 {@link UnresolvedCall}。指向工作区外的调用（JDK/三方依赖）不建节点，只计入
 * {@code externalCalls}。这两条是「宁可少一条边，不造假边」的落点。</p>
 */
final class MethodCallGraphAssembler {

    static final double CONFIDENCE_DIRECT = 1.0;
    static final double CONFIDENCE_SUPERTYPE = 0.8;
    static final double CONFIDENCE_DERIVED_TYPE = 0.9;
    static final double CONFIDENCE_REFERENCE = 0.6;

    private static final int MAX_ENCLOSING_DEPTH = 8;

    private MethodCallGraphAssembler() {
    }

    /** 方法节点；{@code id} 形如 {@code m:com.x.OrderService#save(Order)} */
    record MethodNode(String id, String owner, String name, String signature, String returnType,
                      String packageName, String file, int line, Set<String> modifiers, int externalCalls) {
    }

    /** 调用边；同一行重复调用合并为一条 */
    record CallEdge(String from, String to, int line, double confidence, int argCount) {
    }

    /** 无法解析到工程内唯一目标的调用点，用于在 UI/简报里解释「为什么少了一条边」 */
    record UnresolvedCall(String from, String receiver, String name, int line) {
    }

    record Stats(int types, int methods, int calls, int edges, int externalCalls,
                 int unresolvedCalls, int parseErrors) {
    }

    record MethodCallGraph(List<MethodNode> nodes, List<CallEdge> edges,
                           List<UnresolvedCall> unresolved, Stats stats) {

        static MethodCallGraph empty() {
            return new MethodCallGraph(List.of(), List.of(), List.of(), new Stats(0, 0, 0, 0, 0, 0, 0));
        }
    }

    /** 方法 id 的唯一定义处；{@code paramTypes} 已去泛型，构造器为 {@code <init>} */
    static String methodId(String ownerFqn, MethodFacts method) {
        return "m:" + ownerFqn + "#" + method.name() + "(" + String.join(",", method.paramTypes()) + ")";
    }

    static MethodCallGraph assemble(Map<String, FileFacts> files) {
        if (files == null || files.isEmpty()) {
            return MethodCallGraph.empty();
        }
        Resolver resolver = new Resolver(files);

        Map<String, Integer> externalByMethod = new HashMap<>();
        int parseErrors = 0;
        for (FileFacts facts : files.values()) {
            parseErrors += facts.parseErrors();
        }

        Map<String, CallEdge> uniqueEdges = new LinkedHashMap<>();
        List<UnresolvedCall> unresolved = new ArrayList<>();
        int calls = 0;
        int external = 0;
        for (TypeEntry entry : resolver.types.values()) {
            SourceScope scope = resolver.scope(entry.path());
            for (MethodFacts method : entry.type().methods()) {
                String fromId = methodId(entry.type().fqn(), method);
                for (CallSite call : method.calls()) {
                    calls++;
                    Outcome outcome = resolver.resolve(entry, scope, call);
                    switch (outcome.kind()) {
                        case FOUND -> uniqueEdges.putIfAbsent(
                                fromId + "|" + outcome.methodId() + "|" + call.line(),
                                new CallEdge(fromId, outcome.methodId(), call.line(),
                                        outcome.confidence(), call.argCount()));
                        case EXTERNAL -> {
                            external++;
                            externalByMethod.merge(fromId, 1, Integer::sum);
                        }
                        case UNRESOLVED, AMBIGUOUS -> unresolved.add(new UnresolvedCall(
                                fromId, call.receiverText() == null ? "" : call.receiverText(),
                                call.name(), call.line()));
                        case IMPLICIT -> {
                            // 没有显式构造器声明的默认构造：没有目标节点，不计入未解析
                        }
                    }
                }
            }
        }

        List<CallEdge> edges = new ArrayList<>(uniqueEdges.values());
        edges.sort(Comparator.comparing(CallEdge::from)
                .thenComparingInt(CallEdge::line)
                .thenComparing(CallEdge::to));
        unresolved.sort(Comparator.comparing(UnresolvedCall::from)
                .thenComparingInt(UnresolvedCall::line)
                .thenComparing(UnresolvedCall::name));

        Map<String, MethodNode> nodes = new TreeMap<>();
        for (TypeEntry entry : resolver.types.values()) {
            for (MethodFacts method : entry.type().methods()) {
                String id = methodId(entry.type().fqn(), method);
                nodes.putIfAbsent(id, new MethodNode(id, entry.type().fqn(), method.name(), method.signature(),
                        method.returnType(), entry.file().packageName(), entry.path(), method.line(),
                        method.modifiers(), externalByMethod.getOrDefault(id, 0)));
            }
        }
        Stats stats = new Stats(resolver.types.size(), nodes.size(), calls, edges.size(),
                external, unresolved.size(), parseErrors);
        return new MethodCallGraph(List.copyOf(nodes.values()), List.copyOf(edges),
                List.copyOf(unresolved), stats);
    }

    // ==================== 内部结构 ====================

    private record TypeEntry(String path, FileFacts file, TypeFacts type) {
    }

    private record StaticImport(String targetType, String member) {
    }

    private record ResolvedType(String fqn, double confidence) {
    }

    private enum OutcomeKind { FOUND, AMBIGUOUS, EXTERNAL, UNRESOLVED, IMPLICIT }

    private record Outcome(OutcomeKind kind, String methodId, double confidence) {

        static final Outcome AMBIGUOUS = new Outcome(OutcomeKind.AMBIGUOUS, null, 0);
        static final Outcome EXTERNAL = new Outcome(OutcomeKind.EXTERNAL, null, 0);
        static final Outcome UNRESOLVED = new Outcome(OutcomeKind.UNRESOLVED, null, 0);
        static final Outcome IMPLICIT = new Outcome(OutcomeKind.IMPLICIT, null, 0);

        static Outcome found(String methodId, double confidence) {
            return new Outcome(OutcomeKind.FOUND, methodId, confidence);
        }
    }

    /** 文件级解析上下文：包名 + 三类 import */
    private record SourceScope(String packageName, Map<String, String> explicitImports,
                               List<String> wildcardImports, List<StaticImport> staticImports) {

        static SourceScope of(FileFacts file) {
            Map<String, String> explicit = new LinkedHashMap<>();
            List<String> wildcard = new ArrayList<>();
            List<StaticImport> statics = new ArrayList<>();
            for (ImportSpec spec : file.imports()) {
                if (spec.isStatic()) {
                    if (spec.wildcard()) {
                        statics.add(new StaticImport(spec.target(), null));
                        continue;
                    }
                    int dot = spec.target().lastIndexOf('.');
                    if (dot > 0) {
                        statics.add(new StaticImport(spec.target().substring(0, dot),
                                spec.target().substring(dot + 1)));
                    }
                } else if (spec.wildcard()) {
                    wildcard.add(spec.target());
                } else {
                    int dot = spec.target().lastIndexOf('.');
                    explicit.put(dot < 0 ? spec.target() : spec.target().substring(dot + 1), spec.target());
                }
            }
            return new SourceScope(file.packageName(), Map.copyOf(explicit),
                    List.copyOf(wildcard), List.copyOf(statics));
        }
    }

    /** 父类型闭包；{@code external} 表示链上有工作区外/无法解析的父类型 */
    private record Supers(List<String> fqns, boolean external) {
    }

    private static final class Resolver {

        private final Map<String, FileFacts> files;
        private final Map<String, TypeEntry> types = new TreeMap<>();
        private final Map<String, SourceScope> scopes = new HashMap<>();
        private final Map<String, Supers> supersCache = new HashMap<>();

        Resolver(Map<String, FileFacts> files) {
            this.files = Map.copyOf(files);
            for (Map.Entry<String, FileFacts> entry : new TreeMap<>(files).entrySet()) {
                for (TypeFacts type : entry.getValue().allTypes()) {
                    types.putIfAbsent(type.fqn(), new TypeEntry(entry.getKey(), entry.getValue(), type));
                }
            }
        }

        SourceScope scope(String path) {
            return scopes.computeIfAbsent(path, p -> SourceScope.of(files.get(p)));
        }

        // ==================== 调用点分发 ====================

        Outcome resolve(TypeEntry owner, SourceScope scope, CallSite call) {
            switch (call.receiverKind()) {
                case NONE:
                    return resolveUnqualified(owner, scope, call);
                case THIS:
                    return applyConfidence(
                            findMethod(ownTypes(owner.type().fqn()), call.name(), call.argCount()),
                            call, CONFIDENCE_DIRECT);
                case SUPER:
                    return resolveInSupertypes(supersOf(ownTypes(owner.type().fqn())), call);
                case VARIABLE, NEW, CAST:
                    return resolveByType(call.hint(), scope, call);
                case FIELD: {
                    String fieldType = findFieldType(ownTypes(owner.type().fqn()), call.hint());
                    return fieldType == null ? Outcome.UNRESOLVED : resolveByType(fieldType, scope, call);
                }
                case SIMPLE:
                    return resolveSimple(owner, scope, call);
                case TYPE: {
                    ResolvedType type = resolveTypeName(call.hint(), scope);
                    if (type == null) {
                        return Outcome.EXTERNAL;
                    }
                    return applyConfidence(
                            findMethod(List.of(type.fqn()), call.name(), call.argCount()),
                            call, type.confidence());
                }
                default:
                    return Outcome.UNRESOLVED;
            }
        }

        private Outcome resolveUnqualified(TypeEntry owner, SourceScope scope, CallSite call) {
            Outcome own = findMethod(ownTypes(owner.type().fqn()), call.name(), call.argCount());
            if (own.kind() == OutcomeKind.FOUND
                    || own.kind() == OutcomeKind.AMBIGUOUS
                    || own.kind() == OutcomeKind.IMPLICIT) {
                return applyConfidence(own, call, CONFIDENCE_DIRECT);
            }
            Outcome staticImport = resolveStaticImport(scope, call);
            return staticImport == null ? own : staticImport;
        }

        private Outcome resolveSimple(TypeEntry owner, SourceScope scope, CallSite call) {
            List<String> roots = ownTypes(owner.type().fqn());
            String fieldType = findFieldType(roots, call.hint());
            if (fieldType != null) {
                return resolveByType(fieldType, scope, call);
            }
            ResolvedType type = resolveTypeName(call.hint(), scope);
            if (type != null) {
                return applyConfidence(
                        findMethod(List.of(type.fqn()), call.name(), call.argCount()),
                        call, type.confidence());
            }
            return looksLikeTypeName(call.hint()) || scope.explicitImports().containsKey(call.hint())
                    ? Outcome.EXTERNAL : Outcome.UNRESOLVED;
        }

        private Outcome resolveByType(String typeText, SourceScope scope, CallSite call) {
            ResolvedType type = resolveTypeName(typeText, scope);
            if (type == null) {
                // 局部变量/字段的类型不在工作区里，说明是 JDK 或三方类型
                return Outcome.EXTERNAL;
            }
            return applyConfidence(
                    findMethod(List.of(type.fqn()), call.name(), call.argCount()), call, type.confidence());
        }

        private Outcome resolveInSupertypes(Supers supers, CallSite call) {
            boolean constructor = "<init>".equals(call.name());
            for (String fqn : supers.fqns()) {
                TypeEntry entry = types.get(fqn);
                if (entry == null) {
                    continue;
                }
                Outcome outcome = unique(matchingMethods(entry, call.name(), call.argCount()), CONFIDENCE_SUPERTYPE);
                if (outcome != null) {
                    return applyConfidence(outcome, call, CONFIDENCE_SUPERTYPE);
                }
                if (constructor && implicitConstructor(entry)) {
                    return Outcome.IMPLICIT;
                }
            }
            return supers.external() ? Outcome.EXTERNAL : Outcome.UNRESOLVED;
        }

        private Outcome resolveStaticImport(SourceScope scope, CallSite call) {
            Outcome result = null;
            for (StaticImport staticImport : scope.staticImports()) {
                if (staticImport.member() != null && !staticImport.member().equals(call.name())) {
                    continue;
                }
                ResolvedType type = resolveTypeName(staticImport.targetType(), scope);
                if (type == null) {
                    continue;
                }
                Outcome outcome = findMethod(List.of(type.fqn()), call.name(), call.argCount());
                if (outcome.kind() != OutcomeKind.FOUND) {
                    continue;
                }
                if (result != null) {
                    return Outcome.AMBIGUOUS;
                }
                result = applyConfidence(outcome, call, type.confidence());
            }
            return result;
        }

        private static Outcome applyConfidence(Outcome outcome, CallSite call, double cap) {
            if (outcome.kind() != OutcomeKind.FOUND) {
                return outcome;
            }
            double confidence = Math.min(outcome.confidence(), cap);
            if (call.callKind() == CallKind.REFERENCE) {
                confidence = Math.min(confidence, CONFIDENCE_REFERENCE);
            }
            return Outcome.found(outcome.methodId(), confidence);
        }

        // ==================== 方法查找 ====================

        private Outcome findMethod(List<String> roots, String name, int argCount) {
            boolean constructor = "<init>".equals(name);
            Set<String> visited = new HashSet<>();
            for (String fqn : roots) {
                if (!visited.add(fqn)) {
                    continue;
                }
                TypeEntry entry = types.get(fqn);
                if (entry == null) {
                    continue;
                }
                Outcome outcome = unique(matchingMethods(entry, name, argCount), CONFIDENCE_DIRECT);
                if (outcome != null) {
                    return outcome;
                }
                if (constructor) {
                    if (implicitConstructor(entry)) {
                        return Outcome.IMPLICIT;
                    }
                    // 构造器不继承
                    continue;
                }
            }
            if (constructor) {
                return Outcome.UNRESOLVED;
            }
            Supers supers = supersOf(roots);
            for (String fqn : supers.fqns()) {
                TypeEntry entry = types.get(fqn);
                if (entry == null) {
                    continue;
                }
                Outcome outcome = unique(matchingMethods(entry, name, argCount), CONFIDENCE_SUPERTYPE);
                if (outcome != null) {
                    return outcome;
                }
            }
            return supers.external() ? Outcome.EXTERNAL : Outcome.UNRESOLVED;
        }

        private List<String> matchingMethods(TypeEntry entry, String name, int argCount) {
            List<String> ids = new ArrayList<>();
            for (MethodFacts method : entry.type().methods()) {
                if (!method.name().equals(name)) {
                    continue;
                }
                if (argCount >= 0 && !arityMatches(method, argCount)) {
                    continue;
                }
                ids.add(methodId(entry.type().fqn(), method));
            }
            return ids;
        }

        private static boolean arityMatches(MethodFacts method, int argCount) {
            int params = method.paramTypes().size();
            return method.varargs() ? argCount >= params - 1 : argCount == params;
        }

        private static Outcome unique(List<String> ids, double confidence) {
            if (ids.isEmpty()) {
                return null;
            }
            if (ids.size() == 1) {
                return Outcome.found(ids.get(0), confidence);
            }
            return Outcome.AMBIGUOUS;
        }

        private static boolean implicitConstructor(TypeEntry entry) {
            for (MethodFacts method : entry.type().methods()) {
                if (method.constructor()) {
                    return false;
                }
            }
            return true;
        }

        // ==================== 类型查找 ====================

        /** 自身 + 外层类型（内部类可以不加限定地调用外层方法） */
        private List<String> ownTypes(String fqn) {
            List<String> result = new ArrayList<>();
            String current = fqn;
            while (current != null && result.size() < MAX_ENCLOSING_DEPTH) {
                result.add(current);
                TypeEntry entry = types.get(current);
                if (entry == null) {
                    break;
                }
                String enclosing = entry.type().enclosingFqn();
                if (enclosing == null || enclosing.isBlank() || result.contains(enclosing)) {
                    break;
                }
                current = enclosing;
            }
            return result;
        }

        private Supers supersOf(List<String> roots) {
            String key = String.join(",", roots);
            Supers cached = supersCache.get(key);
            if (cached != null) {
                return cached;
            }
            LinkedHashSet<String> closure = new LinkedHashSet<>();
            Deque<String> queue = new ArrayDeque<>(roots);
            Set<String> visited = new HashSet<>(roots);
            boolean external = false;
            while (!queue.isEmpty()) {
                TypeEntry entry = types.get(queue.poll());
                if (entry == null) {
                    external = true;
                    continue;
                }
                SourceScope scope = scope(entry.path());
                for (String supertype : entry.type().supertypes()) {
                    ResolvedType resolved = resolveTypeName(supertype, scope);
                    if (resolved == null) {
                        external = true;
                        continue;
                    }
                    if (visited.add(resolved.fqn())) {
                        closure.add(resolved.fqn());
                        queue.add(resolved.fqn());
                    }
                }
            }
            Supers result = new Supers(List.copyOf(closure), external);
            supersCache.put(key, result);
            return result;
        }

        private String findFieldType(List<String> roots, String name) {
            if (name == null || name.isEmpty()) {
                return null;
            }
            Set<String> visited = new HashSet<>();
            for (String fqn : roots) {
                if (visited.add(fqn)) {
                    String found = fieldTypeIn(types.get(fqn), name);
                    if (found != null) {
                        return found;
                    }
                }
            }
            for (String fqn : supersOf(roots).fqns()) {
                if (visited.add(fqn)) {
                    String found = fieldTypeIn(types.get(fqn), name);
                    if (found != null) {
                        return found;
                    }
                }
            }
            return null;
        }

        private static String fieldTypeIn(TypeEntry entry, String name) {
            if (entry == null) {
                return null;
            }
            for (FieldFacts field : entry.type().fields()) {
                if (field.name().equals(name)) {
                    return field.type();
                }
            }
            return null;
        }

        /**
         * 把源码里的类型引用解析成工程内 FQN；解析不到返回 null（工作区外或歧义）。
         *
         * <p>顺序：点号限定名 → 同包 → 显式 import 的首段替换 → 同包首段替换 → 通配 import（唯一命中）。</p>
         */
        private ResolvedType resolveTypeName(String text, SourceScope scope) {
            String name = typeName(text);
            if (name.isEmpty()) {
                return null;
            }
            if (name.indexOf('.') >= 0) {
                if (types.containsKey(name)) {
                    return new ResolvedType(name, CONFIDENCE_DIRECT);
                }
                String inPackage = scope.packageName().isEmpty() ? name : scope.packageName() + "." + name;
                if (types.containsKey(inPackage)) {
                    return new ResolvedType(inPackage, CONFIDENCE_DIRECT);
                }
                int dot = name.indexOf('.');
                String head = name.substring(0, dot);
                String rest = name.substring(dot);
                String base = scope.explicitImports().get(head);
                if (base == null && !scope.packageName().isEmpty()) {
                    String samePackage = scope.packageName() + "." + head;
                    if (types.containsKey(samePackage)) {
                        base = samePackage;
                    }
                }
                if (base != null && types.containsKey(base + rest)) {
                    return new ResolvedType(base + rest, CONFIDENCE_DIRECT);
                }
                return null;
            }
            String samePackage = scope.packageName().isEmpty() ? name : scope.packageName() + "." + name;
            if (types.containsKey(samePackage)) {
                return new ResolvedType(samePackage, CONFIDENCE_DIRECT);
            }
            String imported = scope.explicitImports().get(name);
            if (imported != null) {
                return types.containsKey(imported) ? new ResolvedType(imported, CONFIDENCE_DIRECT) : null;
            }
            ResolvedType derived = null;
            for (String wildcard : scope.wildcardImports()) {
                String candidate = wildcard + "." + name;
                if (!types.containsKey(candidate)) {
                    continue;
                }
                if (derived != null) {
                    return null; // 多包同名，宁可少一条边
                }
                derived = new ResolvedType(candidate, CONFIDENCE_DERIVED_TYPE);
            }
            return derived;
        }

        private static String typeName(String text) {
            String raw = JavaMethodAnalyzer.rawTypeName(text);
            if (raw.isEmpty()) {
                return "";
            }
            int bracket = raw.indexOf('[');
            String name = bracket < 0 ? raw : raw.substring(0, bracket);
            if (name.endsWith("...")) {
                name = name.substring(0, name.length() - 3);
            }
            return name.trim();
        }

        private static boolean looksLikeTypeName(String text) {
            return text != null && !text.isEmpty() && Character.isUpperCase(text.charAt(0));
        }
    }
}
