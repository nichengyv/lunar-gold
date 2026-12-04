package com.capsule.agentkey.eval.longsession;

import com.capsule.agentkey.agent.subtask.DelegateSubtasksTool;
import com.capsule.agentkey.client.AgentClient;
import com.capsule.agentkey.client.AgentStreamCallback;
import com.capsule.agentkey.client.ModelCallOptions;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.ai.tool.ToolCallback;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.assertThrows;

class SubtaskDelegationLiveRunnerTest {

    private static final ObjectMapper MAPPER = new ObjectMapper();

    @Test
    void 数据集十例层级正确且不泄露答案() {
        List<SubtaskDelegationDataset.Spec> specs = SubtaskDelegationDataset.loadAll();
        assertTrue(SubtaskDelegationDataset.validate(specs).isEmpty(),
                () -> SubtaskDelegationDataset.validate(specs).toString());
        assertEquals(4, specs.stream().filter(s -> "L1".equals(s.level())).count());
        assertEquals(4, specs.stream().filter(s -> "L2".equals(s.level())).count());
        assertEquals(2, specs.stream().filter(s -> "L3".equals(s.level())).count());
        for (SubtaskDelegationDataset.Spec spec : specs) {
            assertEquals(2, spec.files().size());
            assertTrue(spec.subtasks().get(0).objective().contains(spec.primaryPath()));
            assertTrue(spec.subtasks().get(1).objective().contains(spec.secondaryPath()));
            for (String fact : spec.expectedContains()) {
                assertFalse(spec.prompt().contains(fact), spec.id() + " 提示词不能泄露 " + fact);
            }
        }
    }

    @Test
    void 付费前预检验证固定三臂和项目内工作区且不触网() throws Exception {
        ObjectNode result = SubtaskDelegationLiveRunner.preflight();
        assertTrue(result.path("passed").asBoolean());
        assertEquals(10, result.path("datasetCases").asInt());
        assertEquals(0, result.path("networkCalls").asInt());
        assertEquals("FAST", result.path("reasoning").asText());
        assertEquals("AUTO", result.path("reasoningEffort").asText());
        assertEquals("READ_ONLY", result.path("permission").asText());
        String selectedIds = System.getenv(SubtaskDelegationLiveRunner.CASE_IDS_ENV);
        if (selectedIds != null && !selectedIds.isBlank()) {
            assertEquals(selectedIds.split(",").length, result.path("selectedCases").asInt());
            assertEquals(selectedIds.split(",").length * 3, result.path("plannedRuns").asInt());
        }
        assertFalse(result.path("arms").path("single").path("subtasksEnabled").asBoolean());
        assertEquals(1, result.path("arms").path("serial").path("readOnlyParallelism").asInt());
        assertEquals(2, result.path("arms").path("parallel").path("readOnlyParallelism").asInt());
        assertTrue(Path.of(result.path("workspaceRoot").asText())
                .startsWith(Path.of("").toAbsolutePath().normalize()));
    }

    @Test
    void 三组离线真实ReAct链路核验收据与并行模型重叠() {
        SubtaskDelegationDataset.Spec spec = SubtaskDelegationDataset.loadAll().get(0);
        ObjectNode single = SubtaskDelegationLiveRunner.runOneWithClient(
                new ScriptedG1Client(spec, null), "offline", "scripted", spec,
                SubtaskDelegationLiveRunner.Arm.SINGLE, 60);
        assertTrue(single.path("success").asBoolean(), single.toPrettyString());
        assertEquals(0, single.path("childCount").asInt());
        assertEquals(0, single.path("delegateToolCalls").asInt());
        assertEquals(1, single.path("maxActiveModelCalls").asInt());
        assertTrue(single.path("tokenLedgerMatches").asBoolean(), single.toPrettyString());

        ObjectNode serial = SubtaskDelegationLiveRunner.runOneWithClient(
                new ScriptedG1Client(spec, null), "offline", "scripted", spec,
                SubtaskDelegationLiveRunner.Arm.SERIAL, 60);
        assertTrue(serial.path("success").asBoolean(), serial.toPrettyString());
        assertEquals(2, serial.path("childCount").asInt());
        assertEquals(1, serial.path("delegateToolCalls").asInt());
        assertEquals(1, serial.path("maxActiveModelCalls").asInt());
        assertTrue(serial.path("tokenLedgerMatches").asBoolean(), serial.toPrettyString());
        // G3-01/02：child 按 FACTS 契约输出后，父侧能拿到结构化事实且不需要再重读
        assertTrue(serial.path("factsParsed").asInt() > 0, serial.toPrettyString());
        assertFalse(serial.path("parentRereadAfterDelegate").asBoolean(), serial.toPrettyString());

        CyclicBarrier bothChildrenEntered = new CyclicBarrier(2);
        ObjectNode parallel = SubtaskDelegationLiveRunner.runOneWithClient(
                new ScriptedG1Client(spec, bothChildrenEntered), "offline", "scripted", spec,
                SubtaskDelegationLiveRunner.Arm.PARALLEL, 60);
        assertTrue(parallel.path("success").asBoolean(), parallel.toPrettyString());
        assertEquals(2, parallel.path("childCount").asInt());
        assertEquals(2, parallel.path("maxActiveModelCalls").asInt());
        assertTrue(parallel.path("overlapPassed").asBoolean());
        assertTrue(parallel.path("costExplainable").asBoolean(), parallel.toPrettyString());
        assertTrue(parallel.path("childPromptTokens").asLong() > 0);
        assertTrue(parallel.path("parentOwnPromptTokens").asLong() > 0);
        assertEquals(parallel.path("totalTokens").asLong(),
                parallel.path("parentAggregatedTokens").asLong());
    }

    @Test
    void 批次断点按用例和组别恢复(@TempDir Path tmp) throws Exception {
        String signature = SubtaskDelegationLiveRunner.signature("m", "https://example", 240,
                List.of("g1-l1-billing"));
        ObjectNode single = outcome("g1-l1-billing", "single", true);
        ObjectNode serial = outcome("g1-l1-billing", "serial", true);
        ObjectNode report = MAPPER.createObjectNode();
        report.putArray("runs").add(single).add(serial);
        Path partial = tmp.resolve("partial.json");
        SubtaskDelegationLiveRunner.writePartial(partial, signature, report);

        Map<String, ObjectNode> restored = SubtaskDelegationLiveRunner.loadPartial(partial, signature);
        assertEquals(2, restored.size());
        assertTrue(restored.containsKey("g1-l1-billing|single"));
        assertTrue(restored.containsKey("g1-l1-billing|serial"));
        assertThrows(IllegalStateException.class,
                () -> SubtaskDelegationLiveRunner.loadPartial(partial, signature + "|changed"));
        Files.writeString(partial, "{broken-json");
        assertThrows(IllegalStateException.class,
                () -> SubtaskDelegationLiveRunner.loadPartial(partial, signature),
                "损坏断点必须中止，不能按空批次重复付费");
    }

    @Test
    void 完整样本也只允许进入人工UI复核不能自动打开默认开关() {
        List<SubtaskDelegationDataset.Spec> specs = SubtaskDelegationDataset.loadAll();
        List<ObjectNode> outcomes = new ArrayList<>();
        for (SubtaskDelegationDataset.Spec spec : specs) {
            for (SubtaskDelegationLiveRunner.Arm arm : SubtaskDelegationLiveRunner.Arm.values()) {
                outcomes.add(outcome(spec.id(), arm.name().toLowerCase(), true));
            }
        }
        ObjectNode report = SubtaskDelegationLiveRunner.composeReport("m", "https://example", 240,
                specs, outcomes, "signature");
        assertTrue(report.path("decision").path("eligible").asBoolean());
        assertFalse(report.path("decision").path("defaultOpeningRecommended").asBoolean());
        assertTrue(report.path("decision").path("parallelEligibleForManualUiReview").asBoolean());
        assertEquals("KEEP_DEFAULT_OFF_PENDING_MANUAL_UI_REVIEW",
                report.path("decision").path("recommendedAction").asText());

        ObjectNode single = outcomes.stream().filter(o -> "single".equals(o.path("arm").asText()))
                .findFirst().orElseThrow();
        single.put("costExplainable", false);
        ObjectNode unknownBaselineCost = SubtaskDelegationLiveRunner.composeReport(
                "m", "https://example", 240, specs, outcomes, "signature");
        assertTrue(unknownBaselineCost.path("decision").path("anyArmCostUnknown").asBoolean());
        assertFalse(unknownBaselineCost.path("decision")
                .path("parallelEligibleForManualUiReview").asBoolean());
        assertTrue(unknownBaselineCost.path("comparison").path("parallelToSingleTokenRatio").isNull());
        single.put("costExplainable", true);

        outcomes.removeIf(o -> "g1-l1-billing".equals(o.path("caseId").asText())
                && "parallel".equals(o.path("arm").asText()));
        ObjectNode failed = outcome("g1-l1-billing", "parallel", false);
        outcomes.add(failed);
        ObjectNode regression = SubtaskDelegationLiveRunner.composeReport("m", "https://example", 240,
                specs, outcomes, "signature");
        assertTrue(regression.path("decision").path("parallelQualityRegression").asBoolean());
        assertEquals("KEEP_DEFAULT_OFF_TUNE_OR_DISABLE_PARALLEL",
                regression.path("decision").path("recommendedAction").asText());
    }

    @Test
    void 异常收尾仍把已返回的父usage写入账本且不重复累计() {
        SubtaskDelegationDataset.Spec spec = SubtaskDelegationDataset.loadAll().get(0);
        AgentClient failing = new AgentClient() {
            @Override
            public StreamResult streamChat(String apiKey, String model, List<ObjectNode> messages,
                                           List<ToolCallback> toolCallbacks, String memorySummary,
                                           ModelCallOptions options, AgentStreamCallback callback) {
                callback.onUsage(7, 3);
                callback.onChunk("partial");
                RuntimeException error = new RuntimeException("injected-after-usage");
                callback.onError(error);
                return new StreamResult(error, true);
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
        };

        ObjectNode failed = SubtaskDelegationLiveRunner.runOneWithClient(failing,
                "offline", "scripted", spec, SubtaskDelegationLiveRunner.Arm.SINGLE, 60);

        assertFalse(failed.path("runSucceeded").asBoolean());
        assertEquals(10, failed.path("totalTokens").asLong());
        assertEquals(10, failed.path("parentAggregatedTokens").asLong());
        assertEquals(7, failed.path("parentOwnPromptTokens").asLong());
        assertEquals(3, failed.path("parentOwnCompletionTokens").asLong());
        assertTrue(failed.path("tokenLedgerMatches").asBoolean(), failed.toPrettyString());
    }

    @Test
    void 委派工具描述不再宣称只读子任务全部串行() {
        String description = new DelegateSubtasksTool().getDescription();
        assertTrue(description.contains("最多 2 路并行"));
        assertTrue(description.contains("IMPLEMENT 与前后只读批保持串行"));
        assertFalse(description.contains("前一个子任务验收通过后才会启动下一个"));
    }

    @Test
    void 未委派但质量通过计为带理由通过() {
        SubtaskDelegationDataset.Spec spec = SubtaskDelegationDataset.loadAll().get(0);
        ObjectNode justified = SubtaskDelegationLiveRunner.runOneWithClient(
                new NoDelegationG1Client(spec, false), "offline", "scripted", spec,
                SubtaskDelegationLiveRunner.Arm.SERIAL, 60);
        assertFalse(justified.path("delegationPassed").asBoolean(), justified.toPrettyString());
        assertTrue(justified.path("qualityPassed").asBoolean(), justified.toPrettyString());
        assertTrue(justified.path("success").asBoolean(), justified.toPrettyString());
        assertEquals("PASS_WITH_JUSTIFICATION", justified.path("passMode").asText());
        assertTrue(justified.path("justifiedSkip").asBoolean());

        ObjectNode failed = SubtaskDelegationLiveRunner.runOneWithClient(
                new NoDelegationG1Client(spec, true), "offline", "scripted", spec,
                SubtaskDelegationLiveRunner.Arm.SERIAL, 60);
        assertFalse(failed.path("qualityPassed").asBoolean(), failed.toPrettyString());
        assertFalse(failed.path("success").asBoolean(), failed.toPrettyString());
        assertEquals("FAIL", failed.path("passMode").asText());
        assertFalse(failed.path("justifiedSkip").asBoolean());
    }

    @Test
    void 三臂报表单独统计合理拒委派() {
        List<SubtaskDelegationDataset.Spec> specs = SubtaskDelegationDataset.loadAll();
        List<ObjectNode> outcomes = new ArrayList<>();
        for (SubtaskDelegationDataset.Spec spec : specs) {
            for (SubtaskDelegationLiveRunner.Arm arm : SubtaskDelegationLiveRunner.Arm.values()) {
                outcomes.add(outcome(spec.id(), arm.name().toLowerCase(), true));
            }
        }
        ObjectNode justified = outcome("g1-l1-billing", "serial", true);
        justified.put("delegationPassed", false);
        justified.put("justifiedSkip", true);
        outcomes.removeIf(o -> "g1-l1-billing".equals(o.path("caseId").asText())
                && "serial".equals(o.path("arm").asText()));
        outcomes.add(justified);

        ObjectNode report = SubtaskDelegationLiveRunner.composeReport("m", "https://example", 240,
                specs, outcomes, "signature");
        assertEquals(1, report.path("byArm").path("serial").path("justifiedSkips").asInt());
        assertEquals(0, report.path("byArm").path("single").path("justifiedSkips").asInt());
        assertTrue(report.path("decision").path("summary").asText().contains("justifiedSkips"));
    }

    private static ObjectNode outcome(String caseId, String arm, boolean success) {
        ObjectNode node = MAPPER.createObjectNode();
        node.put("caseId", caseId);
        node.put("arm", arm);
        node.put("success", success);
        node.put("qualityPassed", success);
        node.put("evidencePassed", true);
        node.put("delegationPassed", true);
        node.put("overlapPassed", true);
        node.put("costExplainable", true);
        node.put("totalTokens", 100);
        node.put("modelCalls", 3);
        node.put("totalModelMs", 60);
        node.put("wallMs", 80);
        node.put("maxActiveModelCalls", "parallel".equals(arm) ? 2 : 1);
        return node;
    }

    /** 只读调查但从不委派：用于核验 A 类（合理拒委派）判定口径。 */
    private static final class NoDelegationG1Client implements AgentClient {
        private final SubtaskDelegationDataset.Spec spec;
        private final boolean dropFacts;
        private final AtomicInteger ids = new AtomicInteger();

        private NoDelegationG1Client(SubtaskDelegationDataset.Spec spec, boolean dropFacts) {
            this.spec = spec;
            this.dropFacts = dropFacts;
        }

        @Override
        public StreamResult streamChat(String apiKey, String model, List<ObjectNode> messages,
                                       List<ToolCallback> toolCallbacks, String memorySummary,
                                       ModelCallOptions options, AgentStreamCallback callback) {
            try {
                int reads = toolResultCount(messages);
                if (reads == 0) {
                    return tools(callback, spec.primaryPath());
                }
                if (reads == 1) {
                    return tools(callback, spec.secondaryPath());
                }
                callback.onChunk(answer());
                callback.onUsage(30, 10);
                callback.onComplete();
                return new StreamResult(null, true);
            } catch (Exception e) {
                callback.onError(e);
                return new StreamResult(e, false);
            }
        }

        private String answer() {
            if (dropFacts) {
                return spec.primaryPath() + ":2 已核对\n" + spec.secondaryPath() + ":2 已核对";
            }
            return spec.primaryPath() + ":2 " + valuesOf(spec.primaryPath()) + "\n"
                    + spec.secondaryPath() + ":2 " + valuesOf(spec.secondaryPath());
        }

        private String valuesOf(String path) {
            String source = spec.files().get(path);
            return String.join(" ", spec.expectedContains().stream().filter(source::contains).toList());
        }

        private StreamResult tools(AgentStreamCallback callback, String path) throws Exception {
            ObjectNode call = MAPPER.createObjectNode();
            call.put("id", "nodeleg-" + ids.incrementAndGet());
            ObjectNode function = call.putObject("function");
            function.put("name", "read_file");
            function.put("arguments", MAPPER.writeValueAsString(Map.of("path", path)));
            callback.onToolCalls(List.of(call));
            callback.onUsage(20, 5);
            callback.onComplete();
            return new StreamResult(null, false);
        }

        private static int toolResultCount(List<ObjectNode> messages) {
            return (int) messages.stream()
                    .filter(m -> "tool".equals(m.path("role").asText())).count();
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

    /** 根据消息中的子任务目标与 tool 结果决定下一动作，避免并行时共享全局脚本游标。 */
    private static final class ScriptedG1Client implements AgentClient {
        private final SubtaskDelegationDataset.Spec spec;
        private final CyclicBarrier childBarrier;
        private final AtomicInteger ids = new AtomicInteger();
        private final Map<String, String> factsByPath = new ConcurrentHashMap<>();

        private ScriptedG1Client(SubtaskDelegationDataset.Spec spec, CyclicBarrier childBarrier) {
            this.spec = spec;
            this.childBarrier = childBarrier;
            for (String path : spec.files().keySet()) {
                String source = spec.files().get(path);
                List<String> facts = spec.expectedContains().stream().filter(source::contains).toList();
                factsByPath.put(path, String.join(" ", facts));
            }
        }

        @Override
        public StreamResult streamChat(String apiKey, String model, List<ObjectNode> messages,
                                       List<ToolCallback> toolCallbacks, String memorySummary,
                                       ModelCallOptions options, AgentStreamCallback callback) {
            try {
                String all = messages.toString();
                boolean child = all.contains("【子任务目标】");
                if (child) {
                    String path = all.contains(spec.primaryPath()) ? spec.primaryPath() : spec.secondaryPath();
                    if (toolResultCount(messages) == 0) {
                        if (childBarrier != null) childBarrier.await(5, TimeUnit.SECONDS);
                        return tools(callback, "read_file", MAPPER.writeValueAsString(Map.of("path", path)));
                    }
                    return text(callback, childAnswer(path));
                }
                boolean delegateAvailable = toolCallbacks.stream().anyMatch(tool ->
                        "delegate_subtasks".equals(tool.getToolDefinition().name()));
                if (delegateAvailable) {
                    if (toolResultCount(messages) == 0) {
                        String arguments = MAPPER.writeValueAsString(Map.of("subtasks", spec.subtasks()));
                        return tools(callback, "delegate_subtasks", arguments);
                    }
                    return text(callback, finalAnswer());
                }
                int reads = toolResultCount(messages);
                if (reads == 0) {
                    return tools(callback, "read_file",
                            MAPPER.writeValueAsString(Map.of("path", spec.primaryPath())));
                }
                if (reads == 1) {
                    return tools(callback, "read_file",
                            MAPPER.writeValueAsString(Map.of("path", spec.secondaryPath())));
                }
                return text(callback, finalAnswer());
            } catch (Exception e) {
                callback.onError(e);
                return new StreamResult(e, false);
            }
        }

        /** G3-01：模拟遵守 FACTS 契约的只读 child，用于离线核验结构化回灌度量 */
        private String childAnswer(String path) {
            String source = spec.files().get(path);
            StringBuilder sb = new StringBuilder(path).append(":2 ").append(factsByPath.get(path))
                    .append("\nFACTS:");
            int index = 0;
            for (String value : spec.expectedContains()) {
                if (!source.contains(value)) continue;
                sb.append("\n- FACT_").append(++index).append(" = ").append(value)
                        .append(" @ line 2 @ ").append(path);
            }
            if (index == 0) {
                sb.append("\n- NONE");
            }
            return sb.toString();
        }

        private String finalAnswer() {
            return spec.primaryPath() + ":2 " + factsByPath.get(spec.primaryPath()) + "\n"
                    + spec.secondaryPath() + ":2 " + factsByPath.get(spec.secondaryPath());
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
