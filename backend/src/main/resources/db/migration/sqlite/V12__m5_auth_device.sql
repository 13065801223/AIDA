-- ============================================================================
-- V12（SQLite 等价）：本机免登录凭据
-- 方言差异：TINYINT(1)->INTEGER、去 COMMENT、索引独立建。
-- ============================================================================

CREATE TABLE auth_device
(
    id           VARCHAR(26)  NOT NULL,
    user_id      VARCHAR(26)  NOT NULL,
    token_hash   VARCHAR(128) NOT NULL,
    fingerprint  VARCHAR(64)  NOT NULL DEFAULT '',
    expires_at   DATETIME     NOT NULL,
    last_used_at DATETIME     NULL,
    revoked      INTEGER      NOT NULL DEFAULT 0,
    ua           VARCHAR(255) NOT NULL DEFAULT '',
    created_at   DATETIME     NOT NULL,
    updated_at   DATETIME     NOT NULL,
    del_status   INTEGER      NOT NULL DEFAULT 0,
    del_by       VARCHAR(26)  NOT NULL DEFAULT '',
    PRIMARY KEY (id)
);

CREATE UNIQUE INDEX uk_auth_device_hash ON auth_device (token_hash);
CREATE INDEX idx_auth_device_user ON auth_device (user_id, expires_at);
