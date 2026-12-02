package com.capsule.agentkey.service.codegraph;

import com.capsule.agentkey.service.codegraph.JavaMethodAnalyzer.FileFacts;
import com.capsule.agentkey.service.codegraph.MethodCallGraphAssembler.CallEdge;
import com.capsule.agentkey.service.codegraph.MethodCallGraphAssembler.MethodCallGraph;
import com.capsule.agentkey.service.codegraph.MethodCallGraphAssembler.MethodNode;
import com.capsule.agentkey.service.codegraph.MethodCallGraphAssembler.UnresolvedCall;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.TreeMap;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 方法调用边解析：按设计文档 §4.3 的顺序落目标，歧义/工作区外调用不建边。
 *
 * <p>金标准夹具在 {@code src/test/resources/fixtures/callgraph/}：一个可人工核对的小工程，
 * 覆盖重载、构造器、静态/静态导入、接口回退、lambda、方法引用、内部类、链式调用与无法确定接收者。
 * 期望值三份（methods/edges/unresolved）与一份统计口径，手工核对后固化。</p>
 */
class MethodCallGraphAssemblerTest {

    @Test
    void matchesGoldenFixture() throws Exception {
        Path fixture = fixtureRoot();
        Map<String, FileFacts> files = new TreeMap<>();
        try (Stream<Path> paths = Files.walk(fixture)) {
            for (Path file : paths.filter(path -> path.toString().endsWith(".java")).toList()) {
                String relative = fixture.relativize(file).toString().replace('\\', '/');
                files.put(relative, JavaMethodAnalyzer.analyze(Files.readString(file, StandardCharsets.UTF_8)));
            }
        }

        MethodCallGraph graph = MethodCallGraphAssembler.assemble(files);

        assertEquals(read(fixture, "expected-methods.txt"), methodLines(graph));
        assertEquals(read(fixture, "expected-edges.txt"), edgeLines(graph));
        assertEquals(read(fixture, "expected-unresolved.txt"), unresolvedLines(graph));
        assertEquals(read(fixture, "expected-stats.txt"), statsLines(graph));
    }

    @Test
    void resolvesOverloadByArgumentCount() {
        MethodCallGraph graph = assemble(sources(
                "com/demo/Calc.java", """
                        package com.demo;

                        public class Calc {
                            public int add(int a) {
                                return add(a, 0);
                            }

                            public int add(int a, int b) {
                                return a + b;
                            }
                        }
                        """));

        CallEdge edge = edge(graph, "m:com.demo.Calc#add(int)", "m:com.demo.Calc#add(int,int)");
        assertNotNull(edge);
        assertEquals(1.0, edge.confidence());
        assertEquals(2, edge.argCount());
        assertEquals(5, edge.line());
        assertEquals(0, graph.stats().unresolvedCalls());
    }

    @Test
    void skipsAmbiguousOverloads() {
        MethodCallGraph graph = assemble(sources(
                "com/demo/Calc.java", """
                        package com.demo;

                        public class Calc {
                            public int add(int a) {
                                return a;
                            }

                            public int add(long a) {
                                return (int) a;
                            }

                            public int use() {
                                return add(1);
                            }
                        }
                        """));

        assertTrue(graph.edges().isEmpty());
        assertEquals(1, graph.stats().unresolvedCalls());
        assertEquals("add", graph.unresolved().get(0).name());
        assertEquals("m:com.demo.Calc#use()", graph.unresolved().get(0).from());
    }

    @Test
    void prefersOverrideThenFallsBackToInterface() {
        MethodCallGraph graph = assemble(sources(
                "com/demo/Gateway.java", """
                        package com.demo;

                        public interface Gateway {
                            void pay(String id);
                        }
                        """,
                "com/demo/GatewayImpl.java", """
                        package com.demo;

                        public class GatewayImpl implements Gateway {
                            @Override
                            public void pay(String id) {
                            }

                            public void audit(String id) {
                                pay(id);
                            }
                        }
                        """,
                "com/demo/LegacyGatewayImpl.java", """
                        package com.demo;

                        public class LegacyGatewayImpl implements Gateway {
                        }
                        """,
                "com/demo/GatewayClient.java", """
                        package com.demo;

                        public class GatewayClient {
                            public void run(LegacyGatewayImpl impl) {
                                impl.pay("x");
                            }
                        }
                        """));

        CallEdge override = edge(graph, "m:com.demo.GatewayImpl#audit(String)",
                "m:com.demo.GatewayImpl#pay(String)");
        assertNotNull(override);
        assertEquals(1.0, override.confidence());

        CallEdge inferred = edge(graph, "m:com.demo.GatewayClient#run(LegacyGatewayImpl)",
                "m:com.demo.Gateway#pay(String)");
        assertNotNull(inferred);
        assertEquals(0.8, inferred.confidence());
    }

    @Test
    void resolvesSuperCallToSuperclassMethod() {
        MethodCallGraph graph = assemble(sources(
                "com/demo/Base.java", """
                        package com.demo;

                        public class Base {
                            public void handle() {
                            }
                        }
                        """,
                "com/demo/Child.java", """
                        package com.demo;

                        public class Child extends Base {
                            @Override
                            public void handle() {
                                super.handle();
                            }
                        }
                        """));

        CallEdge edge = edge(graph, "m:com.demo.Child#handle()", "m:com.demo.Base#handle()");
        assertNotNull(edge);
        assertEquals(0.8, edge.confidence());
    }

    @Test
    void resolvesStaticImports() {
        MethodCallGraph graph = assemble(sources(
                "com/demo/Product.java", """
                        package com.demo;

                        public class Product {
                            public static Product of(String name) {
                                return null;
                            }
                        }
                        """,
                "com/demo/Report.java", """
                        package com.demo;

                        import static com.demo.Product.of;

                        public class Report {
                            public Product build() {
                                return of("x");
                            }
                        }
                        """,
                "com/demo/Wild.java", """
                        package com.demo;

                        import static com.demo.Product.*;

                        public class Wild {
                            public Product build() {
                                return of("y");
                            }
                        }
                        """));

        assertNotNull(edge(graph, "m:com.demo.Report#build()", "m:com.demo.Product#of(String)"));
        assertNotNull(edge(graph, "m:com.demo.Wild#build()", "m:com.demo.Product#of(String)"));
    }

    @Test
    void handlesConstructorsAndImplicitDefault() {
        MethodCallGraph graph = assemble(sources(
                "com/demo/Value.java", """
                        package com.demo;

                        public class Value {
                            private final String text;

                            public Value(String text) {
                                this.text = text;
                            }

                            public static Value make() {
                                return new Value("x");
                            }
                        }
                        """,
                "com/demo/Empty.java", """
                        package com.demo;

                        public class Empty {
                        }
                        """,
                "com/demo/Maker.java", """
                        package com.demo;

                        public class Maker {
                            public Object make() {
                                return new Empty();
                            }
                        }
                        """));

        CallEdge edge = edge(graph, "m:com.demo.Value#make()", "m:com.demo.Value#<init>(String)");
        assertNotNull(edge);
        assertEquals(1, edge.argCount());
        assertTrue(graph.nodes().stream().noneMatch(node -> node.id().contains("Empty#<init>")));
        assertTrue(graph.unresolved().isEmpty());
    }

    @Test
    void countsExternalCallsWithoutCreatingNodes() {
        MethodCallGraph graph = assemble(sources(
                "com/demo/Service.java", """
                        package com.demo;

                        public class Service {
                            public void log(String message) {
                                System.out.println(message);
                                message.length();
                            }
                        }
                        """));

        assertEquals(1, graph.nodes().size());
        assertTrue(graph.edges().isEmpty());
        assertTrue(graph.unresolved().isEmpty());
        assertEquals(2, graph.stats().externalCalls());
    }

    @Test
    void marksMethodReferencesAsInferred() {
        MethodCallGraph graph = assemble(sources(
                "com/demo/Sink.java", """
                        package com.demo;

                        public class Sink {
                            public void run() {
                                java.util.List.of("x").forEach(this::consume);
                            }

                            private void consume(String value) {
                            }
                        }
                        """));

        CallEdge edge = edge(graph, "m:com.demo.Sink#run()", "m:com.demo.Sink#consume(String)");
        assertNotNull(edge);
        assertEquals(0.6, edge.confidence());
        assertEquals(-1, edge.argCount());
    }

    @Test
    void reportsUnresolvableReceivers() {
        MethodCallGraph graph = assemble(sources(
                "com/demo/Factory.java", """
                        package com.demo;

                        public class Factory {
                            public Object make() {
                                return null;
                            }

                            public void use(Object value) {
                                make().toString();
                            }
                        }
                        """));

        assertEquals(1, graph.stats().unresolvedCalls());
        UnresolvedCall call = graph.unresolved().get(0);
        assertEquals("toString", call.name());
        assertEquals("make()", call.receiver());
        assertEquals("m:com.demo.Factory#use(Object)", call.from());
    }

    @Test
    void isDeterministicAcrossInputOrder() {
        String service = """
                package com.demo;

                public class OrderService {
                    private final OrderRepository repository;

                    public OrderService(OrderRepository repository) {
                        this.repository = repository;
                    }

                    public void save(Object order) {
                        repository.insert(order);
                    }
                }
                """;
        String repository = """
                package com.demo;

                public class OrderRepository {
                    public void insert(Object order) {
                    }
                }
                """;

        Map<String, FileFacts> forward = new TreeMap<>();
        forward.put("com/demo/OrderService.java", JavaMethodAnalyzer.analyze(service));
        forward.put("com/demo/OrderRepository.java", JavaMethodAnalyzer.analyze(repository));

        Map<String, FileFacts> backward = new LinkedHashMap<>();
        backward.put("com/demo/OrderRepository.java", JavaMethodAnalyzer.analyze(repository));
        backward.put("com/demo/OrderService.java", JavaMethodAnalyzer.analyze(service));

        MethodCallGraph first = MethodCallGraphAssembler.assemble(forward);
        MethodCallGraph second = MethodCallGraphAssembler.assemble(backward);

        assertEquals(first.nodes(), second.nodes());
        assertEquals(first.edges(), second.edges());
        assertEquals(first.stats(), second.stats());
    }

    @Test
    void dropsEdgesWhenFileDisappears() {
        String service = """
                package com.demo;

                public class OrderService {
                    public void save(Object order) {
                        new OrderRepository().insert(order);
                    }
                }
                """;
        String repository = """
                package com.demo;

                public class OrderRepository {
                    public void insert(Object order) {
                    }
                }
                """;

        MethodCallGraph both = assemble(sources(
                "com/demo/OrderService.java", service,
                "com/demo/OrderRepository.java", repository));
        assertEquals(1, both.edges().size());

        MethodCallGraph onlyService = assemble(sources("com/demo/OrderService.java", service));
        assertTrue(onlyService.edges().isEmpty());
        assertNotNull(edge(both, "m:com.demo.OrderService#save(Object)", "m:com.demo.OrderRepository#insert(Object)"));
        assertNull(edge(onlyService, "m:com.demo.OrderService#save(Object)", "m:com.demo.OrderRepository#insert(Object)"));
    }

    // ==================== 辅助 ====================

    private static MethodCallGraph assemble(Map<String, FileFacts> files) {
        return MethodCallGraphAssembler.assemble(files);
    }

    private static Map<String, FileFacts> sources(String... pathAndSource) {
        Map<String, FileFacts> files = new TreeMap<>();
        for (int i = 0; i + 1 < pathAndSource.length; i += 2) {
            files.put(pathAndSource[i], JavaMethodAnalyzer.analyze(pathAndSource[i + 1]));
        }
        return files;
    }

    private static CallEdge edge(MethodCallGraph graph, String from, String to) {
        return graph.edges().stream()
                .filter(edge -> edge.from().equals(from) && edge.to().equals(to))
                .findFirst()
                .orElse(null);
    }

    private static Path fixtureRoot() throws IOException {
        URL resource = Objects.requireNonNull(
                MethodCallGraphAssemblerTest.class.getClassLoader().getResource("fixtures/callgraph"),
                "缺少测试夹具 fixtures/callgraph");
        try {
            return Path.of(resource.toURI());
        } catch (Exception e) {
            throw new IOException("测试夹具路径无法解析: " + resource, e);
        }
    }

    private static List<String> read(Path root, String fileName) throws IOException {
        return Files.readAllLines(root.resolve(fileName), StandardCharsets.UTF_8);
    }

    private static List<String> methodLines(MethodCallGraph graph) {
        List<String> lines = new ArrayList<>();
        for (MethodNode node : graph.nodes()) {
            lines.add(node.id() + " | " + node.signature() + " | " + node.file() + ":" + node.line());
        }
        return lines;
    }

    private static List<String> edgeLines(MethodCallGraph graph) {
        List<String> lines = new ArrayList<>();
        for (CallEdge edge : graph.edges()) {
            lines.add(edge.from() + " -> " + edge.to() + " @" + edge.line()
                    + " conf=" + edge.confidence() + " args=" + edge.argCount());
        }
        return lines;
    }

    private static List<String> unresolvedLines(MethodCallGraph graph) {
        List<String> lines = new ArrayList<>();
        for (UnresolvedCall call : graph.unresolved()) {
            lines.add(call.from() + " -> " + call.name() + " @" + call.line());
        }
        return lines;
    }

    private static List<String> statsLines(MethodCallGraph graph) {
        MethodCallGraphAssembler.Stats stats = graph.stats();
        return List.of(
                "types=" + stats.types(),
                "methods=" + stats.methods(),
                "calls=" + stats.calls(),
                "edges=" + stats.edges(),
                "externalCalls=" + stats.externalCalls(),
                "unresolvedCalls=" + stats.unresolvedCalls(),
                "parseErrors=" + stats.parseErrors());
    }
}
