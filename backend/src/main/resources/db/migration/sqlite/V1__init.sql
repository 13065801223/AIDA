-- ============================================================================
-- AIDA M0 初始表结构（SQLite，desktop profile）
--
-- 与 mysql/V1__init.sql 等价，只做方言映射（SPEC §6.1）：
--   VARCHAR / TEXT / MEDIUMTEXT / LONGTEXT  -> TEXT
--   TINYINT(1) / INT / BIGINT               -> INTEGER
--   DECIMAL(p,s) / DOUBLE                   -> NUMERIC / REAL
--   DATETIME(3)                             -> TEXT（ISO 格式，UTC，毫秒）
--   UNIQUE KEY / KEY                        -> CREATE [UNIQUE] INDEX
--   COMMENT / ENGINE / CHARSET / COLLATE    -> 去掉（SQLite 不支持列注释）
--
-- 表数量：11（sys_user / sys_refresh_token / chat_session / chat_message /
--        agent_run / run_event / tool_call / approval_request / perm_rule /
--        model_provider / audit_log）
--
-- 时间统一存 TEXT：`yyyy-MM-dd HH:mm:ss.SSS`（UTC）。读写由
-- AidaLocalDateTimeTypeHandler 统一，业务代码不感知方言。
-- ============================================================================

-- ---------------------------------------------------------------------------
-- 1. 账号
-- ---------------------------------------------------------------------------
CREATE TABLE sys_user
(
    id            TEXT NOT NULL,
    username      TEXT NOT NULL,
    password_hash TEXT NOT NULL,
    display_name  TEXT NOT NULL DEFAULT '',
    role          TEXT NOT NULL DEFAULT 'USER',
    status        TEXT NOT NULL DEFAULT 'ACTIVE',
    last_login_at TEXT NULL,
    created_at    TEXT NOT NULL,
    updated_at    TEXT NOT NULL,
    PRIMARY KEY (id)
);

CREATE UNIQUE INDEX uk_sys_user_username ON sys_user (username);

-- ---------------------------------------------------------------------------
-- 2. 刷新令牌
-- ---------------------------------------------------------------------------
CREATE TABLE sys_refresh_token
(
    id         TEXT NOT NULL,
    user_id    TEXT NOT NULL,
    token_hash TEXT NOT NULL,
    expires_at TEXT NOT NULL,
    revoked    INTEGER NOT NULL DEFAULT 0,
    ua         TEXT NOT NULL DEFAULT '',
    ip         TEXT NOT NULL DEFAULT '',
    created_at TEXT NOT NULL,
    PRIMARY KEY (id)
);

CREATE UNIQUE INDEX uk_sys_refresh_token_hash ON sys_refresh_token (token_hash);
CREATE INDEX idx_sys_refresh_token_user ON sys_refresh_token (user_id, expires_at);

-- ---------------------------------------------------------------------------
-- 3. 会话
-- ---------------------------------------------------------------------------
CREATE TABLE chat_session
(
    id              TEXT NOT NULL,
    user_id         TEXT NOT NULL,
    title           TEXT DEFAULT '',
    entry           TEXT NOT NULL DEFAULT 'WEB',
    status          TEXT NOT NULL DEFAULT 'ACTIVE',
    last_message_at TEXT NULL,
    archived        INTEGER NOT NULL DEFAULT 0,
    created_at      TEXT NOT NULL,
    updated_at      TEXT NOT NULL,
    PRIMARY KEY (id)
);

CREATE INDEX idx_chat_session_user ON chat_session (user_id, archived, last_message_at);

-- ---------------------------------------------------------------------------
-- 4. 消息
-- ---------------------------------------------------------------------------
CREATE TABLE chat_message
(
    id           TEXT NOT NULL,
    session_id   TEXT NOT NULL,
    run_id       TEXT NULL,
    seq          INTEGER NOT NULL DEFAULT 0,
    role         TEXT NOT NULL,
    content      TEXT NOT NULL,
    content_type TEXT NOT NULL DEFAULT 'text',
    token_in     INTEGER NOT NULL DEFAULT 0,
    token_out    INTEGER NOT NULL DEFAULT 0,
    created_at   TEXT NOT NULL,
    PRIMARY KEY (id)
);

CREATE INDEX idx_chat_message_session ON chat_message (session_id, seq);

-- ---------------------------------------------------------------------------
-- 5. Run
-- ---------------------------------------------------------------------------
CREATE TABLE agent_run
(
    id                TEXT NOT NULL,
    session_id        TEXT NULL,
    user_id           TEXT NULL,
    entry             TEXT NOT NULL DEFAULT 'WEB',
    status            TEXT NOT NULL DEFAULT 'RUNNING',
    model             TEXT DEFAULT '',
    steps             INTEGER NOT NULL DEFAULT 0,
    prompt_tokens     INTEGER NOT NULL DEFAULT 0,
    completion_tokens INTEGER NOT NULL DEFAULT 0,
    cost              NUMERIC NOT NULL DEFAULT 0,
    error_code        TEXT DEFAULT NULL,
    error_msg         TEXT DEFAULT NULL,
    started_at        TEXT NULL,
    ended_at          TEXT NULL,
    trace_id          TEXT DEFAULT NULL,
    created_at        TEXT NOT NULL,
    PRIMARY KEY (id)
);

CREATE INDEX idx_agent_run_session ON agent_run (session_id, started_at);
CREATE INDEX idx_agent_run_status ON agent_run (status, started_at);

-- ---------------------------------------------------------------------------
-- 6. Run 事件
-- ---------------------------------------------------------------------------
CREATE TABLE run_event
(
    id         TEXT NOT NULL,
    run_id     TEXT NOT NULL,
    seq        INTEGER NOT NULL,
    type       TEXT NOT NULL,
    payload    TEXT NOT NULL,
    created_at TEXT NOT NULL,
    PRIMARY KEY (id)
);

CREATE UNIQUE INDEX uk_run_event_run_seq ON run_event (run_id, seq);

-- ---------------------------------------------------------------------------
-- 7. 工具调用
-- ---------------------------------------------------------------------------
CREATE TABLE tool_call
(
    id           TEXT NOT NULL,
    run_id       TEXT NOT NULL,
    tool_call_id TEXT NOT NULL,
    tool_name    TEXT NOT NULL,
    input        TEXT NULL,
    output       TEXT NULL,
    level        TEXT NOT NULL DEFAULT 'CONFIRM',
    decision     TEXT DEFAULT NULL,
    decision_by  TEXT DEFAULT NULL,
    status       TEXT NOT NULL DEFAULT 'PENDING',
    duration_ms  INTEGER NOT NULL DEFAULT 0,
    error        TEXT DEFAULT NULL,
    created_at   TEXT NOT NULL,
    PRIMARY KEY (id)
);

CREATE UNIQUE INDEX uk_tool_call_call_id ON tool_call (tool_call_id);
CREATE INDEX idx_tool_call_run ON tool_call (run_id);

-- ---------------------------------------------------------------------------
-- 8. 审批单
-- ---------------------------------------------------------------------------
CREATE TABLE approval_request
(
    id           TEXT NOT NULL,
    run_id       TEXT NOT NULL,
    tool_call_id TEXT NOT NULL,
    level        TEXT NOT NULL DEFAULT 'CONFIRM',
    reason       TEXT NOT NULL DEFAULT '',
    input_digest TEXT NOT NULL,
    status       TEXT NOT NULL DEFAULT 'PENDING',
    expires_at   TEXT NOT NULL,
    decided_by   TEXT DEFAULT NULL,
    decided_at   TEXT DEFAULT NULL,
    comment      TEXT DEFAULT NULL,
    created_at   TEXT NOT NULL,
    PRIMARY KEY (id)
);

CREATE INDEX idx_approval_run ON approval_request (run_id, status);
CREATE INDEX idx_approval_status ON approval_request (status, expires_at);

-- ---------------------------------------------------------------------------
-- 9. 权限规则
-- ---------------------------------------------------------------------------
CREATE TABLE perm_rule
(
    id          TEXT NOT NULL,
    subject     TEXT NOT NULL DEFAULT '*',
    tool_name   TEXT NOT NULL,
    pattern     TEXT NOT NULL DEFAULT '',
    level       TEXT NOT NULL DEFAULT 'CONFIRM',
    entry_scope TEXT NOT NULL DEFAULT 'ALL',
    priority    INTEGER NOT NULL DEFAULT 100,
    enabled     INTEGER NOT NULL DEFAULT 1,
    source      TEXT NOT NULL DEFAULT 'BUILTIN',
    created_at  TEXT NOT NULL,
    updated_at  TEXT NOT NULL,
    PRIMARY KEY (id)
);

CREATE INDEX idx_perm_rule_lookup ON perm_rule (enabled, tool_name, priority);

-- ---------------------------------------------------------------------------
-- 10. 模型供应商
-- ---------------------------------------------------------------------------
CREATE TABLE model_provider
(
    id          TEXT NOT NULL,
    name        TEXT NOT NULL,
    purpose     TEXT NOT NULL DEFAULT 'chat',
    base_url    TEXT NOT NULL,
    api_key_enc TEXT NOT NULL DEFAULT '',
    model       TEXT NOT NULL,
    temperature NUMERIC NOT NULL DEFAULT 0.30,
    max_tokens  INTEGER NOT NULL DEFAULT 0,
    is_default  INTEGER NOT NULL DEFAULT 0,
    is_fallback INTEGER NOT NULL DEFAULT 0,
    enabled     INTEGER NOT NULL DEFAULT 1,
    extra       TEXT NULL,
    created_at  TEXT NOT NULL,
    updated_at  TEXT NOT NULL,
    PRIMARY KEY (id)
);

CREATE INDEX idx_model_provider_purpose ON model_provider (purpose, enabled);

-- ---------------------------------------------------------------------------
-- 11. 审计日志
-- ---------------------------------------------------------------------------
CREATE TABLE audit_log
(
    id         TEXT NOT NULL,
    user_id    TEXT NULL,
    action     TEXT NOT NULL,
    target     TEXT NOT NULL DEFAULT '',
    detail     TEXT NULL,
    ip         TEXT NOT NULL DEFAULT '',
    trace_id   TEXT NOT NULL DEFAULT '',
    created_at TEXT NOT NULL,
    PRIMARY KEY (id)
);

CREATE INDEX idx_audit_log_action ON audit_log (action, created_at);
CREATE INDEX idx_audit_log_user ON audit_log (user_id, created_at);
