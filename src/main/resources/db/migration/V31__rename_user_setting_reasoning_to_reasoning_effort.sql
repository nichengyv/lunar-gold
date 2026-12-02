-- RE-03：设置页的「默认推理档位」改成用户可见的「默认推理强度」。
-- 旧列 default_reasoning 存的是执行档位（FAST/STANDARD/DEEP）：改变轮次与上下文预算，不是模型原生推理强度。
-- 改名后值域改为 AUTO / LOW / MEDIUM / HIGH，旧值按「等价执行预算」映射：
--   FAST(快速) -> LOW，STANDARD(标准) -> MEDIUM，DEEP(深度) -> HIGH，其余一律 AUTO。
ALTER TABLE user_setting RENAME COLUMN default_reasoning TO default_reasoning_effort;

UPDATE user_setting
SET default_reasoning_effort = CASE UPPER(TRIM(default_reasoning_effort))
    WHEN 'FAST' THEN 'LOW'
    WHEN 'STANDARD' THEN 'MEDIUM'
    WHEN 'DEEP' THEN 'HIGH'
    WHEN 'LOW' THEN 'LOW'
    WHEN 'MEDIUM' THEN 'MEDIUM'
    WHEN 'HIGH' THEN 'HIGH'
    ELSE 'AUTO'
END;

ALTER TABLE user_setting ALTER COLUMN default_reasoning_effort SET DEFAULT 'AUTO';

COMMENT ON COLUMN user_setting.default_reasoning_effort IS '默认推理强度：AUTO / LOW / MEDIUM / HIGH，映射到模型原生参数，不代表工具轮次';
