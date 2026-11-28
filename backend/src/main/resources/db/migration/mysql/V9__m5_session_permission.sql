-- ============================================================================
-- V9：会话级权限档位（M5-P1 收尾）
--
-- 背景：V8 只给 channel_account 加了 permission_mode，Web 会话仍写死"每次弹窗"。
-- 于是"免审批"这件事在两条链路上配置方式不同：远程能配，本机不能配。
-- 这一列把 Web 会话也纳入同一套三档判定（Java 仍是唯一判定入口）。
--
--   STRICT    每次 CONFIRM 都弹窗（默认，行为与 M1~M4 完全一致）
--   TRUSTED   自动批准 CONFIRM 并写审计（信任的会话，省掉反复点确认）
--   READONLY  拒绝一切 CONFIRM，不弹窗，直接把原因回给模型（只读使用）
--
-- DENY 级工具不受此列影响：它们根本不进审批，直接硬拒。
-- 迁移只增不改：V1 的 chat_session 定义保持原样。
-- ============================================================================

ALTER TABLE `chat_session`
    ADD COLUMN `permission_mode` VARCHAR(16) NOT NULL DEFAULT 'STRICT'
        COMMENT 'STRICT / TRUSTED / READONLY';

-- 会话列表按用户 + 最近活跃排序；档位只用于单行回读，不单独建索引
