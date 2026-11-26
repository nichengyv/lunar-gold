-- 联网搜索产品化：用户级联网开关，默认关闭
ALTER TABLE user_setting ADD COLUMN web_search_enabled BOOLEAN NOT NULL DEFAULT FALSE;
