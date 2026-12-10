-- ============================================================================
-- V10：MCP 服务库 + 技能库（SQLite 等价版）
--   mcp_server / skill
-- ============================================================================

CREATE TABLE mcp_server
(
    id            TEXT NOT NULL,
    user_id       TEXT NOT NULL,
    server_key    TEXT NOT NULL,
    display_name  TEXT NOT NULL DEFAULT '',
    template_key  TEXT NOT NULL DEFAULT 'custom',
    transport     TEXT NOT NULL DEFAULT 'stdio',
    command       TEXT NOT NULL DEFAULT '',
    args_json     TEXT NULL,
    url           TEXT NOT NULL DEFAULT '',
    env_enc       TEXT NULL,
    headers_enc   TEXT NULL,
    allow_tools   TEXT NOT NULL DEFAULT '',
    tools_json    TEXT NULL,
    enabled       INTEGER NOT NULL DEFAULT 1,
    last_status   TEXT NOT NULL DEFAULT 'UNKNOWN',
    last_error    TEXT NOT NULL DEFAULT '',
    last_probe_at TEXT NULL,
    created_at    TEXT NOT NULL,
    updated_at    TEXT NOT NULL,
    del_status    INTEGER NOT NULL DEFAULT 0,
    del_by        TEXT NULL,
    PRIMARY KEY (id)
);

CREATE INDEX idx_mcp_server_user ON mcp_server (user_id, del_status, enabled);
CREATE INDEX idx_mcp_server_key ON mcp_server (user_id, server_key);

CREATE TABLE skill
(
    id          TEXT NOT NULL,
    user_id     TEXT NOT NULL,
    name        TEXT NOT NULL,
    description TEXT NOT NULL DEFAULT '',
    content     TEXT NULL,
    files_json  TEXT NULL,
    enabled     INTEGER NOT NULL DEFAULT 1,
    version     INTEGER NOT NULL DEFAULT 1,
    source      TEXT NOT NULL DEFAULT 'UPLOAD',
    created_at  TEXT NOT NULL,
    updated_at  TEXT NOT NULL,
    del_status  INTEGER NOT NULL DEFAULT 0,
    del_by      TEXT NULL,
    PRIMARY KEY (id)
);

CREATE INDEX idx_skill_user ON skill (user_id, del_status, enabled);
