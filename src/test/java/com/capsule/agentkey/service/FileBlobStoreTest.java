package com.capsule.agentkey.service;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** M3 blob 化：旧内容快照存应用数据目录、按 workspace hash 隔离、SHA-256 前两位分桶 */
class FileBlobStoreTest {

    @TempDir
    Path workspace;

    @TempDir
    Path blobRoot;

    @Test
    void 存快照不落工作区并按workspace分目录与hash前两位分桶() throws Exception {
        FileBlobStore store = new FileBlobStore(blobRoot);
        Path source = workspace.resolve("note.txt");
        String content = "hello blob 快照\n第二行\n";
        Files.writeString(source, content, StandardCharsets.UTF_8);

        String hash = store.store(workspace, source);

        assertEquals(WorkspaceFileService.sha256Hex(content), hash);
        Path blob = store.blobPath(workspace, hash);
        assertTrue(Files.isRegularFile(blob));
        assertEquals(hash.substring(0, 2), blob.getParent().getFileName().toString());
        assertEquals(blobRoot.toAbsolutePath().normalize(),
                blob.getParent().getParent().getParent().toAbsolutePath().normalize());
        assertEquals(blobRoot.resolve(store.workspaceKey(workspace)).toAbsolutePath().normalize(),
                blob.getParent().getParent().toAbsolutePath().normalize());
        assertFalse(blob.toAbsolutePath().normalize().startsWith(workspace.toAbsolutePath().normalize()),
                "blob 不得落工作区，避免污染 git status 或被误删");
        assertEquals(content, Files.readString(blob, StandardCharsets.UTF_8));
        assertTrue(store.exists(workspace, hash));
    }

    @Test
    void 相同内容复用同一blob且不同工作区隔离() throws Exception {
        FileBlobStore store = new FileBlobStore(blobRoot);
        Path anotherWorkspace = Files.createDirectory(workspace.getParent().resolve("other-ws-" + System.nanoTime()));
        try {
            Path a = Files.writeString(workspace.resolve("a.txt"), "same-content", StandardCharsets.UTF_8);
            Path b = Files.writeString(anotherWorkspace.resolve("b.txt"), "same-content", StandardCharsets.UTF_8);

            String hashA = store.store(workspace, a);
            String hashB = store.store(anotherWorkspace, b);

            assertEquals(hashA, hashB);
            assertTrue(Files.isRegularFile(store.blobPath(workspace, hashA)));
            assertTrue(Files.isRegularFile(store.blobPath(anotherWorkspace, hashB)));
            assertFalse(store.workspaceKey(workspace).equals(store.workspaceKey(anotherWorkspace)));
        } finally {
            try (var walk = Files.walk(anotherWorkspace)) {
                walk.sorted(java.util.Comparator.reverseOrder()).forEach(p -> {
                    try {
                        Files.deleteIfExists(p);
                    } catch (IOException ignored) {
                        // 忽略清理失败
                    }
                });
            }
        }
    }

    @Test
    void 流式恢复校验hash且缺失或损坏快照时拒绝() throws Exception {
        FileBlobStore store = new FileBlobStore(blobRoot);
        Path source = workspace.resolve("restore.txt");
        String content = "restore-me";
        Files.writeString(source, content, StandardCharsets.UTF_8);
        String hash = store.store(workspace, source);

        Path target = workspace.resolve("restored.txt");
        Path temp = store.stageRestore(workspace, hash, target);
        try {
            assertEquals(content, Files.readString(temp, StandardCharsets.UTF_8));
            assertEquals(hash, WorkspaceFileService.sha256File(temp));
        } finally {
            Files.deleteIfExists(temp);
        }

        String missing = "0".repeat(64);
        assertThrows(IOException.class, () -> store.stageRestore(workspace, missing, target));

        Path blob = store.blobPath(workspace, hash);
        Files.writeString(blob, "corrupted", StandardCharsets.UTF_8);
        assertThrows(IOException.class, () -> store.stageRestore(workspace, hash, target));
    }

    @Test
    void 单文件熔断阈值为256MB() {
        assertEquals(256L * 1024 * 1024, FileBlobStore.MAX_BLOB_BYTES);
    }
}
