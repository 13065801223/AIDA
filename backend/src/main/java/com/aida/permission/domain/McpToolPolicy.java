package com.aida.permission.domain;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.regex.Pattern;

/**
 * 外部 MCP 工具的默认策略（M5-P2）。
 *
 * <p>MCP 工具是"别人写的代码跑在用户机器上"，与内置工具的风险模型不同：
 * 我们既不知道它的实现，也不知道它会不会顺手删文件。所以：</p>
 *
 * <ol>
 *   <li><b>内置 deny 表</b>：按工具名语义拦截高危动作（删除/执行/关机/读环境变量），
 *       命中即 DENY，<b>任何 perm_rule 都改不了</b>——与 SPEC §8.1 第 1 步同级；</li>
 *   <li><b>白名单</b>：配置项 {@code aida.mcp.allow-tools} 里点名的工具默认 ALLOW
 *       （只读类，如文档检索），避免每次查询都弹窗；</li>
 *   <li><b>其余一律 CONFIRM</b>：与"未归档工具保守默认"一致。</li>
 * </ol>
 *
 * <p>为什么白名单不做成"规则表里的一条"：规则表是用户运行期可改的，
 * 而"哪些外部工具可以免确认"属于部署决策（谁知道这个 server 是干什么的），
 * 放在配置里才能随安装包一起审阅。</p>
 */
@Component
public class McpToolPolicy {

    private static final Logger log = LoggerFactory.getLogger(McpToolPolicy.class);

    /** 工具名前缀：与 agent 侧 {@code aida_agent/mcp/tool.py} 必须一致。 */
    public static final String PREFIX = "mcp__";

    /**
     * 高危语义前缀。刻意只覆盖"不可逆"与"提权"两类，不做宽泛匹配——
     * 判太宽会让 MCP 全部工具都变成 DENY，等于没接。
     */
    private static final Pattern HIGH_RISK = Pattern.compile(
            "(?i)^(delete|remove|drop|truncate|purge|unlink|rm|"
                    + "exec|execute|shell|spawn|eval|subprocess|"
                    + "shutdown|reboot|format|kill|terminate|"
                    + "getenv|printenv|readenv|env_dump|dump_env)");

    private final List<String> allowPatterns;

    public McpToolPolicy(@Value("${aida.mcp.allow-tools:}") String allowTools) {
        this.allowPatterns = split(allowTools);
        if (!allowPatterns.isEmpty()) {
            log.info("MCP 白名单工具 {} 条：{}", allowPatterns.size(), allowPatterns);
        }
    }

    /** 仅供单测/无 Spring 上下文使用。 */
    public static McpToolPolicy of(List<String> patterns) {
        return new McpToolPolicy(patterns == null ? "" : String.join(",", patterns));
    }

    public static boolean isMcpTool(String toolName) {
        return toolName != null && toolName.startsWith(PREFIX);
    }

    /**
     * 取工具名里"server 之后的动作名"，用于高危语义匹配。
     * {@code mcp__context7__delete-item} → {@code delete-item}。
     */
    public static String actionOf(String toolName) {
        if (!isMcpTool(toolName)) {
            return "";
        }
        int index = toolName.lastIndexOf("__");
        String tail = index >= 0 ? toolName.substring(index + 2) : toolName.substring(PREFIX.length());
        return tail.toLowerCase(Locale.ROOT);
    }

    /**
     * 语义匹配前先去掉 ``-`` 与 ``_``：MCP 工具的命名风格不统一，
     * 同一个动作可能叫 ``get-env``、``get_env`` 或 ``getEnv``——
     * 只按一种写法匹配，换个 server 就漏判了。
     */
    private static String normalize(String action) {
        return action.replace("-", "").replace("_", "").toLowerCase(Locale.ROOT);
    }

    /** 内置 deny 表：命中的工具永远拒绝，返回原因；未命中返回 null。 */
    public String hardDeny(String toolName) {
        if (!isMcpTool(toolName)) {
            return null;
        }
        String action = actionOf(toolName);
        if (HIGH_RISK.matcher(normalize(action)).find()) {
            return "MCP 高危工具（" + action + "）不允许执行：外部工具的动作不可审计，按内置 deny 表硬拒";
        }
        return null;
    }

    /**
     * 白名单命中则返回 true（免确认），否则 false（走 CONFIRM）。
     *
     * <p>M5-P2 续：白名单从配置搬到了 {@code mcp_server.allow_tools}，所以这里要能
     * 接收"这一次判定所属 server 的模式列表"。{@code extra} 与静态配置是**并集**：
     * 部署级文件 server 继续用 {@code AIDA_MCP_ALLOW_TOOLS}，账号级 server 用自己行上的值。</p>
     *
     * <p>匹配前两边都做 {@link #normalize}（去 ``-``/``_``、转小写），所以
     * ``context7__resolve-library-id``、``context7__resolve_library_id`` 与
     * ``resolve-library-id`` 三种写法等价。通配只支持尾部 ``*``。</p>
     */
    public boolean isAllowed(String toolName) {
        return isAllowed(toolName, List.of());
    }

    public boolean isAllowed(String toolName, java.util.Collection<String> extra) {
        if (!isMcpTool(toolName)) {
            return false;
        }
        boolean hasExtra = extra != null && !extra.isEmpty();
        if (allowPatterns.isEmpty() && !hasExtra) {
            return false;
        }
        String action = normalize(actionOf(toolName));
        // 去掉 mcp__ 前缀后是 "<server>__<action>"，同样归一化
        String body = normalize(toolName.substring(PREFIX.length()));

        java.util.List<String> all = new ArrayList<>(allowPatterns);
        if (hasExtra) {
            all.addAll(extra);
        }
        for (String pattern : all) {
            if (pattern == null || pattern.isBlank()) {
                continue;
            }
            String value = normalize(pattern);
            if (value.endsWith("*")) {
                String head = value.substring(0, value.length() - 1);
                if (!head.isEmpty() && (action.startsWith(head) || body.startsWith(head))) {
                    return true;
                }
            } else if (value.equals(action) || value.equals(body)) {
                return true;
            }
        }
        return false;
    }

    private static List<String> split(String raw) {
        List<String> values = new ArrayList<>();
        if (raw == null || raw.isBlank()) {
            return values;
        }
        for (String item : raw.split(",")) {
            String trimmed = item.trim();
            if (!trimmed.isEmpty()) {
                values.add(trimmed);
            }
        }
        return values;
    }

    /** 供 /api/v1/tools 展示"当前白名单"。 */
    public List<String> allowPatterns() {
        return List.copyOf(allowPatterns);
    }
}
