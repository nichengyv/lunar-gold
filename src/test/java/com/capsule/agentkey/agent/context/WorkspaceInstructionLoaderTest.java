package com.capsule.agentkey.agent.context;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 工作区项目规则：适应用户已有的多种规则格式——自有 .lunargold/rules、Cursor 的 .cursor/rules 与
 * .cursorrules、AGENTS.md、CLAUDE.md、.github/copilot-instructions.md（docs/agent-rules-files.md）。
 */
class WorkspaceInstructionLoaderTest {

    @TempDir
    Path workspace;

    @Test
    void 未绑定工作区或没有规则文件时返回空() {
        assertEquals("", WorkspaceInstructionLoader.load(null));
        assertEquals("", WorkspaceInstructionLoader.load("  "));
        assertEquals("", WorkspaceInstructionLoader.load(workspace.toString()));
        assertEquals("", WorkspaceInstructionLoader.load(workspace.resolve("missing").toString()));
        assertTrue(WorkspaceInstructionLoader.ruleFiles(workspace.toString()).isEmpty());
    }

    @Test
    void 读取AGENTS并标注来源与优先级() throws Exception {
        Files.writeString(workspace.resolve("AGENTS.md"),
                "# 项目约定\n构建用 mvn -q compile\n", StandardCharsets.UTF_8);

        String loaded = WorkspaceInstructionLoader.load(workspace.toString());

        assertTrue(loaded.startsWith("【项目规则文件】"), loaded);
        assertTrue(loaded.contains("--- AGENTS.md ---"), loaded);
        assertTrue(loaded.contains("构建用 mvn -q compile"), loaded);
        assertTrue(loaded.contains("低于应用内显式配置的规则"), loaded);
    }

    @Test
    void 兼容全部常见规则格式并按优先级拼接() throws Exception {
        Files.writeString(workspace.resolve("AGENTS.md"), "AGENTS 约定", StandardCharsets.UTF_8);
        Files.writeString(workspace.resolve("CLAUDE.md"), "CLAUDE 约定", StandardCharsets.UTF_8);
        Files.writeString(workspace.resolve(".cursorrules"), "CURSOR 旧版约定", StandardCharsets.UTF_8);
        Path copilot = Files.createDirectories(workspace.resolve(".github"));
        Files.writeString(copilot.resolve("copilot-instructions.md"), "COPILOT 约定", StandardCharsets.UTF_8);
        Path cursorRules = Files.createDirectories(workspace.resolve(".cursor/rules"));
        Files.writeString(cursorRules.resolve("style.mdc"), "CURSOR 规则", StandardCharsets.UTF_8);
        Path own = Files.createDirectories(workspace.resolve(".lunargold/rules"));
        Files.writeString(own.resolve("rules.md"), "自有规则", StandardCharsets.UTF_8);

        String loaded = WorkspaceInstructionLoader.load(workspace.toString());

        for (String expected : List.of("自有规则", "CURSOR 规则", "CURSOR 旧版约定",
                "AGENTS 约定", "CLAUDE 约定", "COPILOT 约定")) {
            assertTrue(loaded.contains(expected), "缺少 " + expected + "：" + loaded);
        }
        assertTrue(loaded.indexOf("自有规则") < loaded.indexOf("CURSOR 规则"), "自有目录最先注入");
        assertTrue(loaded.indexOf("CURSOR 规则") < loaded.indexOf("CURSOR 旧版约定"));
        assertTrue(loaded.indexOf("AGENTS 约定") < loaded.indexOf("CLAUDE 约定"));
        assertTrue(loaded.indexOf("CLAUDE 约定") < loaded.indexOf("COPILOT 约定"));
        assertTrue(loaded.contains("--- .cursor/rules/style.mdc ---"), loaded);
        assertTrue(loaded.contains("--- .github/copilot-instructions.md ---"), loaded);
    }

    @Test
    void 内容相同的规则只注入一次() throws Exception {
        Files.writeString(workspace.resolve("AGENTS.md"), "同一份约定", StandardCharsets.UTF_8);
        Files.writeString(workspace.resolve("CLAUDE.md"), "同一份约定", StandardCharsets.UTF_8);

        String loaded = WorkspaceInstructionLoader.load(workspace.toString());

        assertTrue(loaded.contains("同一份约定"), loaded);
        assertEquals(1, loaded.split("同一份约定", -1).length - 1, "AGENTS.md 与 CLAUDE.md 互为副本时不能重复注入");
    }

    @Test
    void 自有目录多文件按文件名排序拼接() throws Exception {
        Path dir = Files.createDirectories(workspace.resolve(".lunargold/rules"));
        Files.writeString(dir.resolve("b.md"), "B 规则", StandardCharsets.UTF_8);
        Files.writeString(dir.resolve("a.md"), "A 规则", StandardCharsets.UTF_8);
        Files.writeString(dir.resolve("notes.txt"), "不是规则", StandardCharsets.UTF_8);

        String loaded = WorkspaceInstructionLoader.load(workspace.toString());

        assertTrue(loaded.contains("--- .lunargold/rules/a.md ---"), loaded);
        assertTrue(loaded.indexOf("A 规则") < loaded.indexOf("B 规则"), "按文件名排序拼接");
        assertFalse(loaded.contains("不是规则"), "只读取 md / mdc 文件");
    }

    @Test
    void Cursor规则目录识别mdc与子目录() throws Exception {
        Path nested = Files.createDirectories(workspace.resolve(".cursor/rules/frontend"));
        Files.writeString(nested.resolve("react.mdc"), "组件约定", StandardCharsets.UTF_8);
        Files.writeString(workspace.resolve(".cursor/rules/notes.txt"), "不该读取", StandardCharsets.UTF_8);

        String loaded = WorkspaceInstructionLoader.load(workspace.toString());

        assertTrue(loaded.contains("组件约定"), loaded);
        assertTrue(loaded.contains("--- .cursor/rules/frontend/react.mdc ---"), loaded);
        assertFalse(loaded.contains("不该读取"), "只认 .md / .mdc");
    }

    @Test
    void 不读取子目录里的AGENTS() throws Exception {
        Path nested = Files.createDirectories(workspace.resolve("src"));
        Files.writeString(nested.resolve("AGENTS.md"), "子目录不应读取", StandardCharsets.UTF_8);

        String loaded = WorkspaceInstructionLoader.load(workspace.toString());

        assertEquals("", loaded, "根目录来源不递归");
    }

    @Test
    void 超长文件截断并显式标注() throws Exception {
        Files.writeString(workspace.resolve("AGENTS.md"), "x".repeat(9_000), StandardCharsets.UTF_8);

        String loaded = WorkspaceInstructionLoader.load(workspace.toString());

        assertTrue(loaded.contains("内容过长，已截断"), "必须让模型知道内容不完整");
        assertTrue(loaded.length() < WorkspaceInstructionLoader.MAX_FILE_CHARS + 500,
                "截断后不能继续膨胀：" + loaded.length());
    }

    @Test
    void 去除UTF8BOM() throws Exception {
        Files.writeString(workspace.resolve("AGENTS.md"), "\uFEFF# 规则", StandardCharsets.UTF_8);

        String loaded = WorkspaceInstructionLoader.load(workspace.toString());

        assertFalse(loaded.contains("\uFEFF"), "BOM 不应进入 system prompt");
        assertTrue(loaded.contains("# 规则"));
    }

    @Test
    void 非法编码文件跳过其他文件继续生效() throws Exception {
        Files.write(workspace.resolve("AGENTS.md"), new byte[]{(byte) 0xFF, (byte) 0xFE});
        Files.writeString(workspace.resolve("CLAUDE.md"), "正常约定", StandardCharsets.UTF_8);

        String loaded = WorkspaceInstructionLoader.load(workspace.toString());

        assertFalse(loaded.contains("--- AGENTS.md ---"), "非法编码文件应被跳过");
        assertTrue(loaded.contains("正常约定"), loaded);
    }

    @Test
    void 规则文件列表按优先级返回相对路径() throws Exception {
        Files.writeString(workspace.resolve("AGENTS.md"), "a", StandardCharsets.UTF_8);
        Path own = Files.createDirectories(workspace.resolve(".lunargold/rules"));
        Files.writeString(own.resolve("rules.md"), "b", StandardCharsets.UTF_8);

        List<String> names = WorkspaceInstructionLoader.ruleFiles(workspace).stream()
                .map(p -> WorkspaceInstructionLoader.relativeName(workspace, p))
                .toList();

        assertEquals(List.of(".lunargold/rules/rules.md", "AGENTS.md"), names);
    }
}
