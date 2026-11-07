-- ============================================================================
-- AIDA M0 初始表结构（MySQL 8.4）
--
-- 双方言红线（SPEC §6.1）：
--   1. 主键一律 VARCHAR(26) 应用层 ULID，禁 AUTO_INCREMENT / IDENTITY
--   2. 布尔一律 TINYINT(1) 且 NOT NULL DEFAULT 0/1
--   3. JSON 一律 TEXT 存字符串，业务层序列化
--   4. 不用方言 UPSERT，靠唯一索引兜底
--   5. 时间统一 UTC 存 DATETIME(3)
--   6. 标识符全小写下划线，避开保留字
--   7. 分页只用 LIMIT ? OFFSET ?
--
-- 表数量：11（sys_user / sys_refresh_token / chat_session / chat_message /
--        agent_run / run_event / tool_call / approval_request / perm_rule /
--        model_provider / audit_log）
-- ============================================================================

-- ---------------------------------------------------------------------------
-- 1. 账号
-- ---------------------------------------------------------------------------
CREATE TABLE `sys_user`
(
    `id`            VARCHAR(26)  NOT NULL COMMENT 'ULID 主键',
    `username`      VARCHAR(64)  NOT NULL COMMENT '登录名',
    `password_hash` VARCHAR(100) NOT NULL COMMENT 'BCrypt 摘要，禁止明文',
    `display_name`  VARCHAR(64)  NOT NULL DEFAULT '' COMMENT '显示名',
    `role`          VARCHAR(32)  NOT NULL DEFAULT 'USER' COMMENT 'ADMIN / USER',
    `status`        VARCHAR(16)  NOT NULL DEFAULT 'ACTIVE' COMMENT 'ACTIVE / DISABLED',
    `last_login_at` DATETIME(3)  NULL COMMENT '最近登录时间（UTC）',
    `created_at`    DATETIME(3)  NOT NULL,
    `updated_at`    DATETIME(3)  NOT NULL,
    PRIMARY KEY (`id`),
    UNIQUE KEY `uk_sys_user_username` (`username`)
) ENGINE = InnoDB
  DEFAULT CHARSET = utf8mb4
  COLLATE = utf8mb4_0900_ai_ci COMMENT ='账号';

-- ---------------------------------------------------------------------------
-- 2. 刷新令牌（只存 hash，支持吊销）
-- ---------------------------------------------------------------------------
CREATE TABLE `sys_refresh_token`
(
    `id`         VARCHAR(26)  NOT NULL,
    `user_id`    VARCHAR(26)  NOT NULL,
    `token_hash` VARCHAR(128) NOT NULL COMMENT 'SHA-256(token)',
    `expires_at` DATETIME(3)  NOT NULL,
    `revoked`    TINYINT(1)   NOT NULL DEFAULT 0,
    `ua`         VARCHAR(255) NOT NULL DEFAULT '',
    `ip`         VARCHAR(64)  NOT NULL DEFAULT '',
    `created_at` DATETIME(3)  NOT NULL,
    PRIMARY KEY (`id`),
    UNIQUE KEY `uk_sys_refresh_token_hash` (`token_hash`),
    KEY `idx_sys_refresh_token_user` (`user_id`, `expires_at`)
) ENGINE = InnoDB
  DEFAULT CHARSET = utf8mb4
  COLLATE = utf8mb4_0900_ai_ci COMMENT ='刷新令牌';

-- ---------------------------------------------------------------------------
-- 3. 会话
-- ---------------------------------------------------------------------------
CREATE TABLE `chat_session`
(
    `id`              VARCHAR(26) NOT NULL,
    `user_id`         VARCHAR(26) NOT NULL,
    `title`           VARCHAR(200)         DEFAULT '',
    `entry`           VARCHAR(16) NOT NULL DEFAULT 'WEB' COMMENT 'WEB / SCHEDULE / WECHAT / API',
    `status`          VARCHAR(16) NOT NULL DEFAULT 'ACTIVE',
    `last_message_at` DATETIME(3) NULL,
    `archived`        TINYINT(1)  NOT NULL DEFAULT 0,
    `created_at`      DATETIME(3) NOT NULL,
    `updated_at`      DATETIME(3) NOT NULL,
    PRIMARY KEY (`id`),
    KEY `idx_chat_session_user` (`user_id`, `archived`, `last_message_at`)
) ENGINE = InnoDB
  DEFAULT CHARSET = utf8mb4
  COLLATE = utf8mb4_0900_ai_ci COMMENT ='会话';

-- ---------------------------------------------------------------------------
-- 4. 消息
-- ---------------------------------------------------------------------------
CREATE TABLE `chat_message`
(
    `id`           VARCHAR(26) NOT NULL,
    `session_id`   VARCHAR(26) NOT NULL,
    `run_id`       VARCHAR(26) NULL,
    `seq`          BIGINT      NOT NULL DEFAULT 0 COMMENT '会话内递增序号',
    `role`         VARCHAR(16) NOT NULL COMMENT 'user / assistant / tool / system',
    `content`      LONGTEXT    NOT NULL,
    `content_type` VARCHAR(16) NOT NULL DEFAULT 'text',
    `token_in`     INT         NOT NULL DEFAULT 0,
    `token_out`    INT         NOT NULL DEFAULT 0,
    `created_at`   DATETIME(3) NOT NULL,
    PRIMARY KEY (`id`),
    KEY `idx_chat_message_session` (`session_id`, `seq`)
) ENGINE = InnoDB
  DEFAULT CHARSET = utf8mb4
  COLLATE = utf8mb4_0900_ai_ci COMMENT ='消息';

-- ---------------------------------------------------------------------------
-- 5. Run（一次对话回合）
-- ---------------------------------------------------------------------------
CREATE TABLE `agent_run`
(
    `id`                VARCHAR(26)    NOT NULL,
    `session_id`        VARCHAR(26)    NULL,
    `user_id`           VARCHAR(26)    NULL,
    `entry`             VARCHAR(16)    NOT NULL DEFAULT 'WEB',
    `status`            VARCHAR(24)    NOT NULL DEFAULT 'RUNNING'
        COMMENT 'RUNNING / WAITING_APPROVAL / COMPLETED / FAILED / CANCELLED / INTERRUPTED',
    `model`             VARCHAR(128)             DEFAULT '',
    `steps`             INT            NOT NULL DEFAULT 0,
    `prompt_tokens`     INT            NOT NULL DEFAULT 0,
    `completion_tokens` INT            NOT NULL DEFAULT 0,
    `cost`              DECIMAL(12, 6) NOT NULL DEFAULT 0,
    `error_code`        VARCHAR(16)             DEFAULT NULL,
    `error_msg`         VARCHAR(1000)           DEFAULT NULL,
    `started_at`        DATETIME(3)    NULL,
    `ended_at`          DATETIME(3)    NULL,
    `trace_id`          VARCHAR(64)             DEFAULT NULL,
    `created_at`        DATETIME(3)    NOT NULL,
    PRIMARY KEY (`id`),
    KEY `idx_agent_run_session` (`session_id`, `started_at`),
    KEY `idx_agent_run_status` (`status`, `started_at`)
) ENGINE = InnoDB
  DEFAULT CHARSET = utf8mb4
  COLLATE = utf8mb4_0900_ai_ci COMMENT ='一次 run';

-- ---------------------------------------------------------------------------
-- 6. Run 事件（SSE 断线续传的唯一依据）
-- ---------------------------------------------------------------------------
CREATE TABLE `run_event`
(
    `id`         VARCHAR(26) NOT NULL,
    `run_id`     VARCHAR(26) NOT NULL,
    `seq`        BIGINT      NOT NULL COMMENT 'SSE 帧 id，从 1 递增',
    `type`       VARCHAR(48) NOT NULL COMMENT 'message.delta / tool.start / ...',
    `payload`    TEXT        NOT NULL COMMENT 'JSON 文本',
    `created_at` DATETIME(3) NOT NULL,
    PRIMARY KEY (`id`),
    UNIQUE KEY `uk_run_event_run_seq` (`run_id`, `seq`)
) ENGINE = InnoDB
  DEFAULT CHARSET = utf8mb4
  COLLATE = utf8mb4_0900_ai_ci COMMENT ='run 事件流';

-- ---------------------------------------------------------------------------
-- 7. 工具调用
-- ---------------------------------------------------------------------------
CREATE TABLE `tool_call`
(
    `id`           VARCHAR(26) NOT NULL,
    `run_id`       VARCHAR(26) NOT NULL,
    `tool_call_id` VARCHAR(64) NOT NULL COMMENT 'agent 侧工具调用 ID',
    `tool_name`    VARCHAR(64) NOT NULL,
    `input`        TEXT        NULL,
    `output`       LONGTEXT    NULL,
    `level`        VARCHAR(16) NOT NULL DEFAULT 'CONFIRM' COMMENT 'ALLOW / CONFIRM / DENY',
    `decision`     VARCHAR(16)          DEFAULT NULL,
    `decision_by`  VARCHAR(64)          DEFAULT NULL,
    `status`       VARCHAR(16) NOT NULL DEFAULT 'PENDING',
    `duration_ms`  BIGINT      NOT NULL DEFAULT 0,
    `error`        VARCHAR(1000)        DEFAULT NULL,
    `created_at`   DATETIME(3) NOT NULL,
    PRIMARY KEY (`id`),
    UNIQUE KEY `uk_tool_call_call_id` (`tool_call_id`),
    KEY `idx_tool_call_run` (`run_id`)
) ENGINE = InnoDB
  DEFAULT CHARSET = utf8mb4
  COLLATE = utf8mb4_0900_ai_ci COMMENT ='工具调用';

-- ---------------------------------------------------------------------------
-- 8. 审批单（一次性 + TTL + 三元组绑定）
-- ---------------------------------------------------------------------------
CREATE TABLE `approval_request`
(
    `id`           VARCHAR(26)  NOT NULL,
    `run_id`       VARCHAR(26)  NOT NULL,
    `tool_call_id` VARCHAR(64)  NOT NULL,
    `level`        VARCHAR(16)  NOT NULL DEFAULT 'CONFIRM',
    `reason`       VARCHAR(500) NOT NULL DEFAULT '',
    `input_digest` VARCHAR(80)  NOT NULL COMMENT 'sha256:... 防"批 A 执行 B"',
    `status`       VARCHAR(16)  NOT NULL DEFAULT 'PENDING' COMMENT 'PENDING / APPROVED / DENIED / EXPIRED',
    `expires_at`   DATETIME(3)  NOT NULL,
    `decided_by`   VARCHAR(64)           DEFAULT NULL,
    `decided_at`   DATETIME(3)           DEFAULT NULL,
    `comment`      VARCHAR(500)          DEFAULT NULL,
    `created_at`   DATETIME(3)  NOT NULL,
    PRIMARY KEY (`id`),
    KEY `idx_approval_run` (`run_id`, `status`),
    KEY `idx_approval_status` (`status`, `expires_at`)
) ENGINE = InnoDB
  DEFAULT CHARSET = utf8mb4
  COLLATE = utf8mb4_0900_ai_ci COMMENT ='审批单';

-- ---------------------------------------------------------------------------
-- 9. 权限规则（Java 侧是唯一判定者，Python 只读副本）
-- ---------------------------------------------------------------------------
CREATE TABLE `perm_rule`
(
    `id`          VARCHAR(26)  NOT NULL,
    `subject`     VARCHAR(64)  NOT NULL DEFAULT '*' COMMENT '用户 / 角色 / *',
    `tool_name`   VARCHAR(64)  NOT NULL COMMENT '工具名，* 表示全部',
    `pattern`     VARCHAR(500) NOT NULL DEFAULT '' COMMENT '正则或路径前缀',
    `level`       VARCHAR(16)  NOT NULL DEFAULT 'CONFIRM',
    `entry_scope` VARCHAR(16)  NOT NULL DEFAULT 'ALL' COMMENT 'ALL / WEB / SCHEDULE / WECHAT / API',
    `priority`    INT          NOT NULL DEFAULT 100 COMMENT '数值越小越优先',
    `enabled`     TINYINT(1)   NOT NULL DEFAULT 1,
    `source`      VARCHAR(16)  NOT NULL DEFAULT 'BUILTIN' COMMENT 'BUILTIN / USER',
    `created_at`  DATETIME(3)  NOT NULL,
    `updated_at`  DATETIME(3)  NOT NULL,
    PRIMARY KEY (`id`),
    KEY `idx_perm_rule_lookup` (`enabled`, `tool_name`, `priority`)
) ENGINE = InnoDB
  DEFAULT CHARSET = utf8mb4
  COLLATE = utf8mb4_0900_ai_ci COMMENT ='权限规则';

-- ---------------------------------------------------------------------------
-- 10. 模型供应商（api_key 只存 AES-GCM 密文）
-- ---------------------------------------------------------------------------
CREATE TABLE `model_provider`
(
    `id`          VARCHAR(26)   NOT NULL,
    `name`        VARCHAR(64)   NOT NULL,
    `purpose`     VARCHAR(16)   NOT NULL DEFAULT 'chat' COMMENT 'chat / utility / embedding',
    `base_url`    VARCHAR(255)  NOT NULL,
    `api_key_enc` VARCHAR(512)  NOT NULL DEFAULT '' COMMENT 'AES-256-GCM 密文，永不明文返回',
    `model`       VARCHAR(128)  NOT NULL,
    `temperature` DECIMAL(3, 2) NOT NULL DEFAULT 0.30,
    `max_tokens`  INT           NOT NULL DEFAULT 0,
    `is_default`  TINYINT(1)    NOT NULL DEFAULT 0,
    `is_fallback` TINYINT(1)    NOT NULL DEFAULT 0,
    `enabled`     TINYINT(1)    NOT NULL DEFAULT 1,
    `extra`       TEXT          NULL COMMENT 'JSON 文本',
    `created_at`  DATETIME(3)   NOT NULL,
    `updated_at`  DATETIME(3)   NOT NULL,
    PRIMARY KEY (`id`),
    KEY `idx_model_provider_purpose` (`purpose`, `enabled`)
) ENGINE = InnoDB
  DEFAULT CHARSET = utf8mb4
  COLLATE = utf8mb4_0900_ai_ci COMMENT ='模型供应商';

-- ---------------------------------------------------------------------------
-- 11. 审计日志
-- ---------------------------------------------------------------------------
CREATE TABLE `audit_log`
(
    `id`         VARCHAR(26)   NOT NULL,
    `user_id`    VARCHAR(26)   NULL,
    `action`     VARCHAR(64)   NOT NULL COMMENT 'LOGIN / APPROVAL / TOOL_EXEC / CONFIG_CHANGE',
    `target`     VARCHAR(255)  NOT NULL DEFAULT '',
    `detail`     TEXT          NULL COMMENT 'JSON 文本，禁止写密钥/正文',
    `ip`         VARCHAR(64)   NOT NULL DEFAULT '',
    `trace_id`   VARCHAR(64)   NOT NULL DEFAULT '',
    `created_at` DATETIME(3)   NOT NULL,
    PRIMARY KEY (`id`),
    KEY `idx_audit_log_action` (`action`, `created_at`),
    KEY `idx_audit_log_user` (`user_id`, `created_at`)
) ENGINE = InnoDB
  DEFAULT CHARSET = utf8mb4
  COLLATE = utf8mb4_0900_ai_ci COMMENT ='审计日志';
