package com.capsule.agentkey.service;

import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Locale;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 迁移脚本口径：V40 只允许新增可空列的 schema DDL，不做任何数据回填/迁移；
 * 存量全文/逆补丁记录保持只读兼容。
 */
class V40MigrationScopeTest {

    private static final Path V40 = Path.of(
            "src/main/resources/db/migration/V40__add_pending_file_change_blob.sql");

    @Test
    void V40仅新增可空列且不包含任何数据迁移语句() throws Exception {
        String sql = Files.readString(V40, StandardCharsets.UTF_8);
        String executable = sql.replaceAll("(?m)^\\s*--.*$", "").toUpperCase(Locale.ROOT);

        assertTrue(executable.contains("ADD COLUMN OLD_BLOB_HASH"), "需新增 old_blob_hash 列");
        assertTrue(executable.contains("ADD COLUMN REVERT_UNSUPPORTED_REASON"), "需新增 revert_unsupported_reason 列");
        assertFalse(executable.contains("NOT NULL"), "新增列必须可空，避免存量记录需要回填");
        assertFalse(executable.contains("DEFAULT"), "新增列不应设置默认值回填");
        assertFalse(executable.contains("UPDATE "), "禁止回填/更新存量记录");
        assertFalse(executable.contains("INSERT "), "禁止迁移存量记录");
        assertFalse(executable.contains("DELETE "), "禁止清理存量记录");
        assertFalse(executable.contains("SET INVERSE_PATCH"), "不得改写旧逆补丁字段");
    }
}
