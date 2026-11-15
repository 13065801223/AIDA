-- ============================================================================
-- V2：业务表软删除（逻辑删除）改造
--
-- 对应条款
--   · SPEC §6.1 业务表 + 双方言红线（本次新增「删除」一条）
--   · ADR docs/adr/0002-soft-delete-and-db-accounts.md
--
-- 背景
--   业务表一律只做逻辑删除：del_status 标记 + del_by 记录操作人，物理行永不删。
--   先落 DDL，是因为迁移一旦上线就不好补列；实体层的 @TableLogic 随各 feature 落地。
--   archived（归档）与 del_status（删除）是两个独立维度，本脚本不合并它们。
--
-- 不可回滚原因（为什么没有对应的 undo）
--   1) Flyway 采用前向迁移，本仓库不引入 undo 脚本（避免两套结构真相）；
--   2) 一旦应用写过 del_status=1 的行，回滚结构会直接丢掉"谁删了什么"的语义；
--   3) 桌面版（SQLite）不支持 DROP COLUMN，回滚只能重建表，风险高于收益。
--   需要撤销时请新增 V{n} 做反向 DDL，并同步 ADR。
--
-- 影响行数估算
--   · 只加列、不改既有列：新增列均带默认值，MySQL 8 走 INSTANT/INPLACE，不重写数据行；
--   · 索引：每表 1 个旧索引 DROP + 1 个新索引 ADD，需重建该索引（不是重建表）；
--   · 当前 dev 库：6 表合计 < 100 行，预计 < 1s；
--   · 预估 server 版 10 万行内 < 3s；超过 100 万行请改用 pt-online-schema-change。
-- ============================================================================

-- ---------------------------------------------------------------------------
-- 1. 账号：保留 uk(username)，只加过滤用索引
--    账号名不复用，因此不做 (username, del_status) 复合唯一
-- ---------------------------------------------------------------------------
ALTER TABLE `sys_user`
    ADD COLUMN `del_status` TINYINT(1) NOT NULL DEFAULT 0 COMMENT '0=正常 1=已删除',
    ADD COLUMN `del_by` VARCHAR(26) NULL COMMENT '删除人 user_id，系统触发写 SYSTEM',
    ADD KEY `idx_sys_user_del_status` (`del_status`);

-- ---------------------------------------------------------------------------
-- 2. 会话
-- ---------------------------------------------------------------------------
ALTER TABLE `chat_session`
    ADD COLUMN `del_status` TINYINT(1) NOT NULL DEFAULT 0 COMMENT '0=正常 1=已删除',
    ADD COLUMN `del_by` VARCHAR(26) NULL COMMENT '删除人 user_id，系统触发写 SYSTEM',
    DROP INDEX `idx_chat_session_user`,
    ADD KEY `idx_chat_session_user_del` (`user_id`, `del_status`, `last_message_at`);

-- ---------------------------------------------------------------------------
-- 3. 消息
-- ---------------------------------------------------------------------------
ALTER TABLE `chat_message`
    ADD COLUMN `del_status` TINYINT(1) NOT NULL DEFAULT 0 COMMENT '0=正常 1=已删除',
    ADD COLUMN `del_by` VARCHAR(26) NULL COMMENT '删除人 user_id，系统触发写 SYSTEM',
    DROP INDEX `idx_chat_message_session`,
    ADD KEY `idx_chat_message_session_del` (`session_id`, `del_status`, `seq`);

-- ---------------------------------------------------------------------------
-- 4. Run
-- ---------------------------------------------------------------------------
ALTER TABLE `agent_run`
    ADD COLUMN `del_status` TINYINT(1) NOT NULL DEFAULT 0 COMMENT '0=正常 1=已删除',
    ADD COLUMN `del_by` VARCHAR(26) NULL COMMENT '删除人 user_id，系统触发写 SYSTEM',
    DROP INDEX `idx_agent_run_session`,
    ADD KEY `idx_agent_run_session_del` (`session_id`, `del_status`, `started_at`);

-- ---------------------------------------------------------------------------
-- 5. 权限规则
-- ---------------------------------------------------------------------------
ALTER TABLE `perm_rule`
    ADD COLUMN `del_status` TINYINT(1) NOT NULL DEFAULT 0 COMMENT '0=正常 1=已删除',
    ADD COLUMN `del_by` VARCHAR(26) NULL COMMENT '删除人 user_id，系统触发写 SYSTEM',
    DROP INDEX `idx_perm_rule_lookup`,
    ADD KEY `idx_perm_rule_lookup_del` (`del_status`, `tool_name`, `priority`);

-- ---------------------------------------------------------------------------
-- 6. 模型供应商
-- ---------------------------------------------------------------------------
ALTER TABLE `model_provider`
    ADD COLUMN `del_status` TINYINT(1) NOT NULL DEFAULT 0 COMMENT '0=正常 1=已删除',
    ADD COLUMN `del_by` VARCHAR(26) NULL COMMENT '删除人 user_id，系统触发写 SYSTEM',
    DROP INDEX `idx_model_provider_purpose`,
    ADD KEY `idx_model_provider_purpose_del` (`del_status`, `purpose`, `enabled`);

-- ---------------------------------------------------------------------------
-- 明确不做的表（证据类，永不删除；这里只记录理由，不产生 DDL）
--   sys_refresh_token  已用 revoked 表达失效，无需软删
--   run_event          事件流证据，按 30 天保留期物理清理（白名单例外之一）
--   tool_call          工具执行证据
--   approval_request   审批证据，靠 status/expires_at 表达生命周期
--   audit_log          审计证据，只归档不删除
-- ---------------------------------------------------------------------------
