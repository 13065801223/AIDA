package com.aida.channel.service;

import com.aida.channel.store.ChannelMessageEntity;
import com.aida.channel.store.ChannelOtpEntity;
import com.aida.common.audit.AuditService;
import com.aida.common.event.ApprovalCreatedEvent;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.event.EventListener;
import org.springframework.stereotype.Component;

import java.util.Map;

/**
 * 审批单创建 → 为 IM 入口生成一次性口令 challenge。
 *
 * <p>Web 入口不订阅：前端有弹窗，不需要口令。远程入口没有弹窗，只能靠"用户回一条 PIN"，
 * 所以这里把 approvalId 和一个 120s 的 challenge 绑起来，用户下一条 6 位数字就是口令。</p>
 */
@Component
public class ChannelApprovalListener {

    private static final Logger log = LoggerFactory.getLogger(ChannelApprovalListener.class);

    private final ChannelMessageService messages;
    private final ChannelOtpService otps;
    private final AuditService audit;

    public ChannelApprovalListener(ChannelMessageService messages, ChannelOtpService otps,
                                   AuditService audit) {
        this.messages = messages;
        this.otps = otps;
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
        ChannelOtpEntity otp = otps.create(message.getUserId(), message.getChannel(),
                message.getPeerId(), event.approvalId(), event.runId());
        audit.record(message.getUserId(), "CHANNEL_OTP_CREATED",
                message.getChannel() + ":" + message.getPeerId(),
                Map.of("approvalId", event.approvalId(), "otpId", otp.getId(),
                        "tool", event.toolName() == null ? "" : event.toolName()));
        log.info("远程审批需要口令：run={} approval={} tool={}",
                event.runId(), event.approvalId(), event.toolName());
    }
}
