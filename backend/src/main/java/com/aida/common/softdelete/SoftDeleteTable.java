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
    BG_TASK("bg_task");

    private final String tableName;

    SoftDeleteTable(String tableName) {
        this.tableName = tableName;
    }

    public String tableName() {
        return tableName;
    }
}
