package com.capsule.agentkey.service;

import com.capsule.agentkey.exception.BusinessException;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.test.util.ReflectionTestUtils;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

class WorkspaceFileServiceTest {

    private final WorkspaceFileService service = new WorkspaceFileService();

    @TempDir
    Path workspace;

    /** 脱离 Spring 容器时 @Value 字段为 0，注入生产默认值，避免把配置缺失误测成业务行为 */
    @BeforeEach
    void applyProductionDefaults() {
        ReflectionTestUtils.setField(service, "maxReadBytes", 102400);
        ReflectionTestUtils.setField(service, "maxWriteBytes", 524288);
        ReflectionTestUtils.setField(service, "maxSearchResults", 50);
        ReflectionTestUtils.setField(service, "maxScanFiles", 20000);
        ReflectionTestUtils.setField(service, "maxListDepth", 64);
    }

    @Test
    void 普通路径与尚不存在的嵌套文件可以解析() {
        assertDoesNotThrow(() -> service.resolveInWorkspace(workspace, "src/main/App.java"));
    }

    @Test
    void 点路径逃逸直接拒绝() {
        assertThrows(BusinessException.class,
                () -> service.resolveInWorkspace(workspace, "../outside.txt"));
    }

    @Test
    void 文件软链接不能指向工作区外() throws Exception {
        Path outside = Files.createTempFile("workspace-outside-", ".txt");
        Path link = workspace.resolve("outside-link.txt");
        assumeTrue(createLink(link, outside), "当前系统不允许创建软链接");

        assertThrows(BusinessException.class,
                () -> service.readFile(workspace.toString(), link.getFileName().toString()));
    }

    @Test
    void 新建文件的父目录软链接不能指向工作区外() throws Exception {
        Path outside = Files.createTempDirectory("workspace-outside-dir-");
        Path link = workspace.resolve("outside-dir");
        assumeTrue(createLink(link, outside), "当前系统不允许创建目录软链接");

        assertThrows(BusinessException.class,
                () -> service.writeFile(workspace.toString(), "outside-dir/new.txt", "blocked"));
    }

    @Test
    void 单链目录合并成一级包二级包() throws Exception {
        Files.createDirectories(workspace.resolve("src/main/java/com/demo"));
        Files.writeString(workspace.resolve("src/main/java/com/demo/App.java"), "class App {}");
        Files.createDirectories(workspace.resolve("src/main/resources"));

        // 默认逐级展示
        assertEquals("com", service.listDir(workspace.toString(), "src/main/java").get(0).name());

        // compact 时单链合并成一行，路径仍指向最深一层，方便继续展开
        var compact = service.listDir(workspace.toString(), "src/main/java", true);
        assertEquals(1, compact.size());
        assertEquals("com.demo", compact.get(0).name());
        assertEquals("src/main/java/com/demo", compact.get(0).relativePath());
        assertTrue(compact.get(0).isDirectory());

        // 有多个子项的目录不合并
        assertEquals("main", service.listDir(workspace.toString(), "src", true).get(0).name());
    }

    @Test
    void 大文件编辑不会把截断内容写回() throws Exception {
        String head = "a".repeat(2000);
        String tail = "b".repeat(2000);
        Files.writeString(workspace.resolve("Big.java"), head + "NEEDLE" + tail);
        // 读取上限故意设小：旧实现会把前 1024 字节当成完整内容再写回
        ReflectionTestUtils.setField(service, "maxReadBytes", 1024);

        WorkspaceFileService.EditOutcome outcome =
                service.editFile(workspace.toString(), "Big.java", "NEEDLE", "DONE", false);

        assertEquals(1, outcome.replaced());
        String content = Files.readString(workspace.resolve("Big.java"));
        assertEquals(head + "DONE" + tail, content);
        assertFalse(content.contains("文件过大"));
    }

    @Test
    void 超过写上限的文件拒绝编辑且保持原样() throws Exception {
        String original = "x".repeat(4096);
        Files.writeString(workspace.resolve("Huge.java"), original);
        ReflectionTestUtils.setField(service, "maxWriteBytes", 1024);

        assertThrows(BusinessException.class,
                () -> service.editFile(workspace.toString(), "Huge.java", "x", "y", false));
        assertEquals(original, Files.readString(workspace.resolve("Huge.java")));
    }

    @Test
    void 按行区间读取返回带行号的片段() throws Exception {
        Files.writeString(workspace.resolve("Demo.java"), "line1\nline2\nline3\nline4\n");

        assertEquals("2| line2\n3| line3\n",
                service.readFile(workspace.toString(), "Demo.java", 2, 2));
    }

    @Test
    void 起始行超出文件范围时给出总行数提示() throws Exception {
        Files.writeString(workspace.resolve("Demo.java"), "line1\nline2\nline3\nline4\n");

        assertEquals("（第 99 行开始没有内容：文件共 4 行）",
                service.readFile(workspace.toString(), "Demo.java", 99, 5));
    }

    @Test
    void 编辑默认只替换第一处并报告匹配数() throws Exception {
        Files.writeString(workspace.resolve("Demo.txt"), "a a a");

        WorkspaceFileService.EditOutcome outcome =
                service.editFile(workspace.toString(), "Demo.txt", "a", "b", false);

        assertEquals(3, outcome.occurrences());
        assertEquals(1, outcome.replaced());
        assertEquals("b a a", Files.readString(workspace.resolve("Demo.txt")));
    }

    @Test
    void 编辑可以一次替换全部匹配() throws Exception {
        Files.writeString(workspace.resolve("Demo.txt"), "a a a");

        WorkspaceFileService.EditOutcome outcome =
                service.editFile(workspace.toString(), "Demo.txt", "a", "b", true);

        assertEquals(3, outcome.occurrences());
        assertEquals(3, outcome.replaced());
        assertEquals("b b b", Files.readString(workspace.resolve("Demo.txt")));
    }

    @Test
    void 搜索支持正则模式() throws Exception {
        Files.writeString(workspace.resolve("App.java"), "public class App {}");
        Files.writeString(workspace.resolve("README.md"), "App documentation");

        var hits = service.searchInFiles(workspace.toString(), "class\\s+App", "*.java", true);

        assertEquals(1, hits.size());
        assertEquals("App.java", hits.get(0).file());
        assertEquals(1, hits.get(0).line());
    }

    @Test
    void 无效正则在搜索前被拒绝() {
        assertThrows(BusinessException.class,
                () -> service.searchInFiles(workspace.toString(), "([", null, true));
    }

    @Test
    void 深层目录中的文件仍可被检索到() throws Exception {
        Path deep = workspace.resolve("a/b/c/d/e/f/g/h/i/j/k");
        Files.createDirectories(deep);
        Files.writeString(deep.resolve("Deep.java"), "class Deep {}");

        var hits = service.searchInFiles(workspace.toString(), "class Deep", "*.java", false);

        assertEquals(1, hits.size());
        assertEquals("a/b/c/d/e/f/g/h/i/j/k/Deep.java", hits.get(0).file());
    }

    @Test
    void 达到扫描上限时返回截断标记() throws Exception {
        Files.writeString(workspace.resolve("A.java"), "needle");
        Files.writeString(workspace.resolve("B.java"), "needle");
        ReflectionTestUtils.setField(service, "maxScanFiles", 1);

        WorkspaceFileService.SearchOutcome outcome =
                service.searchFiles(workspace.toString(), "needle", "*.java", false);

        assertEquals(1, outcome.hits().size());
        assertEquals(1, outcome.scannedFiles());
        assertTrue(outcome.truncated());
    }

    @Test
    void 按文件名查找可以命中深层文件() throws Exception {
        Path deep = workspace.resolve("x/y/z/w/v/u/t");
        Files.createDirectories(deep);
        Files.writeString(deep.resolve("TargetFile.java"), "class T {}");

        var nodes = service.findFilesByName(workspace.toString(), "targetfile", 10);

        assertEquals(1, nodes.size());
        assertEquals("TargetFile.java", nodes.get(0).name());
    }

    @Test
    void 按文件名glob查找文件() throws Exception {
        Files.createDirectories(workspace.resolve("src/main/java/com/demo"));
        Files.writeString(workspace.resolve("src/main/java/com/demo/UserService.java"), "class UserService {}");
        Files.writeString(workspace.resolve("README.md"), "# demo");

        var outcome = service.findFilesByGlob(workspace.toString(), "*.java", "", 50);

        assertEquals(1, outcome.files().size());
        assertEquals("src/main/java/com/demo/UserService.java", outcome.files().get(0).relativePath());
    }

    @Test
    void 含路径的glob匹配相对路径并可用子目录限定() throws Exception {
        Files.createDirectories(workspace.resolve("src/main/java/com/demo"));
        Files.createDirectories(workspace.resolve("docs"));
        Files.writeString(workspace.resolve("src/main/java/com/demo/UserService.java"), "class UserService {}");
        Files.writeString(workspace.resolve("src/main/java/com/demo/Other.java"), "class Other {}");
        Files.writeString(workspace.resolve("docs/UserService.md"), "doc");

        var byPath = service.findFilesByGlob(workspace.toString(), "**/*Service.java", "", 50);
        assertEquals(1, byPath.files().size());

        var scoped = service.findFilesByGlob(workspace.toString(), "*.java", "src/main/java/com/demo", 50);
        assertEquals(2, scoped.files().size());
    }

    @Test
    void glob超出扫描预算时返回截断标记() throws Exception {
        Files.writeString(workspace.resolve("A.java"), "class A {}");
        Files.writeString(workspace.resolve("B.java"), "class B {}");
        ReflectionTestUtils.setField(service, "maxScanFiles", 1);

        var outcome = service.findFilesByGlob(workspace.toString(), "*.java", "", 50);

        assertEquals(1, outcome.files().size());
        assertTrue(outcome.truncated());
    }

    @Test
    void 无效glob被拒绝() {
        assertThrows(BusinessException.class,
                () -> service.findFilesByGlob(workspace.toString(), "[", "", 50));
    }

    @Test
    void 批量编辑跨文件成功() throws Exception {
        Files.writeString(workspace.resolve("A.java"), "class A { void oldName() {} }");
        Files.writeString(workspace.resolve("B.java"), "class B { void oldName() {} }");

        var outcomes = service.editFiles(workspace.toString(), List.of(
                new WorkspaceFileService.BatchEdit("A.java", "oldName", "newName", false),
                new WorkspaceFileService.BatchEdit("B.java", "oldName", "newName", false)));

        assertEquals(2, outcomes.size());
        assertTrue(Files.readString(workspace.resolve("A.java")).contains("newName"));
        assertTrue(Files.readString(workspace.resolve("B.java")).contains("newName"));
    }

    @Test
    void 批量编辑任一原文缺失时整体不写入() throws Exception {
        Files.writeString(workspace.resolve("A.java"), "oldName");
        Files.writeString(workspace.resolve("B.java"), "other");

        assertThrows(BusinessException.class, () -> service.editFiles(workspace.toString(), List.of(
                new WorkspaceFileService.BatchEdit("A.java", "oldName", "newName", false),
                new WorkspaceFileService.BatchEdit("B.java", "oldName", "newName", false))));

        assertEquals("oldName", Files.readString(workspace.resolve("A.java")));
        assertEquals("other", Files.readString(workspace.resolve("B.java")));
    }

    @Test
    void 同一文件的多条批量编辑按顺序应用() throws Exception {
        Files.writeString(workspace.resolve("A.java"), "alpha beta");

        var outcomes = service.editFiles(workspace.toString(), List.of(
                new WorkspaceFileService.BatchEdit("A.java", "alpha", "gamma", false),
                new WorkspaceFileService.BatchEdit("A.java", "beta", "delta", false)));

        assertEquals("gamma delta", Files.readString(workspace.resolve("A.java")));
        assertEquals(1, outcomes.size());
        assertEquals(2, outcomes.get(0).replaced());
    }

    @Test
    void 批量编辑要求原文在文件中唯一() throws Exception {
        Files.writeString(workspace.resolve("A.java"), "same same");

        assertThrows(BusinessException.class, () -> service.editFiles(workspace.toString(), List.of(
                new WorkspaceFileService.BatchEdit("A.java", "same", "other", false))));

        assertEquals("same same", Files.readString(workspace.resolve("A.java")));
    }

    @Test
    void 批量编辑大文件不会截断() throws Exception {
        String head = "a".repeat(2000);
        String tail = "b".repeat(2000);
        Files.writeString(workspace.resolve("Big.java"), head + "NEEDLE" + tail);
        ReflectionTestUtils.setField(service, "maxReadBytes", 1024);

        service.editFiles(workspace.toString(), List.of(
                new WorkspaceFileService.BatchEdit("Big.java", "NEEDLE", "DONE", false)));

        assertEquals(head + "DONE" + tail, Files.readString(workspace.resolve("Big.java")));
    }

    @Test
    void 提交中途失败时恢复已提交文件并清理临时文件() throws Exception {
        Files.writeString(workspace.resolve("A.java"), "alpha");
        Files.writeString(workspace.resolve("B.java"), "beta");
        WorkspaceFileService failing = new WorkspaceFileService() {
            private int commits = 0;

            @Override
            void commit(Path temp, Path target) throws IOException {
                if (++commits == 2) throw new IOException("模拟磁盘写入失败");
                super.commit(temp, target);
            }
        };
        ReflectionTestUtils.setField(failing, "maxReadBytes", 102400);
        ReflectionTestUtils.setField(failing, "maxWriteBytes", 524288);

        assertThrows(BusinessException.class, () -> failing.editFiles(workspace.toString(), List.of(
                new WorkspaceFileService.BatchEdit("A.java", "alpha", "ALPHA", false),
                new WorkspaceFileService.BatchEdit("B.java", "beta", "BETA", false))));

        assertEquals("alpha", Files.readString(workspace.resolve("A.java")));
        assertEquals("beta", Files.readString(workspace.resolve("B.java")));
        try (Stream<Path> files = Files.list(workspace)) {
            assertTrue(files.noneMatch(p -> p.getFileName().toString().startsWith(".agentkey-edit-")));
        }
    }

    @Test
    void 批量编辑条数超过上限被拒绝() {
        List<WorkspaceFileService.BatchEdit> edits = new ArrayList<>();
        for (int i = 0; i < 41; i++) {
            edits.add(new WorkspaceFileService.BatchEdit("A.java", "a", "b", false));
        }
        assertThrows(BusinessException.class, () -> service.editFiles(workspace.toString(), edits));
    }

    @Test
    void 批量编辑文件数超过上限被拒绝() {
        List<WorkspaceFileService.BatchEdit> edits = new ArrayList<>();
        for (int i = 0; i < 13; i++) {
            edits.add(new WorkspaceFileService.BatchEdit("F" + i + ".java", "a", "b", false));
        }
        assertThrows(BusinessException.class, () -> service.editFiles(workspace.toString(), edits));
    }

    private boolean createLink(Path link, Path target) {
        try {
            Files.createSymbolicLink(link, target);
            return true;
        } catch (Exception | LinkageError e) {
            return false;
        }
    }
}
