-- ============================================================================
-- V2：业务表软删除（SQLite 等价版）
--
-- 与 mysql/V2__soft_delete.sql 等价。SQLite 的 ALTER TABLE 一次只能加一列，
-- 且不支持 DROP COLUMN（引用该列之前），所以这里：
--   1. 逐条 ADD COLUMN；
--   2. 旧索引 DROP + 新索引 CREATE（SQLite 支持 DROP INDEX）。
--
-- 列语义与 MySQL 完全一致：del_status 0=正常 1=已删除；del_by 记录操作人。
-- ============================================================================

ALTER TABLE sys_user ADD COLUMN del_status INTEGER NOT NULL DEFAULT 0;
ALTER TABLE sys_user ADD COLUMN del_by TEXT NULL;
CREATE INDEX idx_sys_user_del_status ON sys_user (del_status);

ALTER TABLE chat_session ADD COLUMN del_status INTEGER NOT NULL DEFAULT 0;
ALTER TABLE chat_session ADD COLUMN del_by TEXT NULL;
DROP INDEX idx_chat_session_user;
CREATE INDEX idx_chat_session_user_del ON chat_session (user_id, del_status, last_message_at);

ALTER TABLE chat_message ADD COLUMN del_status INTEGER NOT NULL DEFAULT 0;
ALTER TABLE chat_message ADD COLUMN del_by TEXT NULL;
DROP INDEX idx_chat_message_session;
CREATE INDEX idx_chat_message_session_del ON chat_message (session_id, del_status, seq);

ALTER TABLE agent_run ADD COLUMN del_status INTEGER NOT NULL DEFAULT 0;
ALTER TABLE agent_run ADD COLUMN del_by TEXT NULL;
DROP INDEX idx_agent_run_session;
CREATE INDEX idx_agent_run_session_del ON agent_run (session_id, del_status, started_at);

ALTER TABLE perm_rule ADD COLUMN del_status INTEGER NOT NULL DEFAULT 0;
ALTER TABLE perm_rule ADD COLUMN del_by TEXT NULL;
DROP INDEX idx_perm_rule_lookup;
CREATE INDEX idx_perm_rule_lookup_del ON perm_rule (del_status, tool_name, priority);

ALTER TABLE model_provider ADD COLUMN del_status INTEGER NOT NULL DEFAULT 0;
ALTER TABLE model_provider ADD COLUMN del_by TEXT NULL;
DROP INDEX idx_model_provider_purpose;
CREATE INDEX idx_model_provider_purpose_del ON model_provider (del_status, purpose, enabled);
