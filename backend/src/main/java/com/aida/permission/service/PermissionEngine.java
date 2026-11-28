package com.aida.permission.service;

import com.aida.permission.domain.BuiltinRules;
import com.aida.permission.domain.McpToolPolicy;
import com.aida.permission.domain.PermissionLevel;
import com.aida.permission.domain.PermissionMode;
import com.aida.permission.domain.ToolPolicy;
import com.aida.permission.store.PermRuleEntity;
import com.aida.permission.store.PermRuleMapper;
import com.baomidou.mybatisplus.core.toolkit.Wrappers;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.regex.Pattern;
import java.util.regex.PatternSyntaxException;

/**
 * 权限引擎——**唯一判定入口**（SPEC §8.1 / §8.4）。
 *
 * <p>判定顺序（不可重排）：</p>
 * <ol>
 *   <li>硬拒绝表（格式化/注册表/系统目录删除/关机 + MCP 高危工具）→ DENY，任何规则不可覆盖；</li>
 *   <li>DB 策略规则（tool + 正则/路径，按 priority 升序）→ 命中即返回；</li>
 *   <li>MCP 白名单（{@code aida.mcp.allow-tools}）→ ALLOW；</li>
 *   <li>工具默认级别（TOOL_POLICY）；bash 走命令分词 + 白名单，写操作走路径范围；</li>
 *   <li>未命中 → CONFIRM（保守默认）。</li>
 * </ol>
 *
 * <p>最后按<b>会话档位</b>（{@link PermissionMode}）收敛一次：档位只影响 CONFIRM，
 * 不影响 ALLOW/DENY。这样"规则"与"档位"是两个正交维度，排障时能分清是被谁拦的。</p>
 *
 * <p>规则缓存：读多写少，用 volatile 快照 + 写时失效，避免每次工具调用打一次库。</p>
 */
@Service
public class PermissionEngine {

    private static final Logger log = LoggerFactory.getLogger(PermissionEngine.class);

    private static final String WRITE_TOOLS = "write_file,edit_file";

    private final PermRuleMapper permRuleMapper;
    private final ObjectMapper objectMapper;
    private final McpToolPolicy mcpToolPolicy;

    private volatile List<CompiledRule> snapshot;

    public PermissionEngine(PermRuleMapper permRuleMapper, ObjectMapper objectMapper) {
        // 无 Spring 上下文（单测）时用空白名单：MCP 工具一律 CONFIRM，与线上默认一致
        this(permRuleMapper, objectMapper, McpToolPolicy.of(List.of()));
    }

    /**
     * Spring 走这个构造器（多构造器时必须显式标注，否则它去找无参构造）；
     * 上面那个两参的是给单测用的便捷入口。
     */
    @Autowired
    public PermissionEngine(PermRuleMapper permRuleMapper, ObjectMapper objectMapper,
                            McpToolPolicy mcpToolPolicy) {
        this.permRuleMapper = permRuleMapper;
        this.objectMapper = objectMapper;
        this.mcpToolPolicy = mcpToolPolicy;
    }

    /** 判定结果：级别 + 人类可读原因 + 命中的规则（排障用，不回前端明文规则）。 */
    public record Decision(PermissionLevel level, String reason, String ruleId, String source) {
    }

    public Decision decide(String toolName, Map<String, Object> input, String entry) {
        return decide(toolName, input, entry, PermissionMode.STRICT);
    }

    /** 带档位的判定：{@code mode} 只收敛 CONFIRM，见 {@link PermissionMode#apply}。 */
    public Decision decide(String toolName, Map<String, Object> input, String entry, PermissionMode mode) {
        return decide(toolName, input, entry, mode, List.of());
    }

    /**
     * 完整判定：档位 + 该 MCP server 自己的白名单。
     *
     * <p>{@code mcpAllow} 只对 {@code mcp__*} 工具有意义（来自 {@code mcp_server.allow_tools}），
     * 与配置里的全局白名单取并集；内置工具传空即可。</p>
     */
    public Decision decide(String toolName, Map<String, Object> input, String entry,
                           PermissionMode mode, java.util.Collection<String> mcpAllow) {
        Decision raw = decideRaw(toolName, input, entry, mcpAllow);
        PermissionMode effective = mode == null ? PermissionMode.STRICT : mode;
        PermissionLevel gated = effective.apply(raw.level());
        if (gated == raw.level()) {
            return raw;
        }
        log.info("会话档位生效：tool={} {} → {} mode={}", toolName, raw.level(), gated, effective);
        return new Decision(gated, raw.reason() + effective.reasonSuffix(), raw.ruleId(),
                "MODE_" + effective.name());
    }

    private Decision decideRaw(String toolName, Map<String, Object> input, String entry,
                               java.util.Collection<String> mcpAllow) {
        Map<String, Object> safeInput = input == null ? Map.of() : input;
        String command = asText(safeInput.get("command"));
        String path = asText(safeInput.get("path"));

        // 1) 硬拒绝：shell 命令 + MCP 高危工具（两处都只认内置表，规则改不了）
        if ("bash".equals(toolName)) {
            String hit = BuiltinRules.hardDenyBash(command);
            if (hit != null) {
                return new Decision(PermissionLevel.DENY, hit, null, "HARD_DENY");
            }
        }
        String mcpDeny = mcpToolPolicy.hardDeny(toolName);
        if (mcpDeny != null) {
            return new Decision(PermissionLevel.DENY, mcpDeny, null, "MCP_DENY");
        }

        // 2) DB 规则
        String probe = probeText(toolName, safeInput, command, path);
        for (CompiledRule rule : rules()) {
            if (!rule.matches(toolName, entry, probe)) {
                continue;
            }
            log.debug("权限规则命中：tool={} rule={} level={}", toolName, rule.id, rule.level);
            return new Decision(rule.level, "策略规则命中：" + rule.pattern, rule.id, rule.source);
        }

        // 3) MCP 白名单：点名的工具免确认（只读类，避免每次查询都弹窗）
        if (mcpToolPolicy.isAllowed(toolName, mcpAllow)) {
            return new Decision(PermissionLevel.ALLOW, "MCP 白名单工具，免确认", null, "MCP_ALLOW");
        }

        // 4) 工具默认级别
        BuiltinRules.Draft draft = defaultLevel(toolName, command, path);
        return new Decision(draft.level(), draft.reason(), null, "TOOL_POLICY");
    }

    private BuiltinRules.Draft defaultLevel(String toolName, String command, String path) {
        if ("bash".equals(toolName)) {
            return BuiltinRules.classifyBash(command);
        }
        if (WRITE_TOOLS.contains(toolName)) {
            return BuiltinRules.classifyWritePath(path, Path.of(System.getProperty("user.home")));
        }
        ToolPolicy.Decision policy = ToolPolicy.of(toolName);
        return new BuiltinRules.Draft(policy.level(), policy.reason());
    }

    private String probeText(String toolName, Map<String, Object> input, String command, String path) {
        if ("bash".equals(toolName)) {
            return command;
        }
        if (WRITE_TOOLS.contains(toolName)) {
            return path;
        }
        try {
            return objectMapper.writeValueAsString(input);
        } catch (Exception ex) {
            return String.valueOf(input);
        }
    }

    // ------------------------------------------------------------------ 规则装载

    /** 规则变更后调用（PUT /permissions/rules）。 */
    public void invalidate() {
        snapshot = null;
        log.info("权限规则缓存已失效，下次判定重新装载");
    }

    private List<CompiledRule> rules() {
        List<CompiledRule> current = snapshot;
        if (current != null) {
            return current;
        }
        List<PermRuleEntity> rows = permRuleMapper.selectList(
                Wrappers.<PermRuleEntity>lambdaQuery()
                        .eq(PermRuleEntity::getEnabled, true)
                        .orderByAsc(PermRuleEntity::getPriority));
        List<CompiledRule> compiled = new ArrayList<>(rows.size());
        for (PermRuleEntity row : rows) {
            compiled.add(CompiledRule.of(row));
        }
        snapshot = compiled;
        return compiled;
    }

    private static String asText(Object value) {
        return value == null ? "" : String.valueOf(value);
    }

    /** 编译后的规则：正则只编译一次，匹配失败不影响主流程（跳过该条并告警）。 */
    private record CompiledRule(String id, String toolName, String pattern, String entryScope,
                                PermissionLevel level, String source, Pattern regex) {

        static CompiledRule of(PermRuleEntity row) {
            Pattern pattern = null;
            String raw = row.getPattern();
            if (raw != null && !raw.isBlank()) {
                try {
                    pattern = Pattern.compile(raw);
                } catch (PatternSyntaxException ex) {
                    log.warn("权限规则正则非法，已跳过：id={} pattern={}", row.getId(), raw);
                    return new CompiledRule(row.getId(), row.getToolName(), raw, row.getEntryScope(),
                            PermissionLevel.parse(row.getLevel(), PermissionLevel.CONFIRM),
                            row.getSource(), null);
                }
            }
            return new CompiledRule(row.getId(), row.getToolName(), raw, row.getEntryScope(),
                    PermissionLevel.parse(row.getLevel(), PermissionLevel.CONFIRM),
                    row.getSource(), pattern);
        }

        boolean matches(String tool, String entry, String probe) {
            if (toolName != null && !toolName.isBlank() && !"*".equals(toolName) && !toolName.equals(tool)) {
                return false;
            }
            if (entryScope != null && !"ALL".equalsIgnoreCase(entryScope)
                    && entry != null && !entryScope.equalsIgnoreCase(entry)) {
                return false;
            }
            if (regex == null) {
                return pattern == null || pattern.isBlank();
            }
            return regex.matcher(probe == null ? "" : probe).find();
        }
    }

    /** 工具名 → 默认级别的只读视图（/api/v1/tools 用）。 */
    public Map<String, ToolPolicy.Decision> toolDefaults() {
        return ToolPolicy.all();
    }

    public String normalizeEntry(String entry) {
        return entry == null ? "WEB" : entry.toUpperCase(Locale.ROOT);
    }
}
