package com.capsule.agentkey.service.onboarding;

import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.UUID;

/**
 * M6-04：修改计划生成。
 *
 * <p>从 M6-03 的修改范围表 + 修改意图，生成带 file:line 锚点的修改步骤。
 * 每个步骤可直接 apply，变更位置精确可查。</p>
 *
 * <p>代码生成采用意图关键词模板（限流/事务/缓存/日志等），无法匹配时产出带 TODO 标记的注释块，
 * 确保 apply 一定产出真实、可定位的 diff，而不是空计划。</p>
 */
@Service
@Slf4j
public class ModificationPlanService {

    private final ModificationScopeService modificationScopeService;

    public ModificationPlanService(ModificationScopeService modificationScopeService) {
        this.modificationScopeService = modificationScopeService;
    }

    /** 基于已有的 scope 生成计划。 */
    public ModificationPlan plan(ModificationScope scope) {
        Path repoRoot = Path.of(scope.repoRoot());
        List<ModificationStep> steps = new ArrayList<>();
        int seq = 0;
        for (ModificationScopeItem item : scope.items()) {
            if (item.category() != ModificationCategory.MUST_MODIFY) {
                continue;
            }
            if (BusinessChainNode.KIND_HTTP.equals(item.kind())
                    || BusinessChainNode.KIND_TEST.equals(item.kind())) {
                continue;
            }
            ModificationStep step = generateStep(repoRoot, scope, item, seq++);
            if (step != null) {
                steps.add(step);
            }
        }
        return new ModificationPlan(UUID.randomUUID().toString(),
                scope.feature(), scope.intent(), steps, Instant.now());
    }

    /** 从功能名 + 意图直接生成计划（内部先走 scope）。 */
    public ModificationPlan plan(Path repoRoot, String feature, String intent) {
        ModificationScope scope = modificationScopeService.analyze(repoRoot, feature, intent);
        return plan(scope);
    }

    private ModificationStep generateStep(Path repoRoot, ModificationScope scope,
                                          ModificationScopeItem item, int seq) {
        String intent = scope.intent() == null ? "" : scope.intent();
        Template template = matchTemplate(intent);

        Path file = repoRoot.resolve(item.file());
        List<String> lines = readLines(file);
        if (lines.isEmpty()) {
            return null;
        }

        int methodLine = Math.max(1, Math.min(item.line(), lines.size()));
        int targetLine = methodLine;
        String anchor = lines.get(methodLine - 1).trim();

        if (template.type() == TemplateType.ADD_ANNOTATION) {
            // 找到方法上方最近的 @XxxMapping 注解行，在其前插入新注解
            int annoLine = findAnnotationLine(lines, methodLine);
            if (annoLine > 0) {
                targetLine = annoLine;
                anchor = lines.get(annoLine - 1).trim();
            }
        } else if (template.type() == TemplateType.ADD_LOG) {
            // 在方法体首行插入日志（方法签名下一行）
            targetLine = methodLine + 1;
            if (targetLine <= lines.size()) {
                anchor = lines.get(targetLine - 1).trim();
            }
        }

        return new ModificationStep(
                "step-" + seq, item.file(), ModificationStepKind.INSERT_BEFORE_LINE,
                targetLine, anchor, template.content(),
                "意图「" + intent + "」匹配模板: " + template.label()
                        + "（节点: " + item.name() + "）",
                template.confidence());
    }

    /** 从方法行向上扫描，找到最近的 @XxxMapping 注解行号（1-based）。 */
    private static int findAnnotationLine(List<String> lines, int methodLine) {
        for (int i = methodLine - 1; i >= 0 && i >= methodLine - 15; i--) {
            String line = lines.get(i).trim();
            if (line.startsWith("@") && (line.contains("Mapping")
                    || line.contains("GetMapping") || line.contains("PostMapping")
                    || line.contains("PutMapping") || line.contains("DeleteMapping")
                    || line.contains("PatchMapping") || line.contains("RequestMapping"))) {
                return i + 1;
            }
            if (line.startsWith("public ") || line.startsWith("private ")
                    || line.startsWith("protected ") || line.contains(" class ")) {
                break;
            }
        }
        return -1;
    }

    private static List<String> readLines(Path file) {
        try {
            if (!Files.isRegularFile(file)) {
                return List.of();
            }
            return Files.readAllLines(file, StandardCharsets.UTF_8);
        } catch (IOException e) {
            return List.of();
        }
    }

    // ==================== 意图模板匹配 ====================

    private enum TemplateType { ADD_ANNOTATION, ADD_LOG, TODO_MARKER }

    private record Template(TemplateType type, String label, String content, double confidence) {
    }

    private Template matchTemplate(String intent) {
        String lower = intent.toLowerCase(Locale.ROOT);
        if (lower.contains("限流") || lower.contains("ratelimit") || lower.contains("rate-limit")) {
            return new Template(TemplateType.ADD_ANNOTATION, "限流注解",
                    "@RateLimit(permits = 10, period = 60)\n", 0.6);
        }
        if (lower.contains("事务") || lower.contains("transactional") || lower.contains("transaction")) {
            return new Template(TemplateType.ADD_ANNOTATION, "事务注解",
                    "@Transactional\n", 0.8);
        }
        if (lower.contains("缓存") || lower.contains("cacheable") || lower.contains("cache")) {
            return new Template(TemplateType.ADD_ANNOTATION, "缓存注解",
                    "@Cacheable(value = \"default\")\n", 0.6);
        }
        if (lower.contains("日志") || lower.contains("log")) {
            return new Template(TemplateType.ADD_LOG, "日志埋点",
                    "log.info(\"[M6-04] " + intent.replace("\"", "'") + "\");\n", 0.7);
        }
        return new Template(TemplateType.TODO_MARKER, "TODO 标记",
                "// TODO [M6-04] 实现: " + intent + "\n", 0.3);
    }
}
