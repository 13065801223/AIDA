-- ============================================================================
-- V4：M2 运行时（SQLite 等价版）
--
-- 四张表与 mysql/V4__m2_tasks.sql 等价：agent_todo / bg_task / task_message /
-- scheduled_task。列宽在 SQLite 里没有意义，统一 TEXT；布尔 INTEGER。
-- ============================================================================

CREATE TABLE agent_todo
(
    id         TEXT NOT NULL,
    session_id TEXT NOT NULL,
    run_id     TEXT NULL,
    item_id    TEXT NOT NULL,
    title      TEXT NOT NULL,
    status     TEXT NOT NULL,
    note       TEXT NULL,
    seq        INTEGER NOT NULL DEFAULT 0,
    del_status INTEGER NOT NULL DEFAULT 0,
    del_by     TEXT NULL,
    created_at TEXT NOT NULL,
    updated_at TEXT NOT NULL,
    PRIMARY KEY (id)
);

CREATE INDEX idx_agent_todo_session ON agent_todo (session_id, seq);

CREATE TABLE bg_task
(
    id           TEXT NOT NULL,
    run_id       TEXT NULL,
    session_id   TEXT NULL,
    user_id      TEXT NULL,
    command      TEXT NOT NULL,
    status       TEXT NOT NULL,
    exit_code    INTEGER NULL,
    preview      TEXT NULL,
    log_path     TEXT NULL,
    started_at   TEXT NOT NULL,
    ended_at     TEXT NULL,
    heartbeat_at TEXT NULL,
    del_status   INTEGER NOT NULL DEFAULT 0,
    del_by       TEXT NULL,
    created_at   TEXT NOT NULL,
    updated_at   TEXT NOT NULL,
    PRIMARY KEY (id)
);

CREATE INDEX idx_bg_task_run ON bg_task (run_id, started_at);
CREATE INDEX idx_bg_task_status ON bg_task (status, heartbeat_at);

CREATE TABLE task_message
(
    id              TEXT NOT NULL,
    topic           TEXT NOT NULL,
    dedup_key       TEXT NULL,
    payload         TEXT NOT NULL,
    status          TEXT NOT NULL DEFAULT 'PENDING',
    attempts        INTEGER NOT NULL DEFAULT 0,
    next_attempt_at TEXT NOT NULL,
    last_error      TEXT NULL,
    del_status      INTEGER NOT NULL DEFAULT 0,
    del_by          TEXT NULL,
    created_at      TEXT NOT NULL,
    updated_at      TEXT NOT NULL,
    PRIMARY KEY (id)
);

CREATE INDEX idx_task_message_due ON task_message (topic, status, next_attempt_at);
CREATE INDEX idx_task_message_dedup ON task_message (topic, dedup_key);

CREATE TABLE scheduled_task
(
    id           TEXT NOT NULL,
    user_id      TEXT NOT NULL,
    session_id   TEXT NULL,
    name         TEXT NOT NULL,
    cron         TEXT NOT NULL,
    prompt       TEXT NOT NULL,
    entry        TEXT NOT NULL DEFAULT 'SCHEDULE',
    enabled      INTEGER NOT NULL DEFAULT 1,
    next_run_at  TEXT NULL,
    last_run_at  TEXT NULL,
    last_run_id  TEXT NULL,
    last_status  TEXT NULL,
    del_status   INTEGER NOT NULL DEFAULT 0,
    del_by       TEXT NULL,
    created_at   TEXT NOT NULL,
    updated_at   TEXT NOT NULL,
    PRIMARY KEY (id)
);

CREATE INDEX idx_scheduled_task_due ON scheduled_task (enabled, next_run_at);
