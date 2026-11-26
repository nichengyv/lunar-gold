package com.capsule.agentkey.agent.context;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * R8b：工具轨迹压缩为「动作 + 结果摘要」。
 */
class ToolTraceCompactorTest {

    @Test
    void 压缩为动作与结果摘要() {
        String trace = """
                {"tools":[
                  {"name":"read_file","args":"{\\"path\\":\\"src/A.java\\"}","status":"success"},
                  {"name":"edit_file","args":"{\\"path\\":\\"src/A.java\\"}","status":"error",
                   "error":"文件不存在"}
                ]}
                """;

        String result = ToolTraceCompactor.append("已尝试修改", trace);

        assertTrue(result.startsWith("已尝试修改"));
        assertTrue(result.contains(ToolTraceCompactor.MARKER));
        assertTrue(result.contains("read_file(src/A.java) → 成功"));
        assertTrue(result.contains("edit_file(src/A.java) → 失败：文件不存在"));
    }

    @Test
    void 无trace或非法trace时原样返回() {
        assertEquals("正文", ToolTraceCompactor.append("正文", null));
        assertEquals("正文", ToolTraceCompactor.append("正文", ""));
        assertEquals("正文", ToolTraceCompactor.append("正文", "{坏 JSON"));
        assertEquals("正文", ToolTraceCompactor.append("正文", "{\"tools\":[]}"));
        assertEquals("正文", ToolTraceCompactor.append("正文", "{\"tools\":\"bad\"}"));
    }

    @Test
    void 非JSON参数退化为原文并截断() {
        String trace = "{\"tools\":[{\"name\":\"run_command\",\"args\":\"" + "a".repeat(120)
                + "\",\"status\":\"running\"}]}";

        String result = ToolTraceCompactor.append("", trace);

        assertTrue(result.contains("run_command("));
        assertTrue(result.contains("…"));
        assertTrue(result.contains("→ 未完成"));
    }

    @Test
    void 超出条目上限时标注其余动作省略() {
        StringBuilder tools = new StringBuilder();
        for (int i = 0; i < 10; i++) {
            if (i > 0) {
                tools.append(',');
            }
            tools.append("{\"name\":\"read_file\",\"args\":\"{\\\"path\\\":\\\"f").append(i)
                    .append(".txt\\\"}\",\"status\":\"success\"}");
        }
        String trace = "{\"tools\":[" + tools + "]}";

        String result = ToolTraceCompactor.append("正文", trace);

        assertTrue(result.contains("其余动作略"));
        assertTrue(result.length() < 700, "压缩后不能比原始轨迹更长");
    }
}
