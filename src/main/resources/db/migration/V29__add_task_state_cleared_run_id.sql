-- R8d：会话级任务态清除游标。id <= 游标的历史 Run 不再参与任务态投影；
-- 之后的新 Run id 更大，自然恢复跟踪。只影响投影，不删除计划与事件。
ALTER TABLE chat_session ADD COLUMN task_state_cleared_run_id BIGINT NULL;
