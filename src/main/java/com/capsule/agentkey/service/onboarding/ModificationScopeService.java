package com.capsule.agentkey.service.onboarding;

import com.capsule.agentkey.service.codegraph.MethodCallGraphService;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;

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
import java.util.stream.Collectors;

/**
 * M6-03：修改定位。
 *
 * <p>给定业务链（M6-02 产出）与修改意图，把链路上每个节点分类为：
 * 必须修改 / 仅经过 / 可复用 / 需补测试 / 影响调用方。
 * 只输出修改范围表，不直接改代码。</p>
 *
 * <p>分类规则（确定性，不依赖模型）：</p>
 * <ul>
 *   <li>必须修改：节点名/签名命中意图关键词</li>
 *   <li>影响调用方：调用了「必须修改」节点的上游节点</li>
 *   <li>需补测试：覆盖「必须修改」或「影响调用方」节点的测试</li>
 *   <li>可复用：与目标方法共享动词前缀、但非直接目标的相似实现</li>
 *   <li>仅经过：其余链路节点</li>
 * </ul>
 */
@Service
@Slf4j
public class ModificationScopeService {

    private static final Set<String> STOPWORDS = Set.of(
            "的", "了", "是", "在", "和", "与", "或", "给", "把", "被", "让", "使",
            "将", "为", "对", "由", "从", "到", "向", "于", "中", "上", "下", "里",
            "一个", "一下", "这个", "那个", "需要", "想要", "希望", "请", "帮",
            "the", "a", "an", "to", "of", "in", "on", "for", "with", "and", "or",
            "is", "are", "be", "by", "from", "at", "as", "into", "this", "that",
            "please", "need", "want", "would", "should", "could", "can", "may", "i");

    private final BusinessChainService businessChainService;
    private final MethodCallGraphService methodCallGraphService;

    public ModificationScopeService(BusinessChainService businessChainService,
                                    MethodCallGraphService methodCallGraphService) {
        this.businessChainService = businessChainService;
        this.methodCallGraphService = methodCallGraphService;
    }

    /**
     * 分析修改范围。
     *
     * @param repoRoot 仓库根路径
     * @param feature  功能名（用于生成业务链）
     * @param intent   修改意图，如 “给 chat 接口增加限流”“修改 SSE 心跳间隔”
     */
    public ModificationScope analyze(Path repoRoot, String feature, String intent) {
        String root = repoRoot.toAbsolutePath().normalize().toString();
        String normalizedIntent = intent == null ? "" : intent.trim();
        if (normalizedIntent.isEmpty()) {
            return new ModificationScope(feature, root, normalizedIntent, List.of(),
                    List.of("修改意图为空"), Instant.now());
        }

        BusinessChain chain = businessChainService.analyze(repoRoot, feature);
        if (chain.nodes().isEmpty()) {
            List<String> unknowns = new ArrayList<>();
            unknowns.add("业务链为空，无法定位修改范围");
            unknowns.addAll(chain.unknowns());
            return new ModificationScope(feature, root, normalizedIntent, List.of(), unknowns, Instant.now());
        }

        Set<String> intentKeywords = extractKeywords(normalizedIntent);
        // 功能名也作为匹配关键词，但权重低于意图关键词：
        // 意图命中 → 0.5（MUST_MODIFY），仅功能命中 → 0.25（不够 MUST_MODIFY，可作为调用方被识别）
        String featureKeyword = (feature == null || feature.isBlank()) ? null
                : feature.trim().toLowerCase(Locale.ROOT);
        Set<String> allKeywords = new HashSet<>(intentKeywords);
        if (featureKeyword != null) {
            allKeywords.add(featureKeyword);
        }
        if (allKeywords.isEmpty()) {
            return new ModificationScope(feature, root, normalizedIntent, List.of(),
                    List.of("无法从修改意图中提取关键词"), Instant.now());
        }

        // 建立节点索引
        Map<String, BusinessChainNode> nodeById = new HashMap<>();
        for (BusinessChainNode n : chain.nodes()) {
            nodeById.put(n.id(), n);
        }

        // 建立调用邻接表：calls 边 from -> to
        Map<String, List<String>> callersOf = new HashMap<>(); // to -> list of from
        Map<String, List<String>> calleesOf = new HashMap<>(); // from -> list of to
        for (BusinessChainEdge e : chain.edges()) {
            if (!BusinessChainEdge.KIND_CALLS.equals(e.kind())) {
                continue;
            }
            calleesOf.computeIfAbsent(e.from(), k -> new ArrayList<>()).add(e.to());
            callersOf.computeIfAbsent(e.to(), k -> new ArrayList<>()).add(e.from());
        }

        // 预扫描：意图关键词是否命中了任何非测试节点？
        // 命中 → 以意图为主，feature 仅作弱提示；未命中 → feature 对 Controller 节点加权（接口级意图）
        boolean intentMatchedAny = false;
        for (BusinessChainNode node : chain.nodes()) {
            if (BusinessChainNode.KIND_TEST.equals(node.kind())) {
                continue;
            }
            if (intentRelevance(node, intentKeywords) >= 0.5) {
                intentMatchedAny = true;
                break;
            }
        }
        boolean boostControllersByFeature = !intentMatchedAny && featureKeyword != null;

        // 第一轮：识别必须修改节点
        Map<String, ModificationScopeItem> items = new LinkedHashMap<>();
        Set<String> mustModifyIds = new HashSet<>();
        for (BusinessChainNode node : chain.nodes()) {
            if (BusinessChainNode.KIND_TEST.equals(node.kind())) {
                continue; // 测试节点后面单独分类
            }
            double relevance = computeRelevance(node, intentKeywords, featureKeyword, boostControllersByFeature);
            if (relevance >= 0.5) {
                mustModifyIds.add(node.id());
                items.put(node.id(), new ModificationScopeItem(
                        node.id(), node.name(), node.kind(), node.file(), node.line(),
                        ModificationCategory.MUST_MODIFY,
                        "节点命中意图关键词: " + matchedKeywords(node, allKeywords),
                        relevance));
            }
        }

        if (mustModifyIds.isEmpty()) {
            return new ModificationScope(feature, root, normalizedIntent, List.of(),
                    List.of("未找到与意图匹配的必须修改节点（意图关键词: " + allKeywords + "）"),
                    Instant.now());
        }

        // 第二轮：识别影响调用方（调用了 must-modify 节点的上游）
        Set<String> affectsCallerIds = new HashSet<>();
        for (String mustId : mustModifyIds) {
            for (String callerId : callersOf.getOrDefault(mustId, List.of())) {
                if (mustModifyIds.contains(callerId) || affectsCallerIds.contains(callerId)) {
                    continue;
                }
                BusinessChainNode caller = nodeById.get(callerId);
                if (caller == null || BusinessChainNode.KIND_TEST.equals(caller.kind())) {
                    continue;
                }
                affectsCallerIds.add(callerId);
                items.put(callerId, new ModificationScopeItem(
                        caller.id(), caller.name(), caller.kind(), caller.file(), caller.line(),
                        ModificationCategory.AFFECTS_CALLERS,
                        "调用了必须修改节点，可能受接口变更影响",
                        0.8));
            }
        }

        // 第三轮：识别可复用实现（与 must-modify 共享动词前缀的同层方法）
        Set<String> mustModifyNames = mustModifyIds.stream()
                .map(id -> nodeById.get(id).name().toLowerCase(Locale.ROOT))
                .collect(Collectors.toSet());
        Set<String> reusableIds = new HashSet<>();
        for (BusinessChainNode node : chain.nodes()) {
            if (mustModifyIds.contains(node.id()) || affectsCallerIds.contains(node.id())
                    || BusinessChainNode.KIND_TEST.equals(node.kind())
                    || BusinessChainNode.KIND_HTTP.equals(node.kind())) {
                continue;
            }
            String lowerName = node.name().toLowerCase(Locale.ROOT);
            if (sharesVerbPrefix(lowerName, mustModifyNames)) {
                reusableIds.add(node.id());
                items.put(node.id(), new ModificationScopeItem(
                        node.id(), node.name(), node.kind(), node.file(), node.line(),
                        ModificationCategory.REUSABLE,
                        "与目标方法共享动词前缀，可参考其实现模式",
                        0.5));
            }
        }

        // 第四轮：识别需补测试（测试节点对应 must-modify 或 affects-callers）
        Set<String> needsTestIds = new HashSet<>();
        Set<String> targetSimpleNames = new HashSet<>();
        for (String id : mustModifyIds) {
            targetSimpleNames.add(simpleName(nodeById.get(id).name()));
        }
        for (String id : affectsCallerIds) {
            targetSimpleNames.add(simpleName(nodeById.get(id).name()));
        }
        for (BusinessChainNode node : chain.nodes()) {
            if (!BusinessChainNode.KIND_TEST.equals(node.kind())) {
                continue;
            }
            String testBase = simpleName(node.name());
            boolean matches = targetSimpleNames.stream().anyMatch(target ->
                    testBase.equals(target + "Test") || testBase.equals(target + "Tests")
                            || testBase.equals(target + "IT") || testBase.startsWith(target + "Test"));
            if (matches) {
                needsTestIds.add(node.id());
                items.put(node.id(), new ModificationScopeItem(
                        node.id(), node.name(), node.kind(), node.file(), node.line(),
                        ModificationCategory.NEEDS_TEST,
                        "覆盖了必须修改或影响调用方节点，需同步更新测试",
                        0.9));
            }
        }

        // 第五轮：其余节点归为仅经过
        for (BusinessChainNode node : chain.nodes()) {
            if (items.containsKey(node.id())) {
                continue;
            }
            items.put(node.id(), new ModificationScopeItem(
                    node.id(), node.name(), node.kind(), node.file(), node.line(),
                    ModificationCategory.PASS_THROUGH,
                    "在链路中但不涉及本次修改",
                    1.0));
        }

        // 排序：必须修改 → 影响调用方 → 需补测试 → 可复用 → 仅经过
        List<ModificationScopeItem> sorted = new ArrayList<>(items.values());
        sorted.sort(Comparator
                .comparingInt((ModificationScopeItem item) -> categoryOrder(item.category()))
                .thenComparing(ModificationScopeItem::name));

        List<String> unknowns = new ArrayList<>(chain.unknowns());
        if (affectsCallerIds.isEmpty()) {
            unknowns.add("未识别到链内调用方；接口变更的外部影响需另行评估");
        }

        return new ModificationScope(feature, root, normalizedIntent, sorted, unknowns, Instant.now());
    }

    // ==================== 意图关键词提取 ====================

    private Set<String> extractKeywords(String intent) {
        // 按空白与标点切分，保留中英文混合片段
        String[] tokens = intent.toLowerCase(Locale.ROOT).split("[\\s\\p{Punct}，。、；：！？（）【】《》\"'`]+");
        Set<String> keywords = new HashSet<>();
        for (String token : tokens) {
            if (token.isBlank() || STOPWORDS.contains(token)) {
                continue;
            }
            // 中文：按 2-gram 切分，避免单字噪声
            if (isMostlyCjk(token)) {
                for (int i = 0; i + 2 <= token.length(); i += 1) {
                    String gram = token.substring(i, i + 2);
                    if (!STOPWORDS.contains(gram)) {
                        keywords.add(gram);
                    }
                }
                keywords.add(token);
            } else if (token.length() >= 2) {
                keywords.add(token);
            }
        }
        return keywords;
    }

    private static boolean isMostlyCjk(String s) {
        int cjk = 0;
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if ((c >= 0x4E00 && c <= 0x9FFF) || (c >= 0x3400 && c <= 0x4DBF)) {
                cjk++;
            }
        }
        return cjk > s.length() / 2;
    }

    // ==================== 相关性计算 ====================

    private double computeRelevance(BusinessChainNode node, Set<String> intentKeywords,
                                    String featureKeyword, boolean boostControllersByFeature) {
        String name = node.name().toLowerCase(Locale.ROOT);
        String detail = node.detail() == null ? "" : node.detail().toLowerCase(Locale.ROOT);
        double score = intentRelevance(node, intentKeywords);
        // feature 关键词
        if (featureKeyword != null) {
            boolean isApiSurface = BusinessChainNode.KIND_CONTROLLER.equals(node.kind())
                    || BusinessChainNode.KIND_HTTP.equals(node.kind());
            double featureWeight = (boostControllersByFeature && isApiSurface) ? 0.5 : 0.25;
            if (name.contains(featureKeyword)) {
                score += featureWeight;
            }
            if (detail.contains(featureKeyword)) {
                score += featureWeight * 0.5;
            }
        }
        return Math.min(1.0, score);
    }

    /** 仅意图关键词的相关性（不含 feature）。 */
    private double intentRelevance(BusinessChainNode node, Set<String> intentKeywords) {
        String name = node.name().toLowerCase(Locale.ROOT);
        String detail = node.detail() == null ? "" : node.detail().toLowerCase(Locale.ROOT);
        double score = 0;
        for (String kw : intentKeywords) {
            if (name.contains(kw)) {
                score += 0.5;
            }
            if (detail.contains(kw)) {
                score += 0.25;
            }
        }
        return score;
    }

    private String matchedKeywords(BusinessChainNode node, Set<String> keywords) {
        String name = node.name().toLowerCase(Locale.ROOT);
        String detail = node.detail() == null ? "" : node.detail().toLowerCase(Locale.ROOT);
        return keywords.stream()
                .filter(kw -> name.contains(kw) || detail.contains(kw))
                .collect(Collectors.joining(", "));
    }

    // ==================== 可复用判定 ====================

    private boolean sharesVerbPrefix(String lowerName, Set<String> mustModifyNames) {
        // 取方法名（最后一段），与目标方法比较公共前缀长度
        String method = methodPart(lowerName);
        if (method.length() < 3) {
            return false;
        }
        for (String mustName : mustModifyNames) {
            String mustMethod = methodPart(mustName);
            if (mustMethod.length() < 3) {
                continue;
            }
            int common = commonPrefixLength(method, mustMethod);
            if (common >= 4 && !method.equals(mustMethod)) {
                return true;
            }
        }
        return false;
    }

    private static int commonPrefixLength(String a, String b) {
        int len = Math.min(a.length(), b.length());
        int i = 0;
        while (i < len && a.charAt(i) == b.charAt(i)) {
            i++;
        }
        return i;
    }

    private static String methodPart(String dottedName) {
        int dot = dottedName.lastIndexOf('.');
        return dot < 0 ? dottedName : dottedName.substring(dot + 1);
    }

    private static String simpleName(String dottedName) {
        int dot = dottedName.indexOf('.');
        return dot < 0 ? dottedName : dottedName.substring(0, dot);
    }

    private static int categoryOrder(ModificationCategory category) {
        return switch (category) {
            case MUST_MODIFY -> 0;
            case AFFECTS_CALLERS -> 1;
            case NEEDS_TEST -> 2;
            case REUSABLE -> 3;
            case PASS_THROUGH -> 4;
        };
    }
}
