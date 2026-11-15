package com.aida.permission.api;

import com.aida.common.BizException;
import com.aida.common.ErrorCode;
import com.aida.common.Result;
import com.aida.common.TraceIdHolder;
import com.aida.permission.service.ApprovalService;
import com.aida.permission.service.ToolCallService;
import com.aida.permission.store.ApprovalRequestEntity;
import com.aida.permission.store.ToolCallEntity;
import com.aida.run.RunRepository;
import com.aida.run.service.RunService;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * 审批中心（SPEC §5.1 / §8.2）。
 *
 * <p>决策流程：<b>先落库（一次性 CAS）→ 再唤醒 agent</b>。顺序不能反：
 * 如果先唤醒后落库，agent 已经开始执行而我们还没记下谁批的，审计就断了；
 * 如果落库成功但唤醒失败，审批单是 APPROVED 而图还挂着，用户重试会被
 * "已被处理"拦住——所以唤醒失败要显式记日志，允许人工通过重放接口补救。</p>
 */
@Tag(name = "审批")
@RestController
@RequestMapping("/api/v1/approvals")
public class ApprovalController {

    private static final Logger log = LoggerFactory.getLogger(ApprovalController.class);

    private final ApprovalService approvals;
    private final ToolCallService toolCalls;
    private final RunRepository runRepository;
    private final RunService runService;
    private final ObjectMapper objectMapper;

    public ApprovalController(ApprovalService approvals, ToolCallService toolCalls,
                              RunRepository runRepository, RunService runService,
                              ObjectMapper objectMapper) {
        this.approvals = approvals;
        this.toolCalls = toolCalls;
        this.runRepository = runRepository;
        this.runService = runService;
        this.objectMapper = objectMapper;
    }

    @Operation(summary = "待审批列表（只返回仍有效、未过期的 PENDING）")
    @GetMapping
    public Result<List<ApprovalView>> list(@RequestParam(defaultValue = "PENDING") String status) {
        // 只提供"待处理"视图：历史审批看审批单表即可，前端不需要在弹窗场景翻历史
        return Result.ok(approvals.listPending().stream().map(this::toView).toList());
    }

    @Operation(summary = "审批决策（APPROVE / DENY），成功后唤醒 agent 继续")
    @PostMapping("/{id}/decision")
    public Result<DecisionResult> decide(@PathVariable String id,
                                        @Valid @RequestBody DecisionRequest request,
                                        Authentication authentication) {
        String user = authentication == null ? null : String.valueOf(authentication.getName());
        ApprovalRequestEntity approval = approvals.decide(id, request.decision(), request.comment(), user);

        String sessionId = runRepository.findSessionId(approval.getRunId());
        if (sessionId == null || sessionId.isBlank()) {
            // 审批已落库，但找不到 run 的会话：不阻塞用户，返回可诊断的错误
            throw new BizException(ErrorCode.RUN_NOT_FOUND);
        }
        runService.resume(new RunService.ApprovalResume(
                approval.getRunId(), sessionId, approval.getId(), approval.getToolCallId(),
                resumeDecision(approval.getStatus()), approval.getInputDigest(), approval.getComment()),
                TraceIdHolder.current());
        log.info("审批已唤醒 agent：approval={} run={} status={} decision={}",
                id, approval.getRunId(), approval.getStatus(), resumeDecision(approval.getStatus()));
        return Result.ok(new DecisionResult(approval.getId(), approval.getStatus(),
                approval.getDecidedAt() == null ? 0
                        : approval.getDecidedAt().toInstant(ZoneOffset.UTC).toEpochMilli()));
    }

    /**
     * 落库状态 → 图里的决策值。
     *
     * <p>这两个词**不是一回事**：表里存 {@code APPROVED / DENIED / EXPIRED}，
     * 图里认的是 {@code APPROVE / DENY}。曾经把 {@code getStatus()} 直接传给 agent，
     * 于是 {@code "APPROVED" != "APPROVE"}，用户点了批准照样被判成拒绝。</p>
     */
    static String resumeDecision(String status) {
        return "APPROVED".equalsIgnoreCase(status) ? "APPROVE" : "DENY";
    }

    private ApprovalView toView(ApprovalRequestEntity entity) {
        Map<String, Object> input = Map.of();
        Optional<ToolCallEntity> call = Optional.ofNullable(
                toolCalls.findByCallId(entity.getToolCallId()));
        if (call.isPresent() && call.get().getInput() != null) {
            try {
                input = objectMapper.readValue(call.get().getInput(), new TypeReference<>() {
                });
            } catch (Exception ignored) {
                input = Map.of("raw", call.get().getInput());
            }
        }
        return new ApprovalView(entity.getId(), entity.getRunId(), entity.getToolCallId(),
                call.map(ToolCallEntity::getToolName).orElse(""), entity.getLevel(), entity.getReason(),
                input, entity.getInputDigest(), entity.getStatus(), entity.getEntry(),
                entity.getExpiresAt() == null ? 0
                        : entity.getExpiresAt().toInstant(ZoneOffset.UTC).toEpochMilli());
    }

    public record ApprovalView(String approvalId, String runId, String toolCallId, String toolName,
                               String level, String reason, Map<String, Object> input,
                               String inputDigest, String status, String entry, long expiresAt) {
    }

    public record DecisionRequest(@NotBlank String decision, String comment) {
    }

    public record DecisionResult(String approvalId, String status, long decidedAt) {
    }
}
