-- ============================================================================
-- V5：M3 知识库与记忆（阶段③：认识你的资料）
--
-- 只增不改（Flyway checksum）：不触碰 V1–V4 任何一行。
--
-- 新增五张表，共同遵守双方言红线：
--   主键 = 应用层 ULID 字符串（禁自增）、布尔用 TINYINT(1)、JSON 存 TEXT、
--   只有 LIMIT/OFFSET、标识符全小写下划线、业务行只软删（del_status + del_by）。
--
--   1. file_object   上传文件（对象存储或本地盘）；object_key 由后端生成
--   2. kb_document   文档元数据 + 流水线状态机 PENDING→PARSING→EMBEDDING→READY/FAILED
--   3. kb_chunk      切片文本（向量库只存 id，正文以这里为准，可重建向量）
--   4. kb_citation   一次 run 的检索引用快照（回答里的"出处"）
--   5. agent_memory  长期记忆元数据（向量在 Qdrant，正文在这里）
-- ============================================================================

-- ---------------------------------------------------------------------------
-- 1. 上传文件
--    object_key 由后端生成 {userId}/{yyyyMM}/{ulid}，前端不可指定（SPEC §12.1）。
--    upload_id 是对象存储的分片上传句柄；desktop 走本地盘时为空，靠
--    <data_dir>/upload/{fileId}/part-N 文件是否落盘判断续传点。
-- ---------------------------------------------------------------------------
CREATE TABLE `file_object`
(
    `id`          VARCHAR(26)  NOT NULL COMMENT 'ULID',
    `user_id`     VARCHAR(64)  NOT NULL,
    `object_key`  VARCHAR(300) NOT NULL COMMENT '后端生成，前端不可指定',
    `name`        VARCHAR(255) NOT NULL COMMENT '原始文件名（只用于展示与后缀判断）',
    `size_bytes`  BIGINT       NOT NULL DEFAULT 0,
    `mime`        VARCHAR(120) NULL,
    `sha256`      VARCHAR(64)  NULL COMMENT '客户端声明的摘要，仅记录不校验内容',
    `storage`     VARCHAR(16)  NOT NULL DEFAULT 'MINIO' COMMENT 'MINIO / LOCAL',
    `upload_id`   VARCHAR(200) NULL COMMENT '分片上传句柄（本地模式为空）',
    `part_size`   INT          NOT NULL DEFAULT 0,
    `total_parts` INT          NOT NULL DEFAULT 0,
    `status`      VARCHAR(16)  NOT NULL DEFAULT 'UPLOADING' COMMENT 'UPLOADING / COMPLETE / ABORTED',
    `del_status`  TINYINT(1)   NOT NULL DEFAULT 0,
    `del_by`      VARCHAR(26)  NULL,
    `created_at`  DATETIME(3)  NOT NULL,
    `updated_at`  DATETIME(3)  NOT NULL,
    PRIMARY KEY (`id`),
    UNIQUE KEY `uq_file_object_key` (`object_key`)
);

CREATE INDEX `idx_file_object_user` ON `file_object` (`user_id`, `created_at`);

-- ---------------------------------------------------------------------------
-- 2. 知识库文档
--    status 只有五态；解析/向量化都在 TaskBus 里跑，进程重启后未完成的行
--    会被重新领取（见 TaskBus 的 requeueUnfinished）。
--    collection / vector_model / dim 一起决定向量落哪个集合，换 embedding 模型
--    时旧集合保持可读，新文档写新集合。
-- ---------------------------------------------------------------------------
CREATE TABLE `kb_document`
(
    `id`           VARCHAR(26)  NOT NULL COMMENT 'ULID',
    `user_id`      VARCHAR(64)  NOT NULL,
    `file_id`      VARCHAR(26)  NULL COMMENT '来源文件；纯文本粘贴时为空',
    `name`         VARCHAR(255) NOT NULL,
    `mime`         VARCHAR(120) NULL,
    `size_bytes`   BIGINT       NOT NULL DEFAULT 0,
    `source`       VARCHAR(16)  NOT NULL DEFAULT 'UPLOAD' COMMENT 'UPLOAD / TEXT',
    `status`       VARCHAR(16)  NOT NULL DEFAULT 'PENDING' COMMENT 'PENDING/PARSING/EMBEDDING/READY/FAILED',
    `error`        VARCHAR(1000) NULL,
    `chunk_count`  INT          NOT NULL DEFAULT 0,
    `token_count`  INT          NOT NULL DEFAULT 0,
    `collection`   VARCHAR(120) NULL COMMENT 'aida_kb_{model}_{dim}',
    `vector_model` VARCHAR(120) NULL,
    `dim`          INT          NOT NULL DEFAULT 0,
    `tags`         TEXT         NULL COMMENT 'JSON 数组文本',
    `started_at`   DATETIME(3)  NULL,
    `finished_at`  DATETIME(3)  NULL,
    `del_status`   TINYINT(1)   NOT NULL DEFAULT 0,
    `del_by`       VARCHAR(26)  NULL,
    `created_at`   DATETIME(3)  NOT NULL,
    `updated_at`   DATETIME(3)  NOT NULL,
    PRIMARY KEY (`id`)
);

CREATE INDEX `idx_kb_document_user` ON `kb_document` (`user_id`, `status`, `created_at`);
CREATE INDEX `idx_kb_document_file` ON `kb_document` (`file_id`);

-- ---------------------------------------------------------------------------
-- 3. 切片
--    正文以本表为准：向量库丢了可以按这里重算（SPEC §9.1 把向量标为"可重建"）。
--    vector_id 与 Qdrant point id 一致（同一值），删除/排查两边能对上号。
-- ---------------------------------------------------------------------------
CREATE TABLE `kb_chunk`
(
    `id`         VARCHAR(26)  NOT NULL COMMENT 'ULID（同时作为 Qdrant point id）',
    `doc_id`     VARCHAR(26)  NOT NULL,
    `user_id`    VARCHAR(64)  NOT NULL COMMENT '冗余一份：检索与审计都不需要回表',
    `seq`        INT          NOT NULL COMMENT '文档内序号，从 0 开始',
    `content`    MEDIUMTEXT   NOT NULL,
    `tokens`     INT          NOT NULL DEFAULT 0,
    `heading`    VARCHAR(200) NULL COMMENT '所在标题/符号名（代码切片用）',
    `vector_id`  VARCHAR(64)  NULL,
    `del_status` TINYINT(1)   NOT NULL DEFAULT 0,
    `del_by`     VARCHAR(26)  NULL,
    `created_at` DATETIME(3)  NOT NULL,
    `updated_at` DATETIME(3)  NOT NULL,
    PRIMARY KEY (`id`)
);

CREATE INDEX `idx_kb_chunk_doc` ON `kb_chunk` (`doc_id`, `seq`);
CREATE INDEX `idx_kb_chunk_user` ON `kb_chunk` (`user_id`);

-- ---------------------------------------------------------------------------
-- 4. 引用快照
--    回答里点开"出处"要能定位到原文片段：这里存的是**检索当时**的片段与分数，
--    文档后来被改/删也不影响这条历史回答的可信度。
-- ---------------------------------------------------------------------------
CREATE TABLE `kb_citation`
(
    `id`         VARCHAR(26)   NOT NULL COMMENT 'ULID',
    `run_id`     VARCHAR(26)   NOT NULL,
    `session_id` VARCHAR(26)   NOT NULL,
    `user_id`    VARCHAR(64)   NOT NULL,
    `doc_id`     VARCHAR(26)   NOT NULL,
    `doc_name`   VARCHAR(255) NOT NULL,
    `chunk_id`   VARCHAR(26)   NOT NULL,
    `seq`        INT            NOT NULL DEFAULT 0,
    `score`      DOUBLE         NOT NULL DEFAULT 0,
    `quote`      VARCHAR(1000)  NULL COMMENT '片段原文（截断），点开详情由 chunk 接口取全文',
    `del_status` TINYINT(1)     NOT NULL DEFAULT 0,
    `del_by`     VARCHAR(26)    NULL,
    `created_at` DATETIME(3)    NOT NULL,
    `updated_at` DATETIME(3)    NOT NULL,
    PRIMARY KEY (`id`)
);

CREATE INDEX `idx_kb_citation_run` ON `kb_citation` (`run_id`, `score`);
CREATE INDEX `idx_kb_citation_session` ON `kb_citation` (`session_id`, `created_at`);

-- ---------------------------------------------------------------------------
-- 5. 长期记忆
--    向量在 Qdrant（aida_memory_{dim}），正文与命中计数在这里。
--    去重靠向量相似度（> 0.92 视为同一件事），淘汰按"命中少 + 最久未用"。
-- ---------------------------------------------------------------------------
CREATE TABLE `agent_memory`
(
    `id`                VARCHAR(26)   NOT NULL COMMENT 'ULID（同时作为 Qdrant point id）',
    `user_id`           VARCHAR(64)   NOT NULL,
    `kind`              VARCHAR(16)   NOT NULL DEFAULT 'FACT' COMMENT 'FACT / PREFERENCE / EVENT',
    `content`           VARCHAR(1000) NOT NULL,
    `source_session_id` VARCHAR(26)   NULL,
    `source_run_id`     VARCHAR(26)   NULL,
    `vector_id`         VARCHAR(64)   NULL,
    `hits`              INT           NOT NULL DEFAULT 0,
    `last_hit_at`       DATETIME(3)   NULL,
    `del_status`        TINYINT(1)    NOT NULL DEFAULT 0,
    `del_by`            VARCHAR(26)    NULL,
    `created_at`        DATETIME(3)    NOT NULL,
    `updated_at`        DATETIME(3)    NOT NULL,
    PRIMARY KEY (`id`)
);

CREATE INDEX `idx_agent_memory_user` ON `agent_memory` (`user_id`, `created_at`);
