-- ============================================================================
-- V3：M1 运行时（SQLite 等价版）
--
-- 与 mysql/V3__m1_agent_runtime.sql 等价：
--   1. agent_run.heartbeat_at
--   2. approval_request.entry
--   3. perm_rule 两条种子规则
--
-- UTC_TIMESTAMP(3) 在 SQLite 里用 strftime('%Y-%m-%d %H:%M:%f','now')：
-- 该函数返回的 'now' 就是 UTC（与 MySQL 的 UTC_TIMESTAMP 语义一致）。
-- ============================================================================

ALTER TABLE agent_run ADD COLUMN heartbeat_at TEXT NULL;
CREATE INDEX idx_agent_run_heartbeat ON agent_run (status, heartbeat_at);

ALTER TABLE approval_request ADD COLUMN entry TEXT NOT NULL DEFAULT 'WEB';
CREATE INDEX idx_approval_tool_call ON approval_request (run_id, tool_call_id);

INSERT INTO perm_rule
(id, subject, tool_name, pattern, level, entry_scope, priority, enabled, source,
 created_at, updated_at)
VALUES ('0PERMRULE00000000000000001', '*', 'clipboard_set', '', 'ALLOW', 'ALL', 200, 1, 'BUILTIN',
        strftime('%Y-%m-%d %H:%M:%f', 'now'), strftime('%Y-%m-%d %H:%M:%f', 'now')),
       ('0PERMRULE00000000000000002', '*', 'close_app', '(?i)^.*$', 'CONFIRM', 'ALL', 100, 1, 'BUILTIN',
        strftime('%Y-%m-%d %H:%M:%f', 'now'), strftime('%Y-%m-%d %H:%M:%f', 'now'));
