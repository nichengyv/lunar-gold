-- ============================================================
-- SQLite V1 基线
-- 全环境统一 SQLite 后的唯一迁移：由 14 个 JPA 实体整理而来，
-- 不含 PostgreSQL 专属扩展/类型、pgvector 与已下线的 document/vector 表。
-- SQLite 自增主键统一使用 INTEGER PRIMARY KEY（BIGINT PRIMARY KEY 不会自增）。
-- 旧桌面端 PostgreSQL 数据按约定直接新建空库，不做数据迁移。
-- ============================================================

CREATE TABLE "user" (
    id            INTEGER PRIMARY KEY,
    username      VARCHAR(50)  NOT NULL UNIQUE,
    password_hash VARCHAR(255) NOT NULL,
    email         VARCHAR(100),
    create_time   TIMESTAMP DEFAULT CURRENT_TIMESTAMP,
    update_time   TIMESTAMP DEFAULT CURRENT_TIMESTAMP
);
CREATE UNIQUE INDEX uk_user_email_lower ON "user" (lower(email));

CREATE TABLE user_api_key (
    id            INTEGER PRIMARY KEY,
    user_id       BIGINT NOT NULL,
    provider      VARCHAR(20) NOT NULL,
    encrypted_key TEXT NOT NULL,
    key_alias     VARCHAR(50),
    base_url      VARCHAR(500),
    create_time   TIMESTAMP DEFAULT CURRENT_TIMESTAMP,
    update_time   TIMESTAMP DEFAULT CURRENT_TIMESTAMP
);
CREATE INDEX idx_user_provider ON user_api_key (user_id, provider);

CREATE TABLE project (
    id                 INTEGER PRIMARY KEY,
    user_id            BIGINT NOT NULL,
    name               VARCHAR(100) NOT NULL,
    description        TEXT,
    is_default         BOOLEAN NOT NULL DEFAULT FALSE,
    instruction        TEXT,
    workspace_path     TEXT,
    default_permission VARCHAR(20),
    create_time        TIMESTAMP DEFAULT CURRENT_TIMESTAMP,
    update_time        TIMESTAMP DEFAULT CURRENT_TIMESTAMP,
    CONSTRAINT fk_project_user FOREIGN KEY (user_id) REFERENCES "user" (id) ON DELETE CASCADE
);
CREATE INDEX idx_project_user ON project (user_id);
CREATE UNIQUE INDEX uq_project_user_default ON project (user_id) WHERE is_default = 1;

CREATE TABLE chat_session (
    id                       INTEGER PRIMARY KEY,
    user_id                  BIGINT NOT NULL,
    project_id               BIGINT NOT NULL,
    title                    VARCHAR(100),
    context_summary          TEXT,
    summary_until_id         BIGINT,
    model                    VARCHAR(60),
    provider                 VARCHAR(32),
    execution_profile        VARCHAR(20),
    reasoning_effort         VARCHAR(20),
    permission               VARCHAR(20),
    task_state_cleared_run_id BIGINT,
    create_time              TIMESTAMP DEFAULT CURRENT_TIMESTAMP,
    update_time              TIMESTAMP DEFAULT CURRENT_TIMESTAMP,
    CONSTRAINT fk_session_project FOREIGN KEY (project_id) REFERENCES project (id) ON DELETE CASCADE
);
CREATE INDEX idx_chat_session_user ON chat_session (user_id);
CREATE INDEX idx_chat_session_user_project ON chat_session (user_id, project_id);

CREATE TABLE chat_message (
    id          INTEGER PRIMARY KEY,
    user_id     BIGINT NOT NULL,
    session_id  BIGINT NOT NULL,
    role        VARCHAR(20) NOT NULL,
    content     TEXT NOT NULL,
    tool_name   VARCHAR(50),
    trace       TEXT,
    cancelled   BOOLEAN NOT NULL,
    create_time TIMESTAMP DEFAULT CURRENT_TIMESTAMP
);
CREATE INDEX idx_chat_message_session ON chat_message (session_id);

CREATE TABLE chat_attachment (
    id           INTEGER PRIMARY KEY,
    user_id      BIGINT NOT NULL,
    message_id   BIGINT,
    file_name    VARCHAR(255) NOT NULL,
    file_type    VARCHAR(50) NOT NULL,
    file_size    BIGINT NOT NULL,
    storage_path VARCHAR(500) NOT NULL,
    content_text TEXT,
    description  VARCHAR(500),
    create_time  TIMESTAMP DEFAULT CURRENT_TIMESTAMP
);
CREATE INDEX idx_chat_att_msg ON chat_attachment (message_id);
CREATE INDEX idx_chat_att_user ON chat_attachment (user_id);

CREATE TABLE agent_rule (
    id          INTEGER PRIMARY KEY,
    name        VARCHAR(80) NOT NULL,
    description VARCHAR(200),
    content     TEXT NOT NULL,
    scope       VARCHAR(20) NOT NULL,
    user_id     BIGINT,
    project_id  BIGINT,
    session_id  BIGINT,
    enabled     BOOLEAN NOT NULL DEFAULT TRUE,
    builtin     BOOLEAN NOT NULL DEFAULT FALSE,
    migrated    BOOLEAN DEFAULT FALSE NOT NULL,
    created_at  TIMESTAMP,
    updated_at  TIMESTAMP
);
CREATE INDEX idx_ar_scope ON agent_rule (scope);
CREATE INDEX idx_ar_project ON agent_rule (project_id);
CREATE INDEX idx_ar_user ON agent_rule (user_id);
CREATE INDEX idx_ar_session ON agent_rule (session_id);
CREATE INDEX idx_ar_user_scope ON agent_rule (user_id, scope);
CREATE INDEX idx_ar_project_scope ON agent_rule (project_id, scope);
CREATE INDEX idx_ar_session_scope ON agent_rule (session_id, scope);
CREATE INDEX idx_ar_scope_builtin ON agent_rule (scope, builtin);

CREATE TABLE user_setting (
    id                       INTEGER PRIMARY KEY,
    user_id                  BIGINT NOT NULL,
    default_model            VARCHAR(64),
    default_provider         VARCHAR(32),
    default_reasoning_effort VARCHAR(20),
    default_permission       VARCHAR(16),
    web_search_enabled       BOOLEAN NOT NULL,
    command_allow            TEXT,
    command_deny             TEXT,
    created_at               TIMESTAMP,
    updated_at               TIMESTAMP,
    CONSTRAINT uk_us_user UNIQUE (user_id)
);

CREATE TABLE pending_file_change (
    id                        INTEGER PRIMARY KEY,
    project_id                BIGINT NOT NULL,
    session_id                BIGINT,
    turn_id                   VARCHAR(64),
    user_id                   BIGINT NOT NULL,
    file_path                 VARCHAR(500) NOT NULL,
    "action"                  VARCHAR(20) NOT NULL,
    source                    VARCHAR(60) NOT NULL,
    old_content               TEXT,
    new_content               TEXT,
    diff_text                 TEXT,
    old_hash                  VARCHAR(64),
    new_hash                  VARCHAR(64),
    inverse_patch             TEXT,
    old_blob_hash             VARCHAR(64),
    revert_unsupported_reason VARCHAR(255),
    additions                 INTEGER,
    deletions                 INTEGER,
    status                    VARCHAR(20) NOT NULL DEFAULT 'PENDING',
    create_time               TIMESTAMP DEFAULT CURRENT_TIMESTAMP
);
CREATE INDEX idx_pfc_project ON pending_file_change (project_id);
CREATE INDEX idx_pfc_session ON pending_file_change (session_id);
CREATE INDEX idx_pfc_turn ON pending_file_change (session_id, turn_id);
CREATE INDEX idx_pfc_status ON pending_file_change (status);

CREATE TABLE agent_run (
    id                INTEGER PRIMARY KEY,
    user_id           BIGINT NOT NULL,
    session_id        BIGINT,
    project_id        BIGINT,
    client_request_id VARCHAR(128),
    parent_run_id     BIGINT,
    delegation_id     VARCHAR(80),
    state             VARCHAR(20) NOT NULL,
    request_json      TEXT,
    result_json       TEXT,
    plan_json         TEXT,
    checkpoint_json   TEXT,
    error_code        VARCHAR(40),
    error_message     TEXT,
    stop_reason       VARCHAR(32),
    prompt_tokens     BIGINT NOT NULL DEFAULT 0,
    completion_tokens BIGINT NOT NULL DEFAULT 0,
    total_tokens      BIGINT NOT NULL DEFAULT 0,
    cache_read_tokens BIGINT DEFAULT 0 NOT NULL,
    start_time        TIMESTAMP,
    end_time          TIMESTAMP,
    create_time       TIMESTAMP DEFAULT CURRENT_TIMESTAMP,
    update_time       TIMESTAMP DEFAULT CURRENT_TIMESTAMP
);
CREATE UNIQUE INDEX uk_agent_run_client_request
    ON agent_run (user_id, client_request_id) WHERE client_request_id IS NOT NULL;
CREATE UNIQUE INDEX uk_agent_run_subtask ON agent_run (parent_run_id, delegation_id);
CREATE INDEX idx_agent_run_parent ON agent_run (parent_run_id);
CREATE INDEX idx_agent_run_user_state ON agent_run (user_id, state);
CREATE INDEX idx_agent_run_session ON agent_run (session_id);
CREATE INDEX idx_agent_run_session_user ON agent_run (session_id, user_id);
CREATE INDEX idx_agent_run_create ON agent_run (create_time);

CREATE TABLE agent_run_event (
    id          INTEGER PRIMARY KEY,
    run_id      BIGINT NOT NULL,
    seq         INTEGER NOT NULL,
    event_type  VARCHAR(40) NOT NULL,
    payload     TEXT,
    create_time TIMESTAMP DEFAULT CURRENT_TIMESTAMP,
    CONSTRAINT uk_run_event_seq UNIQUE (run_id, seq),
    CONSTRAINT fk_run_event_run FOREIGN KEY (run_id) REFERENCES agent_run (id) ON DELETE CASCADE
);
CREATE INDEX idx_agent_run_event_run_seq ON agent_run_event (run_id, seq);

CREATE TABLE tool_approval (
    id              INTEGER PRIMARY KEY,
    approval_id     VARCHAR(32) NOT NULL UNIQUE,
    user_id         BIGINT NOT NULL,
    session_id      BIGINT,
    tool_name       VARCHAR(100) NOT NULL,
    arguments       TEXT,
    risk            VARCHAR(20) NOT NULL,
    state           VARCHAR(20) NOT NULL,
    expires_at      BIGINT NOT NULL,
    remember_session BOOLEAN NOT NULL DEFAULT FALSE,
    decision_time   TIMESTAMP,
    decision_source VARCHAR(20),
    client_id       VARCHAR(32),
    create_time     TIMESTAMP DEFAULT CURRENT_TIMESTAMP,
    update_time     TIMESTAMP DEFAULT CURRENT_TIMESTAMP
);
CREATE INDEX idx_tool_approval_state ON tool_approval (state);
CREATE INDEX idx_tool_approval_session_decision ON tool_approval (session_id, state, remember_session);
CREATE INDEX idx_tool_approval_session_history ON tool_approval (session_id, user_id, state, create_time);

CREATE TABLE mcp_server (
    id             INTEGER PRIMARY KEY,
    user_id        BIGINT NOT NULL,
    name           VARCHAR(64) NOT NULL,
    command        VARCHAR(512) NOT NULL,
    args_json      TEXT NOT NULL DEFAULT '[]',
    env_encrypted  TEXT,
    plugin_id      VARCHAR(128),
    plugin_version VARCHAR(32),
    enabled        BOOLEAN NOT NULL DEFAULT TRUE,
    create_time    TIMESTAMP DEFAULT CURRENT_TIMESTAMP,
    update_time    TIMESTAMP DEFAULT CURRENT_TIMESTAMP,
    CONSTRAINT uk_mcp_server_user_name UNIQUE (user_id, name)
);
CREATE INDEX idx_mcp_server_user ON mcp_server (user_id);

CREATE TABLE api_client (
    id           INTEGER PRIMARY KEY,
    client_id    VARCHAR(32) NOT NULL UNIQUE,
    user_id      BIGINT NOT NULL,
    name         VARCHAR(64) NOT NULL,
    secret_hash  VARCHAR(64) NOT NULL,
    scopes       VARCHAR(255) NOT NULL,
    created_at   TIMESTAMP NOT NULL,
    revoked_at   TIMESTAMP,
    last_used_at TIMESTAMP
);
CREATE INDEX idx_api_client_user ON api_client (user_id);
