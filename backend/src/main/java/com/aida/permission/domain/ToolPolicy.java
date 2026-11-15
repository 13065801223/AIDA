package com.aida.permission.domain;

import java.util.Map;

/**
 * 工具默认级别（SPEC §8.1 判定顺序第 3 步）。
 *
 * <p>与 agent 侧 {@code aida_agent/policy/builtin.py} 的 TOOL_POLICY 逐条对齐；
 * 未列出的工具一律 CONFIRM（保守默认）。</p>
 */
public final class ToolPolicy {

    private static final Map<String, Decision> DEFAULTS = Map.ofEntries(
            Map.entry("read_file", new Decision(PermissionLevel.ALLOW, "读取文件")),
            Map.entry("glob", new Decision(PermissionLevel.ALLOW, "查找文件")),
            Map.entry("list_dir", new Decision(PermissionLevel.ALLOW, "列出目录")),
            Map.entry("clipboard_get", new Decision(PermissionLevel.ALLOW, "读取剪贴板")),
            Map.entry("clipboard_set", new Decision(PermissionLevel.ALLOW, "写剪贴板（瞬时可逆）")),
            Map.entry("open_app", new Decision(PermissionLevel.ALLOW, "打开应用")),
            Map.entry("close_app", new Decision(PermissionLevel.CONFIRM, "结束进程")),
            Map.entry("system_info", new Decision(PermissionLevel.ALLOW, "查询系统信息"))
    );

    private ToolPolicy() {
    }

    public static Decision of(String toolName) {
        Decision decision = DEFAULTS.get(toolName);
        return decision != null ? decision : new Decision(PermissionLevel.CONFIRM, "未归档工具 " + toolName);
    }

    /** 工具清单（供 /api/v1/tools 展示"当前策略级别"）。 */
    public static Map<String, Decision> all() {
        return DEFAULTS;
    }

    public record Decision(PermissionLevel level, String reason) {
    }
}
