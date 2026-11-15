package com.aida.permission.api;

import com.aida.common.Result;
import com.aida.permission.domain.PermissionLevel;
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
 */
@Tag(name = "内部-工具判定")
@RestController
@RequestMapping("/internal/v1")
public class InternalToolDecisionController {

    private static final Logger log = LoggerFactory.getLogger(InternalToolDecisionController.class);

    private final PermissionEngine engine;
    private final ToolCallService toolCalls;
    private final ApprovalService approvals;

    public InternalToolDecisionController(PermissionEngine engine, ToolCallService toolCalls,
                                          ApprovalService approvals) {
        this.engine = engine;
        this.toolCalls = toolCalls;
        this.approvals = approvals;
    }

    @Operation(summary = "工具调用判定（ALLOW/CONFIRM/DENY）")
    @PostMapping("/tool-decisions")
    public Result<DecisionResponse> decide(@RequestBody ToolDecisionRequest request) {
        String entry = request.entry() == null || request.entry().isBlank() ? "WEB" : request.entry();
        Map<String, Object> input = request.input() == null ? Map.of() : request.input();

        PermissionEngine.Decision decision = engine.decide(request.toolName(), input, entry);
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
            toolCalls.markDecision(request.toolCallId(),
                    decision.level() == PermissionLevel.ALLOW ? "AUTO_ALLOW" : "AUTO_DENY", "SYSTEM");
            log.info("工具判定：run={} tool={} level={} reason={}",
                    request.runId(), request.toolName(), decision.level(), decision.reason());
        }

        return Result.ok(new DecisionResponse(
                decision.level().name(), decision.reason(), request.toolCallId(),
                request.inputDigest(), approvalId, expiresAt));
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
            Long expiresAt
    ) {
    }
}
