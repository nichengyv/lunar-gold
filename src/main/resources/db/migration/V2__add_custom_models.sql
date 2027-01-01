-- B6a：第三方网关关闭 /models 时，允许为每个 API Key 手填自定义模型 ID（英文逗号拼接，由服务层归一化）。
ALTER TABLE user_api_key ADD COLUMN custom_models TEXT;
