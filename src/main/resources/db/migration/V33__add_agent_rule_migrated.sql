-- V33：AgentRule 加 migrated 标记（Agent 指令文件化，docs/agent-rules-files.md）
-- 用户自建的 GLOBAL/PROJECT 规则迁移到规则文件（全局文件 / 工作区 .lunargold/rules.md），
-- 导出成功才置 true，已迁移的规则不再从 DB 注入（文件不存在时回落靠 migrated=false）；
-- SESSION 规则与 builtin 种子规则不迁移，保持 DB 管理。
ALTER TABLE agent_rule ADD COLUMN IF NOT EXISTS migrated BOOLEAN NOT NULL DEFAULT FALSE;
