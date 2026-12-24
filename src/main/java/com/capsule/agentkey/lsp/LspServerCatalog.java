package com.capsule.agentkey.lsp;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;

/**
 * 内置受控语言服务器目录（首批 TS/JS、Python、Java、Go、Rust）。
 *
 * <p>只收录固定版本、官方来源和可校验的包；不做插件市场。npm 类服务器
 * 记录包名、固定版本、tarball 的 SHA-256 与启动脚本，缺失时可按需安装到
 * 应用数据目录；独立二进制（jdtls/gopls/rust-analyzer）只做自动探测与
 * 手动命令覆盖，不伪造下载地址或哈希。</p>
 */
public final class LspServerCatalog {

    public enum InstallKind { NPM, MANUAL }

    /** npm 直接依赖包；sha256 为官方 registry tarball 的 SHA-256（hex） */
    public record NpmPackage(String name, String version, String sha256) {
        public String spec() {
            return name + "@" + version;
        }
    }

    /**
     * 一个内置语言服务器的静态定义。
     *
     * @param id               服务器唯一标识（设置持久化键）
     * @param displayName      展示名
     * @param languages        面向用户的语言标签
     * @param extensions       默认处理的扩展名（小写、带点）
     * @param languageIds      扩展名 -> LSP languageId
     * @param installKind      安装方式
     * @param npmPackages      npm 直接依赖（仅 NPM）
     * @param scriptPath       相对 node_modules 的启动脚本（仅 NPM）
     * @param defaultArgs      默认启动参数
     * @param binaryNames      本机/PATH 探测的可执行文件名
     * @param extraSearchDirs  额外查找目录模板，支持 {home}/{gopath}/{cargo}
     * @param runtimeCheck     运行环境检查命令（如 node/java），空表示无额外要求
     * @param runtimeNote      运行环境说明
     * @param officialSource   官方来源页面
     * @param installHint      不支持自动安装时的说明
     */
    public record LspServerSpec(
            String id,
            String displayName,
            List<String> languages,
            List<String> extensions,
            Map<String, String> languageIds,
            InstallKind installKind,
            List<NpmPackage> npmPackages,
            String scriptPath,
            List<String> defaultArgs,
            List<String> binaryNames,
            List<String> extraSearchDirs,
            String runtimeCheck,
            String runtimeNote,
            String officialSource,
            String installHint) {

        public boolean installSupported() {
            return installKind == InstallKind.NPM && !npmPackages.isEmpty() && scriptPath != null;
        }

        /** 目录版本：所有直接包版本连起来的稳定展示值 */
        public String version() {
            if (installKind == InstallKind.NPM && !npmPackages.isEmpty()) {
                return npmPackages.get(0).version();
            }
            return null;
        }

        public String languageId(String extension) {
            String normalized = normalizeExtension(extension);
            return languageIds.getOrDefault(normalized, fallbackLanguageId(normalized));
        }
    }

    private static final String TS_PACKAGE_SHA256 =
            "33cd0ee1beaa8c9e9d15a9da836c62ddea4c34a42d7c2d349dbc80d94165d22a";
    private static final String TLS_PACKAGE_SHA256 =
            "7e32f3958f4ce9f6e5d7169dd091602456896d2768a62a32b5abc62ea51767b0";
    private static final String PYRIGHT_PACKAGE_SHA256 =
            "bf5f473f6167c0d14175492c3263d783b4489a6956e1c06c18e15228e3a3fa42";

    private static final List<LspServerSpec> SPECS = List.of(
            new LspServerSpec(
                    "typescript",
                    "TypeScript / JavaScript",
                    List.of("TypeScript", "JavaScript"),
                    List.of(".ts", ".tsx", ".mts", ".cts", ".js", ".jsx", ".mjs", ".cjs"),
                    extensionIds(
                            ".ts", "typescript",
                            ".tsx", "typescriptreact",
                            ".mts", "typescript",
                            ".cts", "typescript",
                            ".js", "javascript",
                            ".jsx", "javascriptreact",
                            ".mjs", "javascript",
                            ".cjs", "javascript"),
                    InstallKind.NPM,
                    List.of(
                            new NpmPackage("typescript-language-server", "6.1.0", TLS_PACKAGE_SHA256),
                            new NpmPackage("typescript", "6.0.3", TS_PACKAGE_SHA256)),
                    "typescript-language-server/lib/cli.mjs",
                    List.of("--stdio"),
                    List.of("typescript-language-server"),
                    List.of(),
                    "node",
                    "需要 Node.js ≥ 22（优先使用内置 Node 运行时）",
                    "https://github.com/typescript-language-server/typescript-language-server",
                    ""),
            new LspServerSpec(
                    "python",
                    "Python",
                    List.of("Python"),
                    List.of(".py", ".pyi"),
                    extensionIds(".py", "python", ".pyi", "python"),
                    InstallKind.NPM,
                    List.of(new NpmPackage("pyright", "1.1.414", PYRIGHT_PACKAGE_SHA256)),
                    "pyright/langserver.index.js",
                    List.of("--stdio"),
                    List.of("pyright-langserver", "basedpyright-langserver"),
                    List.of(),
                    "node",
                    "需要 Node.js；项目建议已配置 Python 解释器",
                    "https://github.com/microsoft/pyright",
                    ""),
            new LspServerSpec(
                    "java",
                    "Java",
                    List.of("Java"),
                    List.of(".java"),
                    extensionIds(".java", "java"),
                    InstallKind.MANUAL,
                    List.of(),
                    null,
                    List.of(),
                    List.of("jdtls"),
                    List.of("{home}/.local/share/jdtls"),
                    "java",
                    "需要 JDK 21+",
                    "https://github.com/eclipse-jdtls/eclipse.jdt.ls",
                    "暂不支持自动下载：请安装 Eclipse JDT Language Server（jdtls）并加入 PATH，或配置自定义命令。"),
            new LspServerSpec(
                    "go",
                    "Go",
                    List.of("Go"),
                    List.of(".go"),
                    extensionIds(".go", "go"),
                    InstallKind.MANUAL,
                    List.of(),
                    null,
                    List.of(),
                    List.of("gopls"),
                    List.of("{gopath}/bin", "{home}/go/bin"),
                    "",
                    "gopls 为独立可执行文件",
                    "https://pkg.go.dev/golang.org/x/tools/gopls",
                    "请通过 go install golang.org/x/tools/gopls@<固定版本> 安装并确保在 PATH 中，或配置自定义命令。"),
            new LspServerSpec(
                    "rust",
                    "Rust",
                    List.of("Rust"),
                    List.of(".rs"),
                    extensionIds(".rs", "rust"),
                    InstallKind.MANUAL,
                    List.of(),
                    null,
                    List.of(),
                    List.of("rust-analyzer"),
                    List.of("{cargo}/bin", "{home}/.cargo/bin"),
                    "",
                    "rust-analyzer 为独立可执行文件",
                    "https://rust-analyzer.github.io/",
                    "请通过 rustup component add rust-analyzer 安装并确保在 PATH 中，或配置自定义命令。"));

    private static final Map<String, LspServerSpec> BY_ID = new LinkedHashMap<>();

    static {
        for (LspServerSpec spec : SPECS) {
            BY_ID.put(spec.id(), spec);
        }
    }

    private LspServerCatalog() {
    }

    public static List<LspServerSpec> all() {
        return SPECS;
    }

    public static Optional<LspServerSpec> find(String id) {
        if (id == null) {
            return Optional.empty();
        }
        return Optional.ofNullable(BY_ID.get(id.trim()));
    }

    /** 归一化扩展名：小写、保证带前导点；非法返回 null */
    public static String normalizeExtension(String raw) {
        if (raw == null) {
            return null;
        }
        String value = raw.trim().toLowerCase(Locale.ROOT);
        if (value.isEmpty()) {
            return null;
        }
        if (!value.startsWith(".")) {
            value = "." + value;
        }
        if (value.length() < 2 || !value.matches("\\.[a-z0-9_+-]+")) {
            return null;
        }
        return value;
    }

    public static String extensionOf(String fileNameOrPath) {
        if (fileNameOrPath == null) {
            return "";
        }
        String name = fileNameOrPath.replace('\\', '/');
        int slash = name.lastIndexOf('/');
        if (slash >= 0) {
            name = name.substring(slash + 1);
        }
        int dot = name.lastIndexOf('.');
        if (dot <= 0) {
            return "";
        }
        return name.substring(dot).toLowerCase(Locale.ROOT);
    }

    private static Map<String, String> extensionIds(String... pairs) {
        Map<String, String> map = new LinkedHashMap<>();
        for (int i = 0; i + 1 < pairs.length; i += 2) {
            map.put(pairs[i], pairs[i + 1]);
        }
        return Map.copyOf(map);
    }

    private static String fallbackLanguageId(String extension) {
        String ext = extension == null ? "" : extension.replace(".", "");
        return switch (ext) {
            case "ts", "mts", "cts" -> "typescript";
            case "tsx" -> "typescriptreact";
            case "js", "mjs", "cjs" -> "javascript";
            case "jsx" -> "javascriptreact";
            case "py", "pyi" -> "python";
            case "go" -> "go";
            case "rs" -> "rust";
            case "java" -> "java";
            case "vue" -> "vue";
            case "rb" -> "ruby";
            case "cs" -> "csharp";
            case "kt", "kts" -> "kotlin";
            case "php" -> "php";
            case "c", "h" -> "c";
            case "cpp", "hpp", "cc", "cxx" -> "cpp";
            case "swift" -> "swift";
            case "scala" -> "scala";
            case "lua" -> "lua";
            case "dart" -> "dart";
            case "sh", "bash", "zsh" -> "shellscript";
            case "ps1" -> "powershell";
            case "sql" -> "sql";
            case "html" -> "html";
            case "css" -> "css";
            case "json" -> "json";
            case "yaml", "yml" -> "yaml";
            case "md" -> "markdown";
            case "xml" -> "xml";
            default -> ext.isEmpty() ? "plaintext" : ext;
        };
    }
}
