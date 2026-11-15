package com.aida.permission.service;

import com.aida.permission.domain.BuiltinRules;
import com.aida.permission.domain.PermissionLevel;
import com.aida.permission.domain.ToolPolicy;
import com.aida.permission.store.PermRuleEntity;
import com.aida.permission.store.PermRuleMapper;
import com.baomidou.mybatisplus.core.toolkit.Wrappers;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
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
 *   <li>硬拒绝表（格式化/注册表/系统目录删除/关机）→ DENY，任何规则不可覆盖；</li>
 *   <li>DB 策略规则（tool + 正则/路径，按 priority 升序）→ 命中即返回；</li>
 *   <li>工具默认级别（TOOL_POLICY）；bash 走命令分词 + 白名单，写操作走路径范围；</li>
 *   <li>未命中 → CONFIRM（保守默认）。</li>
 * </ol>
 *
 * <p>规则缓存：读多写少，用 volatile 快照 + 写时失效，避免每次工具调用打一次库。</p>
 */
@Service
public class PermissionEngine {

    private static final Logger log = LoggerFactory.getLogger(PermissionEngine.class);

    private static final String WRITE_TOOLS = "write_file,edit_file";

    private final PermRuleMapper permRuleMapper;
    private final ObjectMapper objectMapper;

    private volatile List<CompiledRule> snapshot;

    public PermissionEngine(PermRuleMapper permRuleMapper, ObjectMapper objectMapper) {
        this.permRuleMapper = permRuleMapper;
        this.objectMapper = objectMapper;
    }

    /** 判定结果：级别 + 人类可读原因 + 命中的规则（排障用，不回前端明文规则）。 */
    public record Decision(PermissionLevel level, String reason, String ruleId, String source) {
    }

    public Decision decide(String toolName, Map<String, Object> input, String entry) {
        Map<String, Object> safeInput = input == null ? Map.of() : input;
        String command = asText(safeInput.get("command"));
        String path = asText(safeInput.get("path"));

        // 1) 硬拒绝：只对 shell 命令生效（路径类的越权由第 3 步的 CONFIRM 兜住）
        if ("bash".equals(toolName)) {
            String hit = BuiltinRules.hardDenyBash(command);
            if (hit != null) {
                return new Decision(PermissionLevel.DENY, hit, null, "HARD_DENY");
            }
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

        // 3) 工具默认级别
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
