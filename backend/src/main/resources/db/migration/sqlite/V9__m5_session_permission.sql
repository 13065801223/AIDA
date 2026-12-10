-- ============================================================================
-- V9：会话级权限档位（SQLite 等价版）
--   Web 会话与 IM 通道共用同一套三档判定（STRICT / TRUSTED / READONLY）。
-- ============================================================================

ALTER TABLE chat_session ADD COLUMN permission_mode TEXT NOT NULL DEFAULT 'STRICT';
