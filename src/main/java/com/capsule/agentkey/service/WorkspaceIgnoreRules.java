package com.capsule.agentkey.service;

import java.nio.file.Path;
import java.util.Locale;
import java.util.Set;

/**
 * 工作区忽略规则唯一来源：搜索、索引、引用候选、repo_map、规则加载、目录浏览共用。
 *
 * <p>只做静态名称判断，不访问磁盘；验证命令探测读取锁文件（package-lock.json /
 * poetry.lock 等）不走这里，避免忽略规则影响依赖识别。</p>
 */
public final class WorkspaceIgnoreRules {

    private WorkspaceIgnoreRules() {
    }

    /** 依赖、构建产物与版本库目录；目录浏览与各类扫描统一跳过 */
    public static final Set<String> IGNORED_DIRECTORIES = Set.of(
            ".git", ".hg", ".svn", ".idea", ".gradle", ".mvn", ".vscode", ".settings",
            ".tox", ".cache", ".next", ".nuxt", ".tmp", ".venv", "venv",
            "node_modules", "target", "build", "dist", "out", "release", "logs",
            "coverage", "bin", "obj", "vendor", "__pycache__", "generated"
    );

    /** 依赖锁定文件：体积大且无源码语义，不参与搜索/索引/引用扫描 */
    public static final Set<String> LOCK_FILES = Set.of(
            "package-lock.json", "npm-shrinkwrap.json", "yarn.lock", "pnpm-lock.yaml",
            "poetry.lock", "uv.lock", "pipfile.lock", "cargo.lock", "gemfile.lock",
            "composer.lock", "go.sum", "flake.lock", "paket.lock", "packages.lock.json"
    );

    /** 二进制与大型资源文件：不进入文本搜索/符号索引/引用候选 */
    public static final Set<String> BINARY_RESOURCE_EXTENSIONS = Set.of(
            "png", "jpg", "jpeg", "gif", "bmp", "webp", "ico", "pdf",
            "zip", "jar", "war", "ear", "tar", "gz", "tgz", "bz2", "xz", "7z", "rar",
            "class", "pyc", "pyo", "so", "dll", "exe", "dylib", "o", "a", "lib",
            "mp3", "mp4", "wav", "avi", "mov", "mkv", "flv",
            "woff", "woff2", "ttf", "otf", "eot", "sqlite", "db", "dat"
    );

    /** 目录名是否命中忽略规则（大小写不敏感） */
    public static boolean isIgnoredDirectoryName(String name) {
        if (name == null || name.isEmpty()) {
            return false;
        }
        return IGNORED_DIRECTORIES.contains(name.toLowerCase(Locale.ROOT));
    }

    /**
     * 扫描类入口沿用历史口径：隐藏目录（以 . 开头）与忽略目录都不进入。
     * 目录浏览/资源管理器不使用该口径，避免把 .github/.lunargold 等一起藏掉。
     */
    public static boolean isHiddenOrIgnoredDirectoryName(String name) {
        return name != null && (name.startsWith(".") || isIgnoredDirectoryName(name));
    }

    public static boolean isLockFile(String name) {
        return name != null && LOCK_FILES.contains(name.toLowerCase(Locale.ROOT));
    }

    public static boolean isBinaryOrResource(String name) {
        if (name == null) {
            return false;
        }
        int dot = name.lastIndexOf('.');
        if (dot < 0 || dot == name.length() - 1) {
            return false;
        }
        return BINARY_RESOURCE_EXTENSIONS.contains(name.substring(dot + 1).toLowerCase(Locale.ROOT));
    }

    /** 文件级忽略：锁文件与二进制/大型资源 */
    public static boolean isIgnoredFileName(String name) {
        return isLockFile(name) || isBinaryOrResource(name);
    }

    /** 文件是否位于任一被忽略目录下（相对 root 逐段判断） */
    public static boolean isUnderIgnoredDirectory(Path root, Path file) {
        return isUnderDirectory(root, file, false);
    }

    /** 文件是否位于隐藏目录或忽略目录下（索引/引用候选口径） */
    public static boolean isUnderHiddenOrIgnoredDirectory(Path root, Path file) {
        return isUnderDirectory(root, file, true);
    }

    private static boolean isUnderDirectory(Path root, Path file, boolean includeHidden) {
        if (root == null || file == null) {
            return false;
        }
        Path relative;
        try {
            relative = root.relativize(file);
        } catch (IllegalArgumentException e) {
            return false;
        }
        for (Path part : relative) {
            String name = part.toString();
            if (includeHidden ? isHiddenOrIgnoredDirectoryName(name) : isIgnoredDirectoryName(name)) {
                return true;
            }
        }
        return false;
    }
}
