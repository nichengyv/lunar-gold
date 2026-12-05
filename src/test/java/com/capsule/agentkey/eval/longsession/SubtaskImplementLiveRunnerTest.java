package com.capsule.agentkey.eval.longsession;

import com.capsule.agentkey.agent.subtask.SubtaskSpec;
import com.capsule.agentkey.client.AgentClient;
import com.capsule.agentkey.client.AgentStreamCallback;
import com.capsule.agentkey.client.ModelCallOptions;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.junit.jupiter.api.Test;
import org.springframework.ai.tool.ToolCallback;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class SubtaskImplementLiveRunnerTest {

    private static final ObjectMapper MAPPER = new ObjectMapper();

    @Test
    void 数据集三例且负样本不指示委派() {
        List<SubtaskImplementLiveRunner.CaseSpec> specs = SubtaskImplementLiveRunner.loadAll();
        assertTrue(SubtaskImplementLiveRunner.validate(specs).isEmpty(),
                () -> SubtaskImplementLiveRunner.validate(specs).toString());
        assertEquals(3, specs.size());
        assertEquals(1, specs.stream().filter(SubtaskImplementLiveRunner.CaseSpec::negative).count());
        for (SubtaskImplementLiveRunner.CaseSpec spec : specs) {
            assertFalse(spec.initialFiles().isEmpty(), spec.id() + " 缺少初始文件");
            assertFalse(spec.expectedAnswerContains().isEmpty(), spec.id() + " 缺少回答断言");
            if (spec.negative()) {
                assertTrue(spec.subtasks().isEmpty());
                assertFalse(spec.prompt().contains("delegate_subtasks"),
                        spec.id() + " 负样本不能把答案写进提示词");
                continue;
            }
            SubtaskSpec subtask = spec.subtasks().get(0);
            assertEquals(SubtaskSpec.Role.IMPLEMENT, subtask.role());
            assertFalse(subtask.acceptance().report(), spec.id() + " IMPLEMENT 不能用 report 验收");
            for (String marker : spec.requiredFileContains().values().stream()
                    .flatMap(List::stream).toList()) {
                // 初始内容里不能已经存在目标片段，否则断言无法证明真的改过
                assertFalse(spec.initialFiles().values().stream().anyMatch(c -> c.contains(marker)),
                        spec.id() + " 初始文件已含目标片段: " + marker);
            }
        }
    }

    @Test
    void 付费前预检不触网且工作区在项目内() throws Exception {
        ObjectNode result = SubtaskImplementLiveRunner.preflight();
        assertTrue(result.path("passed").asBoolean(), result.toPrettyString());
        assertEquals(3, result.path("datasetCases").asInt());
        assertEquals(0, result.path("networkCalls").asInt());
        assertEquals("AUTO", result.path("permission").asText());
        assertTrue(Path.of(result.path("workspaceRoot").asText())
                        .startsWith(Path.of("").toAbsolutePath().normalize()),
                () -> result.path("workspaceRoot").asText() + " vs "
                        + Path.of("").toAbsolutePath().normalize());
    }

    @Test
    void 离线脚本客户端跑通新建修改与不委派三条链路() {
        for (SubtaskImplementLiveRunner.CaseSpec spec : SubtaskImplementLiveRunner.loadAll()) {
            ObjectNode outcome = SubtaskImplementLiveRunner.runOneWithClient(
                    new ScriptedG2Client(spec), "offline", "scripted", spec, 60);
            assertTrue(outcome.path("success").asBoolean(), spec.id() + "\n" + outcome.toPrettyString());
            assertEquals(spec.negative() ? 0 : 1, outcome.path("delegateToolCalls").asInt(),
                    spec.id() + "\n" + outcome.toPrettyString());
            assertTrue(outcome.path("fileAssertionsPassed").asBoolean(), outcome.toPrettyString());
            assertTrue(outcome.path("tokenLedgerMatches").asBoolean(), outcome.toPrettyString());
            assertFalse(outcome.path("overDelegated").asBoolean(), outcome.toPrettyString());
        }
    }

    @Test
    void 报表只有三例全通过才标记IMPLEMENT已真实验证() {
        List<SubtaskImplementLiveRunner.CaseSpec> specs = SubtaskImplementLiveRunner.loadAll();
        List<ObjectNode> outcomes = new ArrayList<>();
        for (SubtaskImplementLiveRunner.CaseSpec spec : specs) {
            outcomes.add(outcome(spec.id(), true));
        }
        ObjectNode report = SubtaskImplementLiveRunner.composeReport(
                "m", "https://example", 180, specs, outcomes);
        assertTrue(report.path("decision").path("eligible").asBoolean());
        assertTrue(report.path("decision").path("implementRoleLiveVerified").asBoolean());

        outcomes.get(2).put("success", false);
        ObjectNode failed = SubtaskImplementLiveRunner.composeReport(
                "m", "https://example", 180, specs, outcomes);
        assertFalse(failed.path("decision").path("implementRoleLiveVerified").asBoolean());

        outcomes.remove(2);
        ObjectNode incomplete = SubtaskImplementLiveRunner.composeReport(
                "m", "https://example", 180, specs, outcomes);
        assertFalse(incomplete.path("decision").path("implementRoleLiveVerified").asBoolean());
        assertEquals(2, incomplete.path("completedRuns").asInt());
        assertNotNull(incomplete.path("decision").path("summary").asText());
    }

    private static ObjectNode outcome(String caseId, boolean success) {
        ObjectNode node = MAPPER.createObjectNode();
        node.put("caseId", caseId);
        node.put("success", success);
        node.put("totalTokens", 10);
        return node;
    }

    /**
     * 离线脚本：IMPLEMENT 用例里父 Agent 先委派、child 真正写文件；负样本里父 Agent 直接写。
     * 只用于验证 runner 的判定口径，不代表真实模型行为。
     */
    private static final class ScriptedG2Client implements AgentClient {
        private final SubtaskImplementLiveRunner.CaseSpec spec;
        private final Map<String, List<String>> markersByPath = new LinkedHashMap<>();
        private final AtomicInteger ids = new AtomicInteger();

        private ScriptedG2Client(SubtaskImplementLiveRunner.CaseSpec spec) {
            this.spec = spec;
            spec.requiredFileContains().forEach(markersByPath::put);
        }

        @Override
        public StreamResult streamChat(String apiKey, String model, List<ObjectNode> messages,
                                       List<ToolCallback> toolCallbacks, String memorySummary,
                                       ModelCallOptions options, AgentStreamCallback callback) {
            try {
                if (spec.negative()) {
                    return toolResultCount(messages) == 0
                            ? tools(callback, "write_file", writeArguments())
                            : text(callback, finalAnswer());
                }
                if (messages.toString().contains("【子任务目标】")) {
                    return toolResultCount(messages) == 0
                            ? tools(callback, "write_file", writeArguments())
                            : text(callback, "已完成：" + String.join(" ", markersByPath.keySet()));
                }
                if (toolResultCount(messages) == 0) {
                    String arguments = MAPPER.writeValueAsString(Map.of("subtasks", spec.subtasks()));
                    return tools(callback, "delegate_subtasks", arguments);
                }
                return text(callback, finalAnswer());
            } catch (Exception e) {
                callback.onError(e);
                return new StreamResult(e, false);
            }
        }

        private String writeArguments() throws Exception {
            Map.Entry<String, String> target = offlineFileContent();
            return MAPPER.writeValueAsString(Map.of("path", target.getKey(),
                    "content", target.getValue()));
        }

        /** 脚本必须写出可编译的 Java，否则产品内的自动验证会反复失败并终止本轮运行。 */
        private Map.Entry<String, String> offlineFileContent() {
            return switch (spec.id()) {
                case "g2-impl-create" -> Map.entry("src/flags/RolloutPlan.java", """
                        public final class RolloutPlan {
                            public static final int ROLLOUT_PERCENT = 15;
                            public static final String ROLLOUT_CODE = "ROLL-PERCENT-15";
                        }
                        """);
                case "g2-impl-edit" -> Map.entry("src/config/TimeoutConfig.java", """
                        public final class TimeoutConfig {
                            public static final int DEFAULT_TIMEOUT_MS = 4000;
                            public static final String TIMEOUT_CODE = "TIMEOUT-4000";
                        }
                        """);
                case "g2-impl-single" -> Map.entry("src/cache/CacheTtl.java", """
                        public final class CacheTtl {
                            public static final int CACHE_TTL_SECONDS = 90;
                            public static final String CACHE_CODE = "TTL-90";
                        }
                        """);
                default -> throw new IllegalStateException("脚本缺少用例内容: " + spec.id());
            };
        }

        private String finalAnswer() {
            return String.join(" ", spec.expectedAnswerContains());
        }

        private static int toolResultCount(List<ObjectNode> messages) {
            return (int) messages.stream().filter(m -> "tool".equals(m.path("role").asText())).count();
        }

        private StreamResult tools(AgentStreamCallback callback, String name, String arguments) {
            ObjectNode call = MAPPER.createObjectNode();
            call.put("id", "script-" + ids.incrementAndGet());
            ObjectNode function = call.putObject("function");
            function.put("name", name);
            function.put("arguments", arguments);
            callback.onToolCalls(List.of(call));
            callback.onUsage(20, 5);
            callback.onComplete();
            return new StreamResult(null, false);
        }

        private StreamResult text(AgentStreamCallback callback, String text) {
            callback.onChunk(text);
            callback.onUsage(30, 10);
            callback.onComplete();
            return new StreamResult(null, true);
        }

        @Override
        public String callSync(String apiKey, String model, List<ObjectNode> messages,
                               ModelCallOptions options) {
            return "";
        }

        @Override
        public String callVision(String apiKey, String model, String instruction,
                                 List<String> imageDataUrls, ModelCallOptions options) {
            return "";
        }
    }
}
