-- ============================================================================
-- V11：多用户 RBAC + 记忆可观测（SQLite 等价版）
--
-- 与 mysql/V11__m5_rbac_sandbox_memory.sql 等价，差异只有函数：
--   CONCAT('rp_admin_', SUBSTRING(id, 6))  ->  'rp_admin_' || substr(id, 6)
--   NOW(3)                                 ->  strftime('%Y-%m-%d %H:%M:%f','now')
--
-- 参考数据（权限点 / 角色权限）用固定 id，保证多环境结果一致。
-- ============================================================================

CREATE TABLE sys_permission
(
    id         TEXT NOT NULL,
    code       TEXT NOT NULL,
    name       TEXT NOT NULL DEFAULT '',
    module     TEXT NOT NULL DEFAULT '',
    created_at TEXT NOT NULL,
    PRIMARY KEY (id)
);

CREATE UNIQUE INDEX uk_sys_permission_code ON sys_permission (code);
CREATE INDEX idx_sys_permission_module ON sys_permission (module);

CREATE TABLE sys_role_permission
(
    id              TEXT NOT NULL,
    role            TEXT NOT NULL,
    permission_code TEXT NOT NULL,
    created_at      TEXT NOT NULL,
    PRIMARY KEY (id)
);

CREATE UNIQUE INDEX uk_role_permission ON sys_role_permission (role, permission_code);
CREATE INDEX idx_role_permission_role ON sys_role_permission (role);

INSERT INTO sys_permission (id, code, name, module, created_at)
VALUES ('perm_model_read', 'model:read', '查看模型配置', 'model', strftime('%Y-%m-%d %H:%M:%f', 'now')),
       ('perm_model_write', 'model:write', '新增/修改/删除模型', 'model', strftime('%Y-%m-%d %H:%M:%f', 'now')),
       ('perm_permission_read', 'permission:read', '查看权限规则', 'permission', strftime('%Y-%m-%d %H:%M:%f', 'now')),
       ('perm_permission_write', 'permission:write', '修改权限规则与审批', 'permission', strftime('%Y-%m-%d %H:%M:%f', 'now')),
       ('perm_audit_read', 'audit:read', '查看审计日志', 'audit', strftime('%Y-%m-%d %H:%M:%f', 'now')),
       ('perm_channel_read', 'channel:read', '查看渠道配置', 'channel', strftime('%Y-%m-%d %H:%M:%f', 'now')),
       ('perm_channel_write', 'channel:write', '修改渠道与白名单', 'channel', strftime('%Y-%m-%d %H:%M:%f', 'now')),
       ('perm_mcp_read', 'mcp:read', '查看 MCP 服务', 'mcp', strftime('%Y-%m-%d %H:%M:%f', 'now')),
       ('perm_mcp_write', 'mcp:write', '增删改 MCP 服务（会在本机起进程）', 'mcp', strftime('%Y-%m-%d %H:%M:%f', 'now')),
       ('perm_skill_read', 'skill:read', '查看技能', 'skill', strftime('%Y-%m-%d %H:%M:%f', 'now')),
       ('perm_skill_write', 'skill:write', '上传/编辑/删除技能', 'skill', strftime('%Y-%m-%d %H:%M:%f', 'now')),
       ('perm_user_read', 'user:read', '查看账号列表', 'user', strftime('%Y-%m-%d %H:%M:%f', 'now')),
       ('perm_user_write', 'user:write', '新增/修改/停用账号', 'user', strftime('%Y-%m-%d %H:%M:%f', 'now')),
       ('perm_memory_read', 'memory:read', '查看长期记忆与压缩记录', 'memory', strftime('%Y-%m-%d %H:%M:%f', 'now')),
       ('perm_memory_write', 'memory:write', '删除/固定长期记忆', 'memory', strftime('%Y-%m-%d %H:%M:%f', 'now')),
       ('perm_knowledge_read', 'knowledge:read', '查看知识库', 'knowledge', strftime('%Y-%m-%d %H:%M:%f', 'now')),
       ('perm_knowledge_write', 'knowledge:write', '上传/删除知识库文档', 'knowledge', strftime('%Y-%m-%d %H:%M:%f', 'now')),
       ('perm_schedule_read', 'schedule:read', '查看定时任务', 'schedule', strftime('%Y-%m-%d %H:%M:%f', 'now')),
       ('perm_schedule_write', 'schedule:write', '新建/修改定时任务', 'schedule', strftime('%Y-%m-%d %H:%M:%f', 'now')),
       ('perm_run_read', 'run:read', '查看运行记录', 'run', strftime('%Y-%m-%d %H:%M:%f', 'now'));

INSERT INTO sys_role_permission (id, role, permission_code, created_at)
SELECT 'rp_admin_' || substr(id, 6), 'ADMIN', code, strftime('%Y-%m-%d %H:%M:%f', 'now')
FROM sys_permission;

INSERT INTO sys_role_permission (id, role, permission_code, created_at)
VALUES ('rp_user_model_read', 'USER', 'model:read', strftime('%Y-%m-%d %H:%M:%f', 'now')),
       ('rp_user_permission_read', 'USER', 'permission:read', strftime('%Y-%m-%d %H:%M:%f', 'now')),
       ('rp_user_channel_read', 'USER', 'channel:read', strftime('%Y-%m-%d %H:%M:%f', 'now')),
       ('rp_user_mcp_read', 'USER', 'mcp:read', strftime('%Y-%m-%d %H:%M:%f', 'now')),
       ('rp_user_skill_read', 'USER', 'skill:read', strftime('%Y-%m-%d %H:%M:%f', 'now')),
       ('rp_user_skill_write', 'USER', 'skill:write', strftime('%Y-%m-%d %H:%M:%f', 'now')),
       ('rp_user_memory_read', 'USER', 'memory:read', strftime('%Y-%m-%d %H:%M:%f', 'now')),
       ('rp_user_memory_write', 'USER', 'memory:write', strftime('%Y-%m-%d %H:%M:%f', 'now')),
       ('rp_user_knowledge_read', 'USER', 'knowledge:read', strftime('%Y-%m-%d %H:%M:%f', 'now')),
       ('rp_user_knowledge_write', 'USER', 'knowledge:write', strftime('%Y-%m-%d %H:%M:%f', 'now')),
       ('rp_user_schedule_read', 'USER', 'schedule:read', strftime('%Y-%m-%d %H:%M:%f', 'now')),
       ('rp_user_schedule_write', 'USER', 'schedule:write', strftime('%Y-%m-%d %H:%M:%f', 'now')),
       ('rp_user_run_read', 'USER', 'run:read', strftime('%Y-%m-%d %H:%M:%f', 'now'));

ALTER TABLE agent_memory ADD COLUMN pinned INTEGER NOT NULL DEFAULT 0;
ALTER TABLE agent_memory ADD COLUMN pinned_at TEXT NULL;
CREATE INDEX idx_agent_memory_user_kind ON agent_memory (user_id, del_status, kind, created_at);

CREATE TABLE compaction_event
(
    id               TEXT NOT NULL,
    user_id          TEXT NOT NULL,
    session_id       TEXT NULL,
    run_id           TEXT NOT NULL,
    layer            INTEGER NOT NULL DEFAULT 0,
    trigger_reason   TEXT NOT NULL DEFAULT 'TOKEN_RATIO',
    before_messages  INTEGER NOT NULL DEFAULT 0,
    after_messages   INTEGER NOT NULL DEFAULT 0,
    dropped_messages INTEGER NOT NULL DEFAULT 0,
    tokens_before    INTEGER NOT NULL DEFAULT 0,
    tokens_after     INTEGER NOT NULL DEFAULT 0,
    window_tokens    INTEGER NOT NULL DEFAULT 0,
    transcript_path  TEXT NOT NULL DEFAULT '',
    dropped_json     TEXT NULL,
    task_card        TEXT NULL,
    created_at       TEXT NOT NULL,
    PRIMARY KEY (id)
);

CREATE INDEX idx_compaction_event_user ON compaction_event (user_id, created_at);
CREATE INDEX idx_compaction_event_session ON compaction_event (session_id, created_at);
CREATE INDEX idx_compaction_event_run ON compaction_event (run_id);

ALTER TABLE chat_session ADD COLUMN task_card TEXT NULL;
ALTER TABLE chat_session ADD COLUMN task_card_at TEXT NULL;
