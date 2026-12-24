package com.capsule.agentkey.service;

import com.fasterxml.jackson.annotation.JsonIgnore;
import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import lombok.Data;

/**
 * M3 第三阶段：文件写入写前日志（WAL）条目。
 *
 * <p>真实文件以 {@code <workspace>/.lunargold/wal/<id>.json} 持久化，旧内容备份为
 * {@code <id>.bak}。写入前先落 PENDING 条目，写入完成标记 COMPLETED；进程在两者之间
 * 崩溃时，启动/刷新会检测到 PENDING 条目并交由用户选择回滚 / 继续 / 忽略。</p>
 */
@Data
@JsonIgnoreProperties(ignoreUnknown = true)
public class FileWriteWalEntry {

    public static final String STATUS_PENDING = "PENDING";
    public static final String STATUS_COMPLETED = "COMPLETED";
    public static final String STATUS_ABORTED = "ABORTED";
    public static final String STATUS_ROLLED_BACK = "ROLLED_BACK";
    public static final String STATUS_CONTINUED = "CONTINUED";
    public static final String STATUS_IGNORED = "IGNORED";

    /** WAL 条目 id */
    private String id;
    /** 同一批写入共享的变更集/操作 id */
    private String changeSetId;
    private Long projectId;
    private Long sessionId;
    private String turnId;
    private Long userId;
    /** 相对工作区根目录的路径（'/' 分隔） */
    private String filePath;
    /** modify / create / delete */
    private String action;
    /** edit_file / edit_files / write_file / delete_entry */
    private String source;
    /** 写入前文件 SHA-256；新建文件为空 */
    private String oldHash;
    /** blob 化：写入前旧内容在 FileBlobStore 中的 hash；顺序要求先落 blob 再写 WAL */
    private String oldBlobHash;
    /** 预期写入后文件 SHA-256；删除为空 */
    private String newHash;
    private boolean existedBefore;
    /** 旧内容备份文件名（位于 WAL 目录内） */
    private String backupFile;
    /** PENDING / COMPLETED / ABORTED / ROLLED_BACK / CONTINUED / IGNORED */
    private String status = STATUS_PENDING;
    private long createdAt;
    private long updatedAt;
    private long resolvedAt;
    /** 恢复动作说明或冲突信息 */
    private String resolution;

    @JsonIgnore
    public boolean isPending() {
        return STATUS_PENDING.equals(status);
    }
}
