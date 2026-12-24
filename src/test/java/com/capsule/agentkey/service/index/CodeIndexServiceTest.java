package com.capsule.agentkey.service.index;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.time.Instant;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** P5-04：符号索引、增量缓存与统计；M3：统一忽略规则与时间/内存双预算。 */
class CodeIndexServiceTest {

    @TempDir
    Path workspace;

    private final CodeIndexService service = new CodeIndexService(new LightweightCodeIndexer());

    @Test
    void 索引跳过统一忽略目录与锁文件() throws IOException {
        write("src/App.java", "public class App {\n}\n");
        write("node_modules/pkg/index.js", "export function noisy() {}\n");
        write("target/Gen.java", "public class Gen {\n}\n");
        write(".venv/lib/a.py", "def noisy():\n    pass\n");
        write("package-lock.json", "{\"lockfileVersion\": 3}\n");

        CodeIndexService.WorkspaceIndex index = service.snapshot(workspace.toString(),
                CodeIndexService.ScanOptions.defaults());

        assertEquals(List.of("src/App.java"),
                index.files().stream().map(CodeIndexService.IndexedFile::path).toList());
    }

    @Test
    void 内存预算超限时提前停止并标记降级原因() throws IOException {
        for (int i = 0; i < 6; i++) {
            write("src/F" + i + ".java", "public class F" + i + " {\n    void m() {}\n}\n");
        }

        CodeIndexService.WorkspaceIndex index = service.snapshot(workspace.toString(),
                new CodeIndexService.ScanOptions(8, 100, 256 * 1024, 0, 400));

        assertTrue(index.limited());
        assertTrue(index.memoryDegraded(), index.stopReason());
        assertTrue(index.stopReason().contains("内存预算"), index.stopReason());
        assertTrue(index.files().size() < 6, "应提前停止，实际 " + index.files().size());
    }

    @Test
    void 时间预算超限时提前停止并标记降级原因() throws IOException {
        for (int i = 0; i < 6; i++) {
            write("src/T" + i + ".java", "public class T" + i + " {\n}\n");
        }
        java.util.concurrent.atomic.AtomicLong ticks = new java.util.concurrent.atomic.AtomicLong();
        service.setNanoClock(() -> ticks.addAndGet(2_000_000L));

        CodeIndexService.WorkspaceIndex index = service.snapshot(workspace.toString(),
                new CodeIndexService.ScanOptions(8, 100, 256 * 1024, 5, 0));

        assertTrue(index.limited());
        assertTrue(index.timeDegraded(), index.stopReason());
        assertTrue(index.stopReason().contains("时间预算"), index.stopReason());
        assertTrue(index.files().size() < 6, "应提前停止，实际 " + index.files().size());
    }

    @Test
    void indexesSymbolsAndFindsThemByName() throws IOException {
        write("src/main/java/com/demo/OrderService.java", """
                package com.demo;

                public class OrderService {
                    public String createOrder(String id) {
                        return id;
                    }
                }
                """);

        CodeIndexService.WorkspaceIndex index = service.snapshot(workspace.toString(),
                CodeIndexService.ScanOptions.defaults());

        assertEquals(1, index.files().size());
        List<String> names = index.files().get(0).symbols().stream().map(CodeSymbol::name).toList();
        assertTrue(names.contains("com.demo"), names.toString());
        assertTrue(names.contains("OrderService"), names.toString());
        assertTrue(names.contains("createOrder"), names.toString());
        assertEquals(names.size(), index.stats().symbolCount());

        List<CodeIndexService.SymbolMatch> matches =
                service.findSymbols(workspace.toString(), "orderservice", 10);
        assertEquals(1, matches.size());
        assertEquals("src/main/java/com/demo/OrderService.java", matches.get(0).path());
        assertEquals("OrderService", matches.get(0).symbol().name());
    }

    @Test
    void indexesAsyncExportedFunctionInTypeScript() throws IOException {
        //export async function 是 TS 里最常见的异步导出写法，中间多一个 async 不能被漏掉
        write("frontend/src/api/orderApi.ts", """
                export async function cancelOrderRemote(id: string) {
                  return id;
                }
                """);

        CodeIndexService.WorkspaceIndex index = service.snapshot(workspace.toString(),
                CodeIndexService.ScanOptions.defaults());

        List<String> names = index.files().get(0).symbols().stream().map(CodeSymbol::name).toList();
        assertTrue(names.contains("cancelOrderRemote"), names.toString());
    }

    @Test
    void rescansOnlyChangedFiles() throws IOException {
        write("A.java", "public class A {\n}\n");
        write("B.java", "public class B {\n}\n");

        CodeIndexService.WorkspaceIndex first = service.snapshot(workspace.toString(),
                CodeIndexService.ScanOptions.defaults());
        assertEquals(2, first.stats().scannedFiles());
        assertEquals(0, first.stats().reusedFiles());

        CodeIndexService.WorkspaceIndex second = service.snapshot(workspace.toString(),
                CodeIndexService.ScanOptions.defaults());
        assertEquals(0, second.stats().scannedFiles());
        assertEquals(2, second.stats().reusedFiles());

        write("A.java", "public class A {\n    public void changed() {\n    }\n}\n");
        Files.setLastModifiedTime(workspace.resolve("A.java"),
                FileTime.from(Instant.now().plusSeconds(5)));

        CodeIndexService.WorkspaceIndex third = service.snapshot(workspace.toString(),
                CodeIndexService.ScanOptions.defaults());
        assertEquals(1, third.stats().scannedFiles());
        assertEquals(1, third.stats().reusedFiles());
        List<String> names = third.files().stream()
                .flatMap(file -> file.symbols().stream())
                .map(CodeSymbol::name)
                .toList();
        assertTrue(names.contains("changed"), names.toString());
    }

    @Test
    void purgesDeletedFilesFromCache() throws IOException {
        write("A.java", "public class A {\n}\n");
        write("B.java", "public class B {\n}\n");
        service.snapshot(workspace.toString(), CodeIndexService.ScanOptions.defaults());

        Files.delete(workspace.resolve("B.java"));
        CodeIndexService.WorkspaceIndex index = service.snapshot(workspace.toString(),
                CodeIndexService.ScanOptions.defaults());

        assertEquals(1, index.files().size());
        assertEquals(1, index.stats().removedFiles());
        assertEquals(0, index.stats().scannedFiles());
        assertEquals(1, index.stats().reusedFiles());
    }

    @Test
    void skipsIgnoredDirectories() throws IOException {
        write("src/App.java", "public class App {\n}\n");
        write("node_modules/pkg/index.js", "export const hidden = 1;\n");

        CodeIndexService.WorkspaceIndex index = service.snapshot(workspace.toString(),
                CodeIndexService.ScanOptions.defaults());

        assertEquals(1, index.files().size());
        assertEquals("src/App.java", index.files().get(0).path());
        assertTrue(service.findSymbols(workspace.toString(), "hidden", 10).isEmpty());
    }

    @Test
    void skipsSymbolExtractionForOversizedFiles() throws IOException {
        write("Big.java", "public class Big {\n    public void method() {\n    }\n}\n");

        CodeIndexService.WorkspaceIndex index = service.snapshot(workspace.toString(),
                new CodeIndexService.ScanOptions(8, 500, 10));

        assertEquals(1, index.files().size());
        assertTrue(index.files().get(0).symbols().isEmpty());
        assertEquals(0, index.stats().symbolCount());
    }

    @Test
    void blankQueryReturnsNothing() throws IOException {
        write("A.java", "public class A {\n}\n");

        assertTrue(service.findSymbols(workspace.toString(), "  ", 10).isEmpty());
        assertTrue(service.findSymbols(workspace.toString(), "A", 0).isEmpty());
        assertFalse(service.findSymbols(workspace.toString(), "A", 10).isEmpty());
    }

    @Test
    void subtreeSnapshotCountsDepthFromSubDirectoryAndKeepsOtherCache() throws IOException {
        write("Other.java", "public class Other {\n}\n");
        write("src/deep/deeper/File.java", "public class File {\n}\n");

        CodeIndexService.ScanOptions shallow = new CodeIndexService.ScanOptions(2, 500,
                CodeIndexService.ScanOptions.defaults().maxFileBytes());
        CodeIndexService.WorkspaceIndex full = service.snapshot(workspace.toString(), shallow);
        assertEquals(1, full.files().size(), "根目录浅扫描看不到深层文件");

        CodeIndexService.WorkspaceIndex subtree =
                service.snapshot(workspace.toString(), shallow, "src/deep");
        assertEquals(1, subtree.files().size());
        assertEquals("src/deep/deeper/File.java", subtree.files().get(0).path());
        assertEquals(0, subtree.stats().removedFiles(), "子树扫描不能清理子目录之外的缓存");

        CodeIndexService.WorkspaceIndex again =
                service.snapshot(workspace.toString(), shallow, "src/deep");
        assertEquals(1, again.files().size());
        assertEquals(0, again.stats().scannedFiles(), "子树重复扫描应命中缓存");
        assertEquals(1, again.stats().reusedFiles());
    }

    @Test
    void 子树索引拒绝上级目录逃逸() throws IOException {
        Path outside = Files.createTempDirectory("code-index-outside-");
        Files.writeString(outside.resolve("Secret.java"), "public class Secret {\n}\n");

        assertTrue(service.snapshot(workspace.toString(),
                CodeIndexService.ScanOptions.defaults(), "../" + outside.getFileName()).files().isEmpty(),
                "子目录参数不能通过 .. 跳出工作区");
    }

    @Test
    void 子树索引拒绝符号链接目录逃逸() throws IOException {
        Path outside = Files.createTempDirectory("code-index-link-outside-");
        Files.writeString(outside.resolve("Secret.java"), "public class Secret {\n}\n");
        Path link = workspace.resolve("outside-link");
        try {
            Files.createSymbolicLink(link, outside);
        } catch (IOException | UnsupportedOperationException e) {
            org.junit.jupiter.api.Assumptions.assumeTrue(false, "当前系统不允许创建软链接");
        }

        assertTrue(service.snapshot(workspace.toString(),
                CodeIndexService.ScanOptions.defaults(), "outside-link").files().isEmpty(),
                "软链接子目录指向工作区外时必须拒绝索引");
    }

    private void write(String relativePath, String content) throws IOException {
        Path file = workspace.resolve(relativePath);
        Files.createDirectories(file.getParent());
        Files.writeString(file, content);
    }
}
