-- V35：命令执行允许/拒绝规则（docs/COMMAND_SHELL_MODE_PLAN.md P1-4）
-- shell 模式下命令需命中 command_allow（为空时使用内置默认列表）；
-- command_deny 是用户追加的拒绝规则，始终优先于允许列表，内置拒绝项不受影响。
ALTER TABLE user_setting ADD COLUMN IF NOT EXISTS command_allow TEXT;
ALTER TABLE user_setting ADD COLUMN IF NOT EXISTS command_deny TEXT;
