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
 * M6-02：业务链理解测试。
 */
class BusinessChainServiceTest {

    @TempDir
    Path workspace;

    private final BusinessChainService service = new BusinessChainService(
            new MethodCallGraphService(new CodeIndexService(new LightweightCodeIndexer())));

    @Test
    void buildsChainFromControllerToRepository() throws IOException {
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
                }
                """);
        write("src/main/java/com/demo/repository/OrderRepository.java", """
                package com.demo.repository;

                public class OrderRepository {
                    public void query() {
                    }
                }
                """);

        BusinessChain chain = service.analyze(workspace, "order");

        assertFalse(chain.nodes().isEmpty());
        // 存在 HTTP 节点
        assertTrue(chain.nodes().stream().anyMatch(n -> "http".equals(n.kind())));
        BusinessChainNode http = chain.nodes().stream()
                .filter(n -> "http".equals(n.kind())).findFirst().orElseThrow();
        assertEquals("GET /api/orders/list", http.name());
        // 存在 Controller、Service、Repository 节点
        assertTrue(chain.nodes().stream().anyMatch(n -> "controller".equals(n.kind())));
        assertTrue(chain.nodes().stream().anyMatch(n -> "service".equals(n.kind())));
        assertTrue(chain.nodes().stream().anyMatch(n -> "repository".equals(n.kind())));
        // 每个节点都带文件路径
        assertTrue(chain.nodes().stream().allMatch(n -> n.file() != null && !n.file().isBlank()));
    }

    @Test
    void returnsUnknownWhenFeatureDoesNotMatch() throws IOException {
        write("src/main/java/com/demo/controller/OrderController.java", """
                package com.demo.controller;

                public class OrderController {
                    public void list() {
                    }
                }
                """);

        BusinessChain chain = service.analyze(workspace, "nonexistent");

        assertTrue(chain.nodes().isEmpty());
        assertFalse(chain.unknowns().isEmpty());
    }

    @Test
    void findsRelatedTestsByNamingConvention() throws IOException {
        write("src/main/java/com/demo/controller/OrderController.java", """
                package com.demo.controller;

                public class OrderController {
                    public void list() {
                    }
                }
                """);
        write("src/test/java/com/demo/controller/OrderControllerTest.java", """
                package com.demo.controller;

                public class OrderControllerTest {
                }
                """);

        BusinessChain chain = service.analyze(workspace, "order");

        assertTrue(chain.nodes().stream().anyMatch(n -> "test".equals(n.kind())));
    }

    @Test
    void marksPossibleRelatedWhenOnlyPackageMatches() throws IOException {
        // 类名 OrderApi 不含 “controller”，只有包名 com.demo.controller 命中，
        // 匹配分较低，节点应标记为 possible 而非 confirmed
        write("src/main/java/com/demo/controller/OrderApi.java", """
                package com.demo.controller;

                public class OrderApi {
                    public void list() {
                    }
                }
                """);

        BusinessChain chain = service.analyze(workspace, "controller");

        assertTrue(chain.nodes().stream()
                .filter(n -> "controller".equals(n.kind()))
                .anyMatch(n -> n.confidence() == BusinessChainNode.CONFIDENCE_POSSIBLE));
    }

    private void write(String relative, String content) throws IOException {
        Path path = workspace.resolve(relative);
        Files.createDirectories(path.getParent());
        Files.writeString(path, content);
    }
}
