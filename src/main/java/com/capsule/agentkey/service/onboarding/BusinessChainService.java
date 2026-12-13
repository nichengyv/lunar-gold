package com.capsule.agentkey.service.onboarding;

import com.capsule.agentkey.service.codegraph.HttpMappingExtractor;
import com.capsule.agentkey.service.codegraph.HttpMappingExtractor.HttpMapping;
import com.capsule.agentkey.service.codegraph.MethodCallGraphService;
import com.capsule.agentkey.service.codegraph.MethodCallGraphService.Chain;
import com.capsule.agentkey.service.codegraph.MethodCallGraphService.ChainNode;
import com.capsule.agentkey.service.codegraph.MethodCallGraphService.EntryPoint;
import com.capsule.agentkey.service.codegraph.MethodCallGraphService.EntryPoints;
import com.capsule.agentkey.service.codegraph.MethodCallGraphService.TraceEdge;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * M6-02：业务链理解。
 *
 * <p>给定仓库根路径与功能名（如 “SSE”“登录”），返回可点击链路：
 * HTTP 端点 → Controller → Service → Repository / 外部依赖 → 相关测试。</p>
 *
 * <p>第一版只支持 Java Spring Boot。入口与下游调用复用
 * {@link MethodCallGraphService}；HTTP 端点与相关测试由本服务从源码静态抽取。
 * 证据不足的节点标记为“可能相关”（confidence {@code < 1.0}），不画成确定链路。</p>
 */
@Service
@Slf4j
public class BusinessChainService {

    private static final int DEFAULT_MAX_ENTRIES = 500;
    private static final int DEFAULT_CHAIN_DEPTH = 12;
    private static final int DEFAULT_CHAIN_NODES = 400;
    private static final int MAX_FEATURE_ENTRIES = 8;

    private final MethodCallGraphService methodCallGraphService;

    public BusinessChainService(MethodCallGraphService methodCallGraphService) {
        this.methodCallGraphService = methodCallGraphService;
    }

    /** 带功能匹配分的入口 */
    private record ScoredEntry(EntryPoint entry, double score) {
    }

    /**
     * 分析指定功能的业务链。
     *
     * @param repoRoot 仓库根路径
     * @param feature  功能名，如 “SSE”“登录”“chat”
     */
    public BusinessChain analyze(Path repoRoot, String feature) {
        String root = repoRoot.toAbsolutePath().normalize().toString();
        String normalized = feature == null ? "" : feature.trim().toLowerCase(Locale.ROOT);
        if (normalized.isEmpty()) {
            return empty(feature, root, List.of("功能名为空"));
        }

        EntryPoints entries = methodCallGraphService.entries(root, DEFAULT_MAX_ENTRIES);
        if (entries.entries().isEmpty()) {
            return empty(feature, root, List.of("未找到 Controller 入口（可能不是 Spring Boot 项目）"));
        }

        List<ScoredEntry> scored = entries.entries().stream()
                .map(entry -> new ScoredEntry(entry, score(entry, normalized)))
                .filter(s -> s.score() > 0)
                .sorted(Comparator.comparingDouble(ScoredEntry::score).reversed())
                .toList();

        if (scored.isEmpty()) {
            return empty(feature, root, List.of("未匹配到与功能 “" + feature + "” 相关的 Controller 入口"));
        }

        // 只取前若干个高分入口，避免大仓一次铺开整张网
        List<ScoredEntry> selected = scored.size() > MAX_FEATURE_ENTRIES
                ? scored.subList(0, MAX_FEATURE_ENTRIES) : scored;

        Map<String, BusinessChainNode> nodeById = new LinkedHashMap<>();
        List<BusinessChainEdge> edges = new ArrayList<>();
        List<String> unknowns = new ArrayList<>();

        for (ScoredEntry scoredEntry : selected) {
            EntryPoint entry = scoredEntry.entry();
            boolean confirmed = scoredEntry.score() >= 0.5;
            double nodeConfidence = confirmed
                    ? BusinessChainNode.CONFIDENCE_CONFIRMED
                    : BusinessChainNode.CONFIDENCE_POSSIBLE;

            // HTTP 端点节点
            HttpMapping mapping = HttpMappingExtractor.extract(
                    Path.of(root).resolve(entry.file()), entry.line());
            if (mapping != null) {
                String httpId = "http:" + entry.id();
                String httpName = mapping.method() + " " + mapping.path();
                putNode(nodeById, new BusinessChainNode(httpId, BusinessChainNode.KIND_HTTP,
                        httpName, entry.file(), entry.line(),
                        BusinessChainNode.CONFIDENCE_CONFIRMED, httpName));
                edges.add(new BusinessChainEdge(httpId, entry.id(),
                        BusinessChainEdge.KIND_MAPS_TO, BusinessChainNode.CONFIDENCE_CONFIRMED));
            }

            // Controller 方法节点
            putNode(nodeById, new BusinessChainNode(entry.id(), BusinessChainNode.KIND_CONTROLLER,
                    entry.ownerName() + "." + entry.name(), entry.file(), entry.line(),
                    nodeConfidence, entry.signature()));

            // 下游调用链
            Chain chain = methodCallGraphService.chain(root, entry.id(),
                    DEFAULT_CHAIN_DEPTH, DEFAULT_CHAIN_NODES);
            for (ChainNode cn : chain.nodes()) {
                if (nodeById.containsKey(cn.id())) {
                    continue;
                }
                String kind = classify(cn);
                putNode(nodeById, new BusinessChainNode(cn.id(), kind,
                        cn.ownerName() + "." + cn.name(), cn.file(), cn.line(),
                        BusinessChainNode.CONFIDENCE_CONFIRMED, cn.signature()));
            }
            for (TraceEdge e : chain.edges()) {
                edges.add(new BusinessChainEdge(e.from(), e.to(),
                        BusinessChainEdge.KIND_CALLS, e.confidence()));
            }
            if (chain.truncated()) {
                unknowns.add("入口 " + entry.ownerName() + "." + entry.name()
                        + " 的下游链被截断（深度或节点数达到上限）");
            }
        }

        // 相关测试
        Set<String> chainClassNames = nodeById.values().stream()
                .map(n -> n.name())
                .filter(name -> name.contains("."))
                .map(name -> name.substring(name.lastIndexOf('.') + 1))
                .collect(java.util.stream.Collectors.toSet());
        List<BusinessChainNode> testNodes = findRelatedTests(root, nodeById.values(), chainClassNames);
        for (BusinessChainNode tn : testNodes) {
            putNode(nodeById, tn);
        }

        if (nodeById.values().stream().noneMatch(n -> BusinessChainNode.KIND_REPOSITORY.equals(n.kind()))) {
            unknowns.add("链路未到达 Repository/DAO 边界，可能是工具类、纯计算逻辑或调用未被静态解析");
        }

        return new BusinessChain(feature, root, List.copyOf(nodeById.values()),
                List.copyOf(edges), List.copyOf(unknowns), Instant.now());
    }

    // ==================== 功能匹配 ====================

    private double score(EntryPoint entry, String feature) {
        double score = 0;
        String method = entry.name().toLowerCase(Locale.ROOT);
        String owner = entry.ownerName().toLowerCase(Locale.ROOT);
        String pkg = entry.packageName() == null ? "" : entry.packageName().toLowerCase(Locale.ROOT);

        if (method.equals(feature)) {
            score = 1.0;
        } else if (method.contains(feature)) {
            score = Math.max(score, 0.8);
        }
        if (owner.contains(feature)) {
            score = Math.max(score, 0.6);
        }
        if (pkg.contains(feature)) {
            score = Math.max(score, 0.3);
        }
        return score;
    }

    // ==================== 节点分类 ====================
    // ==================== 节点分类 ====================

    private String classify(ChainNode node) {
        String simple = node.ownerName();
        if (simple.endsWith("Repository") || simple.endsWith("Dao") || simple.endsWith("Mapper")) {
            return BusinessChainNode.KIND_REPOSITORY;
        }
        String pkg = node.packageName() == null ? "" : node.packageName().toLowerCase(Locale.ROOT);
        if (pkg.contains("repository") || pkg.contains("dao") || pkg.contains("mapper")) {
            return BusinessChainNode.KIND_REPOSITORY;
        }
        if (pkg.contains("controller")) {
            return BusinessChainNode.KIND_CONTROLLER;
        }
        // 其余默认归为 service 层
        return BusinessChainNode.KIND_SERVICE;
    }

    // ==================== 相关测试发现 ====================

    private List<BusinessChainNode> findRelatedTests(String root, Iterable<BusinessChainNode> chainNodes,
                                                     Set<String> chainClassNames) {
        List<BusinessChainNode> tests = new ArrayList<>();
        Path testRoot = Path.of(root, "src", "test");
        if (!Files.isDirectory(testRoot)) {
            return tests;
        }
        // 收集链路上所有类的简单名，用于匹配测试文件名
        Set<String> targetNames = new HashSet<>(chainClassNames);
        for (BusinessChainNode n : chainNodes) {
            String full = n.name();
            if (full != null && full.contains(".")) {
                targetNames.add(full.substring(0, full.indexOf('.')));
            }
        }

        try (var stream = Files.walk(testRoot)) {
            stream.filter(Files::isRegularFile)
                    .filter(p -> p.toString().endsWith(".java"))
                    .forEach(file -> {
                        String name = file.getFileName().toString();
                        String base = name.substring(0, name.length() - ".java".length());
                        // 命名约定匹配：XxxTest / XxxTests / XxxIT
                        boolean matched = targetNames.stream().anyMatch(target ->
                                base.equals(target + "Test") || base.equals(target + "Tests")
                                        || base.equals(target + "IT") || base.equals(target + "Tests")
                                        || base.startsWith(target + "Test"));
                        if (matched) {
                            String relative = Path.of(root).relativize(file).toString().replace('\\', '/');
                            tests.add(new BusinessChainNode(
                                    "test:" + relative, BusinessChainNode.KIND_TEST,
                                    base, relative, 1,
                                    BusinessChainNode.CONFIDENCE_CONFIRMED,
                                    "相关测试（命名匹配）"));
                        }
                    });
        } catch (IOException e) {
            log.debug("扫描测试目录失败: {}", testRoot, e);
        }
        return tests;
    }

    // ==================== 辅助 ====================

    private static void putNode(Map<String, BusinessChainNode> nodeById, BusinessChainNode node) {
        nodeById.putIfAbsent(node.id(), node);
    }

    private static BusinessChain empty(String feature, String root, List<String> unknowns) {
        return new BusinessChain(feature, root, List.of(), List.of(), unknowns, Instant.now());
    }
}
