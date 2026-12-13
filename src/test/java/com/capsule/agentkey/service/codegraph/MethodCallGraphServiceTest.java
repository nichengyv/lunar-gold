package com.capsule.agentkey.service.codegraph;

import com.capsule.agentkey.service.codegraph.MethodCallGraphService.FileChain;
import com.capsule.agentkey.service.codegraph.MethodCallGraphService.MethodTrace;
import com.capsule.agentkey.service.codegraph.MethodCallGraphService.TypeMethods;
import com.capsule.agentkey.service.index.CodeIndexService;
import com.capsule.agentkey.service.index.LightweightCodeIndexer;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** 方法清单、上下游边界、方向与缓存失效。 */
class MethodCallGraphServiceTest {

    @TempDir
    Path workspace;

    private final MethodCallGraphService service =
            new MethodCallGraphService(new CodeIndexService(new LightweightCodeIndexer()));

    @Test
    void listsMethodsAndTracesBothDirections() throws IOException {
        writeFixture();

        TypeMethods methods = service.methods(workspace.toString(), "com.demo.Service");

        assertEquals(2, methods.methods().size());
        MethodCallGraphService.MethodSummary run = methods.methods().stream()
                .filter(method -> "run".equals(method.name()))
                .findFirst()
                .orElseThrow();
        assertEquals(1, run.inbound());
        assertEquals(1, run.outbound());
        assertEquals("src/main/java/com/demo/Service.java", run.file());

        MethodTrace both = service.trace(workspace.toString(), run.id(), "both", 1, 20);
        assertEquals(List.of("Service", "App", "Service"),
                both.nodes().stream().map(MethodCallGraphService.TraceNode::ownerName).toList());
        assertEquals(2, both.edges().size());
        assertFalse(both.truncated());

        MethodTrace up = service.trace(workspace.toString(), run.id(), "up", 4, 20);
        assertEquals(List.of(run.id(), "m:com.demo.App#start()"),
                up.nodes().stream().map(MethodCallGraphService.TraceNode::id).toList());
        MethodTrace down = service.trace(workspace.toString(), run.id(), "down", 4, 20);
        assertEquals(List.of(run.id(), "m:com.demo.Service#helper()"),
                down.nodes().stream().map(MethodCallGraphService.TraceNode::id).toList());
    }

    @Test
    void boundsTraceAndRejectsUnknownRoot() throws IOException {
        writeFixture();
        String root = "m:com.demo.Service#run()";

        MethodTrace bounded = service.trace(workspace.toString(), root, "both", 99, 2);

        assertEquals(2, bounded.nodes().size());
        assertTrue(bounded.truncated());
        assertEquals(0, service.trace(workspace.toString(), "m:missing#x()", "both", 2, 20).nodes().size());
    }

    @Test
    void invalidatesAssembledGraphWhenFilesChange() throws IOException {
        writeFixture();
        assertEquals(2, service.methods(workspace.toString(), "com.demo.Service").methods().size());

        write("src/main/java/com/demo/Service.java", """
                package com.demo;

                public class Service {
                    public void run() {
                        helper();
                        added();
                    }

                    public void helper() {
                    }

                    public void added() {
                    }
                }
                """);

        assertEquals(3, service.methods(workspace.toString(), "com.demo.Service").methods().size());

        Files.delete(workspace.resolve("src/main/java/com/demo/Service.java"));
        assertEquals(0, service.methods(workspace.toString(), "com.demo.Service").methods().size());
        assertEquals(0, service.trace(workspace.toString(), "m:com.demo.Service#run()", "both", 1, 20)
                .nodes().size());
    }

    @Test
    void buildsFileChainFromControllerEntriesAndClassMethods() throws IOException {
        writeFixture();
        write("src/main/java/com/demo/web/controller/OrderController.java", """
                package com.demo.web.controller;

                public class OrderController {
                    private final OrderRepository repo = new OrderRepository();

                    public void list() {
                        repo.find();
                    }

                    public void get() {
                        repo.find();
                    }
                }

                class OrderRepository {
                    void find() {
                    }
                }
                """);

        FileChain controller = service.fileChain(workspace.toString(),
                "src/main/java/com/demo/web/controller/OrderController.java", null, 8, 300, 8);
        assertEquals("entry", controller.mode());
        assertEquals("com.demo.web.controller.OrderController", controller.type());
        assertEquals(List.of("m:com.demo.web.controller.OrderController#get()",
                        "m:com.demo.web.controller.OrderController#list()"),
                controller.nodes().stream().filter(node -> node.depth() == 0)
                        .map(MethodCallGraphService.ChainNode::id).toList());
        assertTrue(controller.nodes().stream().anyMatch(node -> node.boundary() && node.depth() == 1));

        FileChain plain = service.fileChain(workspace.toString(),
                "src/main/java/com/demo/Service.java", null, 8, 300, 8);
        assertEquals("method", plain.mode());
        assertEquals(2, plain.nodes().size());

        FileChain filtered = service.fileChain(workspace.toString(),
                "src/main/java/com/demo/Service.java", "run", 8, 300, 8);
        assertEquals(List.of("m:com.demo.Service#run()", "m:com.demo.Service#helper()"),
                filtered.nodes().stream().map(MethodCallGraphService.ChainNode::id).toList());

        FileChain missing = service.fileChain(workspace.toString(), "src/main/java/com/demo/Nope.java",
                null, 8, 300, 8);
        assertEquals("none", missing.mode());
        assertEquals(0, missing.nodes().size());
    }

    @Test
    void bridgesFrontendLiteralCallsToControllerAndRepository() throws IOException {
        write("src/main/java/com/demo/web/controller/OrderController.java", """
                package com.demo.web.controller;

                import org.springframework.web.bind.annotation.*;

                @RestController
                @RequestMapping("/api/orders")
                public class OrderController {
                    private final OrderService orderService = new OrderService();

                    @GetMapping
                    public String list() {
                        return orderService.list();
                    }

                    @GetMapping("/{id}")
                    public String get() {
                        return orderService.get();
                    }

                    @PostMapping
                    public String create() {
                        return orderService.create();
                    }
                }
                """);
        write("src/main/java/com/demo/web/controller/OrderService.java", """
                package com.demo.web.controller;

                public class OrderService {
                    private final OrderRepository repo = new OrderRepository();

                    public String list() {
                        return repo.find();
                    }

                    public String get() {
                        return repo.find();
                    }

                    public String create() {
                        return repo.find();
                    }
                }

                class OrderRepository {
                    String find() {
                        return "";
                    }
                }
                """);
        write("src/api/orders.ts", """
                export function loadOrders() {
                  return http.get('/api/orders');
                }

                export function getOrder() {
                  return http.get('/api/orders/42');
                }

                export function createOrder() {
                  return http.post('/api/orders', {});
                }

                export function missing() {
                  return http.get('/api/missing');
                }
                """);

        FileChain chain = service.fileChain(workspace.toString(), "src/api/orders.ts", null, 8, 300, 8);

        assertEquals("frontend", chain.mode());
        assertEquals(1, chain.unmatchedRoutes());
        assertEquals(4, chain.nodes().stream().filter(node -> "frontend".equals(node.kind())).count());
        assertEquals(3, chain.edges().stream().filter(edge -> "route".equals(edge.kind())).count());
        assertTrue(chain.nodes().stream().anyMatch(node ->
                "m:com.demo.web.controller.OrderController#get()".equals(node.id()) && node.depth() == 1));
        assertTrue(chain.nodes().stream().anyMatch(node ->
                "OrderRepository".equals(node.ownerName()) && node.boundary()));
        assertTrue(chain.nodes().stream().anyMatch(node ->
                "loadOrders".equals(node.name()) && node.depth() == 0));
    }

    private void writeFixture() throws IOException {
        write("src/main/java/com/demo/App.java", """
                package com.demo;

                public class App {
                    private final Service service = new Service();

                    public void start() {
                        service.run();
                    }
                }
                """);
        write("src/main/java/com/demo/Service.java", """
                package com.demo;

                public class Service {
                    public void run() {
                        helper();
                    }

                    public void helper() {
                    }
                }
                """);
    }

    private void write(String relative, String content) throws IOException {
        Path path = workspace.resolve(relative);
        Files.createDirectories(path.getParent());
        Files.writeString(path, content);
    }
}
