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
            Map.entry("system_info", new Decision(PermissionLevel.ALLOW, "查询系统信息")),
            // M2：清单只改 agent 状态；bash_output 只读日志
            Map.entry("todo_write", new Decision(PermissionLevel.ALLOW, "会话内任务清单（只改 agent 状态）")),
            Map.entry("bash_output", new Decision(PermissionLevel.ALLOW, "读取后台命令输出")),
            // 浏览器：导航/读取/截图放行；点击与填写会触发提交，必须确认
            Map.entry("browser_open", new Decision(PermissionLevel.ALLOW, "打开网页")),
            Map.entry("browser_goto", new Decision(PermissionLevel.ALLOW, "网页跳转")),
            Map.entry("browser_extract", new Decision(PermissionLevel.ALLOW, "读取网页正文")),
            Map.entry("browser_screenshot", new Decision(PermissionLevel.ALLOW, "网页截图")),
            Map.entry("browser_close", new Decision(PermissionLevel.ALLOW, "关闭浏览器")),
            Map.entry("browser_click", new Decision(PermissionLevel.CONFIRM, "点击网页元素（可能触发提交/下单/发送）")),
            Map.entry("browser_fill", new Decision(PermissionLevel.CONFIRM, "填写网页表单（可能包含账号密码）")),
            // M5：读本机技能手册，只读且不触发外部动作
            Map.entry("load_skill", new Decision(PermissionLevel.ALLOW, "读取技能说明（只读）"))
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
