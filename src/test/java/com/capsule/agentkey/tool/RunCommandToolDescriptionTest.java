package com.capsule.agentkey.tool;

import com.capsule.agentkey.service.CommandService;
import com.capsule.agentkey.service.ProjectService;
import org.junit.jupiter.api.Test;

import java.lang.reflect.Field;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;

/** P1-3：run_command 的工具说明随执行模式变化 */
class RunCommandToolDescriptionTest {

    private RunCommandTool tool(String mode) throws Exception {
        RunCommandTool tool = new RunCommandTool(mock(ProjectService.class), mock(CommandService.class));
        Field field = RunCommandTool.class.getDeclaredField("commandMode");
        field.setAccessible(true);
        field.set(tool, mode);
        return tool;
    }

    @Test
    void shell模式说明允许管道串联与内联脚本() throws Exception {
        String description = tool("shell").getDescription();
        assertTrue(description.contains("管道"), description);
        assertTrue(description.contains("串联"), description);
        assertTrue(description.contains("内联脚本"), description);
        assertTrue(description.contains("允许列表"), description);
        assertFalse(description.contains("不支持管道"), description);
    }

    @Test
    void restricted模式说明仍禁止管道与shell包装器() throws Exception {
        String description = tool("restricted").getDescription();
        assertTrue(description.contains("不支持管道"), description);
        assertTrue(description.contains("shell 包装器"), description);
    }

    @Test
    void 参数说明随模式变化() throws Exception {
        assertTrue(commandDescription(tool("shell")).contains("可用管道"), commandDescription(tool("shell")));
        assertTrue(commandDescription(tool("restricted")).contains("不含 shell 管道"),
                commandDescription(tool("restricted")));
    }

    @SuppressWarnings("unchecked")
    private String commandDescription(RunCommandTool tool) {
        Map<String, Object> props = (Map<String, Object>) tool.getParametersSchema().get("properties");
        Map<String, Object> command = (Map<String, Object>) props.get("command");
        return (String) command.get("description");
    }
}
