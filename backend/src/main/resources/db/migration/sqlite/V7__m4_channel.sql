-- ============================================================================
-- V7：IM 远程入口（SQLite 等价版）
--   channel_account / channel_message / channel_otp
-- ============================================================================

CREATE TABLE channel_account
(
    id           TEXT NOT NULL,
    user_id      TEXT NOT NULL,
    channel      TEXT NOT NULL,
    external_id  TEXT NOT NULL,
    display_name TEXT NOT NULL DEFAULT '',
    pin_hash     TEXT NULL,
    enabled      INTEGER NOT NULL DEFAULT 1,
    created_at   TEXT NOT NULL,
    updated_at   TEXT NOT NULL,
    del_status   INTEGER NOT NULL DEFAULT 0,
    del_by       TEXT NULL,
    PRIMARY KEY (id)
);

CREATE UNIQUE INDEX uk_channel_account_external ON channel_account (channel, external_id);
CREATE INDEX idx_channel_account_user ON channel_account (user_id);

CREATE TABLE channel_message
(
    id              TEXT NOT NULL,
    user_id         TEXT NULL,
    channel         TEXT NOT NULL,
    account_id      TEXT NOT NULL DEFAULT '',
    peer_id         TEXT NOT NULL,
    direction       TEXT NOT NULL,
    external_msg_id TEXT NULL,
    client_msg_id   TEXT NULL,
    session_id      TEXT NULL,
    run_id          TEXT NULL,
    content         TEXT NULL,
    status          TEXT NOT NULL,
    error_code      INTEGER NULL,
    created_at      TEXT NOT NULL,
    updated_at      TEXT NOT NULL,
    del_status      INTEGER NOT NULL DEFAULT 0,
    del_by          TEXT NULL,
    PRIMARY KEY (id)
);

CREATE UNIQUE INDEX uk_channel_message_external ON channel_message (channel, external_msg_id);
CREATE UNIQUE INDEX uk_channel_message_client ON channel_message (channel, client_msg_id);
CREATE INDEX idx_channel_message_status ON channel_message (status, created_at);
CREATE INDEX idx_channel_message_peer ON channel_message (channel, peer_id, created_at);
CREATE INDEX idx_channel_message_run ON channel_message (run_id);

CREATE TABLE channel_otp
(
    id          TEXT NOT NULL,
    user_id     TEXT NOT NULL,
    channel     TEXT NOT NULL,
    peer_id     TEXT NOT NULL,
    approval_id TEXT NOT NULL,
    run_id      TEXT NOT NULL,
    status      TEXT NOT NULL,
    attempts    INTEGER NOT NULL DEFAULT 0,
    expires_at  TEXT NOT NULL,
    created_at  TEXT NOT NULL,
    updated_at  TEXT NOT NULL,
    del_status  INTEGER NOT NULL DEFAULT 0,
    del_by      TEXT NULL,
    PRIMARY KEY (id)
);

CREATE INDEX idx_channel_otp_peer ON channel_otp (channel, peer_id, status);
CREATE INDEX idx_channel_otp_approval ON channel_otp (approval_id);
