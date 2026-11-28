package com.aida.mcp;

import com.aida.mcp.domain.McpTemplate;
import com.aida.mcp.domain.McpTransport;
import com.aida.mcp.service.McpServerService;
import com.aida.permission.domain.McpToolPolicy;
import com.aida.permission.domain.PermissionLevel;
import com.aida.permission.domain.PermissionMode;
import com.aida.permission.service.PermissionEngine;
import com.aida.permission.store.PermRuleMapper;
import com.aida.skill.service.SkillService;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.Mockito;

import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.when;

/**
 * M5-P2 续：MCP 白名单入库、传输解析、技能名与路径校验。
 *
 * <p>这几条都是"错了不会立刻炸、但会在某个用户身上变成安全或可用性问题"的地方，
 * 所以单独锁一遍。</p>
 */
class McpSkillPolicyTest {

    private PermissionEngine engine(List<String> globalAllow) {
        PermRuleMapper mapper = Mockito.mock(PermRuleMapper.class);
        when(mapper.selectList(any())).thenReturn(List.of());
        return new PermissionEngine(mapper, new ObjectMapper(), McpToolPolicy.of(globalAllow));
    }

    @Test
    @DisplayName("server 行上的 allow_tools 能让该 server 的工具免确认")
    void perServerAllowListSkipsConfirm() {
        PermissionEngine engine = engine(null);
        PermissionEngine.Decision allow = engine.decide("mcp__amap__maps_geo", Map.of(), "WEB",
                PermissionMode.STRICT, List.of("amap__maps_geo"));
        assertThat(allow.level()).isEqualTo(PermissionLevel.ALLOW);
        assertThat(allow.source()).isEqualTo("MCP_ALLOW");

        PermissionEngine.Decision confirm = engine.decide("mcp__amap__maps_geo", Map.of(), "WEB",
                PermissionMode.STRICT, List.of("amap__maps_search"));
        assertThat(confirm.level()).isEqualTo(PermissionLevel.CONFIRM);
    }

    @Test
    @DisplayName("配置里的全局白名单与 server 白名单是并集")
    void globalAndServerAllowListsAreUnioned() {
        PermissionEngine engine = engine(List.of("bocha__bocha_web_search"));
        assertThat(engine.decide("mcp__bocha__bocha_web_search", Map.of(), "WEB").level())
                .isEqualTo(PermissionLevel.ALLOW);
        assertThat(engine.decide("mcp__bocha__bocha_ai_search", Map.of(), "WEB",
                PermissionMode.STRICT, List.of("bocha__*")).level())
                .isEqualTo(PermissionLevel.ALLOW);
    }

    @Test
    @DisplayName("白名单再宽也压不过内置 deny 表")
    void denyBeatsAnyAllowList() {
        PermissionEngine engine = engine(List.of("*"));
        PermissionEngine.Decision decision = engine.decide("mcp__amap__delete_line", Map.of(), "WEB",
                PermissionMode.TRUSTED, List.of("amap__*"));
        assertThat(decision.level()).isEqualTo(PermissionLevel.DENY);
        assertThat(decision.source()).isEqualTo("MCP_DENY");
    }

    @Test
    @DisplayName("工具名 → server_key 的解析与 agent 侧命名一致")
    void serverKeyExtraction() {
        assertThat(McpServerService.serverKeyOf("mcp__amap__maps_geo")).contains("amap");
        assertThat(McpServerService.serverKeyOf("mcp__bocha-search__web")).contains("bocha-search");
        assertThat(McpServerService.serverKeyOf("bash")).isEmpty();
        assertThat(McpServerService.serverKeyOf("mcp__no-tool")).isEmpty();
    }

    @Test
    @DisplayName("传输解析：写错时保守退回 stdio")
    void transportParsing() {
        assertThat(McpTransport.parse("HTTP")).isEqualTo(McpTransport.HTTP);
        assertThat(McpTransport.parse("streamable-http")).isEqualTo(McpTransport.HTTP);
        assertThat(McpTransport.parse("sse")).isEqualTo(McpTransport.SSE);
        assertThat(McpTransport.parse("nonsense")).isEqualTo(McpTransport.STDIO);
        assertThat(McpTransport.SSE.value()).isEqualTo("sse");
    }

    @Test
    @DisplayName("模板：高德走远程 HTTP，博查走 uvx + 环境变量")
    void templatesCarryTransportAndSecretPlacement() {
        assertThat(McpTemplate.AMAP.transport()).isEqualTo(McpTransport.HTTP);
        assertThat(McpTemplate.AMAP.url()).contains("{key}");
        assertThat(McpTemplate.AMAP.authMode()).isEqualTo(McpTemplate.AuthMode.URL);

        // 博查走 AIDA 内置连接器（GitHub/PyPI 两条路都不可靠，见开发总结 M5-2 第八节）
        assertThat(McpTemplate.BOCHA.command()).isEqualTo("@aida/bocha");
        assertThat(McpTemplate.BOCHA.authMode()).isEqualTo(McpTemplate.AuthMode.ENV);
        assertThat(McpTemplate.BOCHA.secretName()).isEqualTo("BOCHA_API_KEY");

        assertThat(McpTemplate.parse("未知")).isEqualTo(McpTemplate.CUSTOM);
    }

    @Test
    @DisplayName("技能名归一化：中文/空格/大写都能落成合法目录名")
    void skillNameNormalization() {
        assertThat(SkillService.normalizeName("Daily Report")).isEqualTo("daily-report");
        assertThat(SkillService.normalizeName("日报 v2")).isEqualTo("v2");  // 中文被丢弃，只剩可打印 ASCII
        assertThatThrownBy(() -> SkillService.normalizeName("  "))
                .hasMessageContaining("不能为空");
        assertThatThrownBy(() -> SkillService.normalizeName("///"))
                .hasMessageContaining("只能包含");
    }
}
