package com.capsule.agentkey.service.onboarding;

import com.capsule.agentkey.service.codegraph.MethodCallGraphService;
import com.capsule.agentkey.service.index.CodeIndexService;
import com.capsule.agentkey.service.index.LightweightCodeIndexer;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * M6-03：修改定位测试。
 */
class ModificationScopeServiceTest {

    @TempDir
    Path workspace;

    private final ModificationScopeService service = new ModificationScopeService(
            new BusinessChainService(new MethodCallGraphService(new CodeIndexService(new LightweightCodeIndexer()))),
            new MethodCallGraphService(new CodeIndexService(new LightweightCodeIndexer())));

    @Test
    void classifiesNodesByModificationIntent() throws IOException {
        writeFixture();

        ModificationScope scope = service.analyze(workspace, "order", "修改 findAll 分页逻辑");

        // 必须修改：OrderService.findAll 命中 findall
        assertTrue(scope.items().stream()
                .filter(i -> i.category() == ModificationCategory.MUST_MODIFY)
                .anyMatch(i -> i.name().contains("findAll")));

        // 影响调用方：OrderController.listOrders 调用了 findAll
        assertTrue(scope.items().stream()
                .filter(i -> i.category() == ModificationCategory.AFFECTS_CALLERS)
                .anyMatch(i -> i.name().contains("listOrders")));

        // 可复用：OrderService.findById 与 findAll 共享 find 前缀
        assertTrue(scope.items().stream()
                .filter(i -> i.category() == ModificationCategory.REUSABLE)
                .anyMatch(i -> i.name().contains("findById")));

        // 需补测试：OrderServiceTest
        assertTrue(scope.items().stream()
                .filter(i -> i.category() == ModificationCategory.NEEDS_TEST)
                .anyMatch(i -> i.name().contains("OrderServiceTest")));

        // 仅经过：OrderRepository.query
        assertTrue(scope.items().stream()
                .filter(i -> i.category() == ModificationCategory.PASS_THROUGH)
                .anyMatch(i -> i.name().contains("query")));

        // 每个 item 都带文件路径
        assertTrue(scope.items().stream().allMatch(i -> i.file() != null && !i.file().isBlank()));
    }

    @Test
    void returnsUnknownWhenIntentDoesNotMatch() throws IOException {
        writeFixture();

        // 用不匹配任何 Controller 的 feature，链路为空 → 返回 unknowns
        ModificationScope scope = service.analyze(workspace, "nonexistent_feature_xyz", "完全不相关的意图");

        assertTrue(scope.items().isEmpty());
        assertFalse(scope.unknowns().isEmpty());
    }

    @Test
    void returnsUnknownWhenIntentIsEmpty() throws IOException {
        writeFixture();

        ModificationScope scope = service.analyze(workspace, "order", "");

        assertTrue(scope.items().isEmpty());
        assertFalse(scope.unknowns().isEmpty());
    }

    @Test
    void ordersItemsByCategoryPriority() throws IOException {
        writeFixture();

        ModificationScope scope = service.analyze(workspace, "order", "修改 findAll");

        int lastOrder = -1;
        for (ModificationScopeItem item : scope.items()) {
            int order = switch (item.category()) {
                case MUST_MODIFY -> 0;
                case AFFECTS_CALLERS -> 1;
                case NEEDS_TEST -> 2;
                case REUSABLE -> 3;
                case PASS_THROUGH -> 4;
            };
            assertTrue(order >= lastOrder, "分类顺序错误: " + item.category());
            lastOrder = order;
        }
    }

    private void writeFixture() throws IOException {
        write("src/main/java/com/demo/controller/OrderController.java", """
                package com.demo.controller;

                import com.demo.service.OrderService;
                import org.springframework.web.bind.annotation.GetMapping;
                import org.springframework.web.bind.annotation.RequestMapping;
                import org.springframework.web.bind.annotation.RestController;

                @RestController
                @RequestMapping("/api/orders")
                public class OrderController {
                    private final OrderService orderService = new OrderService();

                    @GetMapping("/list")
                    public void listOrders() {
                        orderService.findAll();
                    }

                    @GetMapping("/{id}")
                    public void getOrder() {
                        orderService.findById();
                    }
                }
                """);
        write("src/main/java/com/demo/service/OrderService.java", """
                package com.demo.service;

                import com.demo.repository.OrderRepository;

                public class OrderService {
                    private final OrderRepository repository = new OrderRepository();

                    public void findAll() {
                        repository.query();
                    }

                    public void findById() {
                        repository.query();
                    }
                }
                """);
        write("src/main/java/com/demo/repository/OrderRepository.java", """
                package com.demo.repository;

                public class OrderRepository {
                    public void query() {
                    }
                }
                """);
        write("src/test/java/com/demo/service/OrderServiceTest.java", """
                package com.demo.service;

                public class OrderServiceTest {
                }
                """);
    }

    private void write(String relative, String content) throws IOException {
        Path path = workspace.resolve(relative);
        Files.createDirectories(path.getParent());
        Files.writeString(path, content);
    }
}
