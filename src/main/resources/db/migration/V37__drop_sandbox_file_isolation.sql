-- V37：撤销 V36 的 sandbox_file_isolation 列
-- 结论：桌面端不做文件隔离（审批 + 允许列表 + Job Object 进程级防护即边界），
-- 也不向用户暴露「文件隔离」开关；隔离能力只保留为服务端配置（windows-launcher=lowil/auto）。
ALTER TABLE user_setting DROP COLUMN IF EXISTS sandbox_file_isolation;
