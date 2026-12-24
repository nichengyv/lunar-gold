-- M3 blob 化：仅新增可空列（schema DDL）；不写数据回填/迁移，存量记录继续走全文/逆补丁只读兼容路径
ALTER TABLE pending_file_change ADD COLUMN old_blob_hash VARCHAR(64);
ALTER TABLE pending_file_change ADD COLUMN revert_unsupported_reason VARCHAR(255);
