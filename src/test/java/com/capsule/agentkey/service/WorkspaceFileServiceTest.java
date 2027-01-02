package com.capsule.agentkey.service;

import com.capsule.agentkey.exception.BusinessException;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.test.util.ReflectionTestUtils;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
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
        ReflectionTestUtils.setField(service, "maxEditBytes", 16L * 1024 * 1024);
        ReflectionTestUtils.setField(service, "maxSearchMillis", 60000L);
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
    void 超过编辑上限的文件拒绝编辑且保持原样() throws Exception {
        String original = "x".repeat(4096);
        Files.writeString(workspace.resolve("Huge.java"), original);
        ReflectionTestUtils.setField(service, "maxEditBytes", 1024L);

        assertThrows(BusinessException.class,
                () -> service.editFile(workspace.toString(), "Huge.java", "x", "y", false));
        assertEquals(original, Files.readString(workspace.resolve("Huge.java")));
    }

    @Test
    void 超过写上限但未超编辑上限的文件仍可流式编辑() throws Exception {
        String original = "a".repeat(2000) + "TARGET" + "b".repeat(2000);
        Files.writeString(workspace.resolve("Big.java"), original);
        // 旧实现用 maxWriteBytes 限制编辑导致大文件无法局部修改；现在走流式路径
        ReflectionTestUtils.setField(service, "maxWriteBytes", 1024);

        WorkspaceFileService.EditOutcome outcome =
                service.editFile(workspace.toString(), "Big.java", "TARGET", "DONE", false);

        assertEquals(1, outcome.replaced());
        assertEquals("a".repeat(2000) + "DONE" + "b".repeat(2000),
                Files.readString(workspace.resolve("Big.java")));
    }

    @Test
    void 流式编辑支持跨缓冲区边界匹配与全部替换() throws Exception {
        String marker = "CROSS_BUFFER_NEEDLE";
        StringBuilder sb = new StringBuilder();
        sb.append("x".repeat(8190)).append(marker).append("y".repeat(100));
        sb.append("\n").append(marker).append("\n");
        Files.writeString(workspace.resolve("Cross.java"), sb.toString());

        WorkspaceFileService.EditOutcome outcome =
                service.editFile(workspace.toString(), "Cross.java", marker, "REPLACED", true);

        assertEquals(2, outcome.occurrences());
        assertEquals(2, outcome.replaced());
        String content = Files.readString(workspace.resolve("Cross.java"));
        assertFalse(content.contains(marker));
        assertEquals("x".repeat(8190) + "REPLACED" + "y".repeat(100) + "\nREPLACED\n", content);
    }

    @Test
    void 按行区间读取返回带行号的片段() throws Exception {
        Files.writeString(workspace.resolve("Demo.java"), "line1\nline2\nline3\nline4\n");

        // 小文件（未超 100KB）也必须遵守 offset/limit，不能把整文件塞回上下文
        assertEquals("2| line2\n3| line3\n",
                service.readFile(workspace.toString(), "Demo.java", 2, 2));
    }

    @Test
    void 只传limit时从第一行开始截取() throws Exception {
        Files.writeString(workspace.resolve("Demo.java"), "line1\nline2\nline3\nline4\n");

        assertEquals("1| line1\n2| line2\n",
                service.readFile(workspace.toString(), "Demo.java", null, 2));
    }

    @Test
    void 不传offset和limit时仍返回完整内容() throws Exception {
        Files.writeString(workspace.resolve("Demo.java"), "line1\nline2\nline3\nline4\n");

        assertEquals("line1\nline2\nline3\nline4\n",
                service.readFile(workspace.toString(), "Demo.java", null, null));
    }

    @Test
    void 起始行超出文件范围时给出总行数提示() throws Exception {
        Files.writeString(workspace.resolve("Demo.java"), "line1\nline2\nline3\nline4\n");

        assertEquals("（第 99 行开始没有内容：文件共 4 行）",
                service.readFile(workspace.toString(), "Demo.java", 99, 5));
    }

    @Test
    void 多处匹配默认拒绝并给出行号与replaceAll提示() throws Exception {
        Files.writeString(workspace.resolve("Demo.txt"), "a a a");

        BusinessException ex = assertThrows(BusinessException.class,
                () -> service.editFile(workspace.toString(), "Demo.txt", "a", "b", false));

        assertTrue(ex.getMessage().contains("3 处"), ex.getMessage());
        assertTrue(ex.getMessage().contains("第 1 行"), ex.getMessage());
        assertTrue(ex.getMessage().contains("replaceAll=true"), ex.getMessage());
        assertEquals("a a a", Files.readString(workspace.resolve("Demo.txt")));
        assertEquals(0, workspace.toFile().listFiles((d, name) -> name.startsWith(".agentkey-edit-")).length);
    }

    @Test
    void 多处跨行匹配拒绝时列出不同行号() throws Exception {
        Files.writeString(workspace.resolve("Multi.java"),
                "int a = 1;\nvoid run() { a = 2; }\nvoid other() { a = 3; }\n");

        BusinessException ex = assertThrows(BusinessException.class,
                () -> service.editFile(workspace.toString(), "Multi.java", "a = ", "b = ", false));

        assertTrue(ex.getMessage().contains("3 处"), ex.getMessage());
        assertTrue(ex.getMessage().contains("1、2、3"), ex.getMessage());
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
    void 超长搜索内容报错给出可操作提示() {
        String longPattern = "method".repeat(100);
        BusinessException ex = assertThrows(BusinessException.class,
                () -> service.searchInFiles(workspace.toString(), longPattern, null, true));
        assertTrue(ex.getMessage().contains("上限 500"), "报错应写明上限：" + ex.getMessage());
        assertTrue(ex.getMessage().contains("拆成多个"), "报错应提示拆分搜索：" + ex.getMessage());
        assertTrue(ex.getMessage().contains("read_file"), "报错应提示可直接读文件：" + ex.getMessage());
        assertTrue(ex.getMessage().contains("regex=true"), "报错应说明 OR 需要 regex=true：" + ex.getMessage());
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
    void 搜索和查找统一跳过忽略目录与锁文件() throws Exception {
        Files.createDirectories(workspace.resolve("src"));
        Files.createDirectories(workspace.resolve("node_modules/pkg"));
        Files.createDirectories(workspace.resolve(".venv/lib"));
        Files.writeString(workspace.resolve("src/App.java"), "needle");
        Files.writeString(workspace.resolve("node_modules/pkg/a.js"), "needle");
        Files.writeString(workspace.resolve(".venv/lib/a.py"), "needle");
        Files.writeString(workspace.resolve("package-lock.json"), "{\"x\":\"needle\"}");
        Files.writeString(workspace.resolve("src/Sub.java"), "needle");

        WorkspaceFileService.SearchOutcome outcome =
                service.searchFiles(workspace.toString(), "needle", null, false);

        assertEquals(2, outcome.hits().size());
        assertEquals(List.of("src/App.java", "src/Sub.java"),
                outcome.hits().stream().map(WorkspaceFileService.SearchHit::file).sorted().toList());

        var glob = service.findFilesByGlob(workspace.toString(), "**/*", "", 50);
        assertTrue(glob.files().stream().noneMatch(n ->
                n.relativePath().contains("node_modules") || n.relativePath().contains(".venv")
                        || n.relativePath().equals("package-lock.json")), glob.files().toString());
        var byName = service.findFilesByName(workspace.toString(), "a", 50);
        assertTrue(byName.stream().noneMatch(n -> n.relativePath().contains("node_modules")
                || n.relativePath().contains(".venv")), byName.toString());
    }

    @Test
    void 搜索达到时间预算时提前停止并标记原因() throws Exception {
        for (int i = 0; i < 6; i++) {
            Files.writeString(workspace.resolve("F" + i + ".java"), "needle");
        }
        ReflectionTestUtils.setField(service, "maxSearchMillis", 10L);
        java.util.concurrent.atomic.AtomicLong ticks = new java.util.concurrent.atomic.AtomicLong(0);
        // 每次读取时钟前进 6ms：首次取 deadline 后第二轮检查即超预算
        service.setNanoClock(() -> ticks.addAndGet(6_000_000L));

        WorkspaceFileService.SearchOutcome outcome =
                service.searchFiles(workspace.toString(), "needle", "*.java", false);

        assertTrue(outcome.truncated());
        assertTrue(outcome.stopReason() != null && outcome.stopReason().contains("时间预算"), outcome.stopReason());
        assertTrue(outcome.scannedFiles() < 6, "应提前停止，实际扫描 " + outcome.scannedFiles());
    }

    @Test
    void glob查找达到时间预算时标记原因() throws Exception {
        for (int i = 0; i < 6; i++) {
            Files.writeString(workspace.resolve("G" + i + ".java"), "class G" + i + " {}");
        }
        ReflectionTestUtils.setField(service, "maxSearchMillis", 10L);
        java.util.concurrent.atomic.AtomicLong ticks = new java.util.concurrent.atomic.AtomicLong(0);
        service.setNanoClock(() -> ticks.addAndGet(6_000_000L));

        var outcome = service.findFilesByGlob(workspace.toString(), "*.java", "", 50);

        assertTrue(outcome.truncated());
        assertTrue(outcome.stopReason() != null && outcome.stopReason().contains("时间预算"), outcome.stopReason());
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
            assertTrue(files.noneMatch(p -> p.getFileName().toString().startsWith(".agentkey-")));
        }
    }

    @Test
    void 批量编辑提交失败时恢复并保持原文件mtime与快照一致() throws Exception {
        Path a = workspace.resolve("A.java");
        Files.writeString(a, "alpha");
        Files.writeString(workspace.resolve("B.java"), "beta");
        // 读取建立快照，后续即使回滚恢复也不应误报外部修改
        service.readFile(workspace.toString(), "A.java");
        long mtimeBefore = Files.getLastModifiedTime(a).toMillis();
        WorkspaceFileService failing = new WorkspaceFileService() {
            private int commits = 0;

            @Override
            void commit(Path temp, Path target) throws IOException {
                if (++commits == 2) throw new IOException("模拟磁盘写入失败");
                super.commit(temp, target);
            }
        };
        ReflectionTestUtils.setField(failing, "maxEditBytes", 16L * 1024 * 1024);
        failing.readFile(workspace.toString(), "A.java");

        assertThrows(BusinessException.class, () -> failing.editFiles(workspace.toString(), List.of(
                new WorkspaceFileService.BatchEdit("A.java", "alpha", "ALPHA", false),
                new WorkspaceFileService.BatchEdit("B.java", "beta", "BETA", false))));

        assertEquals("alpha", Files.readString(a));
        assertEquals(mtimeBefore, Files.getLastModifiedTime(a).toMillis());
        // 回滚后继续编辑不应把内部回滚误判成外部修改
        var out = failing.editFiles(workspace.toString(), List.of(
                new WorkspaceFileService.BatchEdit("A.java", "alpha", "ALPHA2", false)));
        assertEquals(1, out.size());
        assertEquals("ALPHA2", Files.readString(a));
    }

    @Test
    void 批量编辑支持超过写上限的大文件与同文件多步替换() throws Exception {
        String head = "a".repeat(600 * 1024);
        String tail = "b".repeat(600 * 1024);
        Files.writeString(workspace.resolve("Big.java"), head + "TOKEN_ONE" + tail);
        ReflectionTestUtils.setField(service, "maxWriteBytes", 1024);

        var outcomes = service.editFiles(workspace.toString(), List.of(
                new WorkspaceFileService.BatchEdit("Big.java", "TOKEN_ONE", "TOKEN_TWO", false),
                new WorkspaceFileService.BatchEdit("Big.java", "TOKEN_TWO", "TOKEN_THREE", false)));

        assertEquals(1, outcomes.size());
        assertEquals(2, outcomes.get(0).replaced());
        assertEquals(head + "TOKEN_THREE" + tail, Files.readString(workspace.resolve("Big.java")));
        try (Stream<Path> files = Files.list(workspace)) {
            assertTrue(files.noneMatch(p -> p.getFileName().toString().startsWith(".agentkey-")));
        }
    }

    @Test
    void 批量编辑检测外部修改并整批拒绝() throws Exception {
        Files.writeString(workspace.resolve("A.java"), "alpha");
        Files.writeString(workspace.resolve("B.java"), "beta");
        service.readFile(workspace.toString(), "A.java");
        service.readFile(workspace.toString(), "B.java");
        // 模拟外部改动 B.java
        Files.writeString(workspace.resolve("B.java"), "beta external");

        BusinessException ex = assertThrows(BusinessException.class,
                () -> service.editFiles(workspace.toString(), List.of(
                        new WorkspaceFileService.BatchEdit("A.java", "alpha", "ALPHA", false),
                        new WorkspaceFileService.BatchEdit("B.java", "beta", "BETA", false))));

        assertTrue(ex.getMessage().contains("外部修改"), ex.getMessage());
        assertEquals("alpha", Files.readString(workspace.resolve("A.java")));
        assertEquals("beta external", Files.readString(workspace.resolve("B.java")));
    }

    @Test
    void 读取后外部修改再编辑被拒绝且原文件不变() throws Exception {
        Path file = workspace.resolve("P.java");
        Files.writeString(file, "alpha beta");
        service.readFile(workspace.toString(), "P.java");
        Files.writeString(file, "alpha beta external");

        BusinessException ex = assertThrows(BusinessException.class,
                () -> service.editFile(workspace.toString(), "P.java", "alpha", "gamma", false));

        assertTrue(ex.getMessage().contains("外部修改"), ex.getMessage());
        assertTrue(ex.getMessage().contains("read_file"), ex.getMessage());
        assertEquals("alpha beta external", Files.readString(file));
    }

    @Test
    void expectedHash与expectedMtime匹配才允许写入() throws Exception {
        Path file = workspace.resolve("H.java");
        String content = "hello target";
        Files.writeString(file, content);
        String hash = WorkspaceFileService.sha256Hex(content);
        long mtime = Files.getLastModifiedTime(file).toMillis();

        // 错误 hash 拒绝
        BusinessException hashMismatch = assertThrows(BusinessException.class,
                () -> service.editFile(workspace.toString(), "H.java", "target", "done",
                        false, "deadbeef", null));
        assertTrue(hashMismatch.getMessage().contains("外部修改"), hashMismatch.getMessage());
        assertEquals(content, Files.readString(file));

        // 错误 mtime 拒绝
        BusinessException mtimeMismatch = assertThrows(BusinessException.class,
                () -> service.editFile(workspace.toString(), "H.java", "target", "done",
                        false, hash, mtime + 12345));
        assertTrue(mtimeMismatch.getMessage().contains("外部修改"), mtimeMismatch.getMessage());
        assertEquals(content, Files.readString(file));

        // 正确 hash + mtime 允许写入
        var outcome = service.editFile(workspace.toString(), "H.java", "target", "done",
                false, hash, mtime);
        assertEquals(1, outcome.replaced());
        assertEquals("hello done", Files.readString(file));
    }

    @Test
    void 写入窗口被外部修改时中止并清理临时文件() throws Exception {
        Path file = workspace.resolve("Window.java");
        String marker = "UNIQUE_WINDOW_TARGET";
        StringBuilder sb = new StringBuilder();
        String line = "    public int value() { return 123456789; } // padding padding padding padding padding\n";
        for (int i = 0; i < 60_000; i++) {
            if (i == 30_000) {
                sb.append("    // ").append(marker).append('\n');
            }
            sb.append(line);
        }
        Files.writeString(file, sb.toString());

        java.util.concurrent.atomic.AtomicBoolean modified = new java.util.concurrent.atomic.AtomicBoolean(false);
        Thread mutator = new Thread(() -> {
            long deadline = System.currentTimeMillis() + 10_000;
            while (!modified.get() && System.currentTimeMillis() < deadline) {
                try (Stream<Path> files = Files.list(workspace)) {
                    if (files.anyMatch(p -> p.getFileName().toString().startsWith(".agentkey-edit-"))) {
                        try {
                            Files.writeString(file, "EXTERNAL CHANGE", StandardCharsets.UTF_8);
                            modified.set(true);
                        } catch (IOException ignored) {
                            // 重试
                        }
                        return;
                    }
                } catch (IOException ignored) {
                    // 继续轮询
                }
                Thread.onSpinWait();
            }
        });
        mutator.start();
        BusinessException ex = assertThrows(BusinessException.class,
                () -> service.editFile(workspace.toString(), "Window.java", marker, "REPLACED", false));
        mutator.join(2000);

        assertTrue(modified.get(), "测试未能在写入窗口触发外部修改");
        assertTrue(ex.getMessage().contains("外部修改"), ex.getMessage());
        assertEquals("EXTERNAL CHANGE", Files.readString(file));
        try (Stream<Path> files = Files.list(workspace)) {
            assertTrue(files.noneMatch(p -> p.getFileName().toString().startsWith(".agentkey-")));
        }
    }

    @Test
    void 编辑失败不破坏原文件且不影响后续正确编辑() throws Exception {
        Files.writeString(workspace.resolve("Retry.java"), "dup dup");
        service.readFile(workspace.toString(), "Retry.java");

        assertThrows(BusinessException.class,
                () -> service.editFile(workspace.toString(), "Retry.java", "dup", "x", false));
        assertEquals("dup dup", Files.readString(workspace.resolve("Retry.java")));

        // 失败不应污染快照，随后唯一匹配的编辑仍可通过外部修改校验
        var outcome = service.editFile(workspace.toString(), "Retry.java", "dup dup", "ok", false);
        assertEquals(1, outcome.replaced());
        assertEquals("ok", Files.readString(workspace.resolve("Retry.java")));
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

    @Test
    void 编辑CRLF文件时LF入参自动适配且保持CRLF() throws Exception {
        Path file = workspace.resolve("Crlf.java");
        Files.writeString(file, "class Crlf {\r\n    void oldName() {}\r\n}\r\n");

        var outcome = service.editFile(workspace.toString(), "Crlf.java",
                "class Crlf {\n    void oldName() {}",
                "class Crlf {\n    void newName() {}", false);

        assertEquals(1, outcome.replaced());
        String content = Files.readString(file);
        assertEquals("class Crlf {\r\n    void newName() {}\r\n}\r\n", content);
        assertFalse(content.replace("\r\n", "").contains("\n"), "CRLF 文件改完必须仍是 CRLF");
    }

    @Test
    void 批量编辑CRLF文件时LF入参自动适配且保持CRLF() throws Exception {
        Path file = workspace.resolve("BatchCrlf.java");
        Files.writeString(file, "class BatchCrlf {\r\n    int a = 1;\r\n    int b = 2;\r\n}\r\n");

        var outcomes = service.editFiles(workspace.toString(), List.of(
                new WorkspaceFileService.BatchEdit("BatchCrlf.java",
                        "int a = 1;\n    int b = 2;",
                        "int a = 10;\n    int b = 20;", false)));

        assertEquals(1, outcomes.size());
        assertEquals(1, outcomes.get(0).replaced());
        String content = Files.readString(file);
        assertEquals("class BatchCrlf {\r\n    int a = 10;\r\n    int b = 20;\r\n}\r\n", content);
        assertFalse(content.replace("\r\n", "").contains("\n"), "CRLF 文件改完必须仍是 CRLF");
    }

    @Test
    void 编辑LF文件时CRLF入参自动适配且保持LF() throws Exception {
        Path file = workspace.resolve("Lf.java");
        Files.writeString(file, "class Lf {\n    void oldName() {}\n}\n");

        var outcome = service.editFile(workspace.toString(), "Lf.java",
                "class Lf {\r\n    void oldName() {}",
                "class Lf {\r\n    void newName() {}", false);

        assertEquals(1, outcome.replaced());
        String content = Files.readString(file);
        assertEquals("class Lf {\n    void newName() {}\n}\n", content);
        assertFalse(content.contains("\r"), "LF 文件改完必须仍是 LF");
    }

    @Test
    void CRLF文件多处匹配仍按唯一匹配语义拒绝() throws Exception {
        Path file = workspace.resolve("DupCrlf.java");
        Files.writeString(file, "a\r\nb\r\n---\r\na\r\nb\r\n");

        assertThrows(BusinessException.class, () -> service.editFile(
                workspace.toString(), "DupCrlf.java", "a\nb", "x", false));
        assertEquals("a\r\nb\r\n---\r\na\r\nb\r\n", Files.readString(file));
    }

    @Test
    void lua文本源码可正常读取与搜索() throws Exception {
        Files.writeString(workspace.resolve("init.lua"), "local needle = 1\nreturn needle\n");

        String text = service.readFile(workspace.toString(), "init.lua");

        assertEquals("local needle = 1\nreturn needle\n", text);
        List<WorkspaceFileService.SearchHit> hits =
                service.searchInFiles(workspace.toString(), "needle", null, false);
        assertEquals(2, hits.size());
    }

    @Test
    void 未知扩展名含NUL的伪造二进制被拒绝且搜索跳过() throws Exception {
        Files.write(workspace.resolve("fake.bar"), new byte[]{'a', 0, 'b', 'c'});
        Files.writeString(workspace.resolve("real.bar"), "plain text needle\n");

        assertThrows(BusinessException.class,
                () -> service.readFile(workspace.toString(), "fake.bar"));
        assertEquals("plain text needle\n",
                service.readFile(workspace.toString(), "real.bar"));
        List<WorkspaceFileService.SearchHit> hits =
                service.searchInFiles(workspace.toString(), "needle", null, false);
        assertEquals(1, hits.size());
        assertEquals("real.bar", hits.get(0).file());
    }

    @Test
    void 已知二进制扩展名即使看似文本也被拒绝() throws Exception {
        Files.writeString(workspace.resolve("image.png"), "not really png");

        assertThrows(BusinessException.class,
                () -> service.readFile(workspace.toString(), "image.png"));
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
