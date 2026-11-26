-- ============================================================================
-- V7：IM 远程入口（M4）
--
-- 三张表：
--   channel_account  白名单（只认自己的 wxid / QQ openid）+ 审批 PIN 摘要
--   channel_message  入站/出站消息：msgId 去重、clientMsgId 幂等、离线队列
--   channel_otp      远程审批的一次性口令 challenge（TTL / 重试 / 锁定）
--
-- 红线（SPEC §6.1）：ULID 字符串主键、无自增、布尔 TINYINT(1)、JSON 存 TEXT、
-- 全小写下划线、只软删（del_status + del_by）。
-- ============================================================================

CREATE TABLE `channel_account`
(
    `id`           VARCHAR(26)  NOT NULL COMMENT 'ULID 主键',
    `user_id`      VARCHAR(26)  NOT NULL COMMENT '归属用户',
    `channel`      VARCHAR(32)  NOT NULL COMMENT 'WECHAT / QQ',
    `external_id`  VARCHAR(128) NOT NULL COMMENT 'wxid / QQ openid',
    `display_name` VARCHAR(64)  NOT NULL DEFAULT '' COMMENT '备注名',
    `pin_hash`     VARCHAR(100) NULL COMMENT '审批 PIN 的 BCrypt 摘要；为空表示未设置',
    `enabled`      TINYINT(1)   NOT NULL DEFAULT 1 COMMENT '是否启用',
    `created_at`   DATETIME(3)  NOT NULL,
    `updated_at`   DATETIME(3)  NOT NULL,
    `del_status`   TINYINT(1)   NOT NULL DEFAULT 0,
    `del_by`       VARCHAR(26)  NULL,
    PRIMARY KEY (`id`),
    UNIQUE KEY `uk_channel_account_external` (`channel`, `external_id`),
    KEY `idx_channel_account_user` (`user_id`)
) ENGINE = InnoDB
  DEFAULT CHARSET = utf8mb4
  COLLATE = utf8mb4_0900_ai_ci COMMENT ='IM 远程入口白名单';

CREATE TABLE `channel_message`
(
    `id`              VARCHAR(26)  NOT NULL COMMENT 'ULID 主键',
    `user_id`         VARCHAR(26)  NULL COMMENT '归属用户（白名单命中后才有）',
    `channel`         VARCHAR(32)  NOT NULL COMMENT 'WECHAT / QQ',
    `account_id`      VARCHAR(128) NOT NULL DEFAULT '' COMMENT '机器人账号（多账号隔离）',
    `peer_id`         VARCHAR(128) NOT NULL COMMENT '会话方 ID（wxid / QQ openid）',
    `direction`       VARCHAR(8)   NOT NULL COMMENT 'IN / OUT',
    `external_msg_id` VARCHAR(128) NULL COMMENT '渠道消息 ID（去重）',
    `client_msg_id`   VARCHAR(128) NULL COMMENT '客户端幂等键',
    `session_id`      VARCHAR(26)  NULL COMMENT 'AIDA 会话',
    `run_id`          VARCHAR(26)  NULL COMMENT 'AIDA run',
    `content`         TEXT         NULL COMMENT '正文（截断到 8k）',
    `status`          VARCHAR(16)  NOT NULL COMMENT 'PENDING / PROCESSING / DONE / FAILED / DROPPED',
    `error_code`      INT          NULL COMMENT '失败时的 ErrorCode',
    `created_at`      DATETIME(3)  NOT NULL,
    `updated_at`      DATETIME(3)  NOT NULL,
    `del_status`      TINYINT(1)   NOT NULL DEFAULT 0,
    `del_by`          VARCHAR(26)  NULL,
    PRIMARY KEY (`id`),
    UNIQUE KEY `uk_channel_message_external` (`channel`, `external_msg_id`),
    UNIQUE KEY `uk_channel_message_client` (`channel`, `client_msg_id`),
    KEY `idx_channel_message_status` (`status`, `created_at`),
    KEY `idx_channel_message_peer` (`channel`, `peer_id`, `created_at`),
    KEY `idx_channel_message_run` (`run_id`)
) ENGINE = InnoDB
  DEFAULT CHARSET = utf8mb4
  COLLATE = utf8mb4_0900_ai_ci COMMENT ='IM 消息（去重 / 离线队列 / 回传）';

CREATE TABLE `channel_otp`
(
    `id`          VARCHAR(26) NOT NULL COMMENT 'ULID 主键',
    `user_id`     VARCHAR(26) NOT NULL,
    `channel`     VARCHAR(32) NOT NULL,
    `peer_id`     VARCHAR(128) NOT NULL,
    `approval_id` VARCHAR(26) NOT NULL COMMENT '待审批单',
    `run_id`      VARCHAR(26) NOT NULL,
    `status`      VARCHAR(16) NOT NULL COMMENT 'PENDING / USED / LOCKED / EXPIRED',
    `attempts`    INT         NOT NULL DEFAULT 0 COMMENT '已失败次数，>=3 锁定',
    `expires_at`  DATETIME(3) NOT NULL COMMENT 'TTL 120s',
    `created_at`  DATETIME(3) NOT NULL,
    `updated_at`  DATETIME(3) NOT NULL,
    `del_status`  TINYINT(1)  NOT NULL DEFAULT 0,
    `del_by`      VARCHAR(26) NULL,
    PRIMARY KEY (`id`),
    KEY `idx_channel_otp_peer` (`channel`, `peer_id`, `status`),
    KEY `idx_channel_otp_approval` (`approval_id`)
) ENGINE = InnoDB
  DEFAULT CHARSET = utf8mb4
  COLLATE = utf8mb4_0900_ai_ci COMMENT ='IM 审批一次性口令';
