package com.aida.permission.api;

import com.aida.chat.service.ConversationService;
import com.aida.common.Result;
import com.aida.mcp.service.McpServerService;
import com.aida.common.audit.AuditService;
import com.aida.permission.domain.PermissionLevel;
import com.aida.permission.domain.PermissionMode;
import com.aida.permission.service.ApprovalService;
import com.aida.permission.service.PermissionEngine;
import com.aida.permission.service.ToolCallService;
import com.aida.permission.store.ApprovalRequestEntity;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.validation.constraints.NotBlank;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;

/**
 * 内部工具判定入口（agent → backend）。
 *
 * <p>这是 SPEC §8.4「Java 是判定权威」的落地方式：agent 在**执行任何工具之前**
 * 都要来这里要一个级别，拿到什么就执行什么——ALLOW 直接跑、CONFIRM 挂起审批、
 * DENY 回绝。agent 侧的本地规则只允许把结论改得更严，不允许放宽。</p>
 *
 * <p>同时把 {@code tool_call} 证据落库（幂等键 tool_call_id），CONFIRM 时创建
 * 审批单并立刻把 {@code tool.approval_required} 推进 run 事件流。</p>
 *
 * <p>M5-P1：Web 会话也按 {@code chat_session.permission_mode} 三档收敛——
 * TRUSTED 自动批准并写审计、READONLY 直接拒绝并说明，都不弹窗。
 * 档位只对 WEB 生效：IM 通道的档位在 {@code channel_account} 上，由审批事件监听器处理，
 * 两处不能同时生效（否则同一次调用会被收敛两次）。</p>
 */
@Tag(name = "内部-工具判定")
@RestController
@RequestMapping("/internal/v1")
public class InternalToolDecisionController {

    private static final Logger log = LoggerFactory.getLogger(InternalToolDecisionController.class);

    private final PermissionEngine engine;
    private final ToolCallService toolCalls;
    private final ApprovalService approvals;
    private final ConversationService conversations;
    private final AuditService audit;
    private final McpServerService mcpServers;

    public InternalToolDecisionController(PermissionEngine engine, ToolCallService toolCalls,
                                          ApprovalService approvals, ConversationService conversations,
                                          AuditService audit, McpServerService mcpServers) {
        this.engine = engine;
        this.toolCalls = toolCalls;
        this.approvals = approvals;
        this.conversations = conversations;
        this.audit = audit;
        this.mcpServers = mcpServers;
    }

    @Operation(summary = "工具调用判定（ALLOW/CONFIRM/DENY）")
    @PostMapping("/tool-decisions")
    public Result<DecisionResponse> decide(@RequestBody ToolDecisionRequest request) {
        String entry = request.entry() == null || request.entry().isBlank() ? "WEB" : request.entry();
        Map<String, Object> input = request.input() == null ? Map.of() : request.input();
        PermissionMode mode = modeFor(entry, request.sessionId());
        // MCP 工具带的是"那个 server 自己的白名单"：allow_tools 落在 mcp_server 行上，
        // 改完下一次判定就生效（不再依赖重启后端）
        List<String> mcpAllow = mcpAllowFor(request.sessionId(), request.toolName());

        PermissionEngine.Decision decision = engine.decide(request.toolName(), input, entry, mode, mcpAllow);
        toolCalls.recordDecision(request.runId(), request.toolCallId(), request.toolName(),
                input, decision.level().name(), decision.reason());

        String approvalId = null;
        Long expiresAt = null;
        if (decision.level() == PermissionLevel.CONFIRM) {
            ApprovalRequestEntity approval = approvals.createPending(
                    request.runId(), request.toolCallId(), request.toolName(),
                    decision.level().name(), decision.reason(), request.inputDigest(), entry, input);
            approvalId = approval.getId();
            expiresAt = approval.getExpiresAt().toInstant(ZoneOffset.UTC).toEpochMilli();
        } else {
            boolean byMode = decision.source() != null && decision.source().startsWith("MODE_");
            String decidedBy = byMode ? decision.source() : "SYSTEM";
            toolCalls.markDecision(request.toolCallId(),
                    decision.level() == PermissionLevel.ALLOW ? "AUTO_ALLOW" : "AUTO_DENY", decidedBy);
            if (byMode) {
                // TRUSTED 放过的是一次本来需要人工确认的操作，必须留痕（谁、哪次、什么工具）
                audit.record(null, "TOOL_AUTO_DECIDED_BY_MODE",
                        request.toolName(),
                        Map.of("runId", request.runId(), "toolCallId", request.toolCallId(),
                                "level", decision.level().name(), "mode", mode.name(),
                                "reason", decision.reason() == null ? "" : decision.reason()));
            }
            log.info("工具判定：run={} tool={} level={} mode={} source={} reason={}",
                    request.runId(), request.toolName(), decision.level(), mode, decision.source(),
                    decision.reason());
        }

        return Result.ok(new DecisionResponse(
                decision.level().name(), decision.reason(), request.toolCallId(),
                request.inputDigest(), approvalId, expiresAt,
                decision.source(), decision.ruleId()));
    }

    /** 取该 MCP server 的免确认模式；非 MCP 工具返回空。 */
    private List<String> mcpAllowFor(String sessionId, String toolName) {
        java.util.Optional<String> serverKey = McpServerService.serverKeyOf(toolName);
        if (serverKey.isEmpty() || sessionId == null || sessionId.isBlank()) {
            return List.of();
        }
        try {
            String userId = conversations.requireSession(sessionId, null).getUserId();
            return mcpServers.allowPatterns(userId, serverKey.get());
        } catch (Exception ex) {
            log.warn("读取 MCP 白名单失败，按空处理：tool={} err={}", toolName, ex.toString());
            return List.of();
        }
    }

    /** 只有 WEB 会话有档位；IM 由审批事件监听器按 channel_account 处理。 */
    private PermissionMode modeFor(String entry, String sessionId) {
        if (!"WEB".equalsIgnoreCase(entry)) {
            return PermissionMode.STRICT;
        }
        try {
            return PermissionMode.parse(conversations.permissionModeOf(sessionId));
        } catch (Exception ex) {
            log.warn("读取会话档位失败，按 STRICT 处理：session={} err={}", sessionId, ex.toString());
            return PermissionMode.STRICT;
        }
    }

    /**
     * @param inputDigest agent 侧算的摘要，Java 只透传（不重算，避免跨语言 JSON 规范化差异）
     */
    public record ToolDecisionRequest(
            @NotBlank String runId,
            String sessionId,
            @NotBlank String toolCallId,
            @NotBlank String toolName,
            Map<String, Object> input,
            String inputDigest,
            String estimatedLevel,
            String estimatedReason,
            String entry
    ) {
    }

    public record DecisionResponse(
            String level,
            String reason,
            String toolCallId,
            String inputDigest,
            String approvalId,
            Long expiresAt,
            /** 判定来源：HARD_DENY / MCP_DENY / BUILTIN / TOOL_POLICY / MCP_ALLOW / MODE_<档位>。 */
            String source,
            /** 命中的 DB 规则 id（没命中为 null），排障与 E2E 断言用。 */
            String ruleId
    ) {
    }
}
