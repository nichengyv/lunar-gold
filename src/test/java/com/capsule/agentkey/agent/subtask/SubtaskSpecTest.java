package com.capsule.agentkey.agent.subtask;

import com.capsule.agentkey.agent.run.PlanStep;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * R7c：子任务规格解析——稳定 id、目标长度与强制验收契约。
 */
class SubtaskSpecTest {

    private final ObjectMapper mapper = new ObjectMapper();

    private List<SubtaskSpec> parse(String json, int max) throws Exception {
        return SubtaskSpec.parse(mapper.readTree(json), max);
    }

    @Test
    void 解析合法子任务并保留验收契约() throws Exception {
        List<SubtaskSpec> specs = parse("""
                {"subtasks":[
                  {"id":"s1","objective":"实现登录","role":"IMPLEMENT","acceptance":{"artifacts":[
                     {"path":"src/Login.java","expectedContains":["class Login"]}]}},
                  {"id":"s2","objective":"补测试","role":"IMPLEMENT","acceptance":{"requireVerify":true}}
                ]}
                """, 4);

        assertEquals(2, specs.size());
        assertEquals("s1", specs.get(0).id());
        assertEquals(SubtaskSpec.Role.IMPLEMENT, specs.get(0).role());
        assertEquals("src/Login.java", specs.get(0).acceptance().artifacts().get(0).path());
        assertTrue(specs.get(1).acceptance().requireVerify());
        assertTrue(specs.get(0).describeAcceptance().contains("src/Login.java"));
    }

    @Test
    void 超过上限直接拒绝() {
        IllegalArgumentException ex = assertThrows(IllegalArgumentException.class, () -> parse("""
                {"subtasks":[
                  {"id":"s1","objective":"a","acceptance":{"requireVerify":true}},
                  {"id":"s2","objective":"b","acceptance":{"requireVerify":true}},
                  {"id":"s3","objective":"c","acceptance":{"requireVerify":true}},
                  {"id":"s4","objective":"d","acceptance":{"requireVerify":true}},
                  {"id":"s5","objective":"e","acceptance":{"requireVerify":true}}
                ]}
                """, 4));
        assertTrue(ex.getMessage().contains("最多 4"));
    }

    @Test
    void 缺少验收契约不能委派() {
        IllegalArgumentException ex = assertThrows(IllegalArgumentException.class, () -> parse("""
                {"subtasks":[{"id":"s1","objective":"a"}]}
                """, 4));
        assertTrue(ex.getMessage().contains("acceptance"));
    }

    @Test
    void id重复被拒绝() {
        IllegalArgumentException ex = assertThrows(IllegalArgumentException.class, () -> parse("""
                {"subtasks":[
                  {"id":"s1","objective":"a","role":"IMPLEMENT","acceptance":{"requireVerify":true}},
                  {"id":"s1","objective":"b","role":"IMPLEMENT","acceptance":{"requireVerify":true}}
                ]}
                """, 4));
        assertTrue(ex.getMessage().contains("重复"));
    }

    @Test
    void 非法id与超长目标被拒绝() {
        assertThrows(IllegalArgumentException.class, () -> parse("""
                {"subtasks":[{"id":"bad id","objective":"a","acceptance":{"requireVerify":true}}]}
                """, 4));
        String longObjective = "x".repeat(SubtaskSpec.MAX_OBJECTIVE_LENGTH + 1);
        assertThrows(IllegalArgumentException.class, () -> parse("""
                {"subtasks":[{"id":"s1","objective":"%s","acceptance":{"requireVerify":true}}]}
                """.formatted(longObjective), 4));
    }

    @Test
    void 空数组与缺失字段被拒绝() {
        assertThrows(IllegalArgumentException.class, () -> parse("{}", 4));
        assertThrows(IllegalArgumentException.class, () -> parse("{\"subtasks\":[]}", 4));
    }

    @Test
    void 工件断言要求至少一条期望文本() {
        assertThrows(IllegalArgumentException.class, () -> parse("""
                {"subtasks":[{"id":"s1","objective":"a","acceptance":{"artifacts":[
                   {"path":"a.txt","expectedContains":[]}]}}]}
                """, 4));
        // 纯空 acceptance 也不构成证据
        assertThrows(IllegalArgumentException.class, () -> parse("""
                {"subtasks":[{"id":"s1","objective":"a","acceptance":{}}]}
                """, 4));
    }

    @Test
    void 验收契约是不可为空的对象() throws Exception {
        List<SubtaskSpec> specs = parse("""
                {"subtasks":[{"id":"s1","objective":"a","role":"IMPLEMENT","acceptance":{"requireVerify":true}}]}
                """, 1);
        PlanStep.Acceptance acceptance = specs.get(0).acceptance();
        assertEquals(0, acceptance.artifacts().size());
        assertTrue(acceptance.requireVerify());
    }

    @Test
    void 只读角色用report验收通过且role与失败策略有默认值() throws Exception {
        List<SubtaskSpec> specs = parse("""
                {"subtasks":[{"id":"s1","objective":"调查登录流程","acceptance":{"report":true}}]}
                """, 4);
        assertEquals(SubtaskSpec.Role.EXPLORE, specs.get(0).role());
        assertTrue(specs.get(0).acceptance().report());
        assertEquals(SubtaskSpec.FailurePolicy.REQUIRED, specs.get(0).failurePolicy());
        assertTrue(specs.get(0).describeAcceptance().contains("调查报告"));
    }

    @Test
    void 只读角色不能用artifacts或requireVerify验收() {
        assertThrows(IllegalArgumentException.class, () -> parse("""
                {"subtasks":[{"id":"s1","objective":"a","role":"REVIEW",
                  "acceptance":{"artifacts":[{"path":"a.txt","expectedContains":["x"]}]}}]}
                """, 4));
        assertThrows(IllegalArgumentException.class, () -> parse("""
                {"subtasks":[{"id":"s1","objective":"a","role":"EXPLORE",
                  "acceptance":{"requireVerify":true}}]}
                """, 4));
    }

    @Test
    void IMPLEMENT角色不能用report验收() {
        assertThrows(IllegalArgumentException.class, () -> parse("""
                {"subtasks":[{"id":"s1","objective":"a","role":"IMPLEMENT","acceptance":{"report":true}}]}
                """, 4));
    }

    @Test
    void 非法role与failurePolicy被拒绝() {
        assertThrows(IllegalArgumentException.class, () -> parse("""
                {"subtasks":[{"id":"s1","objective":"a","role":"HACK","acceptance":{"report":true}}]}
                """, 4));
        assertThrows(IllegalArgumentException.class, () -> parse("""
                {"subtasks":[{"id":"s1","objective":"a","failurePolicy":"MAYBE","acceptance":{"report":true}}]}
                """, 4));
    }

    @Test
    void 解析contextBrief与OPTIONAL失败策略() throws Exception {
        List<SubtaskSpec> specs = parse("""
                {"subtasks":[{"id":"s1","objective":"a","role":"REVIEW",
                  "contextBrief":"用户在登录页点击提交","failurePolicy":"OPTIONAL",
                  "acceptance":{"report":true}}]}
                """, 4);
        assertEquals(SubtaskSpec.Role.REVIEW, specs.get(0).role());
        assertEquals("用户在登录页点击提交", specs.get(0).contextBrief());
        assertEquals(SubtaskSpec.FailurePolicy.OPTIONAL, specs.get(0).failurePolicy());
    }

    @Test
    void 超长contextBrief被拒绝() {
        String longBrief = "x".repeat(SubtaskSpec.MAX_CONTEXT_BRIEF_LENGTH + 1);
        assertThrows(IllegalArgumentException.class, () -> parse("""
                {"subtasks":[{"id":"s1","objective":"a","contextBrief":"%s","acceptance":{"report":true}}]}
                """.formatted(longBrief), 4));
    }
}
