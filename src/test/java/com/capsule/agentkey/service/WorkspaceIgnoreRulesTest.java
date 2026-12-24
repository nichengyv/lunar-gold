package com.capsule.agentkey.service;

import org.junit.jupiter.api.Test;

import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** M3：统一 ignore 规则源覆盖依赖/构建产物/版本库/锁文件/二进制资源。 */
class WorkspaceIgnoreRulesTest {

    @Test
    void 覆盖版本库依赖构建产物与虚拟环境目录() {
        for (String dir : new String[]{".git", ".hg", ".svn", ".idea", ".gradle", ".mvn", ".vscode",
                ".tox", ".cache", ".next", ".nuxt", ".venv", "venv", "node_modules", "target",
                "build", "dist", "out", "release", "coverage", "bin", "obj", "vendor",
                "__pycache__", ".tmp", "generated"}) {
            assertTrue(WorkspaceIgnoreRules.isIgnoredDirectoryName(dir), "应忽略目录: " + dir);
            assertTrue(WorkspaceIgnoreRules.isHiddenOrIgnoredDirectoryName(dir), "扫描应跳过目录: " + dir);
        }
        assertTrue(WorkspaceIgnoreRules.isIgnoredDirectoryName("Node_Modules"));
        assertFalse(WorkspaceIgnoreRules.isIgnoredDirectoryName("src"));
        assertFalse(WorkspaceIgnoreRules.isIgnoredDirectoryName("main"));
    }

    @Test
    void 隐藏目录仅扫描类入口跳过而目录浏览不跳过() {
        assertTrue(WorkspaceIgnoreRules.isHiddenOrIgnoredDirectoryName(".github"));
        assertFalse(WorkspaceIgnoreRules.isIgnoredDirectoryName(".github"));
        assertTrue(WorkspaceIgnoreRules.isHiddenOrIgnoredDirectoryName(".lunargold"));
        // 规则文件本身不在忽略目录列表里，保证规则加载仍可读取
        assertFalse(WorkspaceIgnoreRules.isUnderIgnoredDirectory(Path.of("/repo"),
                Path.of("/repo/.lunargold/rules/AGENTS.md")));
    }

    @Test
    void 覆盖全部常见锁文件() {
        for (String lock : new String[]{"package-lock.json", "npm-shrinkwrap.json", "yarn.lock",
                "pnpm-lock.yaml", "poetry.lock", "uv.lock", "Pipfile.lock", "Cargo.lock",
                "Gemfile.lock", "composer.lock", "go.sum", "flake.lock"}) {
            assertTrue(WorkspaceIgnoreRules.isLockFile(lock), "应识别锁文件: " + lock);
            assertTrue(WorkspaceIgnoreRules.isIgnoredFileName(lock), "应忽略锁文件: " + lock);
        }
        assertFalse(WorkspaceIgnoreRules.isLockFile("package.json"));
    }

    @Test
    void 覆盖二进制与大型资源() {
        for (String file : new String[]{"logo.PNG", "app.jar", "dist.zip", "archive.tar.gz",
                "font.woff2", "demo.mp4", "data.sqlite", "Model.class", "lib.so"}) {
            assertTrue(WorkspaceIgnoreRules.isBinaryOrResource(file), "应忽略资源: " + file);
            assertTrue(WorkspaceIgnoreRules.isIgnoredFileName(file), "应忽略资源: " + file);
        }
        assertFalse(WorkspaceIgnoreRules.isIgnoredFileName("App.java"));
        assertFalse(WorkspaceIgnoreRules.isIgnoredFileName("README.md"));
        assertFalse(WorkspaceIgnoreRules.isIgnoredFileName("application.properties"));
    }

    @Test
    void 相对路径判断能识别嵌套忽略目录() {
        Path root = Path.of("/repo");
        assertTrue(WorkspaceIgnoreRules.isUnderIgnoredDirectory(root,
                Path.of("/repo/node_modules/pkg/index.js")));
        assertTrue(WorkspaceIgnoreRules.isUnderIgnoredDirectory(root,
                Path.of("/repo/frontend/node_modules/.bin/vite")));
        assertFalse(WorkspaceIgnoreRules.isUnderIgnoredDirectory(root,
                Path.of("/repo/src/main/App.java")));
        assertTrue(WorkspaceIgnoreRules.isUnderHiddenOrIgnoredDirectory(root,
                Path.of("/repo/.venv/lib/site.py")));
        assertTrue(WorkspaceIgnoreRules.isUnderHiddenOrIgnoredDirectory(root,
                Path.of("/repo/.github/workflows/ci.yml")));
    }
}
