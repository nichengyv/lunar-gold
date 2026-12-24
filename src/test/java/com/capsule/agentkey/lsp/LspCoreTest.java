package com.capsule.agentkey.lsp;

import com.capsule.agentkey.config.AgentDiagnosticsProperties;
import com.capsule.agentkey.config.AgentRepoMapProperties;
import com.capsule.agentkey.diagnostics.Diagnostic;
import com.capsule.agentkey.diagnostics.DiagnosticsProvider;
import com.capsule.agentkey.diagnostics.DiagnosticsResult;
import com.capsule.agentkey.diagnostics.DiagnosticsService;
import com.capsule.agentkey.diagnostics.LspDiagnosticsProvider;
import com.capsule.agentkey.lsp.LspInstallerService.LspJobView;
import com.capsule.agentkey.lsp.LspServerCatalog.LspServerSpec;
import com.capsule.agentkey.lsp.LspSemanticService.DefinitionOutcome;
import com.capsule.agentkey.lsp.LspSemanticService.DiagnosticsOutcome;
import com.capsule.agentkey.lsp.LspSemanticService.ReferencesOutcome;
import com.capsule.agentkey.lsp.LspSemanticService.RepoMapSymbols;
import com.capsule.agentkey.lsp.LspSemanticService.SymbolsOutcome;
import com.capsule.agentkey.lsp.LspSettingsStore.OverrideUpdate;
import com.capsule.agentkey.lsp.LspSettingsStore.ServerOverride;
import com.capsule.agentkey.service.RepoMapService;
import com.capsule.agentkey.service.WorkspaceFileService;
import com.capsule.agentkey.service.codegraph.CodeReferenceService;
import com.capsule.agentkey.service.index.CodeIndexService;
import com.capsule.agentkey.service.index.LightweightCodeIndexer;
import com.capsule.agentkey.tool.FileChange;
import com.fasterxml.jackson.databind.JsonNode;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
// M3 测试用并发工具通过全限定名调用，避免额外 import 噪音

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * M1 本地 LSP 核心离线测试：用真实子进程 FakeLspServer 覆盖初始化、常驻复用、
 * 多工作区隔离、多语言路由、LRU、崩溃/超时恢复、反向请求、诊断等待，以及
 * find_references / repo_map / 诊断的 LSP 优先与显式降级。
 */
class LspCoreTest {

    @TempDir
    Path tempDir;

    private Path workspace;
    private LspProperties properties;
    private LspSettingsStore store;
    private LspServerDetector detector;
    private LspServerManager manager;
    private LspSemanticService semantic;
    private LspInstallerService installer;

    @BeforeEach
    void setUp() throws IOException {
        workspace = Files.createDirectories(tempDir.resolve("workspace"));
        properties = new LspProperties();
        properties.setDataDir(tempDir.resolve("lsp-data").toString());
        properties.setInitializeTimeoutMs(6000);
        properties.setRequestTimeoutMs(3000);
        properties.setReferenceTimeoutMs(8000);
        properties.setRepoMapTimeoutMs(6000);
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

    /* ================= 基础能力 ================= */

    @Test
    void initializeQueriesAndReuseSameProcess() throws Exception {
        write("src/math.ts", """
                export function add(a: number, b: number): number {
                  return a + b;
                }
                """);
        write("src/use.ts", """
                import { add } from './math';
                export const total = add(1, 2);
                """);
        Path pidFile = tempDir.resolve("pids.txt");
        configureFake("typescript", "--pid-file", pidFile, "--instance", "ts");
        Path math = workspace.resolve("src/math.ts");
        Path use = workspace.resolve("src/use.ts");

        ReferencesOutcome refs = semantic.referencesAt(workspace, math, 1, 17, true, 6000);
        assertTrue(refs.ok(), refs.error());
        assertEquals("typescript", refs.serverId());
        assertTrue(refs.locations().stream()
                .anyMatch(l -> l.path().equals("src/math.ts") && l.line() == 1));
        assertTrue(refs.locations().stream()
                .anyMatch(l -> l.path().equals("src/use.ts") && l.line() == 2));

        DefinitionOutcome definition = semantic.definitionAt(workspace, use, 2, 22, 6000);
        assertTrue(definition.ok(), definition.error());
        assertTrue(definition.locations().stream().anyMatch(l ->
                l.path().equals("src/math.ts") && l.line() == 1 && l.declaration()));

        SymbolsOutcome symbols = semantic.documentSymbols(workspace, math, 6000);
        assertTrue(symbols.ok(), symbols.error());
        assertEquals("typescript", symbols.serverId());
        assertTrue(symbols.symbols().stream().anyMatch(s -> s.name().equals("add") && s.kind() == 12));

        // 多次查询复用同一个常驻进程
        assertTrue(semantic.documentSymbols(workspace, use, 6000).ok());
        assertEquals(1, pidLines(pidFile).size(), "同一工作区应复用同一语言服务器进程");
        assertEquals(1, manager.activeConnectionCount());
    }

    @Test
    void isolatesWorkspacesAndReusesConnectionPerWorkspace() throws Exception {
        Path wsA = Files.createDirectories(tempDir.resolve("wsA"));
        Path wsB = Files.createDirectories(tempDir.resolve("wsB"));
        writeFile(wsA.resolve("src/a.ts"), "export function hello() {\n  return 1;\n}\n");
        writeFile(wsB.resolve("src/a.ts"), "export function hello() {\n  return 2;\n}\n");
        Path pidFile = tempDir.resolve("pids.txt");
        configureFake("typescript", "--pid-file", pidFile);

        assertTrue(semantic.documentSymbols(wsA, wsA.resolve("src/a.ts"), 6000).ok());
        assertTrue(semantic.documentSymbols(wsA, wsA.resolve("src/a.ts"), 6000).ok());
        assertEquals(1, pidLines(pidFile).size());
        assertTrue(semantic.documentSymbols(wsB, wsB.resolve("src/a.ts"), 6000).ok());
        assertEquals(2, pidLines(pidFile).size(), "不同工作区应各自启动独立进程");
        assertTrue(semantic.documentSymbols(wsA, wsA.resolve("src/a.ts"), 6000).ok());
        assertEquals(2, pidLines(pidFile).size(), "再次访问工作区 A 不应重启");
        assertEquals(2, manager.activeConnectionCount());
        List<Long> pids = pidLines(pidFile);
        assertTrue(!pids.get(0).equals(pids.get(1)));
    }

    @Test
    void routesByLanguageToDifferentServers() throws Exception {
        write("src/a.ts", "export function alpha() {\n  return 1;\n}\n");
        write("src/b.py", "def beta():\n    return 2\n");
        Path tsPid = tempDir.resolve("ts.txt");
        Path pyPid = tempDir.resolve("py.txt");
        configureFake("typescript", "--pid-file", tsPid, "--instance", "ts");
        configureFake("python", "--pid-file", pyPid, "--instance", "py");

        SymbolsOutcome ts = semantic.documentSymbols(workspace, workspace.resolve("src/a.ts"), 6000);
        SymbolsOutcome py = semantic.documentSymbols(workspace, workspace.resolve("src/b.py"), 6000);
        assertTrue(ts.ok(), ts.error());
        assertTrue(py.ok(), py.error());
        assertEquals("typescript", ts.serverId());
        assertEquals("python", py.serverId());
        assertTrue(ts.symbols().stream().anyMatch(s -> s.name().equals("alpha")));
        assertTrue(py.symbols().stream().anyMatch(s -> s.name().equals("beta")));
        assertEquals(1, pidLines(tsPid).size());
        assertEquals(1, pidLines(pyPid).size());
        assertEquals(2, manager.activeConnectionCount());
    }

    @Test
    void evictsLeastRecentlyUsedConnectionWhenAtCapacity() throws Exception {
        properties.setMaxConnections(2);
        Path wsA = Files.createDirectories(tempDir.resolve("lruA"));
        Path wsB = Files.createDirectories(tempDir.resolve("lruB"));
        Path wsC = Files.createDirectories(tempDir.resolve("lruC"));
        for (Path ws : List.of(wsA, wsB, wsC)) {
            writeFile(ws.resolve("src/a.ts"), "export function hello() {\n  return 1;\n}\n");
        }
        Path pidFile = tempDir.resolve("lru-pids.txt");
        configureFake("typescript", "--pid-file", pidFile);

        assertTrue(semantic.documentSymbols(wsA, wsA.resolve("src/a.ts"), 6000).ok());
        assertTrue(semantic.documentSymbols(wsB, wsB.resolve("src/a.ts"), 6000).ok());
        // 访问 A，使 B 成为最久未使用
        assertTrue(semantic.documentSymbols(wsA, wsA.resolve("src/a.ts"), 6000).ok());
        assertTrue(semantic.documentSymbols(wsC, wsC.resolve("src/a.ts"), 6000).ok());
        assertEquals(2, manager.activeConnectionCount());
        List<Long> pids = pidLines(pidFile);
        assertEquals(3, pids.size());
        long pidB = pids.get(1);
        awaitProcessStopped(pidB);

        // 被淘汰的 B 再次访问时会启动新进程
        assertTrue(semantic.documentSymbols(wsB, wsB.resolve("src/a.ts"), 6000).ok());
        assertEquals(4, pidLines(pidFile).size());
        assertEquals(2, manager.activeConnectionCount());
    }

    @Test
    void recoversAfterServerCrash() throws Exception {
        write("src/a.ts", "export function crashMe() {\n  return 1;\n}\n");
        Path pidFile = tempDir.resolve("crash-pids.txt");
        Path marker = tempDir.resolve("crash.marker");
        configureFake("typescript", "--pid-file", pidFile,
                "--crash-once", "textDocument/documentSymbol", "--marker", marker.toString());

        SymbolsOutcome first = semantic.documentSymbols(workspace, workspace.resolve("src/a.ts"), 6000);
        assertFalse(first.ok(), "首次调用应因服务端崩溃失败");
        assertNotNull(first.error());

        SymbolsOutcome second = semantic.documentSymbols(workspace, workspace.resolve("src/a.ts"), 6000);
        assertTrue(second.ok(), second.error());
        assertTrue(second.symbols().stream().anyMatch(s -> s.name().equals("crashMe")));
        assertEquals(2, pidLines(pidFile).size(), "崩溃后应重启新进程");
    }

    @Test
    void timesOutOnHangingRequestAndRecovers() throws Exception {
        write("src/a.ts", "export function slowCall() {\n  return 1;\n}\n");
        Path pidFile = tempDir.resolve("hang-pids.txt");
        Path marker = tempDir.resolve("hang.marker");
        configureFake("typescript", "--pid-file", pidFile,
                "--hang-once", "textDocument/documentSymbol", "--marker", marker.toString());

        // 先用 references 预热连接，确保后续 documentSymbol 超时测的是请求等待而不是进程冷启动
        ReferencesOutcome warmup = semantic.referencesAt(workspace, workspace.resolve("src/a.ts"),
                1, 17, true, 6000);
        assertTrue(warmup.ok(), warmup.error());
        assertEquals(1, pidLines(pidFile).size());

        SymbolsOutcome timedOut = semantic.documentSymbols(workspace, workspace.resolve("src/a.ts"), 1500);
        assertFalse(timedOut.ok());
        assertTrue(timedOut.error().contains("超时"), timedOut.error());

        SymbolsOutcome recovered = semantic.documentSymbols(workspace, workspace.resolve("src/a.ts"), 6000);
        assertTrue(recovered.ok(), recovered.error());
        assertTrue(recovered.symbols().stream().anyMatch(s -> s.name().equals("slowCall")));
        assertEquals(2, pidLines(pidFile).size());
    }

    @Test
    void answersServerToClientReverseRequestsAndRejectsUnknownMethod() throws Exception {
        write("src/a.ts", "export function ping() {\n  return 1;\n}\n");
        Path pidFile = tempDir.resolve("reverse-pids.txt");
        List<String> command = fakeCommand("--pid-file", pidFile.toString(), "--reverse-request");
        LspServerSpec spec = LspServerCatalog.find("typescript").orElseThrow();
        try (LspConnection connection = LspConnection.start("typescript", command, workspace, spec, 6000)) {
            JsonNode experimental = connection.initializeResult()
                    .path("capabilities").path("experimental");
            JsonNode configResponse = experimental.path("configResponse");
            assertEquals(9001, configResponse.path("id").asInt());
            assertTrue(configResponse.path("result").isArray(), configResponse.toString());
            assertEquals(1, configResponse.path("result").size());
            assertTrue(configResponse.path("result").get(0).isObject());

            JsonNode unknownResponse = experimental.path("unknownResponse");
            assertEquals(9002, unknownResponse.path("id").asInt());
            assertEquals(-32601, unknownResponse.path("error").path("code").asInt());
            assertEquals(1, pidLines(pidFile).size());
            assertTrue(connection.isAlive());
        }
    }

    /* ================= 诊断 ================= */

    @Test
    void waitsForPublishDiagnosticsAndUpdatesOnDidChange() throws Exception {
        write("src/bad.ts", "export const x = ERROR_TOKEN;\n");
        write("src/clean.ts", "export const y = 1;\n");
        configureFake("typescript", "--diagnostics-delay-ms", "120");
        Path bad = workspace.resolve("src/bad.ts");
        Path clean = workspace.resolve("src/clean.ts");

        DiagnosticsOutcome first = semantic.diagnostics(workspace, List.of(bad, clean), 5000);
        assertTrue(first.available(), first.error());
        assertEquals(1, first.items().size(), first.items().toString());
        assertEquals("src/bad.ts", first.items().get(0).path());
        assertEquals(1, first.items().get(0).line());
        assertEquals(1, first.items().get(0).severity());
        assertTrue(first.items().get(0).message().contains("ERROR_TOKEN"));

        // 修改 clean 文件：通过 didChange 触发重新诊断
        write("src/clean.ts", "export const y = 2;\nexport const z = ERROR_TOKEN;\n");
        DiagnosticsOutcome second = semantic.diagnostics(workspace, List.of(clean), 5000);
        assertTrue(second.available(), second.error());
        assertEquals(1, second.items().size());
        assertEquals("src/clean.ts", second.items().get(0).path());
        assertEquals(2, second.items().get(0).line());
    }

    @Test
    void diagnosticsTimeoutIsUnavailableNotClean() throws Exception {
        write("src/slow.py", "value = ERROR_TOKEN\n");
        configureFake("python", "--diagnostics-delay-ms", "2500");

        DiagnosticsOutcome outcome = semantic.diagnostics(workspace,
                List.of(workspace.resolve("src/slow.py")), 700);
        assertFalse(outcome.available(), "等待诊断超时应返回不可用，而不是当作无错误");
        assertNotNull(outcome.error());
    }

    /* ================= 工具与诊断接入 ================= */

    @Test
    void findReferencesPrefersLspThenFallsBackExplicitly() throws Exception {
        write("src/math.ts", """
                export function add(a: number, b: number): number {
                  return a + b;
                }
                """);
        write("src/use.ts", """
                import { add } from './math';
                export const total = add(1, 2);
                """);
        Path pidFile = tempDir.resolve("ref-pids.txt");
        configureFake("typescript", "--pid-file", pidFile);
        CodeReferenceService service = new CodeReferenceService(new WorkspaceFileService(), semantic);

        CodeReferenceService.ReferenceResult lspResult =
                service.findReferences(workspace.toString(), "add", null, 50);
        assertTrue(lspResult.fromLsp(), "应优先使用 LSP: " + lspResult.note());
        assertEquals("typescript", lspResult.serverId());
        assertEquals(1, lspResult.declarations(), lspResult.toString());
        assertTrue(lspResult.references() >= 1);
        assertTrue(lspResult.files().stream().anyMatch(f -> f.path().equals("src/math.ts")));
        assertTrue(lspResult.files().stream().anyMatch(f -> f.path().equals("src/use.ts")));
        assertTrue(lspResult.files().stream().allMatch(f -> !f.approximate()));
        assertTrue(lspResult.files().stream().flatMap(f -> f.occurrences().stream())
                .anyMatch(o -> o.declaration() && o.detail().equals("声明")));

        // LSP 返回空结果：显式降级并给出说明
        manager.closeServer("typescript");
        configureFake("typescript", "--empty-references");
        detector.invalidate();
        CodeReferenceService.ReferenceResult emptyFallback =
                service.findReferences(workspace.toString(), "add", null, 50);
        assertFalse(emptyFallback.fromLsp());
        assertNotNull(emptyFallback.note());
        assertTrue(emptyFallback.note().contains("未返回引用"), emptyFallback.note());
        assertTrue(emptyFallback.total() > 0, "降级扫描仍应找到词边界命中");

        // 没有可用语言服务器：静默降级但结果里说明
        manager.closeServer("typescript");
        store.clearOverride("typescript");
        detector.invalidate();
        CodeReferenceService.ReferenceResult noServer =
                service.findReferences(workspace.toString(), "add", null, 50);
        assertFalse(noServer.fromLsp());
        assertNotNull(noServer.note());
        assertTrue(noServer.note().contains("未检测到可用语言服务"), noServer.note());
        assertTrue(noServer.total() > 0);
    }

    @Test
    void repoMapPrefersDocumentSymbolAndFallsBackWithFooter() throws Exception {
        write("src/calculator.ts", """
                export class Calculator {
                  add(a: number, b: number) {
                    return a + b;
                  }
                }
                """);
        AgentRepoMapProperties mapProps = new AgentRepoMapProperties();
        CodeIndexService indexService = new CodeIndexService(new LightweightCodeIndexer());
        Path pidFile = tempDir.resolve("map-pids.txt");
        configureFake("typescript", "--pid-file", pidFile);

        RepoMapService withLsp = new RepoMapService(mapProps, indexService, semantic);
        String lspMap = withLsp.build(workspace.toString());
        assertTrue(lspMap.contains("add()"), lspMap);
        assertTrue(lspMap.contains("Calculator"), lspMap);
        assertFalse(lspMap.contains("未检测到可用语言服务"), lspMap);
        assertEquals(1, pidLines(pidFile).size());

        manager.closeServer("typescript");
        store.clearOverride("typescript");
        detector.invalidate();
        RepoMapService withoutLsp = new RepoMapService(mapProps, indexService, semantic);
        String fallbackMap = withoutLsp.build(workspace.toString());
        assertTrue(fallbackMap.contains("（未检测到可用语言服务，符号来自轻量索引）"), fallbackMap);
        assertTrue(fallbackMap.contains("calculator.ts"), fallbackMap);
    }

    @Test
    void diagnosticsProviderUsesLspAndAutoRoutingFallsBackToJavac() throws Exception {
        write("src/bad.ts", "export const x = ERROR_TOKEN;\n");
        write("src/Bad.java", "public class Bad {}\n");
        configureFake("typescript");

        AgentDiagnosticsProperties diagProperties = new AgentDiagnosticsProperties();
        LspDiagnosticsProvider lspProvider = new LspDiagnosticsProvider(diagProperties, semantic);
        List<Diagnostic> direct = lspProvider.diagnose(workspace,
                List.of(workspace.resolve("src/bad.ts")), 5000).diagnostics();
        assertEquals(1, direct.size(), direct.toString());
        assertEquals(Diagnostic.Severity.ERROR, direct.get(0).severity());
        assertEquals("lsp", direct.get(0).source());

        DiagnosticsProvider fakeJavac = new DiagnosticsProvider() {
            @Override
            public String name() {
                return "javac";
            }

            @Override
            public boolean supports(Path file) {
                return file.getFileName().toString().endsWith(".java");
            }

            @Override
            public ProviderResult diagnose(Path workspaceRoot, List<Path> files, long timeoutMs) {
                return ProviderResult.of(List.of(new Diagnostic(Diagnostic.Severity.ERROR,
                        "src/Bad.java", 1, 1, "fake javac error", "javac")));
            }
        };
        DiagnosticsService service = new DiagnosticsService(diagProperties,
                List.of(lspProvider, fakeJavac));

        DiagnosticsResult tsResult = service.collect(workspace, List.of(
                new FileChange("src/bad.ts", "modify", "test", 1, 0, "")));
        assertTrue(tsResult.available(), tsResult.formatForPrompt());
        assertEquals("lsp", tsResult.provider());
        assertEquals(1, tsResult.diagnostics().size());

        DiagnosticsResult javaResult = service.collect(workspace, List.of(
                new FileChange("src/Bad.java", "modify", "test", 1, 0, "")));
        assertTrue(javaResult.available(), javaResult.formatForPrompt());
        assertEquals("javac", javaResult.provider());
        assertEquals("fake javac error", javaResult.diagnostics().get(0).message());

        // Java 配置了不可用的语言服务器（初始化失败）：auto 模式显式降级 javac
        configureFake("java", "--fail-init");
        DiagnosticsResult javaFallback = service.collect(workspace, List.of(
                new FileChange("src/Bad.java", "modify", "test", 1, 0, "")));
        assertTrue(javaFallback.available(), javaFallback.formatForPrompt());
        assertEquals("javac", javaFallback.provider());
        assertEquals("fake javac error", javaFallback.diagnostics().get(0).message());
    }

    /* ================= 设置持久化与校验 ================= */

    @Test
    void persistsOverridesAndVerifiesChecksums() throws Exception {
        store.saveOverride("typescript", new OverrideUpdate(false, "/opt/bin/tls", List.of("--stdio"),
                List.of("ts", ".vue")));
        LspSettingsStore reloaded = new LspSettingsStore(properties);
        ServerOverride override = reloaded.getOverride("typescript");
        assertFalse(override.enabledOrDefault());
        assertEquals("/opt/bin/tls", override.commandOrEmpty());
        assertEquals(List.of("--stdio"), override.argsOrEmpty());
        assertEquals(List.of(".ts", ".vue"), override.extensionsOrEmpty());
        reloaded.clearOverride("typescript");
        assertTrue(new LspSettingsStore(properties).getOverride("typescript").isEmpty());

        Path sample = tempDir.resolve("sample.txt");
        Files.writeString(sample, "abc", StandardCharsets.UTF_8);
        assertEquals("ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad",
                LspInstallerService.sha256Hex(sample));
        String sha512 = "sha512-" + LspInstallerService.sha512Base64(sample);
        assertTrue(LspInstallerService.verifyIntegrity(sample, sha512));
        assertFalse(LspInstallerService.verifyIntegrity(sample, "sha512-AAAA"));
        assertFalse(LspInstallerService.verifyIntegrity(sample, ""));
    }

    @Test
    void installerRejectsChecksumMismatchAndSupportsCancel() throws Exception {
        assumeTrue(detector.nodeRuntime().available(), "需要 Node 运行时才能执行安装器任务");
        AtomicBoolean slowMode = new AtomicBoolean(false);
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        int port = server.getAddress().getPort();
        String base = "http://127.0.0.1:" + port;
        server.createContext("/typescript-language-server/6.1.0", exchange -> {
            String tarball = base + (slowMode.get() ? "/slow.tgz" : "/fake.tgz");
            byte[] body = ("{\"dist\":{\"tarball\":\"" + tarball
                    + "\",\"integrity\":\"sha512-AAAA\"}}").getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Content-Type", "application/json");
            exchange.sendResponseHeaders(200, body.length);
            try (OutputStream out = exchange.getResponseBody()) {
                out.write(body);
            }
        });
        server.createContext("/fake.tgz", exchange -> {
            byte[] body = "not-the-real-tarball".getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(200, body.length);
            try (OutputStream out = exchange.getResponseBody()) {
                out.write(body);
            }
        });
        server.createContext("/slow.tgz", exchange -> {
            try {
                exchange.sendResponseHeaders(200, 0);
                try (OutputStream out = exchange.getResponseBody()) {
                    while (true) {
                        out.write(new byte[4096]);
                        out.flush();
                        Thread.sleep(60);
                    }
                }
            } catch (Exception ignored) {
                // 客户端取消/断开导致写流失败属预期
            }
        });
        server.start();
        try {
            properties.setNpmRegistry(base);

            // 1) 下载内容与固定 SHA-256 不一致：拒绝安装并清理临时目录
            LspJobView mismatch = awaitJob(installer.startInstall("typescript"), 15_000);
            assertEquals("FAILED", mismatch.state(), mismatch.toString());
            assertNotNull(mismatch.error());
            assertTrue(mismatch.error().contains("SHA-256 校验失败"), mismatch.error());
            assertFalse(Files.exists(store.installDir("typescript").resolve("node_modules")));

            // 2) 下载中取消：任务转为 CANCELLED，且不产生安装目录
            slowMode.set(true);
            LspJobView running = installer.startInstall("typescript");
            long downloadDeadline = System.currentTimeMillis() + 8000;
            while (System.currentTimeMillis() < downloadDeadline) {
                LspJobView current = installer.getJob(running.jobId());
                if (current != null && current.message() != null && current.message().contains("下载")) {
                    break;
                }
                TimeUnit.MILLISECONDS.sleep(80);
            }
            installer.cancelJob(running.jobId());
            LspJobView cancelled = awaitJob(running, 8000);
            assertEquals("CANCELLED", cancelled.state(), cancelled.toString());
            assertFalse(Files.exists(store.installDir("typescript").resolve("node_modules")));
        } finally {
            server.stop(0);
        }
    }

    private LspJobView awaitJob(LspJobView initial, long timeoutMs) throws InterruptedException {
        long deadline = System.currentTimeMillis() + timeoutMs;
        LspJobView current = installer.getJob(initial.jobId());
        while (current != null && "RUNNING".equals(current.state()) && System.currentTimeMillis() < deadline) {
            TimeUnit.MILLISECONDS.sleep(100);
            current = installer.getJob(initial.jobId());
        }
        return current == null ? initial : current;
    }

    /* ================= M3：时间预算与快速降级 ================= */

    @Test
    void slowInitializingServerDegradesFastThenReusesBackgroundConnection() throws Exception {
        write("src/a.ts", "export function slowInit() {\n  return 1;\n}\n");
        Path pidFile = tempDir.resolve("slow-init-pids.txt");
        configureFake("typescript", "--pid-file", pidFile,
                "--init-delay-ms", "1200", "--progress");
        properties.setStartupWaitBudgetMs(250);
        Path file = workspace.resolve("src/a.ts");

        long start = System.nanoTime();
        SymbolsOutcome degraded = semantic.documentSymbols(workspace, file, 6000);
        long elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start);

        assertFalse(degraded.ok(), "初始化未完成时应快速降级");
        assertTrue(degraded.error() != null && degraded.error().contains("初始化"), degraded.error());
        assertTrue(elapsedMs < 1000, "快速降级不应等待完整初始化，实际 " + elapsedMs + "ms");
        assertEquals("INITIALIZING", manager.runtimeState("typescript"));

        long deadline = System.currentTimeMillis() + 5000;
        while (!"READY".equals(manager.runtimeState("typescript")) && System.currentTimeMillis() < deadline) {
            TimeUnit.MILLISECONDS.sleep(50);
        }
        assertEquals("READY", manager.runtimeState("typescript"));
        assertEquals("Indexing 42%", manager.runtimeProgress("typescript"));

        SymbolsOutcome ready = semantic.documentSymbols(workspace, file, 6000);
        assertTrue(ready.ok(), ready.error());
        assertTrue(ready.symbols().stream().anyMatch(s -> s.name().equals("slowInit")));
        assertEquals(1, pidLines(pidFile).size(), "后台初始化完成后应复用同一进程，不应重启");

        LspServerStatusService statusService =
                new LspServerStatusService(properties, store, detector, manager, installer);
        var ts = statusService.status().servers().stream()
                .filter(s -> s.id().equals("typescript")).findFirst().orElseThrow();
        assertEquals("READY", ts.runtimeState());
        assertEquals("就绪", ts.runtimeLabel());
        assertEquals("Indexing 42%", ts.progress());
    }

    @Test
    void busyServerFastDegradesInsteadOfQueueing() throws Exception {
        write("src/a.ts", "export function busyFn() {\n  return 1;\n}\n");
        Path pidFile = tempDir.resolve("busy-pids.txt");
        configureFake("typescript", "--pid-file", pidFile, "--delay-ms", "900");
        Path file = workspace.resolve("src/a.ts");
        assertTrue(semantic.documentSymbols(workspace, file, 6000).ok());
        assertEquals("READY", manager.runtimeState("typescript"));

        java.util.concurrent.ExecutorService pool = java.util.concurrent.Executors.newSingleThreadExecutor();
        try {
            java.util.concurrent.Future<SymbolsOutcome> slow =
                    pool.submit(() -> semantic.documentSymbols(workspace, file, 6000));
            long deadline = System.currentTimeMillis() + 3000;
            while (!"BUSY".equals(manager.runtimeState("typescript")) && System.currentTimeMillis() < deadline) {
                TimeUnit.MILLISECONDS.sleep(20);
            }
            assertEquals("BUSY", manager.runtimeState("typescript"));

            long start = System.nanoTime();
            SymbolsOutcome busy = semantic.documentSymbols(workspace, file, 6000);
            long elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start);
            assertFalse(busy.ok());
            assertTrue(busy.error() != null && busy.error().contains("忙碌"), busy.error());
            assertTrue(elapsedMs < 500, "忙碌时应快速降级，实际 " + elapsedMs + "ms");
            assertTrue(slow.get(4, TimeUnit.SECONDS).ok(), "在途请求不应被快速降级打断");
        } finally {
            pool.shutdownNow();
        }
    }

    @Test
    void memoryOverLimitRestartsConnectionBestEffort() throws Exception {
        write("src/mem.ts", "export function memFn() {\n  return 1;\n}\n");
        Path pidFile = tempDir.resolve("mem-pids.txt");
        configureFake("typescript", "--pid-file", pidFile, "--instance", "mem");
        Path file = workspace.resolve("src/mem.ts");
        assertTrue(semantic.documentSymbols(workspace, file, 6000).ok());
        assertEquals(1, pidLines(pidFile).size());
        assertEquals("READY", manager.runtimeState("typescript"));

        properties.setMemoryLimitMb(1);
        properties.setMemorySampleIntervalMs(1000);
        manager.setMemoryProbe(pid -> java.util.OptionalLong.of(8L * 1024 * 1024));

        SymbolsOutcome afterRestart = semantic.documentSymbols(workspace, file, 6000);
        assertTrue(afterRestart.ok(), afterRestart.error());
        assertEquals(2, pidLines(pidFile).size(), "超过内存阈值后应关闭旧连接并重启新进程");
        assertEquals(1, manager.activeConnectionCount());
        assertEquals("READY", manager.runtimeState("typescript"));

        // 关闭策略后继续复用重启后的连接，不反复重启
        properties.setMemoryLimitMb(0);
        assertTrue(semantic.documentSymbols(workspace, file, 6000).ok());
        assertEquals(2, pidLines(pidFile).size());

        // 采样失败按未知处理，不触发重启
        properties.setMemoryLimitMb(1);
        properties.setMemorySampleIntervalMs(1000);
        manager.setMemoryProbe(pid -> java.util.OptionalLong.empty());
        assertTrue(semantic.documentSymbols(workspace, file, 6000).ok());
        assertEquals(2, pidLines(pidFile).size());
    }

    /* ================= 测试辅助 ================= */

    private void configureFake(String serverId, Object... options) {
        store.saveOverride(serverId, new OverrideUpdate(null, javaExecutable(), fakeArgs(options), null));
        detector.invalidate();
    }

    private List<String> fakeArgs(Object... options) {
        List<String> args = new ArrayList<>();
        args.add("-cp");
        args.add(testClasspath());
        args.add(FakeLspServer.class.getName());
        for (Object option : options) {
            args.add(String.valueOf(option));
        }
        return args;
    }

    private List<String> fakeCommand(Object... options) {
        List<String> command = new ArrayList<>();
        command.add(javaExecutable());
        command.addAll(fakeArgs(options));
        return command;
    }

    private static String javaExecutable() {
        return Path.of(System.getProperty("java.home"), "bin",
                LspServerDetector.isWindows() ? "java.exe" : "java").toString();
    }

    private static String testClasspath() {
        String cp = System.getProperty("surefire.test.class.path");
        if (cp == null || cp.isBlank()) {
            cp = System.getProperty("java.class.path");
        }
        // FakeLspServer 只依赖 JDK 与 Jackson；裁剪完整测试 classpath 可避免 Windows 下
        // 子进程逐个解析数百个 jar 导致冷启动超过快速降级预算（1500ms）。
        String separator = java.io.File.pathSeparator;
        List<String> entries = new ArrayList<>();
        for (String entry : cp.split(java.util.regex.Pattern.quote(separator))) {
            if (entry.contains("jackson")
                    || entry.endsWith("target" + java.io.File.separator + "classes")
                    || entry.endsWith("target" + java.io.File.separator + "test-classes")) {
                entries.add(entry);
            }
        }
        return String.join(separator, entries);
    }

    private static List<Long> pidLines(Path pidFile) throws IOException {
        if (!Files.exists(pidFile)) {
            return List.of();
        }
        return Files.readAllLines(pidFile, StandardCharsets.UTF_8).stream()
                .filter(line -> !line.isBlank())
                .map(String::trim)
                .map(Long::parseLong)
                .toList();
    }

    private static void awaitProcessStopped(long pid) throws InterruptedException {
        long deadline = System.currentTimeMillis() + 4000;
        while (System.currentTimeMillis() < deadline) {
            boolean alive = ProcessHandle.of(pid).map(ProcessHandle::isAlive).orElse(false);
            if (!alive) {
                return;
            }
            TimeUnit.MILLISECONDS.sleep(100);
        }
        assertFalse(ProcessHandle.of(pid).map(ProcessHandle::isAlive).orElse(false),
                "LRU 淘汰后旧语言服务器进程应被关闭: " + pid);
    }

    private void write(String relative, String content) throws IOException {
        writeFile(workspace.resolve(relative), content);
    }

    private static void writeFile(Path file, String content) throws IOException {
        Files.createDirectories(file.getParent());
        Files.writeString(file, content, StandardCharsets.UTF_8);
    }
}
