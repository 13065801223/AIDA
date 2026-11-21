-- ============================================================================
-- V6：M3.5 聊天附件（图片 / PDF / DOCX / XLSX 插入对话）
--
-- 只增不改：V1–V5 一个字符都不动，这里只做两件事。
--
--   1. file_object 增加 purpose：同一套预签名分片上传要服务两种用途——
--      KB（进解析流水线）与 CHAT（只挂在消息上，不进向量库）。
--      没有这一列，"complete" 就必须相信客户端第二次请求里说的用途，
--      等于让前端决定"这份文件要不要被解析"。列进库，判定就只有一个来源。
--   2. chat_attachment：消息与文件的绑定关系 + 展示所需元数据。
--      正文/像素都不进库，字节仍在 file_object 指向的对象里（SPEC §12.1）。
--
-- 双方言红线照旧：ULID 字符串主键、布尔 TINYINT(1)、无 UPSERT、只软删。
-- ============================================================================

ALTER TABLE `file_object`
    ADD COLUMN `purpose` VARCHAR(16) NOT NULL DEFAULT 'KB' COMMENT 'KB / CHAT';

CREATE INDEX `idx_file_object_purpose` ON `file_object` (`purpose`, `user_id`, `created_at`);

-- ---------------------------------------------------------------------------
-- 聊天附件
--    status：DRAFT（上传完成、还没发出去）→ BOUND（已挂在某条消息上）。
--            DRAFT 行 message_id 为空；绑定时按 (file_id) 找到它再补齐，
--            所以同一份文件不会被两条消息共用（发送时独占）。
--    kind：image / pdf / docx / xlsx。存下来是为了"历史消息降级成占位符"
--          与前端分组展示都不必再猜扩展名。
--    width/height/page_count：上传端能算就填，算不出留空——
--          "不知道"比"编一个 0"更诚实。
--    sort_no：同一条消息内的展示顺序，0 开始。
-- ---------------------------------------------------------------------------
CREATE TABLE `chat_attachment`
(
    `id`          VARCHAR(26)  NOT NULL COMMENT 'ULID',
    `message_id`  VARCHAR(26)  NULL COMMENT 'DRAFT 时为空，发送时绑定',
    `file_id`     VARCHAR(26)  NOT NULL,
    `kind`        VARCHAR(16)  NOT NULL COMMENT 'image / pdf / docx / xlsx',
    `name`        VARCHAR(255) NOT NULL COMMENT '原始文件名（占位符与缩略图都用它）',
    `mime`        VARCHAR(120) NULL,
    `size_bytes`  BIGINT       NOT NULL DEFAULT 0,
    `width`       INT          NULL,
    `height`      INT          NULL,
    `page_count`  INT          NULL,
    `caption`     VARCHAR(500) NULL COMMENT '用户给附件写的说明，拼进占位符',
    `sort_no`     INT          NOT NULL DEFAULT 0,
    `status`      VARCHAR(16)  NOT NULL DEFAULT 'DRAFT' COMMENT 'DRAFT / BOUND',
    `del_status`  TINYINT(1)   NOT NULL DEFAULT 0,
    `del_by`      VARCHAR(26)  NULL,
    `created_at`  DATETIME(3)  NOT NULL,
    `updated_at`  DATETIME(3)  NOT NULL,
    PRIMARY KEY (`id`)
);

CREATE INDEX `idx_chat_attachment_message` ON `chat_attachment` (`message_id`, `sort_no`);
CREATE INDEX `idx_chat_attachment_status` ON `chat_attachment` (`status`, `created_at`);
CREATE INDEX `idx_chat_attachment_file` ON `chat_attachment` (`file_id`);
