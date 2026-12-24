package com.capsule.agentkey.lsp;

import com.capsule.agentkey.exception.BusinessException;
import com.capsule.agentkey.exception.ErrorCode;
import com.capsule.agentkey.lsp.LspServerCatalog.LspServerSpec;
import com.capsule.agentkey.lsp.LspServerCatalog.NpmPackage;
import com.capsule.agentkey.lsp.LspServerDetector.NodeRuntime;
import com.capsule.agentkey.lsp.LspSettingsStore.InstalledMetadata;
import com.capsule.agentkey.lsp.LspSettingsStore.InstalledPackage;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.annotation.PreDestroy;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.FileVisitResult;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.SimpleFileVisitor;
import java.nio.file.StandardCopyOption;
import java.nio.file.attribute.BasicFileAttributes;
import java.security.MessageDigest;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;

/**
 * 按需安装内置受控目录中的 npm 类语言服务器。
 *
 * <p>安全边界：
 * <ul>
 *   <li>只安装目录中固定版本、固定 SHA-256 的包；</li>
 *   <li>元数据与 tarball 只来自配置的官方 npm registry，并校验哈希；</li>
 *   <li>npm 使用 {@code --ignore-scripts --omit=dev}，不执行包安装脚本；</li>
 *   <li>安装到应用数据目录 {@code <dataDir>/servers/<serverId>}，可取消、可卸载；</li>
 *   <li>后台任务上报阶段与进度，失败不影响已有版本。</li>
 * </ul>
 * 独立二进制服务器（jdtls/gopls/rust-analyzer）不做自动下载，只支持探测与手动命令覆盖。
 */
@Service
@Slf4j
public class LspInstallerService {

    public record LspJobView(String jobId, String serverId, String state, int progress,
                             String message, String error, long startedAt, long finishedAt) {
    }

    private static final class InstallJob {
        private final String jobId;
        private final String serverId;
        private final long startedAt = System.currentTimeMillis();
        private volatile String state = "RUNNING";
        private volatile int progress;
        private volatile String message = "准备安装";
        private volatile String error;
        private volatile long finishedAt;
        private volatile boolean cancelled;
        private volatile Process process;
        private final AtomicLong processedBytes = new AtomicLong();

        private InstallJob(String jobId, String serverId) {
            this.jobId = jobId;
            this.serverId = serverId;
        }

        private LspJobView view() {
            return new LspJobView(jobId, serverId, state, progress, message, error, startedAt, finishedAt);
        }
    }

    private static final class InstallCancelledException extends Exception {
        private InstallCancelledException() {
            super("安装已取消");
        }
    }

    private record RegistryDist(String tarball, String integrity) {
    }

    private final LspProperties properties;
    private final LspSettingsStore settingsStore;
    private final LspServerDetector detector;
    private final LspServerManager manager;
    private final ObjectMapper mapper = new ObjectMapper();
    private final HttpClient httpClient = HttpClient.newBuilder()
            .connectTimeout(Duration.ofSeconds(15))
            .followRedirects(HttpClient.Redirect.NORMAL)
            .build();
    private final ExecutorService executor = Executors.newCachedThreadPool(r -> {
        Thread thread = new Thread(r, "lsp-installer");
        thread.setDaemon(true);
        return thread;
    });
    private final Object jobLock = new Object();
    private final Map<String, InstallJob> jobs = new LinkedHashMap<>();
    private final Map<String, String> runningJobByServer = new ConcurrentHashMap<>();
    private final Map<String, String> latestJobByServer = new ConcurrentHashMap<>();

    public LspInstallerService(LspProperties properties, LspSettingsStore settingsStore,
                               LspServerDetector detector, LspServerManager manager) {
        this.properties = properties;
        this.settingsStore = settingsStore;
        this.detector = detector;
        this.manager = manager;
    }

    /* ================= 对外接口 ================= */

    public LspJobView startInstall(String serverId) {
        LspServerSpec spec = LspServerCatalog.find(serverId)
                .orElseThrow(() -> new BusinessException(ErrorCode.NOT_FOUND, "未知的语言服务：" + serverId));
        if (!spec.installSupported()) {
            throw new BusinessException(ErrorCode.PARAM_INVALID,
                    "该语言服务暂不支持自动安装，请手动安装或在上方配置自定义命令");
        }
        synchronized (jobLock) {
            String runningId = runningJobByServer.get(serverId);
            if (runningId != null) {
                InstallJob running = jobs.get(runningId);
                if (running != null && "RUNNING".equals(running.state)) {
                    return running.view();
                }
            }
            InstallJob job = new InstallJob(serverId + "-" + UUID.randomUUID().toString().substring(0, 8), serverId);
            jobs.put(job.jobId, job);
            runningJobByServer.put(serverId, job.jobId);
            latestJobByServer.put(serverId, job.jobId);
            trimJobs();
            executor.submit(() -> runInstall(job, spec));
            return job.view();
        }
    }

    public LspJobView getJob(String jobId) {
        InstallJob job = jobById(jobId);
        return job == null ? null : job.view();
    }

    public LspJobView cancelJob(String jobId) {
        InstallJob job = jobById(jobId);
        if (job == null) {
            return null;
        }
        job.cancelled = true;
        Process process = job.process;
        if (process != null && process.isAlive()) {
            process.destroyForcibly();
        }
        if ("RUNNING".equals(job.state)) {
            job.message = "正在取消…";
        }
        return job.view();
    }

    /** 设置页展示用：该服务器最近一次任务（运行中或刚结束） */
    public LspJobView latestJob(String serverId) {
        String jobId = latestJobByServer.get(serverId);
        InstallJob job = jobId == null ? null : jobById(jobId);
        return job == null ? null : job.view();
    }

    public boolean isInstalled(String serverId) {
        LspServerSpec spec = LspServerCatalog.find(serverId).orElse(null);
        if (spec == null || !spec.installSupported()) {
            return false;
        }
        return Files.isRegularFile(settingsStore.installDir(serverId)
                .resolve("node_modules").resolve(spec.scriptPath()));
    }

    /** 卸载应用数据目录中的语言服务器；正在安装时拒绝 */
    public void uninstall(String serverId) {
        LspServerSpec spec = LspServerCatalog.find(serverId)
                .orElseThrow(() -> new BusinessException(ErrorCode.NOT_FOUND, "未知的语言服务：" + serverId));
        String runningId = runningJobByServer.get(serverId);
        if (runningId != null) {
            InstallJob running = jobs.get(runningId);
            if (running != null && "RUNNING".equals(running.state)) {
                throw new BusinessException(ErrorCode.BUSINESS_ERROR, "该语言服务正在安装或更新，请先取消");
            }
        }
        if (!spec.installSupported()) {
            throw new BusinessException(ErrorCode.PARAM_INVALID, "该语言服务不是由应用数据目录安装的，无需卸载");
        }
        manager.closeServer(serverId);
        Path installDir = settingsStore.installDir(serverId);
        Path serversRoot = settingsStore.dataDir().resolve("servers").normalize();
        if (!installDir.normalize().startsWith(serversRoot)) {
            throw new BusinessException(ErrorCode.PARAM_INVALID, "非法的安装目录");
        }
        deleteRecursively(installDir);
        detector.invalidate();
        log.info("已卸载语言服务器: {}", serverId);
    }

    @PreDestroy
    public void shutdown() {
        synchronized (jobLock) {
            for (InstallJob job : jobs.values()) {
                if ("RUNNING".equals(job.state)) {
                    job.cancelled = true;
                    Process process = job.process;
                    if (process != null && process.isAlive()) {
                        process.destroyForcibly();
                    }
                }
            }
        }
        executor.shutdownNow();
    }

    /* ================= 安装主流程 ================= */

    private void runInstall(InstallJob job, LspServerSpec spec) {
        Path staging = null;
        Path backup = null;
        Path tmpDir = settingsStore.dataDir().resolve("tmp").resolve(job.jobId);
        try {
            update(job, 3, "检查 Node.js 运行时");
            NodeRuntime node = detector.nodeRuntime();
            if (!node.available()) {
                throw new IllegalStateException(node.error() == null ? "未找到 Node.js" : node.error());
            }
            if (node.npmCli() == null && node.npmCommand() == null) {
                throw new IllegalStateException("未找到 npm（内置运行时缺少 npm-cli.js，且 PATH 中没有 npm）");
            }
            Files.createDirectories(tmpDir);

            List<Path> tarballs = new ArrayList<>();
            List<InstalledPackage> installedPackages = new ArrayList<>();
            int packageCount = spec.npmPackages().size();
            for (int i = 0; i < packageCount; i++) {
                checkCancelled(job);
                NpmPackage pkg = spec.npmPackages().get(i);
                int baseProgress = 8 + (i * 48 / packageCount);
                update(job, baseProgress, "获取 " + pkg.spec() + " 元信息");
                RegistryDist dist = fetchRegistryDist(job, pkg);
                checkCancelled(job);
                update(job, baseProgress + 2, "下载 " + pkg.spec());
                String safeName = pkg.name().replace('/', '_').replace('@', '_');
                Path tgz = tmpDir.resolve(safeName + "-" + pkg.version() + ".tgz");
                downloadTarball(job, dist.tarball(), tgz, baseProgress + 2, baseProgress + 40);
                checkCancelled(job);
                update(job, baseProgress + 42, "校验 " + pkg.spec() + " SHA-256");
                verifyPackage(job, tgz, pkg);
                tarballs.add(tgz);
                installedPackages.add(new InstalledPackage(pkg.name(), pkg.version(), pkg.sha256()));
            }
            checkCancelled(job);

            Path installDir = settingsStore.installDir(spec.id());
            Path parent = installDir.getParent();
            Files.createDirectories(parent);
            staging = parent.resolve("." + spec.id() + "-staging-" + job.jobId);
            backup = parent.resolve("." + spec.id() + "-old-" + job.jobId);
            deleteRecursively(staging);
            deleteRecursively(backup);
            Files.createDirectories(staging);

            update(job, 66, "安装依赖（精确版本，不执行安装脚本）");
            List<String> command = buildNpmInstallCommand(node, staging, tarballs);
            runProcess(job, command, node, 66, 94);
            checkCancelled(job);

            Path script = staging.resolve("node_modules").resolve(spec.scriptPath());
            if (!Files.isRegularFile(script)) {
                throw new IllegalStateException("安装结果缺少启动脚本：" + spec.scriptPath());
            }
            InstalledMetadata metadata = new InstalledMetadata(spec.id(), spec.version(),
                    Instant.now().toString(), installedPackages);
            Path metadataFile = staging.resolve("install.json");
            mapper.writerWithDefaultPrettyPrinter().writeValue(metadataFile.toFile(), metadata);

            update(job, 96, "切换到新版本");
            manager.closeServer(spec.id());
            boolean hadOld = Files.exists(installDir);
            if (hadOld) {
                Files.move(installDir, backup, StandardCopyOption.REPLACE_EXISTING);
            }
            try {
                Files.move(staging, installDir, StandardCopyOption.REPLACE_EXISTING);
            } catch (IOException moveError) {
                if (hadOld && Files.exists(backup) && !Files.exists(installDir)) {
                    try {
                        Files.move(backup, installDir, StandardCopyOption.REPLACE_EXISTING);
                    } catch (IOException restoreError) {
                        log.warn("恢复旧版本语言服务器目录失败: {}", restoreError.getMessage());
                    }
                }
                throw moveError;
            }
            deleteRecursively(backup);
            staging = null;
            detector.invalidate();
            detector.nodeRuntime();
            finish(job, "SUCCEEDED", 100, "已安装 " + spec.displayName()
                    + (spec.version() == null ? "" : " " + spec.version()), null);
            log.info("语言服务器安装完成: server={}, version={}", spec.id(), spec.version());
        } catch (InstallCancelledException e) {
            finish(job, "CANCELLED", job.progress, "已取消", null);
            log.info("语言服务器安装已取消: server={}", spec.id());
        } catch (Exception e) {
            if (job.cancelled) {
                finish(job, "CANCELLED", job.progress, "已取消", null);
            } else {
                String message = e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage();
                finish(job, "FAILED", job.progress, "安装失败", truncate(message, 500));
                log.warn("语言服务器安装失败: server={}, error={}", spec.id(), message);
            }
        } finally {
            synchronized (jobLock) {
                runningJobByServer.remove(job.serverId, job.jobId);
            }
            deleteRecursivelyQuietly(staging);
            deleteRecursivelyQuietly(tmpDir);
        }
    }

    private RegistryDist fetchRegistryDist(InstallJob job, NpmPackage pkg) throws Exception {
        String base = trimTrailingSlash(properties.getNpmRegistry());
        String encoded = pkg.name().startsWith("@") ? pkg.name().replace("/", "%2f") : pkg.name();
        String url = base + "/" + encoded + "/" + pkg.version();
        HttpRequest request = HttpRequest.newBuilder(URI.create(url))
                .timeout(Duration.ofSeconds(25))
                .header("Accept", "application/json")
                .GET()
                .build();
        HttpResponse<String> response = httpClient.send(request, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
        if (response.statusCode() != 200) {
            throw new IllegalStateException("获取 " + pkg.spec() + " 元信息失败（HTTP " + response.statusCode() + "）");
        }
        JsonNode root = mapper.readTree(response.body());
        JsonNode dist = root.path("dist");
        String tarball = dist.path("tarball").asText("");
        if (tarball.isEmpty()) {
            throw new IllegalStateException("元信息缺少 tarball：" + pkg.spec());
        }
        URI registryUri = URI.create(base);
        URI tarballUri = URI.create(tarball);
        if (!sameHost(registryUri, tarballUri)
                || (!"https".equalsIgnoreCase(tarballUri.getScheme())
                && !"http".equalsIgnoreCase(registryUri.getScheme()))) {
            throw new IllegalStateException("拒绝非官方 registry 的下载地址：" + tarball);
        }
        return new RegistryDist(tarball, dist.path("integrity").asText(null));
    }

    private void downloadTarball(InstallJob job, String tarballUrl, Path target,
                                 int progressStart, int progressEnd) throws Exception {
        HttpRequest request = HttpRequest.newBuilder(URI.create(tarballUrl))
                .timeout(Duration.ofSeconds(90))
                .GET()
                .build();
        HttpResponse<InputStream> response = httpClient.send(request, HttpResponse.BodyHandlers.ofInputStream());
        if (response.statusCode() != 200) {
            throw new IllegalStateException("下载失败（HTTP " + response.statusCode() + "）：" + tarballUrl);
        }
        job.processedBytes.set(0);
        byte[] buffer = new byte[16 * 1024];
        try (InputStream in = response.body(); OutputStream out = Files.newOutputStream(target)) {
            int read;
            long lastReport = 0;
            while ((read = in.read(buffer)) != -1) {
                checkCancelled(job);
                out.write(buffer, 0, read);
                long total = job.processedBytes.addAndGet(read);
                if (total - lastReport >= 128 * 1024) {
                    lastReport = total;
                    float ratio = Math.min(0.85f, total / (5.0f * 1024 * 1024));
                    int progress = progressStart + (int) ((progressEnd - progressStart) * ratio);
                    job.progress = Math.min(progressEnd, progress);
                    job.message = "下载中（" + (total / 1024) + " KB）";
                }
            }
        }
    }

    private void verifyPackage(InstallJob job, Path tgz, NpmPackage pkg) throws Exception {
        checkCancelled(job);
        String expected = normalizeHex(pkg.sha256());
        if (!expected.isEmpty()) {
            String actual = sha256Hex(tgz);
            if (!expected.equals(actual)) {
                throw new IllegalStateException("SHA-256 校验失败：" + pkg.spec()
                        + "（期望 " + expected.substring(0, 12) + "…，实际 " + actual.substring(0, 12) + "…）");
            }
            return;
        }
        // 目录未固定 SHA-256 时不猜测来源，直接拒绝安装
        throw new IllegalStateException("目录缺少 " + pkg.spec() + " 的 SHA-256 校验值，拒绝安装");
    }

    private void runProcess(InstallJob job, List<String> command, NodeRuntime node,
                            int progressStart, int progressEnd) throws Exception {
        ProcessBuilder builder = new ProcessBuilder(command);
        builder.redirectErrorStream(true);
        prependPath(builder, node.node().getParent());
        Process process = builder.start();
        job.process = process;
        StringBuilder output = new StringBuilder();
        Thread drain = new Thread(() -> {
            try (var reader = new java.io.BufferedReader(
                    new java.io.InputStreamReader(process.getInputStream(), StandardCharsets.UTF_8))) {
                String line;
                while ((line = reader.readLine()) != null) {
                    synchronized (output) {
                        if (output.length() < 4000) {
                            output.append(line).append('\n');
                        }
                    }
                }
            } catch (IOException ignored) {
                // 进程结束时流关闭属正常
            }
        }, "lsp-install-npm");
        drain.setDaemon(true);
        drain.start();

        long deadline = System.currentTimeMillis() + Math.max(10_000, properties.getInstallTimeoutMs());
        job.message = "安装依赖中…";
        int progress = progressStart;
        while (true) {
            if (job.cancelled) {
                process.destroyForcibly();
                throw new InstallCancelledException();
            }
            if (process.waitFor(200, TimeUnit.MILLISECONDS)) {
                break;
            }
            if (System.currentTimeMillis() > deadline) {
                process.destroyForcibly();
                throw new IllegalStateException("安装依赖超时（" + properties.getInstallTimeoutMs() + "ms）");
            }
            progress = Math.min(progressEnd, progress + 1);
            job.progress = progress;
        }
        drain.join(1000);
        if (process.exitValue() != 0) {
            String tail;
            synchronized (output) {
                tail = output.toString().trim();
            }
            if (tail.length() > 600) {
                tail = tail.substring(tail.length() - 600);
            }
            throw new IllegalStateException("npm install 失败（exit=" + process.exitValue() + "）"
                    + (tail.isEmpty() ? "" : "：" + tail));
        }
        job.progress = progressEnd;
    }

    private List<String> buildNpmInstallCommand(NodeRuntime node, Path staging, List<Path> tarballs) {
        List<String> command = new ArrayList<>();
        if (node.npmCli() != null) {
            command.add(node.node().toString());
            command.add(node.npmCli().toString());
        } else {
            command.addAll(LspServerDetector.wrapCommand(node.npmCommand()));
        }
        command.add("install");
        command.add("--prefix");
        command.add(staging.toString());
        command.add("--registry");
        command.add(trimTrailingSlash(properties.getNpmRegistry()));
        command.add("--no-audit");
        command.add("--no-fund");
        command.add("--ignore-scripts");
        command.add("--omit=dev");
        command.add("--loglevel=error");
        for (Path tarball : tarballs) {
            command.add(tarball.toString());
        }
        return command;
    }

    private static void prependPath(ProcessBuilder builder, Path dir) {
        if (dir == null) {
            return;
        }
        Map<String, String> env = builder.environment();
        String key = "PATH";
        for (String existing : env.keySet()) {
            if (existing.equalsIgnoreCase("PATH")) {
                key = existing;
                break;
            }
        }
        String old = env.get(key);
        String prefix = dir.toString();
        env.put(key, old == null || old.isBlank() ? prefix : prefix + java.io.File.pathSeparator + old);
    }

    private void checkCancelled(InstallJob job) throws InstallCancelledException {
        if (job.cancelled || Thread.currentThread().isInterrupted()) {
            throw new InstallCancelledException();
        }
    }

    private void update(InstallJob job, int progress, String message) {
        job.progress = Math.max(0, Math.min(100, progress));
        job.message = message;
    }

    private void finish(InstallJob job, String state, int progress, String message, String error) {
        job.state = state;
        job.progress = Math.max(0, Math.min(100, progress));
        job.message = message;
        job.error = error;
        job.finishedAt = System.currentTimeMillis();
        job.process = null;
    }

    private InstallJob jobById(String jobId) {
        if (jobId == null) {
            return null;
        }
        synchronized (jobLock) {
            return jobs.get(jobId);
        }
    }

    private void trimJobs() {
        if (jobs.size() <= 200) {
            return;
        }
        List<String> finished = new ArrayList<>();
        for (Map.Entry<String, InstallJob> entry : jobs.entrySet()) {
            if (!"RUNNING".equals(entry.getValue().state)) {
                finished.add(entry.getKey());
            }
        }
        for (String id : finished) {
            if (jobs.size() <= 150) {
                break;
            }
            jobs.remove(id);
        }
    }

    private static boolean sameHost(URI a, URI b) {
        String hostA = a.getHost();
        String hostB = b.getHost();
        if (hostA == null || hostB == null || !hostA.equalsIgnoreCase(hostB)) {
            return false;
        }
        int portA = a.getPort() == -1 ? defaultPort(a.getScheme()) : a.getPort();
        int portB = b.getPort() == -1 ? defaultPort(b.getScheme()) : b.getPort();
        return portA == portB;
    }

    private static int defaultPort(String scheme) {
        return "https".equalsIgnoreCase(scheme) ? 443 : 80;
    }

    private static String trimTrailingSlash(String value) {
        String result = value == null ? "" : value.trim();
        while (result.endsWith("/")) {
            result = result.substring(0, result.length() - 1);
        }
        return result;
    }

    private static String normalizeHex(String value) {
        return value == null ? "" : value.trim().toLowerCase();
    }

    private static String truncate(String value, int max) {
        return value.length() <= max ? value : value.substring(0, max) + "…";
    }

    /* ================= 校验工具（包内可见便于离线测试） ================= */

    static String sha256Hex(Path file) throws Exception {
        return digestHex(file, "SHA-256");
    }

    static String sha512Base64(Path file) throws Exception {
        MessageDigest digest = MessageDigest.getInstance("SHA-512");
        updateDigest(file, digest);
        return Base64.getEncoder().encodeToString(digest.digest());
    }

    static boolean verifyIntegrity(Path file, String integrity) throws Exception {
        if (integrity == null || integrity.isBlank()) {
            return false;
        }
        for (String token : integrity.trim().split("\\s+")) {
            int dash = token.indexOf('-');
            if (dash <= 0) {
                continue;
            }
            String algo = token.substring(0, dash).toUpperCase();
            String expected = token.substring(dash + 1);
            String normalizedAlgo = switch (algo) {
                case "SHA256" -> "SHA-256";
                case "SHA384" -> "SHA-384";
                case "SHA512" -> "SHA-512";
                default -> algo;
            };
            try {
                MessageDigest digest = MessageDigest.getInstance(normalizedAlgo);
                updateDigest(file, digest);
                String actual = Base64.getEncoder().encodeToString(digest.digest());
                if (actual.equals(expected)) {
                    return true;
                }
            } catch (Exception ignored) {
                // 不支持的算法跳过
            }
        }
        return false;
    }

    private static String digestHex(Path file, String algorithm) throws Exception {
        MessageDigest digest = MessageDigest.getInstance(algorithm);
        updateDigest(file, digest);
        StringBuilder sb = new StringBuilder();
        for (byte b : digest.digest()) {
            sb.append(String.format("%02x", b));
        }
        return sb.toString();
    }

    private static void updateDigest(Path file, MessageDigest digest) throws IOException {
        try (InputStream in = Files.newInputStream(file)) {
            byte[] buffer = new byte[32 * 1024];
            int read;
            while ((read = in.read(buffer)) != -1) {
                digest.update(buffer, 0, read);
            }
        }
    }

    static void deleteRecursively(Path dir) {
        if (dir == null || !Files.exists(dir)) {
            return;
        }
        try {
            Files.walkFileTree(dir, new SimpleFileVisitor<>() {
                @Override
                public FileVisitResult visitFile(Path file, BasicFileAttributes attrs) throws IOException {
                    Files.deleteIfExists(file);
                    return FileVisitResult.CONTINUE;
                }

                @Override
                public FileVisitResult postVisitDirectory(Path d, IOException exc) throws IOException {
                    Files.deleteIfExists(d);
                    return FileVisitResult.CONTINUE;
                }
            });
        } catch (IOException e) {
            log.warn("删除目录失败: {}: {}", dir, e.getMessage());
        }
    }

    private static void deleteRecursivelyQuietly(Path dir) {
        if (dir == null) {
            return;
        }
        try {
            deleteRecursively(dir);
        } catch (Exception ignored) {
            // 清理失败不影响任务结果
        }
    }
}
