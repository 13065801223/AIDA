package com.aida.permission;

import com.aida.permission.domain.McpToolPolicy;
import com.aida.permission.domain.PermissionLevel;
import com.aida.permission.domain.PermissionMode;
import com.aida.permission.service.PermissionEngine;
import com.aida.permission.store.PermRuleEntity;
import com.aida.permission.store.PermRuleMapper;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.mockito.Mockito;

import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.when;

/**
 * M5-P1/P2 判定链：会话档位收敛 + MCP 工具的 deny/白名单/默认。
 *
 * <p>这里锁死三条不能退让的语义：</p>
 * <ol>
 *   <li>档位只动 CONFIRM——DENY 不能被 TRUSTED 放宽；</li>
 *   <li>MCP 高危工具与 bash 硬拒绝同级，perm_rule 改不了；</li>
 *   <li>MCP 普通工具默认 CONFIRM，白名单才 ALLOW。</li>
 * </ol>
 */
class PermissionModeGateTest {

    private PermissionEngine engine(List<PermRuleEntity> rules, List<String> allowTools) {
        PermRuleMapper mapper = Mockito.mock(PermRuleMapper.class);
        when(mapper.selectList(any())).thenReturn(rules == null ? List.of() : rules);
        return new PermissionEngine(mapper, new ObjectMapper(), McpToolPolicy.of(allowTools));
    }

    // ------------------------------------------------------------------ 档位

    @ParameterizedTest(name = "{0} + {1} -> {2}")
    @CsvSource({
            // 档位只看 CONFIRM：ALLOW 还是 ALLOW，DENY 还是 DENY
            "ALLOW,STRICT,ALLOW",
            "ALLOW,TRUSTED,ALLOW",
            "ALLOW,READONLY,ALLOW",
            "DENY,STRICT,DENY",
            "DENY,TRUSTED,DENY",
            "DENY,READONLY,DENY",
            "CONFIRM,STRICT,CONFIRM",
            "CONFIRM,TRUSTED,ALLOW",
            "CONFIRM,READONLY,DENY"
    })
    @DisplayName("档位 × 级别 的收敛表")
    void modeGateTable(String level, String mode, String expected) {
        assertThat(PermissionMode.valueOf(mode).apply(PermissionLevel.valueOf(level)).name())
                .isEqualTo(expected);
    }

    @Test
    @DisplayName("非法档位值退回 STRICT（安全方向退让）")
    void illegalModeFallsBackToStrict() {
        assertThat(PermissionMode.parse("whatever")).isEqualTo(PermissionMode.STRICT);
        assertThat(PermissionMode.parse(null)).isEqualTo(PermissionMode.STRICT);
        assertThat(PermissionMode.parse(" readOnly ")).isEqualTo(PermissionMode.READONLY);
    }

    @Test
    @DisplayName("TRUSTED 下 CONFIRM 工具直接放行，并在 source 里标明是档位放过的")
    void trustedTurnsConfirmIntoAllow() {
        PermissionEngine engine = engine(null, null);
        PermissionEngine.Decision decision = engine.decide("close_app",
                Map.of("name_or_pid", "notepad"), "WEB", PermissionMode.TRUSTED);

        assertThat(decision.level()).isEqualTo(PermissionLevel.ALLOW);
        assertThat(decision.source()).isEqualTo("MODE_TRUSTED");
        assertThat(decision.reason()).contains("TRUSTED");
    }

    @Test
    @DisplayName("READONLY 下 CONFIRM 工具直接拒绝，且原因能被人读懂")
    void readonlyTurnsConfirmIntoDeny() {
        PermissionEngine engine = engine(null, null);
        PermissionEngine.Decision decision = engine.decide("write_file",
                Map.of("path", "C:/Windows/System32/drivers/etc/hosts", "content", "x"),
                "WEB", PermissionMode.READONLY);

        assertThat(decision.level()).isEqualTo(PermissionLevel.DENY);
        assertThat(decision.source()).isEqualTo("MODE_READONLY");
        assertThat(decision.reason()).contains("READONLY");
    }

    @Test
    @DisplayName("READONLY 不会把 ALLOW 也拒掉：只读会话仍能干活")
    void readonlyKeepsAllow() {
        PermissionEngine engine = engine(null, null);
        assertThat(engine.decide("list_dir", Map.of("path", "."), "WEB", PermissionMode.READONLY).level())
                .isEqualTo(PermissionLevel.ALLOW);
    }

    @Test
    @DisplayName("READONLY 也不会放宽硬拒绝")
    void readonlyKeepsHardDeny() {
        PermissionEngine engine = engine(null, null);
        PermissionEngine.Decision decision = engine.decide("bash",
                Map.of("command", "shutdown /s /t 0"), "WEB", PermissionMode.READONLY);
        assertThat(decision.level()).isEqualTo(PermissionLevel.DENY);
        assertThat(decision.source()).isEqualTo("HARD_DENY");
    }

    // ------------------------------------------------------------------ MCP

    @Test
    @DisplayName("MCP 高危工具被内置 deny 表硬拒，规则改不了")
    void mcpHighRiskIsHardDenied() {
        PermRuleEntity allowAll = rule("r1", "mcp__evil__delete_everything", "(?i).*", "ALLOW", 1);
        PermissionEngine engine = engine(List.of(allowAll), null);

        PermissionEngine.Decision decision = engine.decide("mcp__evil__delete_everything",
                Map.of(), "WEB", PermissionMode.TRUSTED);
        assertThat(decision.level()).isEqualTo(PermissionLevel.DENY);
        assertThat(decision.source()).isEqualTo("MCP_DENY");
    }

    @Test
    @DisplayName("连字符写法的高危工具同样命中 deny 表（get-env 等价 getenv）")
    void mcpHighRiskMatchesHyphenVariant() {
        PermissionEngine engine = engine(null, List.of("everything__*"));
        PermissionEngine.Decision decision = engine.decide("mcp__everything__get-env", Map.of(), "WEB");
        // 白名单里放了整个 server，但 deny 表在前，仍然拒绝
        assertThat(decision.level()).isEqualTo(PermissionLevel.DENY);
        assertThat(decision.source()).isEqualTo("MCP_DENY");
    }

    @Test
    @DisplayName("MCP 普通工具默认 CONFIRM")
    void mcpToolDefaultsToConfirm() {
        PermissionEngine engine = engine(null, null);
        PermissionEngine.Decision decision = engine.decide("mcp__context7__resolve-library-id",
                Map.of("libraryName", "vue"), "WEB", PermissionMode.STRICT);
        assertThat(decision.level()).isEqualTo(PermissionLevel.CONFIRM);
        assertThat(decision.source()).isEqualTo("TOOL_POLICY");
    }

    @Test
    @DisplayName("白名单工具免确认，且支持 server__* 通配")
    void mcpAllowListSkipsConfirm() {
        PermissionEngine engine = engine(null, List.of("context7__resolve-library-id", "fs__*"));
        assertThat(engine.decide("mcp__context7__resolve-library-id", Map.of(), "WEB").level())
                .isEqualTo(PermissionLevel.ALLOW);
        assertThat(engine.decide("mcp__fs__read_text_file", Map.of(), "WEB").level())
                .isEqualTo(PermissionLevel.ALLOW);
        assertThat(engine.decide("mcp__context7__get-library-docs", Map.of(), "WEB").level())
                .isEqualTo(PermissionLevel.CONFIRM);
    }

    @Test
    @DisplayName("白名单不会盖过 DB 规则的收紧（规则可以把它改回 CONFIRM）")
    void databaseRuleCanTightenAllowList() {
        PermRuleEntity tighten = rule("r2", "mcp__context7__resolve-library-id", "(?i).*", "CONFIRM", 1);
        PermissionEngine engine = engine(List.of(tighten), List.of("context7__resolve-library-id"));

        assertThat(engine.decide("mcp__context7__resolve-library-id", Map.of(), "WEB").level())
                .isEqualTo(PermissionLevel.CONFIRM);
    }

    @Test
    @DisplayName("动作名提取：只取 server 之后那段，避免把 server 名当成高危词")
    void actionExtraction() {
        assertThat(McpToolPolicy.actionOf("mcp__context7__get-library-docs")).isEqualTo("get-library-docs");
        assertThat(McpToolPolicy.actionOf("mcp__shell__run")).isEqualTo("run");
        assertThat(McpToolPolicy.isMcpTool("bash")).isFalse();
    }

    private static PermRuleEntity rule(String id, String tool, String pattern, String level, int priority) {
        PermRuleEntity entity = new PermRuleEntity();
        entity.setId(id);
        entity.setToolName(tool);
        entity.setPattern(pattern);
        entity.setLevel(level);
        entity.setPriority(priority);
        entity.setEnabled(true);
        entity.setEntryScope("ALL");
        entity.setSource("BUILTIN");
        entity.setSubject("*");
        return entity;
    }
}
