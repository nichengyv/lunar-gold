-- 多厂商 API 适配：Key 可绑定自定义 OpenAI 兼容 base-url；会话与用户默认值记住 provider。
-- base_url 为空表示使用内置厂商地址（ProviderCatalog），不把内置地址写进库，
-- 避免厂商更换域名后历史数据失效。
ALTER TABLE user_api_key ADD COLUMN IF NOT EXISTS base_url varchar(500);

-- 会话使用的 provider（DEEPSEEK / OPENAI / SILICONFLOW / 自定义名称）。
-- 为空表示旧会话，运行时按用户已配置的 Key 回落。
ALTER TABLE chat_session ADD COLUMN IF NOT EXISTS provider varchar(32);

-- 设置页的默认对话模型所属 provider，新会话据此初始化，避免默认模型落到别的厂商。
ALTER TABLE user_setting ADD COLUMN IF NOT EXISTS default_provider varchar(32);

COMMENT ON COLUMN user_api_key.base_url IS '自定义 OpenAI 兼容 base-url（含版本段，如 https://xxx/v1）；为空用内置地址';
COMMENT ON COLUMN chat_session.provider IS '会话使用的模型服务提供方；为空按用户已配置 Key 回落';
COMMENT ON COLUMN user_setting.default_provider IS '默认对话模型所属 provider；为空按回落规则解析';
