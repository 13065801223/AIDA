-- ============================================================================
-- V6：M3.5 聊天附件（SQLite 等价版）
--   1. file_object.purpose
--   2. chat_attachment
-- ============================================================================

ALTER TABLE file_object ADD COLUMN purpose TEXT NOT NULL DEFAULT 'KB';
CREATE INDEX idx_file_object_purpose ON file_object (purpose, user_id, created_at);

CREATE TABLE chat_attachment
(
    id         TEXT NOT NULL,
    message_id TEXT NULL,
    file_id    TEXT NOT NULL,
    kind       TEXT NOT NULL,
    name       TEXT NOT NULL,
    mime       TEXT NULL,
    size_bytes INTEGER NOT NULL DEFAULT 0,
    width      INTEGER NULL,
    height     INTEGER NULL,
    page_count INTEGER NULL,
    caption    TEXT NULL,
    sort_no    INTEGER NOT NULL DEFAULT 0,
    status     TEXT NOT NULL DEFAULT 'DRAFT',
    del_status INTEGER NOT NULL DEFAULT 0,
    del_by     TEXT NULL,
    created_at TEXT NOT NULL,
    updated_at TEXT NOT NULL,
    PRIMARY KEY (id)
);

CREATE INDEX idx_chat_attachment_message ON chat_attachment (message_id, sort_no);
CREATE INDEX idx_chat_attachment_status ON chat_attachment (status, created_at);
CREATE INDEX idx_chat_attachment_file ON chat_attachment (file_id);
