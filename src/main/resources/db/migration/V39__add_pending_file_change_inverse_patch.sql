ALTER TABLE pending_file_change ADD COLUMN old_hash VARCHAR(64);
ALTER TABLE pending_file_change ADD COLUMN new_hash VARCHAR(64);
ALTER TABLE pending_file_change ADD COLUMN inverse_patch TEXT;
