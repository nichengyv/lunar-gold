package com.capsule.agentkey.lsp;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.databind.ObjectMapper;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;

/**
 * LSP 设置与安装目录管理。
 *
 * <p>所有可变状态只落在应用数据目录：
 * <ul>
 *   <li>{@code <dataDir>/settings.json}：启停与自定义命令/参数/扩展名覆盖；</li>
 *   <li>{@code <dataDir>/servers/<serverId>/}：按需安装的语言服务器；</li>
 *   <li>{@code <dataDir>/servers/<serverId>/install.json}：已安装版本与校验记录。</li>
 * </ul>
 * 不读取仓库内任何命令配置，也不执行仓库指定的程序。</p>
 */
@Component
@Slf4j
public class LspSettingsStore {

    private final LspProperties properties;
    private final ObjectMapper mapper = new ObjectMapper();

    private final Object lock = new Object();
    private Map<String, ServerOverride> overrides;

    public LspSettingsStore(LspProperties properties) {
        this.properties = properties;
    }

    /** 用户覆盖项；args/extensions 为空表示使用目录默认值 */
    @JsonIgnoreProperties(ignoreUnknown = true)
    public record ServerOverride(
            Boolean enabled,
            String command,
            List<String> args,
            List<String> extensions) {

        public static ServerOverride empty() {
            return new ServerOverride(null, null, List.of(), List.of());
        }

        public boolean enabledOrDefault() {
            return enabled == null || enabled;
        }

        public String commandOrEmpty() {
            return command == null ? "" : command.trim();
        }

        public List<String> argsOrEmpty() {
            return args == null ? List.of() : args.stream()
                    .filter(a -> a != null && !a.isBlank())
                    .map(String::trim)
                    .toList();
        }

        public List<String> extensionsOrEmpty() {
            return extensions == null ? List.of() : extensions.stream()
                    .map(LspServerCatalog::normalizeExtension)
                    .filter(e -> e != null)
                    .distinct()
                    .toList();
        }

        public boolean isEmpty() {
            return (enabled == null || enabled) && commandOrEmpty().isEmpty()
                    && argsOrEmpty().isEmpty() && extensionsOrEmpty().isEmpty();
        }
    }

    /** 一次更新请求：字段为 null 表示不改动（由调用方合并） */
    public record OverrideUpdate(Boolean enabled, String command, List<String> args, List<String> extensions) {
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    public record InstalledPackage(String name, String version, String sha256) {
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    public record InstalledMetadata(String serverId, String version, String installedAt,
                                    List<InstalledPackage> packages) {
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    private static final class SettingsFile {
        public Map<String, ServerOverride> servers = new LinkedHashMap<>();
    }

    public Path dataDir() {
        String configured = properties.getDataDir();
        Path dir;
        if (configured != null && !configured.isBlank()) {
            dir = Path.of(configured.trim());
        } else {
            dir = Path.of(System.getProperty("user.home", "."), ".lunargold", "lsp");
        }
        return dir.toAbsolutePath().normalize();
    }

    public Path installDir(String serverId) {
        return dataDir().resolve("servers").resolve(serverId).normalize();
    }

    public Path settingsFile() {
        return dataDir().resolve("settings.json");
    }

    public ServerOverride getOverride(String serverId) {
        synchronized (lock) {
            return load().getOrDefault(serverId, ServerOverride.empty());
        }
    }

    public boolean isEnabled(String serverId) {
        return getOverride(serverId).enabledOrDefault();
    }

    public List<String> effectiveArgs(LspServerCatalog.LspServerSpec spec, ServerOverride override) {
        List<String> args = override == null ? List.of() : override.argsOrEmpty();
        if (!args.isEmpty()) {
            return args;
        }
        return spec.defaultArgs();
    }

    public List<String> effectiveExtensions(LspServerCatalog.LspServerSpec spec, ServerOverride override) {
        List<String> extensions = override == null ? List.of() : override.extensionsOrEmpty();
        if (!extensions.isEmpty()) {
            return extensions;
        }
        return spec.extensions();
    }

    /**
     * 保存覆盖项。update 中为 null 的字段保持原值；command 传空串表示清除命令；
     * args/extensions 传空列表表示恢复默认。
     */
    public ServerOverride saveOverride(String serverId, OverrideUpdate update) {
        synchronized (lock) {
            Map<String, ServerOverride> current = load();
            ServerOverride existing = current.getOrDefault(serverId, ServerOverride.empty());
            Boolean enabled = update.enabled() != null ? update.enabled() : existing.enabled();
            String command = update.command() != null
                    ? normalizeCommand(update.command())
                    : existing.commandOrEmpty();
            List<String> args = update.args() != null
                    ? cleanArgs(update.args())
                    : existing.argsOrEmpty();
            List<String> extensions = update.extensions() != null
                    ? normalizeExtensions(update.extensions())
                    : existing.extensionsOrEmpty();
            ServerOverride merged = new ServerOverride(enabled, command.isEmpty() ? null : command,
                    args, extensions);
            current.put(serverId, merged);
            write(current);
            return merged;
        }
    }

    public void clearOverride(String serverId) {
        synchronized (lock) {
            Map<String, ServerOverride> current = load();
            if (current.remove(serverId) != null) {
                write(current);
            }
        }
    }

    public Optional<InstalledMetadata> installedMetadata(String serverId) {
        Path file = installDir(serverId).resolve("install.json");
        if (!Files.isRegularFile(file)) {
            return Optional.empty();
        }
        try {
            return Optional.of(mapper.readValue(file.toFile(), InstalledMetadata.class));
        } catch (Exception e) {
            log.warn("读取 LSP 安装元数据失败: {}", e.getMessage());
            return Optional.empty();
        }
    }

    public void writeInstalledMetadata(InstalledMetadata metadata) throws IOException {
        Path dir = installDir(metadata.serverId());
        Files.createDirectories(dir);
        Path tmp = dir.resolve("install.json.tmp");
        mapper.writerWithDefaultPrettyPrinter().writeValue(tmp.toFile(), metadata);
        moveReplacing(tmp, dir.resolve("install.json"));
    }

    private Map<String, ServerOverride> load() {
        if (overrides != null) {
            return new LinkedHashMap<>(overrides);
        }
        Path file = settingsFile();
        Map<String, ServerOverride> loaded = new LinkedHashMap<>();
        if (Files.isRegularFile(file)) {
            try {
                SettingsFile parsed = mapper.readValue(Files.readString(file, StandardCharsets.UTF_8),
                        SettingsFile.class);
                if (parsed != null && parsed.servers != null) {
                    parsed.servers.forEach((key, value) -> {
                        if (key != null && value != null) {
                            loaded.put(key, value);
                        }
                    });
                }
            } catch (Exception e) {
                log.warn("读取 LSP 设置文件失败，按默认设置处理: {}", e.getMessage());
            }
        }
        overrides = loaded;
        return new LinkedHashMap<>(overrides);
    }

    private void write(Map<String, ServerOverride> servers) {
        SettingsFile file = new SettingsFile();
        file.servers = new LinkedHashMap<>(servers);
        try {
            Files.createDirectories(dataDir());
            Path tmp = dataDir().resolve("settings.json.tmp");
            mapper.writerWithDefaultPrettyPrinter().writeValue(tmp.toFile(), file);
            moveReplacing(tmp, settingsFile());
            overrides = new LinkedHashMap<>(servers);
        } catch (IOException e) {
            log.warn("写入 LSP 设置文件失败: {}", e.getMessage());
            throw new IllegalStateException("保存语言服务设置失败：" + e.getMessage(), e);
        }
    }

    public static void moveReplacing(Path from, Path to) throws IOException {
        try {
            Files.move(from, to, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
        } catch (IOException e) {
            Files.move(from, to, StandardCopyOption.REPLACE_EXISTING);
        }
    }

    private static List<String> normalizeExtensions(List<String> raw) {
        List<String> result = new ArrayList<>();
        for (String item : raw) {
            if (item == null) {
                continue;
            }
            for (String part : item.split("[,\\s]+")) {
                String normalized = LspServerCatalog.normalizeExtension(part);
                if (normalized != null && !result.contains(normalized)) {
                    result.add(normalized);
                }
            }
        }
        return result;
    }

    private static List<String> cleanArgs(List<String> raw) {
        return raw.stream()
                .filter(a -> a != null && !a.isBlank())
                .map(String::trim)
                .toList();
    }

    private static String normalizeCommand(String command) {
        return command == null ? "" : command.trim();
    }

    /** 扩展名是否被某个服务器覆盖配置覆盖（用于 DiagnosticsService 的 supports 预筛选） */
    public boolean isExtensionOverridden(String extension) {
        String ext = LspServerCatalog.normalizeExtension(extension);
        if (ext == null) {
            return false;
        }
        synchronized (lock) {
            for (Map.Entry<String, ServerOverride> entry : load().entrySet()) {
                if (!entry.getValue().enabledOrDefault()) {
                    continue;
                }
                if (entry.getValue().extensionsOrEmpty().contains(ext.toLowerCase(Locale.ROOT))) {
                    return true;
                }
            }
        }
        return false;
    }
}
