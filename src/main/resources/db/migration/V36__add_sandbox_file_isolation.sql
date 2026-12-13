-- V36：桌面端「为工作区启用文件隔离」开关（默认关闭）
-- 默认边界是审批 + 允许列表 + Job Object（进程级防护）；
-- 开启后命令才以低完整性（Low IL）启动，工作区外不可写。
ALTER TABLE user_setting ADD COLUMN IF NOT EXISTS sandbox_file_isolation BOOLEAN NOT NULL DEFAULT FALSE;
