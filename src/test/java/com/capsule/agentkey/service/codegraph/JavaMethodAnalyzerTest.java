package com.capsule.agentkey.service.codegraph;

import com.capsule.agentkey.service.codegraph.JavaMethodAnalyzer.CallKind;
import com.capsule.agentkey.service.codegraph.JavaMethodAnalyzer.CallSite;
import com.capsule.agentkey.service.codegraph.JavaMethodAnalyzer.FileFacts;
import com.capsule.agentkey.service.codegraph.JavaMethodAnalyzer.ImportSpec;
import com.capsule.agentkey.service.codegraph.JavaMethodAnalyzer.MethodFacts;
import com.capsule.agentkey.service.codegraph.JavaMethodAnalyzer.ReceiverKind;
import com.capsule.agentkey.service.codegraph.JavaMethodAnalyzer.TypeFacts;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** 方法级事实抽取：签名/行号、接收者形态、作用域、内部类与匿名类边界。 */
class JavaMethodAnalyzerTest {

    @Test
    void extractsPackageImportsAndMethodFacts() {
        FileFacts facts = JavaMethodAnalyzer.analyze("""
                package com.demo;

                import java.util.List;
                import static com.demo.Util.trim;

                public class OrderService {
                    private final OrderRepository repository;

                    public OrderService(OrderRepository repository) {
                        this.repository = repository;
                    }

                    @Override
                    public Order save(Order order, List<Order> extra) {
                        return repository.save(order);
                    }
                }
                """);

        assertEquals("com.demo", facts.packageName());
        assertEquals(List.of(
                new ImportSpec("java.util.List", false, false),
                new ImportSpec("com.demo.Util.trim", false, true)), facts.imports());
        assertEquals(0, facts.parseErrors());

        TypeFacts type = facts.allTypes().get(0);
        assertEquals("com.demo.OrderService", type.fqn());
        assertNull(type.enclosingFqn());
        assertEquals(2, type.methods().size());

        MethodFacts constructor = type.methods().get(0);
        assertEquals("<init>", constructor.name());
        assertTrue(constructor.constructor());
        assertEquals("OrderService(OrderRepository repository)", constructor.signature());
        assertEquals(9, constructor.line());

        MethodFacts save = type.methods().get(1);
        assertEquals("save", save.name());
        assertEquals(List.of("Order", "List"), save.paramTypes());
        assertEquals("Order save(Order order, List<Order> extra)", save.signature());
        assertTrue(save.modifiers().contains("public"));
        assertEquals(13, save.line()); // 声明起始行包含注解行

        CallSite call = save.calls().get(0);
        assertEquals(ReceiverKind.SIMPLE, call.receiverKind());
        assertEquals("repository", call.hint());
        assertEquals("save", call.name());
        assertEquals(1, call.argCount());
        assertEquals(15, call.line());
    }

    @Test
    void classifiesReceiverShapes() {
        FileFacts facts = JavaMethodAnalyzer.analyze("""
                package com.demo;

                public class Gateway {
                    private final Router router;
                    private final PayClient client = new PayClient();

                    public Gateway(Router router) {
                        this.router = router;
                    }

                    public void run(PayClient param) {
                        helper();
                        this.helper();
                        super.toString();
                        param.charge();
                        router.route();
                        client.charge();
                        new PayClient().charge();
                        ((PayClient) param).charge();
                        PayClient.staticCharge();
                        factory().charge();
                        this.client.charge();
                    }

                    private void helper() {
                    }

                    private PayClient factory() {
                        return client;
                    }
                }
                """);

        MethodFacts run = method(facts, "run");
        assertEquals(List.of(
                "NONE:helper",
                "THIS:helper",
                "SUPER:toString",
                "VARIABLE:charge",
                "SIMPLE:route",
                "SIMPLE:charge",
                "NEW:charge",
                "NEW:<init>",
                "CAST:charge",
                "SIMPLE:staticCharge",
                "UNKNOWN:charge",
                "NONE:factory",
                "FIELD:charge"), run.calls().stream()
                .map(call -> call.receiverKind() + ":" + call.name())
                .toList());

        CallSite cast = run.calls().stream()
                .filter(call -> call.receiverKind() == ReceiverKind.CAST)
                .findFirst()
                .orElseThrow();
        assertEquals("PayClient", cast.hint());

        CallSite field = run.calls().stream()
                .filter(call -> call.receiverKind() == ReceiverKind.FIELD)
                .findFirst()
                .orElseThrow();
        assertEquals("client", field.hint());
        assertEquals(22, field.line());
    }

    @Test
    void keepsLambdaParametersMemberReferencesAndVarargs() {
        FileFacts facts = JavaMethodAnalyzer.analyze("""
                package com.demo;

                public class Sink {
                    public void submit(String... ids) {
                        java.util.List.of(ids).forEach((String id) -> id.trim());
                        java.util.List.of(ids).forEach(this::consume);
                    }

                    private void consume(String id) {
                    }

                    static class Nested {
                        void ping() {
                            consume("x");
                        }
                    }
                }
                """);

        MethodFacts submit = method(facts, "submit");
        assertTrue(submit.varargs());
        assertEquals(List.of("String[]"), submit.paramTypes());
        assertEquals("void submit(String... ids)", submit.signature());
        assertTrue(submit.calls().stream().anyMatch(call ->
                call.receiverKind() == ReceiverKind.VARIABLE && "id".equals(call.receiverText())
                        && "String".equals(call.hint())));

        CallSite reference = submit.calls().stream()
                .filter(call -> call.callKind() == CallKind.REFERENCE)
                .findFirst()
                .orElseThrow();
        assertEquals("consume", reference.name());
        assertEquals(-1, reference.argCount());
        assertEquals(ReceiverKind.THIS, reference.receiverKind());

        TypeFacts nested = facts.allTypes().stream()
                .filter(type -> "com.demo.Sink.Nested".equals(type.fqn()))
                .findFirst()
                .orElseThrow();
        assertEquals("com.demo.Sink", nested.enclosingFqn());

        MethodFacts ping = method(nested, "ping");
        assertEquals("consume", ping.calls().get(0).name());
    }

    @Test
    void skipsAnonymousClassBodies() {
        FileFacts facts = JavaMethodAnalyzer.analyze("""
                package com.demo;

                public class Launcher {
                    public void start() {
                        Runnable task = new Runnable() {
                            @Override
                            public void run() {
                                internal();
                            }
                        };
                        task.run();
                    }

                    private void internal() {
                    }
                }
                """);

        assertEquals(1, facts.allTypes().size());
        MethodFacts start = method(facts, "start");
        assertTrue(start.calls().stream().noneMatch(call -> "internal".equals(call.name())));
        assertTrue(start.calls().stream().anyMatch(call -> "run".equals(call.name())));
    }

    @Test
    void returnsEmptyFactsForBlankSource() {
        assertEquals(FileFacts.empty(), JavaMethodAnalyzer.analyze(" "));
        assertEquals(FileFacts.empty(), JavaMethodAnalyzer.analyze(null));
    }

    @Test
    void survivesBrokenSource() {
        FileFacts facts = assertDoesNotThrow(() -> JavaMethodAnalyzer.analyze("""
                package com.demo;

                public class Broken {
                    public void oops( {
                """));
        assertNotNull(facts);
        assertFalse(facts.types().isEmpty() && facts.parseErrors() == 0);
    }

    private static MethodFacts method(FileFacts facts, String name) {
        return method(facts.allTypes().get(0), name);
    }

    private static MethodFacts method(TypeFacts type, String name) {
        return type.methods().stream()
                .filter(method -> method.name().equals(name))
                .findFirst()
                .orElseThrow(() -> new AssertionError("没有找到方法: " + name));
    }
}
