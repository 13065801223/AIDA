-- ============================================================================
-- V4：M2 运行时（任务规划 + 后台任务 + 定时任务 + TaskBus）
--
-- 只增不改（Flyway checksum）：不触碰 V1/V2/V3 任何一行。
--
-- 新增四张表，共同遵守双方言红线：
--   主键 = 应用层 ULID 字符串（禁自增）、布尔用 TINYINT(1)、JSON 存 MEDIUMTEXT、
--   只有 LIMIT/OFFSET、标识符全小写下划线、业务行只软删（del_status + del_by）。
--
--   1. agent_todo    会话内任务清单快照（模型 todo_write 的落库结果，
--                    刷新页面/重启后前端仍能看到进度）
--   2. bg_task       后台命令（长任务），重启后未结束的标 INTERRUPTED
--   3. task_message  TaskBus 的持久化队列（失败重试 3 次进死信）
--   4. scheduled_task 定时任务（5 段 cron + next_run_at）
-- ============================================================================

-- ---------------------------------------------------------------------------
-- 1. 会话内任务清单
--    item_id 由模型给出（不稳定），所以不用唯一索引，而是按 (session_id, item_id)
--    查后写；从清单里移除的条目软删（保留历史轨迹）。
-- ---------------------------------------------------------------------------
CREATE TABLE `agent_todo`
(
    `id`         VARCHAR(26)  NOT NULL COMMENT 'ULID',
    `session_id` VARCHAR(26)  NOT NULL COMMENT '所属会话',
    `run_id`     VARCHAR(26)  NULL COMMENT '最近一次提交它的 run',
    `item_id`    VARCHAR(64)  NOT NULL COMMENT '模型给的稳定标识',
    `title`      VARCHAR(200) NOT NULL,
    `status`     VARCHAR(16)  NOT NULL COMMENT 'PENDING/IN_PROGRESS/DONE/CANCELLED',
    `note`       VARCHAR(300) NULL,
    `seq`        INT          NOT NULL DEFAULT 0 COMMENT '清单内顺序',
    `del_status` TINYINT(1)   NOT NULL DEFAULT 0,
    `del_by`     VARCHAR(26)  NULL,
    `created_at` DATETIME(3)  NOT NULL,
    `updated_at` DATETIME(3)  NOT NULL,
    PRIMARY KEY (`id`)
);

CREATE INDEX `idx_agent_todo_session` ON `agent_todo` (`session_id`, `seq`);

-- ---------------------------------------------------------------------------
-- 2. 后台命令
--    id 直接用 agent 侧的 bgTaskId（前端、模型、日志里是同一个号，便于对账）。
--    log_path 只记路径，不存输出正文——输出可能很大，DB 不是日志仓库。
-- ---------------------------------------------------------------------------
CREATE TABLE `bg_task`
(
    `id`           VARCHAR(32)  NOT NULL COMMENT 'agent 生成的 bgTaskId',
    `run_id`       VARCHAR(26)  NULL COMMENT '发起它的 run',
    `session_id`   VARCHAR(26)  NULL,
    `user_id`      VARCHAR(64)  NULL,
    `command`      MEDIUMTEXT   NOT NULL,
    `status`       VARCHAR(16)  NOT NULL COMMENT 'RUNNING/COMPLETED/FAILED/KILLED/INTERRUPTED',
    `exit_code`    INT          NULL,
    `preview`      MEDIUMTEXT   NULL COMMENT '最后一次已知输出的尾部（agent 重启后仍可展示）',
    `log_path`     VARCHAR(500) NULL,
    `started_at`   DATETIME(3)  NOT NULL,
    `ended_at`     DATETIME(3)  NULL,
    `heartbeat_at` DATETIME(3)  NULL,
    `del_status`   TINYINT(1)   NOT NULL DEFAULT 0,
    `del_by`       VARCHAR(26)  NULL,
    `created_at`   DATETIME(3)  NOT NULL,
    `updated_at`   DATETIME(3)  NOT NULL,
    PRIMARY KEY (`id`)
);

CREATE INDEX `idx_bg_task_run` ON `bg_task` (`run_id`, `started_at`);
CREATE INDEX `idx_bg_task_status` ON `bg_task` (`status`, `heartbeat_at`);

-- ---------------------------------------------------------------------------
-- 3. TaskBus 持久化队列
--    status: PENDING（待投递）/ PROCESSING（已领取）/ DONE / DEAD（死信）
--    attempts 到 3 就进死信，不再重试；死信行只增不删，便于排障与人工重放。
--    dedup_key 用于"同一件事只投一次"（定时任务同一个计划点重复扫描不会重复执行）。
-- ---------------------------------------------------------------------------
CREATE TABLE `task_message`
(
    `id`              VARCHAR(26)  NOT NULL COMMENT 'ULID',
    `topic`           VARCHAR(64)  NOT NULL,
    `dedup_key`       VARCHAR(128) NULL COMMENT '可空；非空时同 topic 内去重',
    `payload`         MEDIUMTEXT   NOT NULL COMMENT 'JSON',
    `status`          VARCHAR(16)  NOT NULL DEFAULT 'PENDING',
    `attempts`        INT          NOT NULL DEFAULT 0,
    `next_attempt_at` DATETIME(3)  NOT NULL,
    `last_error`      VARCHAR(1000) NULL,
    `del_status`      TINYINT(1)   NOT NULL DEFAULT 0,
    `del_by`          VARCHAR(26)  NULL,
    `created_at`      DATETIME(3)  NOT NULL,
    `updated_at`      DATETIME(3)  NOT NULL,
    PRIMARY KEY (`id`)
);

CREATE INDEX `idx_task_message_due` ON `task_message` (`topic`, `status`, `next_attempt_at`);
CREATE INDEX `idx_task_message_dedup` ON `task_message` (`topic`, `dedup_key`);

-- ---------------------------------------------------------------------------
-- 4. 定时任务
--    cron 是 5 段式（分 时 日 月 周），与 Quartz 的 6 段式区分开；
--    next_run_at 由应用侧算好落库，扫描任务只做 next_run_at <= now 的比较，
--    不在数据库里做 cron 计算（SQLite/MySQL 都没有这个能力）。
-- ---------------------------------------------------------------------------
CREATE TABLE `scheduled_task`
(
    `id`           VARCHAR(26)  NOT NULL COMMENT 'ULID',
    `user_id`      VARCHAR(64)  NOT NULL,
    `session_id`   VARCHAR(26)  NULL COMMENT '执行结果落到哪个会话；为空时自动建',
    `name`         VARCHAR(120) NOT NULL,
    `cron`         VARCHAR(64)  NOT NULL COMMENT '5 段式：分 时 日 月 周',
    `prompt`       MEDIUMTEXT   NOT NULL COMMENT '到点后发给 agent 的那句话',
    `entry`        VARCHAR(16)  NOT NULL DEFAULT 'SCHEDULE',
    `enabled`      TINYINT(1)   NOT NULL DEFAULT 1,
    `next_run_at`  DATETIME(3)  NULL,
    `last_run_at`  DATETIME(3)  NULL,
    `last_run_id`  VARCHAR(26)  NULL,
    `last_status`  VARCHAR(16)  NULL,
    `del_status`   TINYINT(1)   NOT NULL DEFAULT 0,
    `del_by`       VARCHAR(26)  NULL,
    `created_at`   DATETIME(3)  NOT NULL,
    `updated_at`   DATETIME(3)  NOT NULL,
    PRIMARY KEY (`id`)
);

CREATE INDEX `idx_scheduled_task_due` ON `scheduled_task` (`enabled`, `next_run_at`);
