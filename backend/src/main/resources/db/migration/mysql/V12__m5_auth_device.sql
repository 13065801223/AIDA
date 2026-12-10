-- ============================================================================
-- V12：本机免登录凭据（"记住此设备"）
--
-- 与 sys_refresh_token 同构：只存 SHA-256，不存明文；多一个 hardware fingerprint，
-- 拷贝到别的机器上即失效。明文 token 写在 {data-dir}/desktop/device.token，
-- 由桌面壳与后端共用（仅当前 Windows 用户可读）。
-- ============================================================================

CREATE TABLE `auth_device`
(
    `id`           VARCHAR(26)  NOT NULL COMMENT 'ULID 主键',
    `user_id`      VARCHAR(26)  NOT NULL COMMENT 'sys_user.id',
    `token_hash`   VARCHAR(128) NOT NULL COMMENT 'SHA-256(token)，禁止存明文',
    `fingerprint`  VARCHAR(64)  NOT NULL DEFAULT '' COMMENT '签发时的硬件指纹',
    `expires_at`   DATETIME(3)  NOT NULL COMMENT '过期时间（UTC）',
    `last_used_at` DATETIME(3)  NULL COMMENT '最近一次免登录时间（UTC）',
    `revoked`      TINYINT(1)   NOT NULL DEFAULT 0 COMMENT '退出登录/改密后置 1',
    `ua`           VARCHAR(255) NOT NULL DEFAULT '' COMMENT '签发时的客户端标识',
    `created_at`   DATETIME(3)  NOT NULL,
    `updated_at`   DATETIME(3)  NOT NULL,
    `del_status`   TINYINT(1)   NOT NULL DEFAULT 0 COMMENT '软删标记（R3 红线）',
    `del_by`       VARCHAR(26)  NOT NULL DEFAULT '' COMMENT '软删操作者',
    PRIMARY KEY (`id`),
    UNIQUE KEY `uk_auth_device_hash` (`token_hash`),
    KEY `idx_auth_device_user` (`user_id`, `expires_at`)
) ENGINE = InnoDB
  DEFAULT CHARSET = utf8mb4
  COLLATE = utf8mb4_0900_ai_ci COMMENT ='本机免登录凭据';
