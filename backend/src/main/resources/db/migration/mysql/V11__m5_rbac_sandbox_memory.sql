-- ============================================================================
-- V11：多用户 RBAC + 记忆可观测（M5-P3 / P5 的数据层）
--
-- 三件事：
--   1. RBAC：补 sys_permission / sys_role_permission 两张关系表，并把"角色"
--      从"一个字符串"变成"一组权限点"。V1 建 sys_user 时只留了 role 列，
--      接口层当时用 hasAnyRole('ADMIN') 硬判，多用户阶段必须能按权限点收敛。
--   2. 记忆：agent_memory 加 pinned（钉住的记忆不参与淘汰）+ 按类型检索的索引。
--   3. 压缩可观测：新增 compaction_event（一条压缩一行，可回看"丢了哪些消息、
--      token 从多少降到多少、当时触发原因"）+ chat_session.task_card（任务卡快照，
--      压缩后仍要能显示约束，所以存在会话上而不是某条消息里）。
--
-- 双方言红线照旧：ULID/字符串主键、无 AUTO_INCREMENT、TINYINT(1) 布尔、
-- JSON 存 TEXT、全小写下划线、只做逻辑删除（compaction_event 是证据表，不删）。
--
-- 为什么 sys_permission 的主键用可读的固定串而不是 ULID：
--   这是迁移脚本插入的**参考数据**，固定 id 才能让重复执行/多环境对比
--   得到同一份结果（ULID 每次生成都不一样）。业务行仍然全部 ULID。
-- ============================================================================

-- ---------------------------------------------------------------------------
-- 1. 权限点
-- ---------------------------------------------------------------------------
CREATE TABLE `sys_permission`
(
    `id`         VARCHAR(40)  NOT NULL COMMENT '固定串：perm_<module>_<action>',
    `code`       VARCHAR(64)  NOT NULL COMMENT '权限点，如 model:write',
    `name`       VARCHAR(64)  NOT NULL DEFAULT '' COMMENT '中文名，界面展示',
    `module`     VARCHAR(32)  NOT NULL DEFAULT '' COMMENT '所属模块',
    `created_at` DATETIME(3)  NOT NULL,
    PRIMARY KEY (`id`),
    UNIQUE KEY `uk_sys_permission_code` (`code`),
    KEY `idx_sys_permission_module` (`module`)
) ENGINE = InnoDB
  DEFAULT CHARSET = utf8mb4
  COLLATE = utf8mb4_0900_ai_ci COMMENT ='RBAC 权限点（参考数据，随迁移维护）';

-- ---------------------------------------------------------------------------
-- 2. 角色 → 权限点
--    角色只有 ADMIN / USER 两个（SPEC §8.3）；要加角色是加行，不是改代码。
-- ---------------------------------------------------------------------------
CREATE TABLE `sys_role_permission`
(
    `id`              VARCHAR(40) NOT NULL COMMENT '固定串：rp_<role>_<module>_<action>',
    `role`            VARCHAR(32) NOT NULL COMMENT 'ADMIN / USER',
    `permission_code` VARCHAR(64) NOT NULL,
    `created_at`      DATETIME(3) NOT NULL,
    PRIMARY KEY (`id`),
    UNIQUE KEY `uk_role_permission` (`role`, `permission_code`),
    KEY `idx_role_permission_role` (`role`)
) ENGINE = InnoDB
  DEFAULT CHARSET = utf8mb4
  COLLATE = utf8mb4_0900_ai_ci COMMENT ='角色权限关系（参考数据）';

INSERT INTO `sys_permission` (`id`, `code`, `name`, `module`, `created_at`)
VALUES ('perm_model_read', 'model:read', '查看模型配置', 'model', NOW(3)),
       ('perm_model_write', 'model:write', '新增/修改/删除模型', 'model', NOW(3)),
       ('perm_permission_read', 'permission:read', '查看权限规则', 'permission', NOW(3)),
       ('perm_permission_write', 'permission:write', '修改权限规则与审批', 'permission', NOW(3)),
       ('perm_audit_read', 'audit:read', '查看审计日志', 'audit', NOW(3)),
       ('perm_channel_read', 'channel:read', '查看渠道配置', 'channel', NOW(3)),
       ('perm_channel_write', 'channel:write', '修改渠道与白名单', 'channel', NOW(3)),
       ('perm_mcp_read', 'mcp:read', '查看 MCP 服务', 'mcp', NOW(3)),
       ('perm_mcp_write', 'mcp:write', '增删改 MCP 服务（会在本机起进程）', 'mcp', NOW(3)),
       ('perm_skill_read', 'skill:read', '查看技能', 'skill', NOW(3)),
       ('perm_skill_write', 'skill:write', '上传/编辑/删除技能', 'skill', NOW(3)),
       ('perm_user_read', 'user:read', '查看账号列表', 'user', NOW(3)),
       ('perm_user_write', 'user:write', '新增/修改/停用账号', 'user', NOW(3)),
       ('perm_memory_read', 'memory:read', '查看长期记忆与压缩记录', 'memory', NOW(3)),
       ('perm_memory_write', 'memory:write', '删除/固定长期记忆', 'memory', NOW(3)),
       ('perm_knowledge_read', 'knowledge:read', '查看知识库', 'knowledge', NOW(3)),
       ('perm_knowledge_write', 'knowledge:write', '上传/删除知识库文档', 'knowledge', NOW(3)),
       ('perm_schedule_read', 'schedule:read', '查看定时任务', 'schedule', NOW(3)),
       ('perm_schedule_write', 'schedule:write', '新建/修改定时任务', 'schedule', NOW(3)),
       ('perm_run_read', 'run:read', '查看运行记录', 'run', NOW(3));

-- ADMIN：全部权限（含后续新增的：接口层按 code 判，漏配只会更严，不会更松）
INSERT INTO `sys_role_permission` (`id`, `role`, `permission_code`, `created_at`)
SELECT CONCAT('rp_admin_', SUBSTRING(`id`, 6)), 'ADMIN', `code`, NOW(3)
FROM `sys_permission`;

-- USER：只给自己名下的资产与"看得到但改不了"的只读入口。
-- 刻意不给：model:write（改端点/换 Key）、permission:write（改判定规则）、
--          audit:read（全局审计）、channel:write（远程入口白名单）、
--          mcp:write（会在宿主机起进程）、user:read/write（账号管理）。
INSERT INTO `sys_role_permission` (`id`, `role`, `permission_code`, `created_at`)
VALUES ('rp_user_model_read', 'USER', 'model:read', NOW(3)),
       ('rp_user_permission_read', 'USER', 'permission:read', NOW(3)),
       ('rp_user_channel_read', 'USER', 'channel:read', NOW(3)),
       ('rp_user_mcp_read', 'USER', 'mcp:read', NOW(3)),
       ('rp_user_skill_read', 'USER', 'skill:read', NOW(3)),
       ('rp_user_skill_write', 'USER', 'skill:write', NOW(3)),
       ('rp_user_memory_read', 'USER', 'memory:read', NOW(3)),
       ('rp_user_memory_write', 'USER', 'memory:write', NOW(3)),
       ('rp_user_knowledge_read', 'USER', 'knowledge:read', NOW(3)),
       ('rp_user_knowledge_write', 'USER', 'knowledge:write', NOW(3)),
       ('rp_user_schedule_read', 'USER', 'schedule:read', NOW(3)),
       ('rp_user_schedule_write', 'USER', 'schedule:write', NOW(3)),
       ('rp_user_run_read', 'USER', 'run:read', NOW(3));

-- ---------------------------------------------------------------------------
-- 3. 长期记忆：固定（pin）后不参与淘汰
--    淘汰发生在 agent 侧的向量库（Qdrant），pin 的判定依据必须能被 agent 读到，
--    所以状态存库、由 agent 反向查询，而不是在 agent 内存里记一份。
-- ---------------------------------------------------------------------------
ALTER TABLE `agent_memory`
    ADD COLUMN `pinned`    TINYINT(1)  NOT NULL DEFAULT 0 COMMENT '1=已固定，不参与淘汰',
    ADD COLUMN `pinned_at` DATETIME(3) NULL,
    ADD KEY `idx_agent_memory_user_kind` (`user_id`, `del_status`, `kind`, `created_at`);

-- ---------------------------------------------------------------------------
-- 4. 压缩事件：一条压缩一行
--    run_event 里也有压缩事件（前端实时看），但那张表按 30 天物理清理，
--    而"我上次那轮为什么把上下文砍了"需要长期可查，所以单独存证据。
-- ---------------------------------------------------------------------------
CREATE TABLE `compaction_event`
(
    `id`               VARCHAR(26)  NOT NULL COMMENT 'ULID',
    `user_id`          VARCHAR(26)  NOT NULL,
    `session_id`       VARCHAR(26)  NULL,
    `run_id`           VARCHAR(26)  NOT NULL,
    `layer`            INT          NOT NULL DEFAULT 0 COMMENT '1-3 免费层 / 4 模型总结',
    `trigger_reason`   VARCHAR(32)  NOT NULL DEFAULT 'TOKEN_RATIO'
        COMMENT 'TOKEN_RATIO / STEP_LIMIT / MESSAGE_COUNT / CALL_BUDGET',
    `before_messages`  INT          NOT NULL DEFAULT 0,
    `after_messages`   INT          NOT NULL DEFAULT 0,
    `dropped_messages` INT          NOT NULL DEFAULT 0,
    `tokens_before`    INT          NOT NULL DEFAULT 0,
    `tokens_after`     INT          NOT NULL DEFAULT 0,
    `window_tokens`    INT          NOT NULL DEFAULT 0,
    `transcript_path`  VARCHAR(500) NOT NULL DEFAULT '',
    `dropped_json`     TEXT         NULL COMMENT '被丢弃消息的摘要（role + 前 120 字，最多 20 条）',
    `task_card`        TEXT         NULL COMMENT '当时的任务卡快照（JSON），用于证明约束没被压掉',
    `created_at`       DATETIME(3)  NOT NULL,
    PRIMARY KEY (`id`),
    KEY `idx_compaction_event_user` (`user_id`, `created_at`),
    KEY `idx_compaction_event_session` (`session_id`, `created_at`),
    KEY `idx_compaction_event_run` (`run_id`)
) ENGINE = InnoDB
  DEFAULT CHARSET = utf8mb4
  COLLATE = utf8mb4_0900_ai_ci COMMENT ='上下文压缩事件（证据表，不软删）';

-- ---------------------------------------------------------------------------
-- 5. 任务卡：本轮总目标 + 已确认约束
--    存在会话上而不是 run 上：用户关心"这次会话的约束是什么"，
--    而每一次 run 都会刷新它（后说的覆盖先说的）。
-- ---------------------------------------------------------------------------
ALTER TABLE `chat_session`
    ADD COLUMN `task_card`    TEXT        NULL COMMENT '任务卡 JSON：{"goal":"...","constraints":["..."]}',
    ADD COLUMN `task_card_at` DATETIME(3) NULL;
