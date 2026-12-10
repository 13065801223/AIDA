-- ============================================================================
-- V5：M3 知识库与记忆（SQLite 等价版）
--
-- 五张表与 mysql/V5__m3_knowledge.sql 等价：
--   file_object / kb_document / kb_chunk / kb_citation / agent_memory
-- ============================================================================

CREATE TABLE file_object
(
    id          TEXT NOT NULL,
    user_id     TEXT NOT NULL,
    object_key  TEXT NOT NULL,
    name        TEXT NOT NULL,
    size_bytes  INTEGER NOT NULL DEFAULT 0,
    mime        TEXT NULL,
    sha256      TEXT NULL,
    storage     TEXT NOT NULL DEFAULT 'MINIO',
    upload_id   TEXT NULL,
    part_size   INTEGER NOT NULL DEFAULT 0,
    total_parts INTEGER NOT NULL DEFAULT 0,
    status      TEXT NOT NULL DEFAULT 'UPLOADING',
    del_status  INTEGER NOT NULL DEFAULT 0,
    del_by      TEXT NULL,
    created_at  TEXT NOT NULL,
    updated_at  TEXT NOT NULL,
    PRIMARY KEY (id)
);

CREATE UNIQUE INDEX uq_file_object_key ON file_object (object_key);
CREATE INDEX idx_file_object_user ON file_object (user_id, created_at);

CREATE TABLE kb_document
(
    id           TEXT NOT NULL,
    user_id      TEXT NOT NULL,
    file_id      TEXT NULL,
    name         TEXT NOT NULL,
    mime         TEXT NULL,
    size_bytes   INTEGER NOT NULL DEFAULT 0,
    source       TEXT NOT NULL DEFAULT 'UPLOAD',
    status       TEXT NOT NULL DEFAULT 'PENDING',
    error        TEXT NULL,
    chunk_count  INTEGER NOT NULL DEFAULT 0,
    token_count  INTEGER NOT NULL DEFAULT 0,
    collection   TEXT NULL,
    vector_model TEXT NULL,
    dim          INTEGER NOT NULL DEFAULT 0,
    tags         TEXT NULL,
    started_at   TEXT NULL,
    finished_at  TEXT NULL,
    del_status   INTEGER NOT NULL DEFAULT 0,
    del_by       TEXT NULL,
    created_at   TEXT NOT NULL,
    updated_at   TEXT NOT NULL,
    PRIMARY KEY (id)
);

CREATE INDEX idx_kb_document_user ON kb_document (user_id, status, created_at);
CREATE INDEX idx_kb_document_file ON kb_document (file_id);

CREATE TABLE kb_chunk
(
    id         TEXT NOT NULL,
    doc_id     TEXT NOT NULL,
    user_id    TEXT NOT NULL,
    seq        INTEGER NOT NULL,
    content    TEXT NOT NULL,
    tokens     INTEGER NOT NULL DEFAULT 0,
    heading    TEXT NULL,
    vector_id  TEXT NULL,
    del_status INTEGER NOT NULL DEFAULT 0,
    del_by     TEXT NULL,
    created_at TEXT NOT NULL,
    updated_at TEXT NOT NULL,
    PRIMARY KEY (id)
);

CREATE INDEX idx_kb_chunk_doc ON kb_chunk (doc_id, seq);
CREATE INDEX idx_kb_chunk_user ON kb_chunk (user_id);

CREATE TABLE kb_citation
(
    id         TEXT NOT NULL,
    run_id     TEXT NOT NULL,
    session_id TEXT NOT NULL,
    user_id    TEXT NOT NULL,
    doc_id     TEXT NOT NULL,
    doc_name   TEXT NOT NULL,
    chunk_id   TEXT NOT NULL,
    seq        INTEGER NOT NULL DEFAULT 0,
    score      REAL NOT NULL DEFAULT 0,
    quote      TEXT NULL,
    del_status INTEGER NOT NULL DEFAULT 0,
    del_by     TEXT NULL,
    created_at TEXT NOT NULL,
    updated_at TEXT NOT NULL,
    PRIMARY KEY (id)
);

CREATE INDEX idx_kb_citation_run ON kb_citation (run_id, score);
CREATE INDEX idx_kb_citation_session ON kb_citation (session_id, created_at);

CREATE TABLE agent_memory
(
    id                TEXT NOT NULL,
    user_id           TEXT NOT NULL,
    kind              TEXT NOT NULL DEFAULT 'FACT',
    content           TEXT NOT NULL,
    source_session_id TEXT NULL,
    source_run_id     TEXT NULL,
    vector_id         TEXT NULL,
    hits              INTEGER NOT NULL DEFAULT 0,
    last_hit_at       TEXT NULL,
    del_status        INTEGER NOT NULL DEFAULT 0,
    del_by            TEXT NULL,
    created_at        TEXT NOT NULL,
    updated_at        TEXT NOT NULL,
    PRIMARY KEY (id)
);

CREATE INDEX idx_agent_memory_user ON agent_memory (user_id, created_at);
