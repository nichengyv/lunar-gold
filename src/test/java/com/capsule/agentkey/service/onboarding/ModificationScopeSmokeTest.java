package com.capsule.agentkey.service.onboarding;

import com.capsule.agentkey.service.codegraph.MethodCallGraphService;
import com.capsule.agentkey.service.index.CodeIndexService;
import com.capsule.agentkey.service.index.LightweightCodeIndexer;
import org.junit.jupiter.api.Test;

import java.nio.file.Path;
import java.util.EnumMap;
import java.util.Map;

/**
 * 真实仓库冒烟验证：对金月自身跑修改定位，确认端到端可用。
 * 不做硬断言（仓库结构会变），只打印范围表供人工核对。
 */
class ModificationScopeSmokeTest {

    private final ModificationScopeService service = new ModificationScopeService(
            new BusinessChainService(new MethodCallGraphService(new CodeIndexService(new LightweightCodeIndexer()))),
            new MethodCallGraphService(new CodeIndexService(new LightweightCodeIndexer())));

    @Test
    void analyzeCurrentRepositoryChatScope() {
        Path root = Path.of("").toAbsolutePath().normalize();
        ModificationScope scope = service.analyze(root, "chat", "给 chat 接口增加限流");

        Map<ModificationCategory, Long> counts = new EnumMap<>(ModificationCategory.class);
        for (ModificationCategory c : ModificationCategory.values()) {
            counts.put(c, 0L);
        }
        for (ModificationScopeItem item : scope.items()) {
            counts.merge(item.category(), 1L, Long::sum);
        }

        System.out.println("=== feature=chat, intent=给 chat 接口增加限流 ===");
        System.out.printf("items=%d (must=%d, affects=%d, needsTest=%d, reusable=%d, pass=%d)%n",
                scope.items().size(),
                counts.get(ModificationCategory.MUST_MODIFY),
                counts.get(ModificationCategory.AFFECTS_CALLERS),
                counts.get(ModificationCategory.NEEDS_TEST),
                counts.get(ModificationCategory.REUSABLE),
                counts.get(ModificationCategory.PASS_THROUGH));

        System.out.println("--- 必须修改 ---");
        scope.items().stream()
                .filter(i -> i.category() == ModificationCategory.MUST_MODIFY)
                .limit(15)
                .forEach(i -> System.out.printf("  %s @ %s:%d  (%s)%n",
                        i.name(), i.file(), i.line(), i.reason()));

        System.out.println("--- 影响调用方 ---");
        scope.items().stream()
                .filter(i -> i.category() == ModificationCategory.AFFECTS_CALLERS)
                .limit(10)
                .forEach(i -> System.out.printf("  %s @ %s:%d%n", i.name(), i.file(), i.line()));

        System.out.println("--- 需补测试 ---");
        scope.items().stream()
                .filter(i -> i.category() == ModificationCategory.NEEDS_TEST)
                .limit(10)
                .forEach(i -> System.out.printf("  %s @ %s:%d%n", i.name(), i.file(), i.line()));

        if (!scope.unknowns().isEmpty()) {
            System.out.println("--- unknowns ---");
            scope.unknowns().forEach(u -> System.out.println("  - " + u));
        }
    }
}
