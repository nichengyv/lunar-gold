-- V34：下线内置规则种子（docs/agent-rules-files.md「内置规则并入系统提示词」）
-- 7 条内置 GLOBAL 规则拆分处理：技术栈/改码规范等并入 classpath:prompts/ 的固定提示词，
-- 不再作为可开关的 DB 规则展示。仅清理 GLOBAL 的 builtin 行；
-- SESSION scope 的 builtin=true 行是会话记忆提炼结果，必须保留。
DELETE FROM agent_rule WHERE builtin = TRUE AND scope = 'GLOBAL';
