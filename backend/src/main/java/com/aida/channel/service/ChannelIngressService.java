package com.aida.channel.service;

import com.aida.channel.domain.ChannelType;
import com.aida.channel.store.ChannelAccountEntity;
import com.aida.channel.store.ChannelMessageEntity;
import com.aida.channel.store.ChannelOtpEntity;
import com.aida.common.audit.AuditService;
import com.aida.common.ErrorCode;
import com.aida.config.AidaProperties;
import com.aida.permission.service.ApprovalService;
import com.aida.permission.store.ApprovalRequestEntity;
import com.aida.run.RunRepository;
import com.aida.run.service.RunService;
import com.aida.taskbus.TaskBus;
import com.aida.taskbus.TaskTopics;
import com.aida.common.TraceIdHolder;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Optional;

/**
 * 远程入口的入站编排：白名单 → 去重 → 限频 → 口令 → 投递。
 *
 * <p>顺序不可交换：</p>
 * <ol>
 *   <li><b>白名单先行</b>：非白名单的消息连 run 都不建，只落一条 DROPPED 供审计；</li>
 *   <li><b>去重早于限频</b>：渠道重投同一条消息不应该消耗令牌；</li>
 *   <li><b>口令早于起 run</b>：待审批状态下用户回的 6 位数字是口令，不是新指令。</li>
 * </ol>
 *
 * <p>真正起 run 在 {@code ChannelInboundHandler}（TaskBus 消费侧），
 * 这样"消息已收但 agent 没起来"也能靠 TaskBus 重试，不会丢。</p>
 */
@Service
public class ChannelIngressService {

    private static final Logger log = LoggerFactory.getLogger(ChannelIngressService.class);

    private static final String PIN_PATTERN = "\\d{6}";

    private final ChannelAccountService accounts;
    private final ChannelMessageService messages;
    private final ChannelOtpService otps;
    private final ChannelRateLimiter rateLimiter;
    private final ApprovalService approvals;
    private final RunRepository runRepository;
    private final RunService runService;
    private final TaskBus taskBus;
    private final AuditService audit;
    private final AidaProperties props;

    public ChannelIngressService(ChannelAccountService accounts, ChannelMessageService messages,
                                 ChannelOtpService otps, ChannelRateLimiter rateLimiter,
                                 ApprovalService approvals, RunRepository runRepository,
                                 RunService runService, TaskBus taskBus, AuditService audit,
                                 AidaProperties props) {
        this.accounts = accounts;
        this.messages = messages;
        this.otps = otps;
        this.rateLimiter = rateLimiter;
        this.approvals = approvals;
        this.runRepository = runRepository;
        this.runService = runService;
        this.taskBus = taskBus;
        this.audit = audit;
        this.props = props;
    }

    public record InboundCommand(String channel, String accountId, String peerId,
                                 String msgId, String clientMsgId, String text) {
    }

    /**
     * @param status ACCEPTED / DUPLICATE / DROPPED / RATE_LIMITED / NEED_OTP / OTP_OK / OTP_MISMATCH / OTP_LOCKED
     */
    public record InboundResult(String status, String messageId, String reply, String runId,
                                String approvalId, int remainingAttempts) {
    }

    public InboundResult inbound(InboundCommand cmd) {
        if (!props.getChannel().isEnabled()) {
            return new InboundResult("DISABLED", null, "远程入口未启用", null, null, 0);
        }
        ChannelType type = ChannelType.parse(cmd.channel());
        String channel = type.name();
        String peerId = cmd.peerId() == null ? "" : cmd.peerId().trim();
        String text = cmd.text() == null ? "" : cmd.text().trim();

        // 1) 白名单：未命中直接丢弃
        Optional<ChannelAccountEntity> allowed = accounts.findAllowed(channel, peerId);
        if (allowed.isEmpty()) {
            messages.recordDropped(channel, cmd.accountId(), peerId, cmd.msgId(), text);
            audit.record(null, "CHANNEL_DENY", channel + ":" + mask(peerId),
                    Map.of("reason", "not-in-allowlist"));
            log.warn("非白名单消息已丢弃：channel={} peer={}", channel, mask(peerId));
            return new InboundResult("DROPPED", null, "该账号不在白名单，指令已丢弃", null, null, 0);
        }
        ChannelAccountEntity account = allowed.get();

        // 2) 去重 + 落库（唯一索引兜底）
        ChannelMessageEntity message = messages.enqueue(account.getUserId(), channel, cmd.accountId(),
                peerId, cmd.msgId(), cmd.clientMsgId(), text);
        if (message == null) {
            return new InboundResult("DUPLICATE", null, "重复消息已忽略", null, null, 0);
        }

        // 3) 限频
        if (!rateLimiter.tryAcquire(channel, peerId, props.getChannel().getRateLimitPerMinute())) {
            messages.markFailed(message.getId(), ErrorCode.CHANNEL_RATE_LIMITED.code());
            audit.record(account.getUserId(), "CHANNEL_RATE_LIMIT", channel + ":" + mask(peerId), Map.of());
            return new InboundResult("RATE_LIMITED", message.getId(),
                    "指令太频繁了，歇一分钟再试", null, null, 0);
        }

        // 4) 待审批 + 6 位数字 → 口令校验（不投递 TaskBus）
        ChannelOtpEntity pending = otps.findPending(channel, peerId);
        if (pending != null) {
            if (text.matches(PIN_PATTERN)) {
                return verifyOtp(account, pending, text, message);
            }
            messages.markFailed(message.getId(), ErrorCode.CHANNEL_OTP_REQUIRED.code());
            return new InboundResult("NEED_OTP", message.getId(),
                    "当前有待审批操作，请回复 6 位口令，或发送「取消」放弃该操作",
                    pending.getRunId(), pending.getApprovalId(), ChannelOtpService.MAX_ATTEMPTS - safeAttempts(pending));
        }

        // 5) 正常指令 → TaskBus 异步起 run
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("messageId", message.getId());
        payload.put("channel", channel);
        payload.put("peerId", peerId);
        payload.put("userId", account.getUserId());
        taskBus.publish(TaskTopics.IM_INBOUND, "im:" + message.getId(), payload);
        audit.record(account.getUserId(), "CHANNEL_INBOUND", channel + ":" + mask(peerId),
                Map.of("messageId", message.getId(), "length", text.length()));
        return new InboundResult("ACCEPTED", message.getId(), null, null, null, 0);
    }

    private InboundResult verifyOtp(ChannelAccountEntity account, ChannelOtpEntity otp,
                                    String pin, ChannelMessageEntity message) {
        String channel = otp.getChannel();
        if (!accounts.hasPin(account)) {
            otps.mark(otp.getId(), "LOCKED");
            messages.markFailed(message.getId(), ErrorCode.CHANNEL_PIN_NOT_SET.code());
            return new InboundResult("NEED_PIN", message.getId(),
                    "尚未设置审批 PIN，请先在 AIDA 设置页设置 6 位 PIN", otp.getRunId(), otp.getApprovalId(), 0);
        }
        if (!accounts.verifyPin(account, pin)) {
            int attempts = otps.recordFailure(otp.getId(), safeAttempts(otp));
            audit.record(account.getUserId(), "CHANNEL_OTP_FAIL", channel + ":" + mask(otp.getPeerId()),
                    Map.of("approvalId", otp.getApprovalId(), "attempts", attempts));
            if (attempts >= ChannelOtpService.MAX_ATTEMPTS) {
                // 锁定后必须让图收尾：只把审批单置 DENY 而不 resume，run 会一直挂着占住会话锁，
                // 后面的指令全部撞 RUN_BUSY（实测踩到过）
                ApprovalRequestEntity denied = approvals.decide(otp.getApprovalId(), "DENY",
                        "OTP_LOCKED", account.getUserId());
                String lockedSession = runRepository.findSessionId(denied.getRunId());
                if (lockedSession != null && !lockedSession.isBlank()) {
                    try {
                        runService.resume(new RunService.ApprovalResume(
                                denied.getRunId(), lockedSession, denied.getId(), denied.getToolCallId(),
                                "DENY", denied.getInputDigest(), "OTP_LOCKED"), TraceIdHolder.current());
                    } catch (RuntimeException ex) {
                        log.warn("口令锁定后 resume 失败（run 会保持挂起）：run={} err={}",
                                denied.getRunId(), ex.toString());
                    }
                }
                messages.markFailed(message.getId(), ErrorCode.CHANNEL_OTP_LOCKED.code());
                log.warn("口令锁定并告警：channel={} peer={} approval={}",
                        channel, mask(otp.getPeerId()), otp.getApprovalId());
                return new InboundResult("OTP_LOCKED", message.getId(),
                        "口令连续错误 3 次，操作已取消并锁定 5 分钟", otp.getRunId(), otp.getApprovalId(), 0);
            }
            messages.markFailed(message.getId(), ErrorCode.CHANNEL_OTP_MISMATCH.code());
            return new InboundResult("OTP_MISMATCH", message.getId(),
                    "口令错误，还可尝试 " + (ChannelOtpService.MAX_ATTEMPTS - attempts) + " 次",
                    otp.getRunId(), otp.getApprovalId(), ChannelOtpService.MAX_ATTEMPTS - attempts);
        }

        otps.mark(otp.getId(), "USED");
        ApprovalRequestEntity approval = approvals.decide(otp.getApprovalId(), "APPROVE", "IM_PIN",
                account.getUserId());
        String sessionId = runRepository.findSessionId(approval.getRunId());
        if (sessionId != null && !sessionId.isBlank()) {
            runService.resume(new RunService.ApprovalResume(
                    approval.getRunId(), sessionId, approval.getId(), approval.getToolCallId(),
                    "APPROVE", approval.getInputDigest(), "IM_PIN"), TraceIdHolder.current());
        } else {
            log.warn("口令通过但找不到会话，审批已落库：approval={} run={}",
                    approval.getId(), approval.getRunId());
        }
        messages.markDone(message.getId());
        audit.record(account.getUserId(), "CHANNEL_OTP_OK", channel + ":" + mask(otp.getPeerId()),
                Map.of("approvalId", otp.getApprovalId(), "runId", otp.getRunId()));
        return new InboundResult("OTP_OK", message.getId(), "口令正确，已继续执行", otp.getRunId(),
                otp.getApprovalId(), 0);
    }

    private static int safeAttempts(ChannelOtpEntity otp) {
        return otp.getAttempts() == null ? 0 : otp.getAttempts();
    }

    private static String mask(String value) {
        if (value == null || value.length() <= 6) {
            return "***";
        }
        return value.substring(0, 3) + "***" + value.substring(value.length() - 3);
    }
}
