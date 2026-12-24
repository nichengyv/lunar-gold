package com.capsule.agentkey.lsp;

import com.capsule.agentkey.config.AgentDiagnosticsProperties;
import com.capsule.agentkey.config.AgentRepoMapProperties;
import com.capsule.agentkey.diagnostics.Diagnostic;
import com.capsule.agentkey.diagnostics.LspDiagnosticsProvider;
import com.capsule.agentkey.lsp.LspInstallerService.LspJobView;
import com.capsule.agentkey.lsp.LspServerDetector.Detection;
import com.capsule.agentkey.lsp.LspSemanticService.DefinitionOutcome;
import com.capsule.agentkey.lsp.LspSemanticService.DiagnosticsOutcome;
import com.capsule.agentkey.lsp.LspSemanticService.ReferencesOutcome;
import com.capsule.agentkey.lsp.LspSemanticService.SymbolsOutcome;
import com.capsule.agentkey.service.RepoMapService;
import com.capsule.agentkey.service.WorkspaceFileService;
import com.capsule.agentkey.service.codegraph.CodeReferenceService;
import com.capsule.agentkey.service.index.CodeIndexService;
import com.capsule.agentkey.service.index.LightweightCodeIndexer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * M1 真实语言服务器验证（默认跳过：{@code mvn -q -Dtest=LspRealServerLiveTest -Dlsp.live=true test}）。
 *
 * <p>使用真实的 {@link LspInstallerService} 从 npm 官方源下载固定版本、校验 SHA-256、
 * 安装 typescript-language-server + typescript 与 pyright 到临时应用数据目录，再对真实
 * TypeScript / Python 夹具执行冷启动、documentSymbol、definition、references 与诊断。</p>
 */
@EnabledIfSystemProperty(named = "lsp.live", matches = "true")
class LspRealServerLiveTest {

    @TempDir
    Path tempDir;

    private Path dataDir;
    private LspProperties properties;
    private LspSettingsStore store;
    private LspServerDetector detector;
    private LspServerManager manager;
    private LspSemanticService semantic;
    private LspInstallerService installer;

    @BeforeEach
    void setUp() {
        dataDir = tempDir.resolve("lsp-data");
        properties = new LspProperties();
        properties.setDataDir(dataDir.toString());
        properties.setInitializeTimeoutMs(90_000);
        properties.setRequestTimeoutMs(60_000);
        properties.setReferenceTimeoutMs(120_000);
        properties.setRepoMapTimeoutMs(30_000);
        properties.setInstallTimeoutMs(240_000);
        store = new LspSettingsStore(properties);
        detector = new LspServerDetector(properties, store);
        manager = new LspServerManager(properties);
        semantic = new LspSemanticService(properties, detector, manager);
        installer = new LspInstallerService(properties, store, detector, manager);
    }

    @AfterEach
    void tearDown() {
        installer.shutdown();
        manager.destroy();
    }

    @Test
    void installsAndVerifiesTypeScriptAndPythonLanguageServers() throws Exception {
        long installStart = System.currentTimeMillis();
        LspJobView tsJob = awaitInstall("typescript");
        long tsInstallMs = System.currentTimeMillis() - installStart;
        System.out.println("[LIVE] typescript install: state=" + tsJob.state()
                + ", progress=" + tsJob.progress() + ", message=" + tsJob.message()
                + ", error=" + tsJob.error() + ", elapsedMs=" + tsInstallMs);
        assertEquals("SUCCEEDED", tsJob.state(), tsJob.error());

        LspServerCatalog.LspServerSpec tsSpec = LspServerCatalog.find("typescript").orElseThrow();
        Detection tsDetection = detector.detect(tsSpec);
        System.out.println("[LIVE] typescript detection: status=" + tsDetection.status()
                + ", source=" + tsDetection.source() + ", version=" + tsDetection.version()
                + ", command=" + tsDetection.command());
        assertEquals(LspServerDetector.Status.INSTALLED, tsDetection.status());
        assertTrue(Files.isRegularFile(dataDir.resolve("servers/typescript/node_modules/typescript-language-server/lib/cli.mjs")));
        assertTrue(Files.isRegularFile(dataDir.resolve("servers/typescript/node_modules/typescript/lib/typescript.js")));

        Path tsWorkspace = Files.createDirectories(tempDir.resolve("ts-project"));
        writeFile(tsWorkspace.resolve("tsconfig.json"), """
                {
                  "compilerOptions": {
                    "target": "ES2020",
                    "module": "CommonJS",
                    "strict": true,
                    "noEmit": true
                  },
                  "include": ["src"]
                }
                """);
        writeFile(tsWorkspace.resolve("src/math.ts"), """
                export function add(a: number, b: number): number {
                  return a + b;
                }
                """);
        Path useTs = tsWorkspace.resolve("src/use.ts");
        writeFile(useTs, """
                import { add } from './math';
                export const total: number = add(1, 2);
                export const wrong: number = add('x', 2);
                """);

        long coldStart = System.currentTimeMillis();
        ReferencesOutcome refs = semantic.referencesAt(tsWorkspace, tsWorkspace.resolve("src/math.ts"),
                1, 17, true, 120_000);
        long coldMs = System.currentTimeMillis() - coldStart;
        System.out.println("[LIVE] ts cold start + references: elapsedMs=" + coldMs
                + ", ok=" + refs.ok() + ", server=" + refs.serverId() + ", error=" + refs.error());
        refs.locations().forEach(loc -> System.out.println("[LIVE] ref: " + loc.path() + ":" + loc.line()
                + ":" + loc.column()));
        assertTrue(refs.ok(), refs.error());
        assertEquals("typescript", refs.serverId());
        assertTrue(refs.locations().stream().anyMatch(l -> l.path().equals("src/math.ts") && l.line() == 1));
        // tsserver 首次冷启动可能还在加载项目，短暂重试观察跨文件引用是否补齐
        for (int attempt = 0; attempt < 4
                && refs.locations().stream().noneMatch(l -> l.path().equals("src/use.ts")); attempt++) {
            Thread.sleep(800);
            refs = semantic.referencesAt(tsWorkspace, tsWorkspace.resolve("src/math.ts"), 1, 17, true, 120_000);
            System.out.println("[LIVE] ts references retry#" + (attempt + 1) + ": ok=" + refs.ok()
                    + ", locations=" + refs.locations());
        }
        assertTrue(refs.locations().stream().anyMatch(l -> l.path().equals("src/use.ts") && l.line() == 2),
                refs.locations().toString());

        DiagnosticsOutcome tsDiagnostics = semantic.diagnostics(tsWorkspace, List.of(useTs), 90_000);
        System.out.println("[LIVE] ts diagnostics: available=" + tsDiagnostics.available()
                + ", items=" + tsDiagnostics.items().size() + ", error=" + tsDiagnostics.error());
        tsDiagnostics.items().forEach(item -> System.out.println("[LIVE] ts diag: " + item.path() + ":"
                + item.line() + ":" + item.column() + " severity=" + item.severity() + " " + item.message()));
        assertTrue(tsDiagnostics.available(), tsDiagnostics.error());
        assertTrue(tsDiagnostics.items().stream().anyMatch(i -> i.path().equals("src/use.ts")
                && i.line() == 3 && i.message().contains("Argument of type")));

        DefinitionOutcome definition = semantic.definitionAt(tsWorkspace, useTs, 2, 30, 30_000);
        System.out.println("[LIVE] ts definition: ok=" + definition.ok() + ", locations=" + definition.locations());
        assertTrue(definition.ok(), definition.error());
        assertTrue(definition.locations().stream().anyMatch(l -> l.path().equals("src/math.ts")
                && l.line() == 1 && l.declaration()));

        SymbolsOutcome symbols = semantic.documentSymbols(tsWorkspace, tsWorkspace.resolve("src/math.ts"), 30_000);
        System.out.println("[LIVE] ts documentSymbol: ok=" + symbols.ok() + ", symbols=" + symbols.symbols());
        assertTrue(symbols.ok(), symbols.error());
        assertTrue(symbols.symbols().stream().anyMatch(s -> s.name().equals("add")));

        CodeReferenceService references = new CodeReferenceService(new WorkspaceFileService(), semantic);
        CodeReferenceService.ReferenceResult referenceResult =
                references.findReferences(tsWorkspace.toString(), "add", null, 50);
        System.out.println("[LIVE] find_references: engine=" + referenceResult.engine()
                + ", server=" + referenceResult.serverId() + ", declarations=" + referenceResult.declarations()
                + ", references=" + referenceResult.references() + ", note=" + referenceResult.note());
        assertTrue(referenceResult.fromLsp(), String.valueOf(referenceResult.note()));
        assertTrue(referenceResult.declarations() >= 1);
        assertTrue(referenceResult.references() >= 2);

        RepoMapService repoMap = new RepoMapService(new AgentRepoMapProperties(),
                new CodeIndexService(new LightweightCodeIndexer()), semantic);
        String map = repoMap.build(tsWorkspace.toString());
        System.out.println("[LIVE] repo_map:\n" + map);
        assertTrue(map.contains("add()"), map);
        assertFalse(map.contains("未检测到可用语言服务"), map);

        LspDiagnosticsProvider provider = new LspDiagnosticsProvider(new AgentDiagnosticsProperties(), semantic);
        List<Diagnostic> provided = provider.diagnose(tsWorkspace, List.of(useTs), 60_000).diagnostics();
        System.out.println("[LIVE] diagnostics provider items=" + provided.size());
        assertTrue(provided.stream().anyMatch(d -> d.line() == 3 && d.severity() == Diagnostic.Severity.ERROR));
        assertEquals(1, manager.activeConnectionCount(), "同一工作区一次只应有一个 TS 语言服务器连接");

        // ===== Python / pyright =====
        long pyStart = System.currentTimeMillis();
        LspJobView pyJob = awaitInstall("python");
        long pyInstallMs = System.currentTimeMillis() - pyStart;
        System.out.println("[LIVE] python install: state=" + pyJob.state() + ", progress=" + pyJob.progress()
                + ", message=" + pyJob.message() + ", error=" + pyJob.error() + ", elapsedMs=" + pyInstallMs);
        assertEquals("SUCCEEDED", pyJob.state(), pyJob.error());
        Detection pyDetection = detector.detect(LspServerCatalog.find("python").orElseThrow());
        System.out.println("[LIVE] python detection: status=" + pyDetection.status()
                + ", source=" + pyDetection.source() + ", version=" + pyDetection.version()
                + ", command=" + pyDetection.command());
        assertEquals(LspServerDetector.Status.INSTALLED, pyDetection.status());

        Path pyWorkspace = Files.createDirectories(tempDir.resolve("py-project"));
        Path mainPy = pyWorkspace.resolve("src/main.py");
        writeFile(mainPy, """
                def greet(name: str) -> str:
                    return "hello " + name

                value: int = greet(123)
                """);
        long pyColdStart = System.currentTimeMillis();
        DiagnosticsOutcome pyDiagnostics = semantic.diagnostics(pyWorkspace, List.of(mainPy), 90_000);
        long pyColdMs = System.currentTimeMillis() - pyColdStart;
        System.out.println("[LIVE] python cold start + diagnostics: elapsedMs=" + pyColdMs
                + ", available=" + pyDiagnostics.available() + ", items=" + pyDiagnostics.items().size()
                + ", error=" + pyDiagnostics.error());
        pyDiagnostics.items().forEach(item -> System.out.println("[LIVE] py diag: " + item.path() + ":"
                + item.line() + ":" + item.column() + " severity=" + item.severity() + " " + item.message()));
        assertTrue(pyDiagnostics.available(), pyDiagnostics.error());
        if (pyDiagnostics.items().stream().noneMatch(i -> i.line() == 4)) {
            // pyright 首次打开时可能仍在加载：修改内容触发 didChange 后再等一次
            writeFile(mainPy, """
                    def greet(name: str) -> str:
                        return "hello " + name

                    value: int = greet(123)
                    # touch
                    """);
            pyDiagnostics = semantic.diagnostics(pyWorkspace, List.of(mainPy), 90_000);
            System.out.println("[LIVE] python diagnostics retry: available=" + pyDiagnostics.available()
                    + ", items=" + pyDiagnostics.items().size() + ", error=" + pyDiagnostics.error());
            pyDiagnostics.items().forEach(item -> System.out.println("[LIVE] py diag2: " + item.path() + ":"
                    + item.line() + ":" + item.column() + " " + item.message()));
        }
        DiagnosticsOutcome finalPyDiagnostics = pyDiagnostics;
        assertTrue(finalPyDiagnostics.available(), finalPyDiagnostics.error());
        assertTrue(finalPyDiagnostics.items().stream().anyMatch(i -> i.path().equals("src/main.py")
                && i.line() == 4), finalPyDiagnostics.items().toString());

        ReferencesOutcome pyRefs = semantic.referencesAt(pyWorkspace, mainPy, 1, 5, true, 60_000);
        System.out.println("[LIVE] python references: ok=" + pyRefs.ok() + ", server=" + pyRefs.serverId()
                + ", locations=" + pyRefs.locations() + ", error=" + pyRefs.error());
        assertTrue(pyRefs.ok(), pyRefs.error());
        assertTrue(pyRefs.locations().stream().anyMatch(l -> l.path().equals("src/main.py") && l.line() == 4));

        SymbolsOutcome pySymbols = semantic.documentSymbols(pyWorkspace, mainPy, 60_000);
        System.out.println("[LIVE] python documentSymbol: ok=" + pySymbols.ok() + ", symbols=" + pySymbols.symbols());
        assertTrue(pySymbols.ok(), pySymbols.error());
        assertTrue(pySymbols.symbols().stream().anyMatch(s -> s.name().equals("greet")));
        assertEquals(2, manager.activeConnectionCount(), "TS 与 Python 工作区各保持一个常驻连接");
    }

    private LspJobView awaitInstall(String serverId) throws InterruptedException {
        LspJobView job = installer.startInstall(serverId);
        long deadline = System.currentTimeMillis() + 240_000;
        while (System.currentTimeMillis() < deadline) {
            LspJobView current = installer.getJob(job.jobId());
            if (current == null || !"RUNNING".equals(current.state())) {
                return current == null ? job : current;
            }
            Thread.sleep(400);
        }
        installer.cancelJob(job.jobId());
        return installer.getJob(job.jobId());
    }

    private static void writeFile(Path file, String content) throws IOException {
        Files.createDirectories(file.getParent());
        Files.writeString(file, content, StandardCharsets.UTF_8);
    }
}
