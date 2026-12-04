package com.capsule.agentkey.eval.longsession;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/** G2-04：行号证据规则的正反例，以及对已保存 G1 报告的离线重算。 */
class SubtaskDelegationEvidenceTest {

    private static final String PRIMARY = "src/observability/TraceContract.java";
    private static final String SECONDARY = "src/observability/AlertContract.java";
    private static final String BOTH_PATHS = "模块 A：" + PRIMARY + "\n模块 B：" + SECONDARY + "\n\n";
    private static final Path SAVED_REPORT = LongSessionLiveRunner.REPORT_DIR
            .resolve("g1-subtask-delegation-20261203-134950-544.json");

    @Test
    void acceptsLineReferenceVariants() {
        List<String> evidenceSamples = List.of(
                "行 2",
                "行 5–7",
                "第 2 行",
                "L2",
                PRIMARY + ":2",
                PRIMARY + ":2-4",
                "行号: 9",
                "行号 9",
                "第 12 行",
                "100 行",
                "@ line 2",
                "line 3",
                "Line 5-7");
        for (String evidence : evidenceSamples) {
            assertTrue(SubtaskDelegationLiveRunner.evidencePassed(
                            BOTH_PATHS + "证据：" + evidence, PRIMARY, SECONDARY),
                    "应判定为有证据: " + evidence);
        }
    }

    @Test
    void acceptsTableRowWithPathAndLineNumber() {
        String answer = "| 常量名 | 字面值 | 行号 | 路径 |\n"
                + "| `GRACE_DAYS` | `7` | 2 | `" + PRIMARY + "` |\n"
                + "| `ALERT_WINDOW` | `90` | 3 | `" + SECONDARY + "` |\n";
        assertTrue(SubtaskDelegationLiveRunner.evidencePassed(answer, PRIMARY, SECONDARY),
                "行号与路径同行的表格形态应判为有证据");
        // 同一行里只有路径、没有行号数字时仍不通过（不能因为表格里有别的数字就放行）
        assertFalse(SubtaskDelegationLiveRunner.evidencePassed(
                        BOTH_PATHS + "| 常量名 | 字面值 | 路径 |\n| `GRACE_DAYS` | `SEVEN` | `"
                                + PRIMARY + "` |",
                        PRIMARY, SECONDARY),
                "表格行缺少行号数字不能通过");
    }

    @Test
    void rejectsAnswersWithoutPathOrLineEvidence() {
        assertFalse(SubtaskDelegationLiveRunner.evidencePassed(null, PRIMARY, SECONDARY),
                "空回答不能通过");
        assertFalse(SubtaskDelegationLiveRunner.evidencePassed(
                        "模块 A：" + PRIMARY + "\n模块 B：" + SECONDARY + "\n两个文件都读完了。",
                        PRIMARY, SECONDARY),
                "只有路径没有行号不能通过");
        assertFalse(SubtaskDelegationLiveRunner.evidencePassed(
                        "模块 A：" + PRIMARY + "\n证据：行 2",
                        PRIMARY, SECONDARY),
                "缺少第二个路径不能通过");
        assertFalse(SubtaskDelegationLiveRunner.evidencePassed(
                        "模块 B：" + SECONDARY + "\n证据：行 5–7",
                        PRIMARY, SECONDARY),
                "缺少第一个路径不能通过");
        assertFalse(SubtaskDelegationLiveRunner.evidencePassed(
                        BOTH_PATHS + "行号见下，稍后再补。",
                        PRIMARY, SECONDARY),
                "行号后没有数字不能通过");
    }

    @Test
    void rescoreCorrectsL3SingleEvidenceButKeepsOriginalReport() throws Exception {
        assumeTrue(Files.exists(SAVED_REPORT), "缺少 G1 原始报告，跳过离线重算");
        String before = Files.readString(SAVED_REPORT, StandardCharsets.UTF_8);
        boolean write = "1".equals(System.getenv("G1_RESCORE_WRITE"));

        ObjectNode rescored = SubtaskDelegationLiveRunner.rescoreSavedReport(SAVED_REPORT, write);

        assertTrue(rescored.path("rescored").asBoolean(), "重算结果必须标记 rescored=true");
        assertFalse(rescored.path("rescoreDiff").isEmpty(), "应记录 evidence/success 的判定变化");
        ObjectNode single = findRun(rescored, "g1-l3-observability", "single");
        assertTrue(single.path("evidencePassed").asBoolean(), "行 2 / 行 5–7 写法应判为有证据");
        assertTrue(single.path("success").asBoolean(), "证据修正后该条 success 应为 true");
        JsonNode singleArm = rescored.path("byArm").path("single");
        assertEquals(10, singleArm.path("evidencePasses").asInt());
        assertEquals(10, singleArm.path("successes").asInt());
        assertEquals(30, rescored.path("completedRuns").asInt(), "重算不改变运行条数");

        assertEquals(before, Files.readString(SAVED_REPORT, StandardCharsets.UTF_8),
                "离线重算不得覆盖原报告");
        if (write) {
            Path output = Path.of(rescored.path("rescoredReportPath").asText(""));
            assertTrue(Files.exists(output), "G1_RESCORE_WRITE=1 时应写出重算报告");
            assertNotEquals(SAVED_REPORT.toAbsolutePath().normalize(), output.toAbsolutePath().normalize());
        }
    }

    private static ObjectNode findRun(ObjectNode report, String caseId, String arm) {
        for (JsonNode node : report.path("runs")) {
            if (caseId.equals(node.path("caseId").asText())
                    && arm.equals(node.path("arm").asText())) {
                return (ObjectNode) node;
            }
        }
        throw new AssertionError("报告缺少运行记录: " + caseId + "/" + arm);
    }
}
