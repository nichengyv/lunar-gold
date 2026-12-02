-- RE-01：把「用户可见的推理强度」与「服务端内部执行档位」拆成两个字段。
-- 旧 reasoning 列（FAST/STANDARD/DEEP）只描述轮次与上下文预算，不是模型原生推理强度；
-- 改名后仅由服务端内部使用，历史值原样保留，不参与新的推理强度语义。
ALTER TABLE chat_session RENAME COLUMN reasoning TO execution_profile;

-- 用户侧推理强度：AUTO / LOW / MEDIUM / HIGH；为空按 AUTO 处理（旧会话自然兼容）。
ALTER TABLE chat_session ADD COLUMN reasoning_effort VARCHAR(20) NULL;

COMMENT ON COLUMN chat_session.execution_profile IS '内部执行档位：FAST / STANDARD / DEEP，决定轮次与上下文预算，不代表模型原生推理强度';
COMMENT ON COLUMN chat_session.reasoning_effort IS '用户选择推理强度：AUTO / LOW / MEDIUM / HIGH，为空按 AUTO';
