package com.aida.common.softdelete;

/**
 * 允许软删除的表白名单（ADR-0002）。
 *
 * <p>只枚举、不接受字符串入参：SQL 里的表名来自这里，永远不可能被外部输入污染。
 * 新增表要软删时，先加迁移列，再在这里登记。</p>
 */
public enum SoftDeleteTable {

    SYS_USER("sys_user"),
    CHAT_SESSION("chat_session"),
    CHAT_MESSAGE("chat_message"),
    AGENT_RUN("agent_run"),
    PERM_RULE("perm_rule"),
    MODEL_PROVIDER("model_provider"),
    // M2：定时任务可删；todo 条目随清单移除而软删（保留轨迹）
    SCHEDULED_TASK("scheduled_task"),
    AGENT_TODO("agent_todo"),
    BG_TASK("bg_task"),
    // M3：上传文件、文档、切片、记忆都可以被用户删；删＝标记，不抹历史
    FILE_OBJECT("file_object"),
    KB_DOCUMENT("kb_document"),
    KB_CHUNK("kb_chunk"),
    AGENT_MEMORY("agent_memory"),
    // M5：外部工具与技能都是"账号资产"，删＝下架，历史保留（排障要看"他当时装了什么"）
    MCP_SERVER("mcp_server"),
    SKILL("skill");

    private final String tableName;

    SoftDeleteTable(String tableName) {
        this.tableName = tableName;
    }

    public String tableName() {
        return tableName;
    }
}
