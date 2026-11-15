-- ============================================================================
-- V3：M1 运行时（真实模型 + 工具 + 审批闭环）
--
-- 只增不改（Flyway checksum）：本脚本不触碰 V1/V2 已应用的任何一行。
--
-- 三处补充，都有明确用途：
--   1. agent_run.heartbeat_at —— 后端重启后要能识别"心跳超时的 RUNNING"并
--      标为 INTERRUPTED（任务卡 §6）。没有心跳列就只能靠 started_at 猜，
--      长任务会被误杀。
--   2. approval_request.entry —— SPEC §8.2 要求审批单记录"入口"，
--      远程入口（微信/定时）的审批策略与本地不同，必须留痕。
--   3. perm_rule 种子规则 —— 证明"DB 规则优先于工具默认级别"这条链路是通的；
--      不复制硬拒绝表（那份在代码里，且优先级更高，DB 无法覆盖）。
--
-- 不新增表：会话/消息/工具调用/审批单 V1 已建齐，M1 只补列。
-- ============================================================================

-- ---------------------------------------------------------------------------
-- 1. run 心跳：用于启动时的僵死 run 回收
-- ---------------------------------------------------------------------------
ALTER TABLE `agent_run`
    ADD COLUMN `heartbeat_at` DATETIME(3) NULL COMMENT '最近心跳，超时判定为 INTERRUPTED';

CREATE INDEX `idx_agent_run_heartbeat` ON `agent_run` (`status`, `heartbeat_at`);

-- ---------------------------------------------------------------------------
-- 2. 审批单补"入口"，远程入口与本地入口的审批语义不同
-- ---------------------------------------------------------------------------
ALTER TABLE `approval_request`
    ADD COLUMN `entry` VARCHAR(16) NOT NULL DEFAULT 'WEB' COMMENT 'WEB / SCHEDULE / WECHAT / API';

CREATE INDEX `idx_approval_tool_call` ON `approval_request` (`run_id`, `tool_call_id`);

-- ---------------------------------------------------------------------------
-- 3. 示例策略规则（source=BUILTIN，可在设置页改成 USER 覆盖）
--    说明：硬拒绝表（格式化/删系统目录/关机）在代码里，优先级高于本表，
--          因此这里不放"更危险"的规则，只放"把某个工具抬到 CONFIRM"的例子。
-- ---------------------------------------------------------------------------
INSERT INTO `perm_rule`
(`id`, `subject`, `tool_name`, `pattern`, `level`, `entry_scope`, `priority`, `enabled`, `source`,
 `created_at`, `updated_at`)
VALUES ('0PERMRULE00000000000000001', '*', 'clipboard_set', '', 'ALLOW', 'ALL', 200, 1, 'BUILTIN',
        UTC_TIMESTAMP(3), UTC_TIMESTAMP(3)),
       ('0PERMRULE00000000000000002', '*', 'close_app', '(?i)^.*$', 'CONFIRM', 'ALL', 100, 1, 'BUILTIN',
        UTC_TIMESTAMP(3), UTC_TIMESTAMP(3));
