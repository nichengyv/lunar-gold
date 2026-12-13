package com.capsule.agentkey.service.codegraph;

import com.capsule.agentkey.service.codegraph.HttpMappingExtractor.HttpMapping;
import com.capsule.agentkey.service.codegraph.MethodCallGraphAssembler.CallEdge;
import com.capsule.agentkey.service.codegraph.MethodCallGraphAssembler.MethodCallGraph;
import com.capsule.agentkey.service.codegraph.MethodCallGraphAssembler.MethodNode;
import com.capsule.agentkey.service.index.CodeIndexService;
import com.capsule.agentkey.service.index.CodeIndexService.IndexedFile;
import com.capsule.agentkey.service.index.CodeIndexService.ScanOptions;
import com.capsule.agentkey.service.index.CodeIndexService.WorkspaceIndex;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.BasicFileAttributes;
import java.nio.file.attribute.FileTime;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.Deque;
import java.util.HashMap;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.locks.ReentrantLock;

/**
 * 方法级调用图查询：类的所有方法，以及以某个方法为中心的有界上下游子图。
 *
 * <p>文件事实按大小与修改时间缓存，组装结果按代码版本复用；不落库。
 * 只读接口永远不会返回全量方法图，避免大仓一次把前端压垮。</p>
 */
@Service
@Slf4j
public class MethodCallGraphService {

    private static final String JAVA_SUFFIX = ".java";
    private static final Set<String> FRONTEND_SUFFIXES = Set.of(
            ".ts", ".tsx", ".js", ".jsx", ".mjs", ".cjs", ".vue");
    private static final long DEFAULT_MAX_FILE_BYTES = 512 * 1024;
    private static final int VERSION_HASH_LENGTH = 12;
    private static final int MAX_DEPTH = 6;
    private static final int MAX_NODES = 300;
    private static final int MAX_FANOUT = 50;

    private final CodeIndexService codeIndexService;
    private final Map<String, Map<String, CachedFacts>> caches = new ConcurrentHashMap<>();
    private final Map<String, CachedGraph> graphs = new ConcurrentHashMap<>();
    private final Map<String, CachedRoutes> routeCaches = new ConcurrentHashMap<>();
    private final Map<String, ReentrantLock> locks = new ConcurrentHashMap<>();

    public MethodCallGraphService(CodeIndexService codeIndexService) {
        this.codeIndexService = codeIndexService;
    }

    public record MethodSummary(String id, String name, String signature, String file, int line,
                                int inbound, int outbound, int externalCalls) {
    }

    public record TypeMethods(String type, String version, List<MethodSummary> methods,
                              boolean truncated, int unresolvedCalls) {
    }

    public record TraceNode(String id, String kind, String name, String signature, String owner,
                            String ownerName, String packageName, String file, int line,
                            int depth, String dir) {
    }

    public record TraceEdge(String from, String to, String kind, int line,
                            double confidence, int argCount) {
    }

    public record TraceStats(int methods, int visited, int unresolvedCalls, String version) {
    }

    public record MethodTrace(String root, List<TraceNode> nodes, List<TraceEdge> edges,
                              boolean truncated, TraceStats stats) {
    }

    /** 类间方法调用聚合：from 类调用了 to 类的方法；同类内调用不计，同对只保留一条（取最大置信度） */
    public record ClassCall(String fromFqn, String toFqn, double confidence, int callCount) {
    }

    public List<ClassCall> classCalls(String workspaceRoot) {
        Snapshot snapshot = snapshot(workspaceRoot);
        MethodCallGraph graph = snapshot.graph();
        Map<String, String> methodOwner = new HashMap<>();
        for (MethodNode node : graph.nodes()) {
            methodOwner.put(node.id(), node.owner());
        }
        Map<String, ClassCall> aggregated = new HashMap<>();
        for (CallEdge edge : graph.edges()) {
            String fromFqn = methodOwner.get(edge.from());
            String toFqn = methodOwner.get(edge.to());
            if (fromFqn == null || toFqn == null || fromFqn.equals(toFqn)) {
                continue;
            }
            String key = fromFqn + "|" + toFqn;
            ClassCall existing = aggregated.get(key);
            if (existing == null) {
                aggregated.put(key, new ClassCall(fromFqn, toFqn, edge.confidence(), 1));
            } else {
                aggregated.put(key, new ClassCall(fromFqn, toFqn,
                        Math.max(existing.confidence(), edge.confidence()), existing.callCount() + 1));
            }
        }
        List<ClassCall> result = new ArrayList<>(aggregated.values());
        result.sort(Comparator.comparing(ClassCall::fromFqn).thenComparing(ClassCall::toFqn));
        return List.copyOf(result);
    }

    /** 类的全部方法，按签名与行号稳定排序 */
    public TypeMethods methods(String workspaceRoot, String type) {
        Snapshot snapshot = snapshot(workspaceRoot);
        if (type == null || type.isBlank()) {
            return new TypeMethods("", snapshot.version(), List.of(), snapshot.limited(),
                    snapshot.graph().stats().unresolvedCalls());
        }
        Map<String, Integer> inbound = new HashMap<>();
        Map<String, Integer> outbound = new HashMap<>();
        for (CallEdge edge : snapshot.graph().edges()) {
            inbound.merge(edge.to(), 1, Integer::sum);
            outbound.merge(edge.from(), 1, Integer::sum);
        }
        List<MethodSummary> methods = new ArrayList<>();
        for (MethodNode node : snapshot.graph().nodes()) {
            if (!type.equals(node.owner())) {
                continue;
            }
            methods.add(new MethodSummary(node.id(), node.name(), node.signature(), node.file(), node.line(),
                    inbound.getOrDefault(node.id(), 0), outbound.getOrDefault(node.id(), 0),
                    node.externalCalls()));
        }
        methods.sort(Comparator.comparing(MethodSummary::name)
                .thenComparing(MethodSummary::id)
                .thenComparingInt(MethodSummary::line));
        return new TypeMethods(type, snapshot.version(), List.copyOf(methods), snapshot.limited(),
                snapshot.graph().stats().unresolvedCalls());
    }

    /**
     * 有界上下游追踪。{@code direction} 只接受 up / down / both；depth 最大 6，maxNodes 最大 300。
     * 超过单方法 50 个邻居时截断，并在响应里显式标记。
     */
    public MethodTrace trace(String workspaceRoot, String methodId, String direction,
                             int depth, int maxNodes) {
        Snapshot snapshot = snapshot(workspaceRoot);
        MethodCallGraph graph = snapshot.graph();
        Map<String, MethodNode> byId = new HashMap<>();
        for (MethodNode node : graph.nodes()) {
            byId.put(node.id(), node);
        }
        String root = methodId == null ? "" : methodId;
        TraceStats stats = new TraceStats(graph.nodes().size(), 0,
                graph.stats().unresolvedCalls(), snapshot.version());
        if (!byId.containsKey(root)) {
            return new MethodTrace(root, List.of(), List.of(), snapshot.limited(), stats);
        }

        String mode = switch (direction == null ? "both" : direction) {
            case "up" -> "up";
            case "down" -> "down";
            default -> "both";
        };
        int depthLimit = Math.max(1, Math.min(MAX_DEPTH, depth));
        int nodeLimit = Math.max(1, Math.min(MAX_NODES, maxNodes));
        Map<String, List<CallEdge>> outgoing = new HashMap<>();
        Map<String, List<CallEdge>> incoming = new HashMap<>();
        for (CallEdge edge : graph.edges()) {
            outgoing.computeIfAbsent(edge.from(), key -> new ArrayList<>()).add(edge);
            incoming.computeIfAbsent(edge.to(), key -> new ArrayList<>()).add(edge);
        }
        Comparator<CallEdge> byOtherEnd = Comparator.comparing(CallEdge::from)
                .thenComparing(CallEdge::to)
                .thenComparingInt(CallEdge::line);
        outgoing.values().forEach(edges -> edges.sort(byOtherEnd));
        incoming.values().forEach(edges -> edges.sort(byOtherEnd));

        Map<String, TraceNode> visited = new LinkedHashMap<>();
        Deque<TraceNode> queue = new ArrayDeque<>();
        TraceNode rootNode = traceNode(byId.get(root), 0, "root");
        visited.put(root, rootNode);
        queue.add(rootNode);
        boolean truncated = snapshot.limited();

        while (!queue.isEmpty()) {
            TraceNode current = queue.poll();
            if (current.depth() >= depthLimit || visited.size() >= nodeLimit) {
                if (current.depth() >= depthLimit) {
                    continue;
                }
                truncated = true;
                break;
            }
            List<CallEdge> candidates = new ArrayList<>();
            if (!"down".equals(mode)) {
                candidates.addAll(incoming.getOrDefault(current.id(), List.of()));
            }
            if (!"up".equals(mode)) {
                candidates.addAll(outgoing.getOrDefault(current.id(), List.of()));
            }
            if (candidates.size() > MAX_FANOUT) {
                truncated = true;
            }
            int accepted = 0;
            for (CallEdge edge : candidates) {
                boolean upstream = edge.to().equals(current.id());
                String nextId = upstream ? edge.from() : edge.to();
                if (visited.containsKey(nextId)) {
                    continue;
                }
                if (accepted++ >= MAX_FANOUT || visited.size() >= nodeLimit) {
                    truncated = true;
                    break;
                }
                MethodNode next = byId.get(nextId);
                if (next == null) {
                    continue;
                }
                TraceNode nextNode = traceNode(next, current.depth() + 1, upstream ? "in" : "out");
                visited.put(nextId, nextNode);
                queue.add(nextNode);
            }
        }

        List<TraceNode> nodes = new ArrayList<>(visited.values());
        nodes.sort(Comparator.comparingInt(TraceNode::depth)
                .thenComparing(TraceNode::dir)
                .thenComparing(TraceNode::id));
        Set<String> visible = visited.keySet();
        List<TraceEdge> edges = new ArrayList<>();
        for (CallEdge edge : graph.edges()) {
            if (visible.contains(edge.from()) && visible.contains(edge.to())) {
                edges.add(new TraceEdge(edge.from(), edge.to(), "call", edge.line(),
                        edge.confidence(), edge.argCount()));
            }
        }
        edges.sort(Comparator.comparing(TraceEdge::from)
                .thenComparing(TraceEdge::to)
                .thenComparingInt(TraceEdge::line));
        return new MethodTrace(root, List.copyOf(nodes), List.copyOf(edges), truncated,
                new TraceStats(graph.nodes().size(), nodes.size(),
                        graph.stats().unresolvedCalls(), snapshot.version()));
    }

    /** 调用入口：controller 包下的公开方法 */
    public record EntryPoint(String id, String owner, String ownerName, String packageName,
                             String name, String signature, String file, int line, int outbound) {
    }

    public record EntryPoints(String version, List<EntryPoint> entries, boolean truncated) {
    }

    /** 端到端链路节点；{@code boundary} 表示已到 Repository/DB 边界，不再向下展开 */
    public record ChainNode(String id, String name, String signature, String owner, String ownerName,
                            String packageName, String file, int line, int depth, boolean boundary,
                            String kind) {
    }

    /** M4b：前端调用点匹配结果用于 header 汇总，未匹配数量见 {@link FileChain#unmatchedRoutes()} */

    public record ChainStats(int methods, int visited, int boundaryHits, int unresolvedCalls, String version) {
    }

    public record Chain(String entry, List<ChainNode> nodes, List<TraceEdge> edges,
                        boolean truncated, ChainStats stats) {
    }

    /** 单文件链路；{@code mode} 为 entry（controller 入口）/ method（类方法）/ frontend（前端调用）/ none（无方法） */
    public record FileChain(String file, String type, String typeName, String mode,
                            List<ChainNode> nodes, List<TraceEdge> edges,
                            boolean truncated, ChainStats stats, int unmatchedRoutes) {
    }

    private static final int MAX_CHAIN_DEPTH = 12;
    private static final int MAX_CHAIN_NODES = 400;
    private static final int MAX_ENTRIES = 500;
    private static final int MAX_FILE_ROOTS = 8;

    /** 列出可作为链路起点的 controller 方法，按类名与方法名排序 */
    public EntryPoints entries(String workspaceRoot, int limit) {
        Snapshot snapshot = snapshot(workspaceRoot);
        MethodCallGraph graph = snapshot.graph();
        Map<String, Integer> outbound = new HashMap<>();
        for (CallEdge edge : graph.edges()) {
            outbound.merge(edge.from(), 1, Integer::sum);
        }
        int max = Math.max(1, Math.min(MAX_ENTRIES, limit));
        List<EntryPoint> entries = new ArrayList<>();
        for (MethodNode node : graph.nodes()) {
            if ("<init>".equals(node.name()) || !isController(node)) {
                continue;
            }
            if (node.modifiers() != null && !node.modifiers().contains("public")) {
                continue;
            }
            entries.add(new EntryPoint(node.id(), node.owner(), shortName(node.owner()), node.packageName(),
                    node.name(), node.signature(), node.file(), node.line(),
                    outbound.getOrDefault(node.id(), 0)));
        }
        entries.sort(Comparator.comparing(EntryPoint::ownerName)
                .thenComparing(EntryPoint::name)
                .thenComparing(EntryPoint::id));
        boolean truncated = entries.size() > max;
        return new EntryPoints(snapshot.version(),
                List.copyOf(truncated ? entries.subList(0, max) : entries), truncated);
    }

    /**
     * 端到端链路：从入口只向下展开调用，遇到 Repository/DAO/Mapper 边界即停，
     * 返回所有可达路径叠加成的网（{@code boundary} 节点标记 DB 边界）。
     */
    public Chain chain(String workspaceRoot, String methodId, int maxDepth, int maxNodes) {
        Snapshot snapshot = snapshot(workspaceRoot);
        MethodCallGraph graph = snapshot.graph();
        Map<String, MethodNode> byId = new HashMap<>();
        for (MethodNode node : graph.nodes()) {
            byId.put(node.id(), node);
        }
        String root = methodId == null ? "" : methodId;
        ChainStats emptyStats = new ChainStats(graph.nodes().size(), 0, 0,
                graph.stats().unresolvedCalls(), snapshot.version());
        if (!byId.containsKey(root)) {
            return new Chain(root, List.of(), List.of(), snapshot.limited(), emptyStats);
        }

        Explored explored = explore(graph, byId, List.of(byId.get(root)),
                Math.max(1, Math.min(MAX_CHAIN_DEPTH, maxDepth)),
                Math.max(1, Math.min(MAX_CHAIN_NODES, maxNodes)), snapshot.limited());
        return new Chain(root, List.copyOf(explored.nodes()), List.copyOf(explored.edges()),
                explored.truncated(), new ChainStats(graph.nodes().size(), explored.nodes().size(),
                explored.boundaryHits(), graph.stats().unresolvedCalls(), snapshot.version()));
    }

    /**
     * 单文件链路：controller 类从它自己的所有入口展开，普通类从类方法展开；给定 {@code method}
     * 时只取该名字的方法（重载会叠加）。多条根节点的路径共用一个网，按各自最短深度展示。
     */
    public FileChain fileChain(String workspaceRoot, String file, String method,
                               int maxDepth, int maxNodes, int maxRoots) {
        Snapshot snapshot = snapshot(workspaceRoot);
        MethodCallGraph graph = snapshot.graph();
        String target = normalizePath(file);
        ChainStats emptyStats = new ChainStats(graph.nodes().size(), 0, 0,
                graph.stats().unresolvedCalls(), snapshot.version());
        if (target.isEmpty()) {
            return new FileChain("", null, null, "none", List.of(), List.of(), false, emptyStats, 0);
        }

        Path root = Path.of(workspaceRoot).toAbsolutePath().normalize();
        if (isFrontendFile(target)) {
            return frontendFileChain(root, snapshot, target, maxDepth, maxNodes);
        }

        Map<String, MethodNode> byId = new HashMap<>();
        List<MethodNode> fileNodes = new ArrayList<>();
        for (MethodNode node : graph.nodes()) {
            byId.put(node.id(), node);
            if (target.equals(normalizePath(node.file()))) {
                fileNodes.add(node);
            }
        }
        if (fileNodes.isEmpty()) {
            return new FileChain(target, null, null, "none", List.of(), List.of(), false, emptyStats, 0);
        }

        String type = fileNodes.get(0).owner();
        String nameFilter = method == null ? "" : method.trim();
        boolean truncated = snapshot.limited();
        List<MethodNode> roots;
        String mode;
        if (!nameFilter.isEmpty()) {
            roots = fileNodes.stream().filter(node -> nameFilter.equals(node.name())).toList();
            mode = "method";
        } else {
            roots = fileNodes.stream().filter(MethodCallGraphService::isEntry).toList();
            if (roots.isEmpty()) {
                Map<String, Integer> outbound = new HashMap<>();
                for (CallEdge edge : graph.edges()) {
                    outbound.merge(edge.from(), 1, Integer::sum);
                }
                List<MethodNode> candidates = new ArrayList<>(fileNodes.stream()
                        .filter(node -> !"<init>".equals(node.name()))
                        .toList());
                candidates.sort(Comparator
                        .comparingInt((MethodNode node) -> node.modifiers() != null
                                && node.modifiers().contains("public") ? 0 : 1)
                        .thenComparingInt(node -> -outbound.getOrDefault(node.id(), 0))
                        .thenComparingInt(MethodNode::line)
                        .thenComparing(MethodNode::id));
                int limit = Math.max(1, Math.min(MAX_FILE_ROOTS, maxRoots));
                if (candidates.size() > limit) {
                    truncated = true;
                    candidates = candidates.subList(0, limit);
                }
                roots = candidates;
                mode = "method";
            } else {
                mode = "entry";
            }
        }

        if (roots.isEmpty()) {
            return new FileChain(target, type, shortName(type), "none",
                    List.of(), List.of(), truncated, emptyStats, 0);
        }
        Explored explored = explore(graph, byId, roots,
                Math.max(1, Math.min(MAX_CHAIN_DEPTH, maxDepth)),
                Math.max(1, Math.min(MAX_CHAIN_NODES, maxNodes)), truncated);
        return new FileChain(target, type, shortName(type), mode,
                List.copyOf(explored.nodes()), List.copyOf(explored.edges()),
                explored.truncated(), new ChainStats(graph.nodes().size(), explored.nodes().size(),
                explored.boundaryHits(), graph.stats().unresolvedCalls(), snapshot.version()), 0);
    }

    /**
     * 前端调用链：从文件里的 http/axios/fetch 字面量调用出发，按「HTTP 方法 + 路径」
     * 匹配后端 Controller，再把 Controller 的下游调用接上。
     *
     * <p>只匹配唯一命中；同一路由有多个处理器时按未匹配处理，避免画错边。</p>
     */
    private FileChain frontendFileChain(Path root, Snapshot snapshot, String target,
                                        int maxDepth, int maxNodes) {
        MethodCallGraph graph = snapshot.graph();
        ChainStats emptyStats = new ChainStats(graph.nodes().size(), 0, 0,
                graph.stats().unresolvedCalls(), snapshot.version());
        Path file = root.resolve(target).normalize();
        if (!file.startsWith(root) || !Files.isRegularFile(file)) {
            return new FileChain(target, null, null, "none", List.of(), List.of(), false, emptyStats, 0);
        }

        List<FrontendRouteAnalyzer.CallSite> calls;
        boolean truncated = snapshot.limited();
        try {
            if (Files.size(file) > DEFAULT_MAX_FILE_BYTES) {
                return new FileChain(target, null, null, "frontend", List.of(), List.of(),
                        true, emptyStats, 0);
            }
            calls = FrontendRouteAnalyzer.analyze(Files.readString(file, StandardCharsets.UTF_8));
        } catch (IOException e) {
            return new FileChain(target, null, null, "none", List.of(), List.of(), false, emptyStats, 0);
        }
        if (calls.isEmpty()) {
            return new FileChain(target, null, null, "frontend", List.of(), List.of(),
                    truncated, emptyStats, 0);
        }

        List<RouteEntry> routes = routes(root, snapshot);
        Map<String, MethodNode> byId = new HashMap<>();
        for (MethodNode node : graph.nodes()) {
            byId.put(node.id(), node);
        }

        List<ChainNode> frontendNodes = new ArrayList<>();
        List<TraceEdge> routeEdges = new ArrayList<>();
        List<MethodNode> handlers = new ArrayList<>();
        Set<String> handlerIds = new HashSet<>();
        int unmatched = 0;
        for (FrontendRouteAnalyzer.CallSite call : calls) {
            List<RouteEntry> matches = new ArrayList<>();
            for (RouteEntry route : routes) {
                if (route.httpMethod().equalsIgnoreCase(call.httpMethod())
                        && routeMatches(route.path(), call.path())) {
                    matches.add(route);
                }
            }
            boolean matched = matches.size() == 1;
            String label = call.functionName() == null || call.functionName().isBlank()
                    ? call.httpMethod() + " " + call.path()
                    : call.functionName();
            String signature = call.httpMethod() + " " + call.path()
                    + (matched ? "" : " · 未匹配");
            String id = "fe:" + target + ":" + call.line() + ":" + call.httpMethod() + " " + call.path();
            frontendNodes.add(new ChainNode(id, label, signature, target, fileName(target), "",
                    target, call.line(), 0, false, "frontend"));
            if (!matched) {
                unmatched++;
                continue;
            }
            MethodNode handler = matches.get(0).handler();
            if (handlerIds.add(handler.id())) {
                handlers.add(handler);
            }
            routeEdges.add(new TraceEdge(id, handler.id(), "route", call.line(), 1.0, 0));
        }

        Explored explored = new Explored(List.of(), List.of(), 0, truncated);
        if (!handlers.isEmpty()) {
            int remaining = Math.max(1, maxNodes - frontendNodes.size());
            explored = explore(graph, byId, handlers, Math.max(0, maxDepth - 1), remaining, truncated);
        }

        List<ChainNode> nodes = new ArrayList<>(frontendNodes);
        Set<String> visible = new HashSet<>();
        for (ChainNode node : frontendNodes) {
            visible.add(node.id());
        }
        for (ChainNode node : explored.nodes()) {
            ChainNode shifted = new ChainNode(node.id(), node.name(), node.signature(), node.owner(),
                    node.ownerName(), node.packageName(), node.file(), node.line(),
                    node.depth() + 1, node.boundary(), node.kind());
            nodes.add(shifted);
            visible.add(shifted.id());
        }
        List<TraceEdge> edges = new ArrayList<>();
        for (TraceEdge edge : routeEdges) {
            if (visible.contains(edge.to())) {
                edges.add(edge);
            }
        }
        for (TraceEdge edge : explored.edges()) {
            edges.add(edge);
        }
        nodes.sort(Comparator.comparingInt(ChainNode::depth)
                .thenComparing(ChainNode::ownerName)
                .thenComparing(ChainNode::name)
                .thenComparing(ChainNode::id));
        edges.sort(Comparator.comparing(TraceEdge::from)
                .thenComparing(TraceEdge::to)
                .thenComparingInt(TraceEdge::line));
        return new FileChain(target, null, null, "frontend", List.copyOf(nodes), List.copyOf(edges),
                explored.truncated(), new ChainStats(graph.nodes().size(), nodes.size(),
                explored.boundaryHits(), graph.stats().unresolvedCalls(), snapshot.version()), unmatched);
    }

    /** Controller 路由索引；按代码版本缓存，文件变化后重新抽取 */
    private List<RouteEntry> routes(Path root, Snapshot snapshot) {
        String key = root.toString();
        CachedRoutes cached = routeCaches.get(key);
        if (cached != null && cached.version().equals(snapshot.version())) {
            return cached.routes();
        }
        List<RouteEntry> routes = new ArrayList<>();
        for (MethodNode node : snapshot.graph().nodes()) {
            if (!isEntry(node)) {
                continue;
            }
            HttpMapping mapping = HttpMappingExtractor.extract(
                    root.resolve(node.file()), node.line());
            if (mapping == null) {
                continue;
            }
            routes.add(new RouteEntry(mapping.method(), normalizeRoute(mapping.path()), node));
        }
        routeCaches.put(key, new CachedRoutes(snapshot.version(), List.copyOf(routes)));
        return List.copyOf(routes);
    }

    private static boolean isFrontendFile(String path) {
        String lower = path.toLowerCase(java.util.Locale.ROOT);
        return FRONTEND_SUFFIXES.stream().anyMatch(lower::endsWith);
    }

    private static String fileName(String path) {
        int slash = path.lastIndexOf('/');
        return slash < 0 ? path : path.substring(slash + 1);
    }

    /** 路径归一化：去查询串/哈希、折叠斜杠、去尾部斜杠 */
    private static String normalizeRoute(String path) {
        String value = path == null ? "/" : path.trim();
        int query = value.indexOf('?');
        if (query >= 0) {
            value = value.substring(0, query);
        }
        int hash = value.indexOf('#');
        if (hash >= 0) {
            value = value.substring(0, hash);
        }
        value = value.replaceAll("/{2,}", "/");
        if (value.length() > 1 && value.endsWith("/")) {
            value = value.substring(0, value.length() - 1);
        }
        if (!value.startsWith("/")) {
            value = "/" + value;
        }
        return value;
    }

    /**
     * 路由匹配：路径段数必须一致；后端 {@code {id}} 占位符可匹配任意非空段。
     * 只在前端给出字面量的前提下使用，不做跨段模糊匹配。
     */
    private static boolean routeMatches(String pattern, String actual) {
        String expected = normalizeRoute(pattern);
        String given = normalizeRoute(actual);
        if (expected.equals(given)) {
            return true;
        }
        String[] expectedParts = expected.split("/", -1);
        String[] givenParts = given.split("/", -1);
        if (expectedParts.length != givenParts.length) {
            return false;
        }
        for (int i = 0; i < expectedParts.length; i++) {
            String part = expectedParts[i];
            if (part.startsWith("{") && part.endsWith("}")) {
                if (givenParts[i].isEmpty()) {
                    return false;
                }
                continue;
            }
            if (!part.equals(givenParts[i])) {
                return false;
            }
        }
        return true;
    }

    private record RouteEntry(String httpMethod, String path, MethodNode handler) {
    }

    private record CachedRoutes(String version, List<RouteEntry> routes) {
    }

    /** 向下展开的共用 BFS：多个根节点共享 visited，保证路径叠加成一整张网 */
    private Explored explore(MethodCallGraph graph, Map<String, MethodNode> byId,
                             List<MethodNode> roots, int depthLimit, int nodeLimit, boolean truncated) {
        Map<String, List<CallEdge>> outgoing = new HashMap<>();
        for (CallEdge edge : graph.edges()) {
            outgoing.computeIfAbsent(edge.from(), key -> new ArrayList<>()).add(edge);
        }
        outgoing.values().forEach(edges -> edges.sort(Comparator.comparing(CallEdge::to)
                .thenComparingInt(CallEdge::line)));

        Map<String, ChainNode> visited = new LinkedHashMap<>();
        Deque<ChainNode> queue = new ArrayDeque<>();
        int boundaryHits = 0;
        for (MethodNode root : roots) {
            if (root == null || visited.containsKey(root.id())) {
                continue;
            }
            ChainNode rootNode = chainNode(root, 0);
            visited.put(root.id(), rootNode);
            queue.add(rootNode);
            if (rootNode.boundary()) {
                boundaryHits++;
            }
        }

        while (!queue.isEmpty()) {
            ChainNode current = queue.poll();
            if (current.boundary() || current.depth() >= depthLimit) {
                continue;
            }
            if (visited.size() >= nodeLimit) {
                truncated = true;
                break;
            }
            List<CallEdge> candidates = outgoing.getOrDefault(current.id(), List.of());
            if (candidates.size() > MAX_FANOUT) {
                truncated = true;
            }
            int accepted = 0;
            for (CallEdge edge : candidates) {
                if (visited.containsKey(edge.to())) {
                    continue;
                }
                if (accepted++ >= MAX_FANOUT || visited.size() >= nodeLimit) {
                    truncated = true;
                    break;
                }
                MethodNode next = byId.get(edge.to());
                if (next == null) {
                    continue;
                }
                ChainNode nextNode = chainNode(next, current.depth() + 1);
                if (nextNode.boundary()) {
                    boundaryHits++;
                }
                visited.put(edge.to(), nextNode);
                queue.add(nextNode);
            }
        }

        List<ChainNode> nodes = new ArrayList<>(visited.values());
        nodes.sort(Comparator.comparingInt(ChainNode::depth)
                .thenComparing(ChainNode::ownerName)
                .thenComparing(ChainNode::name)
                .thenComparing(ChainNode::id));
        Set<String> visible = visited.keySet();
        List<TraceEdge> edges = new ArrayList<>();
        for (CallEdge edge : graph.edges()) {
            if (visible.contains(edge.from()) && visible.contains(edge.to())) {
                edges.add(new TraceEdge(edge.from(), edge.to(), "call", edge.line(),
                        edge.confidence(), edge.argCount()));
            }
        }
        edges.sort(Comparator.comparing(TraceEdge::from)
                .thenComparing(TraceEdge::to)
                .thenComparingInt(TraceEdge::line));
        return new Explored(nodes, edges, boundaryHits, truncated);
    }

    private record Explored(List<ChainNode> nodes, List<TraceEdge> edges,
                            int boundaryHits, boolean truncated) {
    }

    private static boolean isEntry(MethodNode node) {
        return !"<init>".equals(node.name()) && isController(node)
                && node.modifiers() != null && node.modifiers().contains("public");
    }

    /**
     * 判断节点是否属于 Controller 层。
     * 既检查包名含 "controller" 段，也检查类名以 "Controller" 结尾，
     * 以兼容按业务域分包（如 owner/vet）而非 controller 子包的项目结构。
     */
    private static boolean isController(MethodNode node) {
        if (inPackage(node, "controller")) {
            return true;
        }
        String simple = shortName(node.owner());
        return simple != null && simple.endsWith("Controller");
    }

    private static String normalizePath(String file) {
        if (file == null) {
            return "";
        }
        String normalized = file.trim().replace('\\', '/');
        while (normalized.startsWith("./")) {
            normalized = normalized.substring(2);
        }
        return normalized;
    }

    private static ChainNode chainNode(MethodNode node, int depth) {
        return new ChainNode(node.id(), node.name(), node.signature(), node.owner(),
                shortName(node.owner()), node.packageName(), node.file(), node.line(),
                depth, isBoundary(node), "method");
    }

    private static boolean inPackage(MethodNode node, String segment) {
        String pkg = node.packageName() == null ? "" : node.packageName();
        for (String part : pkg.split("\\.")) {
            if (part.equals(segment)) {
                return true;
            }
        }
        return false;
    }

    /** DB 边界：Repository / DAO / Mapper 的类或所在包 */
    private static boolean isBoundary(MethodNode node) {
        String simple = shortName(node.owner());
        if (simple.endsWith("Repository") || simple.endsWith("Dao") || simple.endsWith("Mapper")) {
            return true;
        }
        return inPackage(node, "repository") || inPackage(node, "dao") || inPackage(node, "mapper");
    }

    private static TraceNode traceNode(MethodNode node, int depth, String direction) {
        return new TraceNode(node.id(), "method", node.name(), node.signature(), node.owner(),
                shortName(node.owner()), node.packageName(), node.file(), node.line(), depth, direction);
    }

    private static String shortName(String fqn) {
        int dot = fqn.lastIndexOf('.');
        return dot < 0 ? fqn : fqn.substring(dot + 1);
    }

    // ==================== 文件事实与版本缓存 ====================

    private Snapshot snapshot(String workspaceRoot) {
        if (workspaceRoot == null || workspaceRoot.isBlank()) {
            return Snapshot.empty();
        }
        Path root;
        try {
            root = Path.of(workspaceRoot).toAbsolutePath().normalize();
        } catch (Exception e) {
            return Snapshot.empty();
        }
        if (!Files.isDirectory(root)) {
            return Snapshot.empty();
        }
        String key = root.toString();
        ReentrantLock lock = locks.computeIfAbsent(key, ignored -> new ReentrantLock());
        lock.lock();
        try {
            Collected collected = collect(root, key);
            CachedGraph cached = graphs.get(key);
            if (cached != null && cached.version().equals(collected.version())) {
                return new Snapshot(cached.graph(), cached.version(), cached.limited());
            }
            MethodCallGraph graph = MethodCallGraphAssembler.assemble(collected.facts());
            graphs.put(key, new CachedGraph(collected.version(), collected.limited(), graph));
            return new Snapshot(graph, collected.version(), collected.limited());
        } catch (Exception e) {
            log.warn("方法调用图抽取失败: {}", e.getMessage());
            return Snapshot.empty();
        } finally {
            lock.unlock();
        }
    }

    private Collected collect(Path root, String key) {
        WorkspaceIndex index = codeIndexService.snapshot(root.toString(),
                new ScanOptions(24, 20000, DEFAULT_MAX_FILE_BYTES));
        Map<String, CachedFacts> cache = caches.computeIfAbsent(key, ignored -> new HashMap<>());
        Map<String, JavaMethodAnalyzer.FileFacts> facts = new TreeMap<>();
        Set<String> seen = new HashSet<>();
        List<String> versionLines = new ArrayList<>();

        for (IndexedFile file : index.files()) {
            if (!file.path().endsWith(JAVA_SUFFIX)) {
                continue;
            }
            Path path = root.resolve(file.path());
            BasicFileAttributes attrs;
            try {
                attrs = Files.readAttributes(path, BasicFileAttributes.class);
            } catch (IOException e) {
                continue;
            }
            seen.add(file.path());
            versionLines.add(file.path() + "|" + attrs.size() + "|" + attrs.lastModifiedTime().toMillis());
            CachedFacts cached = cache.get(file.path());
            JavaMethodAnalyzer.FileFacts parsed;
            if (cached != null && cached.matches(attrs.size(), attrs.lastModifiedTime())) {
                parsed = cached.facts();
            } else {
                parsed = parse(path, attrs.size());
                cache.put(file.path(), new CachedFacts(attrs.size(), attrs.lastModifiedTime(), parsed));
            }
            facts.put(file.path(), parsed);
        }
        purgeMissing(cache, seen);
        versionLines.sort(Comparator.naturalOrder());
        return new Collected(facts, version(versionLines), index.limited());
    }

    private static JavaMethodAnalyzer.FileFacts parse(Path path, long size) {
        if (size > DEFAULT_MAX_FILE_BYTES) {
            return JavaMethodAnalyzer.FileFacts.empty();
        }
        try {
            return JavaMethodAnalyzer.analyze(Files.readString(path, StandardCharsets.UTF_8));
        } catch (Exception e) {
            return JavaMethodAnalyzer.FileFacts.empty();
        }
    }

    private static void purgeMissing(Map<String, CachedFacts> cache, Set<String> seen) {
        Iterator<String> iterator = cache.keySet().iterator();
        while (iterator.hasNext()) {
            if (!seen.contains(iterator.next())) {
                iterator.remove();
            }
        }
    }

    private static String version(List<String> lines) {
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            for (String line : lines) {
                digest.update(line.getBytes(StandardCharsets.UTF_8));
                digest.update((byte) '\n');
            }
            return HexFormat.of().formatHex(digest.digest()).substring(0, VERSION_HASH_LENGTH);
        } catch (NoSuchAlgorithmException e) {
            return "";
        }
    }

    private record CachedFacts(long size, FileTime modified, JavaMethodAnalyzer.FileFacts facts) {

        private boolean matches(long size, FileTime modified) {
            return this.size == size && this.modified.equals(modified);
        }
    }

    private record CachedGraph(String version, boolean limited, MethodCallGraph graph) {
    }

    private record Collected(Map<String, JavaMethodAnalyzer.FileFacts> facts, String version, boolean limited) {
    }

    private record Snapshot(MethodCallGraph graph, String version, boolean limited) {

        static Snapshot empty() {
            return new Snapshot(MethodCallGraph.empty(), "", false);
        }
    }
}
