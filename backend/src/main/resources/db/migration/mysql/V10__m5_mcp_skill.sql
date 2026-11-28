-- ============================================================================
-- V10：MCP 服务库 + 技能库（M5-P2 续：从"文件配置"升级为"账号级可管理"）
--
-- 为什么要入库：
--   1. 高德 / 博查这类服务必须带 API Key，明文落在 mcp.json 里既不可交付也不可审计；
--   2. "页面上加一条、下一条消息就生效"要求配置能被运行期读取，文件版本必须重启进程；
--   3. 多用户阶段同一台机器上的两个人不能共用一套外部工具清单。
--
-- 密钥列（env_enc / headers_enc）存的是 AES-GCM 密文（CryptoService），
-- AAD 绑定 "mcp:<server_id>"，任何接口都不返回明文。
--
-- 双方言红线照旧：ULID 字符串主键、no AUTO_INCREMENT、TINYINT(1) 布尔、
-- JSON 存 TEXT、全小写下划线、只做逻辑删除。
-- ============================================================================

CREATE TABLE `mcp_server`
(
    `id`           VARCHAR(26)   NOT NULL,
    `user_id`      VARCHAR(26)   NOT NULL,
    `server_key`   VARCHAR(32)   NOT NULL COMMENT '工具名前缀 mcp__<server_key>__<tool>；创建后不可改',
    `display_name` VARCHAR(100)  NOT NULL DEFAULT '' COMMENT '界面展示名，如「高德地图」',
    `template_key` VARCHAR(32)   NOT NULL DEFAULT 'custom' COMMENT 'amap / bocha / context7 / custom',
    `transport`    VARCHAR(16)   NOT NULL DEFAULT 'stdio' COMMENT 'stdio / http / sse',
    `command`      VARCHAR(200)  NOT NULL DEFAULT '' COMMENT 'transport=stdio 时的启动器：npx / node / uvx',
    `args_json`    TEXT          NULL COMMENT '启动参数（JSON 数组）',
    `url`          VARCHAR(500)  NOT NULL DEFAULT '' COMMENT 'transport=http/sse 时的地址',
    `env_enc`      TEXT          NULL COMMENT '子进程环境变量（AES-GCM 密文，含 API Key）',
    `headers_enc`  TEXT          NULL COMMENT 'HTTP 头（AES-GCM 密文，含 Authorization）',
    `allow_tools`  VARCHAR(1000) NOT NULL DEFAULT '' COMMENT '免确认白名单，逗号分隔，支持 server__* 通配',
    `tools_json`   TEXT          NULL COMMENT '最近一次探测到的工具清单（排障/界面展示）',
    `enabled`      TINYINT(1)    NOT NULL DEFAULT 1,
    `last_status`  VARCHAR(16)   NOT NULL DEFAULT 'UNKNOWN' COMMENT 'UP / DOWN / UNKNOWN / DISABLED',
    `last_error`   VARCHAR(500)  NOT NULL DEFAULT '',
    `last_probe_at` DATETIME(3)  NULL,
    `created_at`   DATETIME(3)   NOT NULL,
    `updated_at`   DATETIME(3)   NOT NULL,
    `del_status`   TINYINT(1)    NOT NULL DEFAULT 0,
    `del_by`       VARCHAR(26)   NULL,
    PRIMARY KEY (`id`),
    KEY `idx_mcp_server_user` (`user_id`, `del_status`, `enabled`),
    KEY `idx_mcp_server_key` (`user_id`, `server_key`)
) ENGINE = InnoDB
  DEFAULT CHARSET = utf8mb4
  COLLATE = utf8mb4_general_ci COMMENT ='MCP 服务（账号级）';

CREATE TABLE `skill`
(
    `id`           VARCHAR(26)   NOT NULL,
    `user_id`      VARCHAR(26)   NOT NULL,
    `name`         VARCHAR(64)   NOT NULL COMMENT '技能名（load_skill 用它取全文）',
    `description`  VARCHAR(500)  NOT NULL DEFAULT '' COMMENT '一句话描述，进系统提示目录',
    `content`      MEDIUMTEXT    NULL COMMENT 'SKILL.md 正文（已去掉 frontmatter）',
    `files_json`   TEXT          NULL COMMENT '同目录脚本等文件：[{"path":"a.py","content":"..."}]',
    `enabled`      TINYINT(1)    NOT NULL DEFAULT 1,
    `version`      INT           NOT NULL DEFAULT 1 COMMENT '每次编辑 +1，agent 侧据此刷新落盘文件',
    `source`       VARCHAR(16)   NOT NULL DEFAULT 'UPLOAD' COMMENT 'UPLOAD / SEED',
    `created_at`   DATETIME(3)   NOT NULL,
    `updated_at`   DATETIME(3)   NOT NULL,
    `del_status`   TINYINT(1)    NOT NULL DEFAULT 0,
    `del_by`       VARCHAR(26)   NULL,
    PRIMARY KEY (`id`),
    KEY `idx_skill_user` (`user_id`, `del_status`, `enabled`)
) ENGINE = InnoDB
  DEFAULT CHARSET = utf8mb4
  COLLATE = utf8mb4_general_ci COMMENT ='技能（账号级）';
