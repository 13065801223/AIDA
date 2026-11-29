package com.aida.rbac;

/**
 * 权限点常量（SPEC §8.3）。
 *
 * <p>为什么要有这个类：{@code @PreAuthorize("hasAuthority('model:write')")} 里的字符串
 * 没有任何编译期保护，写错一个字母的后果是"接口永远 403"或更糟——"永远放行"
 * （如果写成 ROLE_ 前缀）。集中在一处 + {@code PermissionCatalogTest} 对着迁移脚本
 * 逐个校验，才算把这条约束钉住。</p>
 *
 * <p>命名 {@code module:action}；模块与迁移脚本 {@code sys_permission.module} 对齐。</p>
 */
public final class PermissionCode {

    // 模型配置：read 给所有登录用户（聊天页要选模型），write 只在 ADMIN
    public static final String MODEL_READ = "model:read";
    public static final String MODEL_WRITE = "model:write";

    // 权限规则：看一眼可以，改判定规则不行
    public static final String PERMISSION_READ = "permission:read";
    public static final String PERMISSION_WRITE = "permission:write";

    // 审计：全局视角，ADMIN 专属
    public static final String AUDIT_READ = "audit:read";

    // 渠道（远程入口）：改白名单等于改"谁能指挥这台机器"
    public static final String CHANNEL_READ = "channel:read";
    public static final String CHANNEL_WRITE = "channel:write";

    // MCP：write 会在宿主机拉起进程，与执行权同级
    public static final String MCP_READ = "mcp:read";
    public static final String MCP_WRITE = "mcp:write";

    // 技能：纯文本，账号级资产，用户可以自己管
    public static final String SKILL_READ = "skill:read";
    public static final String SKILL_WRITE = "skill:write";

    // 账号管理
    public static final String USER_READ = "user:read";
    public static final String USER_WRITE = "user:write";

    // 记忆与压缩记录
    public static final String MEMORY_READ = "memory:read";
    public static final String MEMORY_WRITE = "memory:write";

    // 知识库
    public static final String KNOWLEDGE_READ = "knowledge:read";
    public static final String KNOWLEDGE_WRITE = "knowledge:write";

    // 定时任务
    public static final String SCHEDULE_READ = "schedule:read";
    public static final String SCHEDULE_WRITE = "schedule:write";

    // 运行记录
    public static final String RUN_READ = "run:read";

    private PermissionCode() {
    }

    /** 迁移脚本里必须存在的全部权限点（测试用，避免代码与数据两头漂移）。 */
    public static final String[] ALL = {
            MODEL_READ, MODEL_WRITE,
            PERMISSION_READ, PERMISSION_WRITE,
            AUDIT_READ,
            CHANNEL_READ, CHANNEL_WRITE,
            MCP_READ, MCP_WRITE,
            SKILL_READ, SKILL_WRITE,
            USER_READ, USER_WRITE,
            MEMORY_READ, MEMORY_WRITE,
            KNOWLEDGE_READ, KNOWLEDGE_WRITE,
            SCHEDULE_READ, SCHEDULE_WRITE,
            RUN_READ
    };
}
