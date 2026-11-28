package com.aida.channel.service;

import com.aida.channel.store.ChannelMessageEntity;
import com.aida.channel.store.ChannelOtpEntity;
import com.aida.common.TraceIdHolder;
import com.aida.common.audit.AuditService;
import com.aida.common.event.ApprovalCreatedEvent;
import com.aida.permission.service.ApprovalService;
import com.aida.permission.store.ApprovalRequestEntity;
import com.aida.run.RunRepository;
import com.aida.run.service.RunService;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.event.EventListener;
import org.springframework.stereotype.Component;

import java.util.Map;

/**
 * 审批单创建 → 按通道策略处理：口令 / 自动批准 / 直接拒绝。
 *
 * <p>Web 入口不订阅（前端有弹窗）。远程入口没有弹窗，所以只能三选一：</p>
 *
 * <ul>
 *   <li>{@code STRICT}（默认）：生成一次性口令，等用户回 6 位数字——M4 的行为；</li>
 *   <li>{@code TRUSTED}：立刻批准并唤醒 run，同时写审计。给"自己手机上的通道"用，
 *       否则一天下来口令比指令还多；</li>
 *   <li>{@code READONLY}：直接拒绝，run 继续并报告"被拒绝"，适合临时把电脑借人看。</li>
 * </ul>
 *
 * <p>策略读 {@code channel_account.permission_mode}，按 (channel, peerId) 查。
 * DENY 级工具不受影响：它们根本不生成审批单，直接硬拒。</p>
 */
@Component
public class ChannelApprovalListener {

    private static final Logger log = LoggerFactory.getLogger(ChannelApprovalListener.class);

    private final ChannelMessageService messages;
    private final ChannelOtpService otps;
    private final ChannelAccountService accounts;
    private final ApprovalService approvals;
    private final RunService runService;
    private final RunRepository runRepository;
    private final AuditService audit;

    public ChannelApprovalListener(ChannelMessageService messages, ChannelOtpService otps,
                                   ChannelAccountService accounts, ApprovalService approvals,
                                   RunService runService, RunRepository runRepository,
                                   AuditService audit) {
        this.messages = messages;
        this.otps = otps;
        this.accounts = accounts;
        this.approvals = approvals;
        this.runService = runService;
        this.runRepository = runRepository;
        this.audit = audit;
    }

    @EventListener
    public void onApprovalCreated(ApprovalCreatedEvent event) {
        if (event.entry() == null || "WEB".equalsIgnoreCase(event.entry())
                || "SCHEDULE".equalsIgnoreCase(event.entry())) {
            return;
        }
        ChannelMessageEntity message = messages.findByRunId(event.runId());
        if (message == null) {
            log.debug("审批来自非 IM run，跳过口令：run={} entry={}", event.runId(), event.entry());
            return;
        }

        String mode = accounts.findAllowed(message.getChannel(), message.getPeerId())
                .map(accounts::modeOf)
                .orElse(ChannelAccountService.MODE_STRICT);

        if (ChannelAccountService.MODE_TRUSTED.equals(mode)) {
            decideAndResume(event, message, "APPROVE", "IM_AUTO_TRUSTED");
            return;
        }
        if (ChannelAccountService.MODE_READONLY.equals(mode)) {
            decideAndResume(event, message, "DENY", "IM_READONLY");
            return;
        }

        ChannelOtpEntity otp = otps.create(message.getUserId(), message.getChannel(),
                message.getPeerId(), event.approvalId(), event.runId());
        audit.record(message.getUserId(), "CHANNEL_OTP_CREATED",
                message.getChannel() + ":" + message.getPeerId(),
                Map.of("approvalId", event.approvalId(), "otpId", otp.getId(),
                        "tool", event.toolName() == null ? "" : event.toolName()));
        log.info("远程审批需要口令：run={} approval={} tool={}",
                event.runId(), event.approvalId(), event.toolName());
    }

    /**
     * 不走口令，直接替用户做决定并唤醒图。
     *
     * <p>顺序与 ApprovalController 一致：先落库决策，再 resume。落库成功但 resume 失败时
     * 审批单是 APPROVED 而图还挂着，用户重试会被判"重复决策"——所以失败要留日志，不能静默。</p>
     */
    private void decideAndResume(ApprovalCreatedEvent event, ChannelMessageEntity message,
                                 String decision, String reason) {
        try {
            ApprovalRequestEntity approval = approvals.decide(event.approvalId(), decision, reason,
                    message.getUserId());
            String sessionId = runRepository.findSessionId(approval.getRunId());
            if (sessionId == null || sessionId.isBlank()) {
                log.warn("通道策略已决策但找不到会话：approval={} run={} policy={}",
                        event.approvalId(), event.runId(), reason);
                return;
            }
            runService.resume(new RunService.ApprovalResume(
                    approval.getRunId(), sessionId, approval.getId(), approval.getToolCallId(),
                    decision, approval.getInputDigest(), reason), TraceIdHolder.current());
            audit.record(message.getUserId(),
                    "APPROVE".equals(decision) ? "CHANNEL_AUTO_APPROVE" : "CHANNEL_AUTO_DENY",
                    message.getChannel() + ":" + message.getPeerId(),
                    Map.of("approvalId", event.approvalId(), "runId", event.runId(),
                            "tool", event.toolName() == null ? "" : event.toolName(),
                            "policy", reason));
            log.info("通道策略自动决策：run={} approval={} decision={} policy={}",
                    event.runId(), event.approvalId(), decision, reason);
        } catch (Exception ex) {
            log.error("通道策略决策失败：approval={} run={} ({})",
                    event.approvalId(), event.runId(), ex.toString());
        }
    }
}
