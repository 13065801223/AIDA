package com.aida.run.service;

import com.aida.config.AidaProperties;
import com.aida.permission.service.ApprovalService;
import com.aida.permission.store.ApprovalRequestEntity;
import com.aida.permission.store.ApprovalRequestMapper;
import com.aida.run.RunChannel;
import com.aida.run.RunChannelRegistry;
import com.aida.run.RunRepository;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.List;

/**
 * run 的看护任务：启动恢复 + 心跳 + 审批超时。
 *
 * <p>三件事各自解耦，都"只做该做的"：</p>
 * <ol>
 *   <li><b>启动恢复</b>：上次进程死掉时留下的 RUNNING/WAITING_APPROVAL，
 *       心跳必然停在过去——把它们标成 INTERRUPTED，并作废其挂着的审批单。
 *       没有这一步，前端会永远看到一个"正在运行"的假象。</li>
 *   <li><b>心跳</b>：给内存里仍打开的 channel 续 {@code heartbeat_at}，
 *       让下一次启动的恢复逻辑能区分"真活着"和"死掉了"。</li>
 *   <li><b>审批超时</b>：把过期的 PENDING 置 EXPIRED（TTL 120s 的落库侧保障）。</li>
 * </ol>
 */
@Component
public class RunRecoveryJob {

    private static final Logger log = LoggerFactory.getLogger(RunRecoveryJob.class);

    private final RunRepository repository;
    private final RunChannelRegistry registry;
    private final ApprovalService approvals;
    private final ApprovalRequestMapper approvalMapper;
    private final RunService runService;
    private final AidaProperties props;

    public RunRecoveryJob(RunRepository repository, RunChannelRegistry registry,
                          ApprovalService approvals, ApprovalRequestMapper approvalMapper,
                          RunService runService, AidaProperties props) {
        this.repository = repository;
        this.registry = registry;
        this.approvals = approvals;
        this.approvalMapper = approvalMapper;
        this.runService = runService;
        this.props = props;
    }

    @EventListener(ApplicationReadyEvent.class)
    public void recoverOnStartup() {
        long staleSec = props.getRun().getStaleSec();
        List<String> staleRuns = repository.findStaleRunIds(staleSec);
        if (staleRuns.isEmpty()) {
            log.info("启动恢复：没有需要回收的僵死 run");
            return;
        }
        int marked = repository.markInterrupted(staleRuns);
        LocalDateTime now = LocalDateTime.now(ZoneOffset.UTC);
        int expired = 0;
        for (String runId : staleRuns) {
            expired += approvalMapper.expireByRun(runId, now, "服务重启，run 已中断");
        }
        log.warn("启动恢复：{} 个 run 标记为 INTERRUPTED，{} 张审批单作废", marked, expired);
    }

    @Scheduled(fixedDelayString = "${aida.run.heartbeat-ms:15000}",
            initialDelayString = "${aida.run.heartbeat-ms:15000}")
    public void heartbeat() {
        for (RunChannel channel : registry.active()) {
            if (!channel.isClosed()) {
                repository.heartbeat(channel.runId());
            }
        }
    }

    @Scheduled(fixedDelay = 30_000L, initialDelay = 30_000L)
    public void expireApprovals() {
        List<ApprovalRequestEntity> expired = approvals.expireOverdue();
        for (ApprovalRequestEntity approval : expired) {
            String sessionId = repository.findSessionId(approval.getRunId());
            if (sessionId == null || sessionId.isBlank()) {
                log.warn("审批过期但找不到会话，跳过唤醒：approval={} run={}",
                        approval.getId(), approval.getRunId());
                continue;
            }
            try {
                // 超时 = DENY，并把原因回给模型（任务卡 §5）
                runService.resume(new RunService.ApprovalResume(
                        approval.getRunId(), sessionId, approval.getId(), approval.getToolCallId(),
                        "DENY", approval.getInputDigest(), "审批超时（TTL "
                        + props.getApproval().getTtlSec() + "s），已自动拒绝"),
                        null);
                log.info("审批超时已通知 agent：approval={} run={}", approval.getId(), approval.getRunId());
            } catch (RuntimeException ex) {
                log.warn("审批超时唤醒 agent 失败：approval={} err={}",
                        approval.getId(), ex.toString());
                repository.updateStatus(approval.getRunId(), "INTERRUPTED", null, null, null,
                        "APPROVAL_EXPIRED", "审批超时且无法唤醒 agent", true);
            }
        }
    }
}
