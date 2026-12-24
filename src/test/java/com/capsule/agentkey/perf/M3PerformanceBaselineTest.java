package com.capsule.agentkey.perf;

import com.capsule.agentkey.service.WorkspaceFileService;
import com.capsule.agentkey.service.index.CodeIndexService;
import com.capsule.agentkey.service.index.LightweightCodeIndexer;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;

import java.io.BufferedWriter;
import java.io.IOException;
import java.lang.management.ManagementFactory;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.List;

/**
 * M3 第一阶段性能 profile（不进入默认单测）。
 *
 * <p>运行：{@code mvn -q -Dtest=M3PerformanceBaselineTest -Dperf.m3=true test}。
 * 可用 {@code -Dperf.files=100000} / {@code -Dperf.lines=50000} 调整规模，
 * {@code -Dperf.out=target/m3-perf.txt} 指定输出文件。夹具放在项目 target 下
 * （{@code -Dperf.dir=...} 可改），避免系统临时目录在 Windows 上的扫描抖动；
 * 首次创建后保留复用，重复测量直接跳过夹具生成。</p>
 */
class M3PerformanceBaselineTest {

    @Test
    void largeRepoIndexAndSearchProfile() throws Exception {
        Assumptions.assumeTrue(Boolean.getBoolean("perf.m3"), "性能 profile 默认跳过，传 -Dperf.m3=true 运行");
        int fileCount = Integer.getInteger("perf.files", 100_000);
        List<String> out = new ArrayList<>();
        out.add("== M3 性能基线：大仓库索引/搜索 ==");
        out.add("files=" + fileCount + ", jvm=" + System.getProperty("java.version")
                + ", os=" + System.getProperty("os.name") + ", cpus=" + Runtime.getRuntime().availableProcessors());

        Path repo = fixtureBase().resolve("large-repo-" + fileCount);
        long createStart = System.nanoTime();
        boolean created = ensureLargeRepo(repo, fileCount);
        out.add("fixtureCreated=" + created + ", fixtureMs=" + elapsedMs(createStart));
        appendReport(out);
        out.clear();

        CodeIndexService indexService = new CodeIndexService(new LightweightCodeIndexer());
        CodeIndexService.ScanOptions options = new CodeIndexService.ScanOptions(12, fileCount + 1000, 256 * 1024);

        long allocBeforeIndex = allocatedBytes();
        long indexStart = System.nanoTime();
        CodeIndexService.WorkspaceIndex first = indexService.snapshot(repo.toString(), options);
        long firstIndexMs = elapsedMs(indexStart);
        out.add("firstIndexMs=" + firstIndexMs + ", files=" + first.files().size()
                + ", scanned=" + first.stats().scannedFiles() + ", reused=" + first.stats().reusedFiles()
                + ", symbols=" + first.stats().symbolCount() + ", limited=" + first.limited()
                + ", allocMb=" + mb(allocatedBytes() - allocBeforeIndex));
        appendReport(out);
        out.clear();

        long allocBeforeInc = allocatedBytes();
        long incStart = System.nanoTime();
        CodeIndexService.WorkspaceIndex second = indexService.snapshot(repo.toString(), options);
        long incrementalMs = elapsedMs(incStart);
        out.add("incrementalIndexMs=" + incrementalMs + ", files=" + second.files().size()
                + ", scanned=" + second.stats().scannedFiles() + ", reused=" + second.stats().reusedFiles()
                + ", removed=" + second.stats().removedFiles()
                + ", allocMb=" + mb(allocatedBytes() - allocBeforeInc));
        appendReport(out);
        out.clear();

        WorkspaceFileService fileService = new WorkspaceFileService();
        ReflectionTestUtils.setField(fileService, "maxReadBytes", 102400);
        ReflectionTestUtils.setField(fileService, "maxWriteBytes", 524288);
        ReflectionTestUtils.setField(fileService, "maxSearchResults", 50);
        ReflectionTestUtils.setField(fileService, "maxScanFiles", fileCount + 1000);
        ReflectionTestUtils.setField(fileService, "maxListDepth", 64);
        long allocBeforeSearch = allocatedBytes();
        long searchStart = System.nanoTime();
        WorkspaceFileService.SearchOutcome search =
                fileService.searchFiles(repo.toString(), "needle_m3_not_present_xyz", "*.java", false);
        long searchMs = elapsedMs(searchStart);
        out.add("searchAllMs=" + searchMs + ", scanned=" + search.scannedFiles() + ", truncated=" + search.truncated()
                + ", hits=" + search.hits().size() + ", allocMb=" + mb(allocatedBytes() - allocBeforeSearch));
        appendReport(out);
    }

    @Test
    void largeFileEditProfile() throws Exception {
        Assumptions.assumeTrue(Boolean.getBoolean("perf.m3"), "性能 profile 默认跳过，传 -Dperf.m3=true 运行");
        int lineCount = Integer.getInteger("perf.lines", 50_000);
        List<String> out = new ArrayList<>();
        out.add("== M3 性能基线：5 万行大文件编辑 ==");
        out.add("lines=" + lineCount);

        Path file = fixtureBase().resolve("large-file-" + lineCount + ".java");
        long createStart = System.nanoTime();
        createLargeJavaFile(file, lineCount);
        long fileBytes = Files.size(file);
        out.add("fixtureMs=" + elapsedMs(createStart) + ", bytes=" + fileBytes);

        WorkspaceFileService service = new WorkspaceFileService();
        ReflectionTestUtils.setField(service, "maxReadBytes", 102400);
        // 旧实现按 maxWriteBytes 判断整文件编辑；基线阶段放宽到 10MB 以测到编辑本身的开销
        ReflectionTestUtils.setField(service, "maxWriteBytes", 10 * 1024 * 1024);
        ReflectionTestUtils.setField(service, "maxSearchResults", 50);
        ReflectionTestUtils.setField(service, "maxScanFiles", 20000);
        ReflectionTestUtils.setField(service, "maxListDepth", 64);

        String markerOld = "/* M3_EDIT_TARGET_NEEDLE */";
        String markerNew = "/* M3_EDIT_DONE_" + System.nanoTime() + " */";
        long heapBefore = usedHeapBytes();
        long allocBefore = allocatedBytes();
        long editStart = System.nanoTime();
        WorkspaceFileService.EditOutcome outcome =
                service.editFile(fixtureBase().toString(), file.getFileName().toString(), markerOld, markerNew, false);
        long editMs = elapsedMs(editStart);
        long allocEdit = allocatedBytes() - allocBefore;
        long heapAfter = usedHeapBytes();
        String content = Files.readString(file, StandardCharsets.UTF_8);
        out.add("editMs=" + editMs + ", replaced=" + outcome.replaced()
                + ", occurrences=" + outcome.occurrences()
                + ", newBytes=" + Files.size(file)
                + ", allocMb=" + mb(allocEdit)
                + ", heapDeltaMb=" + mb(Math.max(0, heapAfter - heapBefore))
                + ", containsNew=" + content.contains(markerNew)
                + ", containsOld=" + content.contains(markerOld));
        appendReport(out);
    }

    private static Path fixtureBase() {
        return Path.of(System.getProperty("perf.dir", "target/m3-perf-fixture"));
    }

    private static boolean ensureLargeRepo(Path repo, int fileCount) throws IOException {
        Path marker = repo.resolve(".complete-" + fileCount);
        if (Files.isRegularFile(marker)) {
            return false;
        }
        Path src = repo.resolve("src");
        Files.createDirectories(src);
        int dirs = 100;
        for (int i = 0; i < fileCount; i++) {
            Path dir = src.resolve("m" + (i % dirs)).resolve("p" + ((i / dirs) % 10));
            if (i < dirs * 10) {
                Files.createDirectories(dir);
            }
            Path file = dir.resolve("File" + i + ".java");
            String content = "package m" + (i % dirs) + ";\npublic class File" + i + " {\n"
                    + "    public void method" + i + "() {\n    }\n}\n";
            Files.writeString(file, content, StandardCharsets.UTF_8,
                    StandardOpenOption.CREATE, StandardOpenOption.TRUNCATE_EXISTING, StandardOpenOption.WRITE);
        }
        Files.writeString(marker, String.valueOf(fileCount), StandardCharsets.UTF_8);
        return true;
    }

    private static void createLargeJavaFile(Path file, int lineCount) throws IOException {
        String markerOld = "/* M3_EDIT_TARGET_NEEDLE */";
        if (file.getParent() != null) {
            Files.createDirectories(file.getParent());
        }
        try (BufferedWriter writer = Files.newBufferedWriter(file, StandardCharsets.UTF_8,
                StandardOpenOption.CREATE, StandardOpenOption.TRUNCATE_EXISTING, StandardOpenOption.WRITE)) {
            writer.write("public class LargeFile {\n");
            for (int i = 0; i < lineCount; i++) {
                if (i == lineCount / 2) {
                    writer.write("    private int target = 0; " + markerOld + "\n");
                } else {
                    writer.write("    public int method" + i + "() { return " + i + "; }\n");
                }
            }
            writer.write("}\n");
        }
    }

    private static void appendReport(List<String> lines) {
        String joined = String.join(System.lineSeparator(), lines);
        System.out.println(joined);
        String outPath = System.getProperty("perf.out", "target/m3-perf.txt");
        try {
            Path out = Path.of(outPath);
            if (out.getParent() != null) {
                Files.createDirectories(out.getParent());
            }
            Files.writeString(out, joined + System.lineSeparator(), StandardCharsets.UTF_8,
                    StandardOpenOption.CREATE, StandardOpenOption.APPEND);
        } catch (IOException e) {
            System.out.println("写性能报告失败: " + e.getMessage());
        }
    }

    private static long allocatedBytes() {
        try {
            var bean = ManagementFactory.getThreadMXBean();
            if (bean instanceof com.sun.management.ThreadMXBean sunBean) {
                return sunBean.getCurrentThreadAllocatedBytes();
            }
        } catch (Throwable ignored) {
            // 非 HotSpot JVM 无法读取线程分配字节时退回堆估算
        }
        return usedHeapBytes();
    }

    private static long usedHeapBytes() {
        Runtime runtime = Runtime.getRuntime();
        return runtime.totalMemory() - runtime.freeMemory();
    }

    private static long elapsedMs(long startNanos) {
        return (System.nanoTime() - startNanos) / 1_000_000;
    }

    private static String mb(long bytes) {
        return String.format("%.2f", bytes / (1024.0 * 1024.0));
    }
}
