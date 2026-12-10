-- ============================================================================
-- V8：渠道级权限策略（SQLite 等价版）
--   STRICT / TRUSTED / READONLY 三档，DENY 级工具不受影响。
-- ============================================================================

ALTER TABLE channel_account ADD COLUMN permission_mode TEXT NOT NULL DEFAULT 'STRICT';
