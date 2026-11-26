package com.aida.permission.service;

import com.aida.common.BizException;
import com.aida.common.ErrorCode;
import com.aida.common.Ulid;
import com.aida.common.event.RunEventPublisher;
import com.aida.config.AidaProperties;
import com.aida.permission.store.ApprovalRequestEntity;
import com.aida.permission.store.ApprovalRequestMapper;
import com.baomidou.mybatisplus.core.toolkit.Wrappers;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 审批单生命周期（SPEC §8.2）。
 *
 * <p>四条硬属性：</p>
 * <ul>
 *   <li><b>一次性</b>：决策走条件更新 {@code WHERE status='PENDING'}，抢不到就是已被处理；</li>
 *   <li><b>时效</b>：默认 120s，超时置 EXPIRED 并让模型收到"审批超时"；</li>
 *   <li><b>绑定</b>：(runId, toolCallId, inputDigest) 由 agent 在 resume 时校验；</li>
 *   <li><b>留痕</b>：决策人、入口、时间、备注全部落库。</li>
 * </ul>
 */
@Service
public class ApprovalService {

    private static final Logger log = LoggerFactory.getLogger(ApprovalService.class);

    private final ApprovalRequestMapper mapper;
    private final AidaProperties props;
    private final RunEventPublisher publisher;
    private final org.springframework.context.ApplicationEventPublisher events;

    public ApprovalService(ApprovalRequestMapper mapper, AidaProperties props, RunEventPublisher publisher,
                           org.springframework.context.ApplicationEventPublisher events) {
        this.mapper = mapper;
        this.props = props;
        this.publisher = publisher;
        this.events = events;
    }

    /**
     * 创建待审批单，并把 {@code tool.approval_required} 推给前端。
     *
     * <p>事件在这里发而不是让 agent 发：审批单在 Java 落库，只有这里能保证
     * "事件里的 approvalId 一定存在且未过期"，也避免 agent 节点重跑时重复推送。</p>
     */
    public ApprovalRequestEntity createPending(String runId, String toolCallId, String toolName,
                                               String level, String reason, String inputDigest,
                                               String entry, Map<String, Object> input) {
        LocalDateTime now = now();
        ApprovalRequestEntity entity = new ApprovalRequestEntity();
        entity.setId(Ulid.next());
        entity.setRunId(runId);
        entity.setToolCallId(toolCallId);
        entity.setLevel(level);
        entity.setReason(trim(reason, 500));
        entity.setInputDigest(inputDigest);
        entity.setStatus("PENDING");
        entity.setExpiresAt(now.plusSeconds(Math.max(1, props.getApproval().getTtlSec())));
        entity.setEntry(entry == null ? "WEB" : entry);
        entity.setCreatedAt(now);
        mapper.insert(entity);

        Map<String, Object> data = new LinkedHashMap<>();
        data.put("runId", runId);
        data.put("approvalId", entity.getId());
        data.put("toolCallId", toolCallId);
        data.put("toolName", toolName);
        data.put("input", input == null ? Map.of() : input);
        data.put("inputDigest", inputDigest);
        data.put("reason", entity.getReason());
        data.put("expiresAt", entity.getExpiresAt().toInstant(ZoneOffset.UTC).toEpochMilli());
        publisher.publish(runId, "tool.approval_required", data);
        // IM 远程入口据此生成一次性口令；Web 入口没有订阅者，等于无操作
        events.publishEvent(new com.aida.common.event.ApprovalCreatedEvent(
                runId, entity.getId(), toolName, inputDigest, entity.getEntry()));
        log.info("待审批：approval={} run={} tool={} level={} ttl={}s",
                entity.getId(), runId, toolName, level, props.getApproval().getTtlSec());
        return entity;
    }

    public ApprovalRequestEntity requirePending(String approvalId) {
        ApprovalRequestEntity entity = mapper.selectById(approvalId);
        if (entity == null) {
            throw new BizException(ErrorCode.APPROVAL_NOT_FOUND);
        }
        return entity;
    }

    public List<ApprovalRequestEntity> listPending() {
        return mapper.selectList(Wrappers.<ApprovalRequestEntity>lambdaQuery()
                .eq(ApprovalRequestEntity::getStatus, "PENDING")
                .gt(ApprovalRequestEntity::getExpiresAt, now())
                .orderByDesc(ApprovalRequestEntity::getCreatedAt));
    }

    public List<ApprovalRequestEntity> listByRun(String runId) {
        return mapper.selectList(Wrappers.<ApprovalRequestEntity>lambdaQuery()
                .eq(ApprovalRequestEntity::getRunId, runId)
                .orderByDesc(ApprovalRequestEntity::getCreatedAt));
    }

    /**
     * 决策：APPROVE / DENY。
     *
     * @return 已落库的审批单（调用方据此触发 agent resume）
     */
    public ApprovalRequestEntity decide(String approvalId, String decision, String comment, String user) {
        ApprovalRequestEntity entity = requirePending(approvalId);
        String status = "APPROVE".equalsIgnoreCase(decision) ? "APPROVED" : "DENIED";
        LocalDateTime now = now();

        int affected = mapper.consume(approvalId, status, user, now, trim(comment, 500), now);
        if (affected == 0) {
            // 抢不到：要么已过期，要么已被处理（一次性语义）
            ApprovalRequestEntity latest = mapper.selectById(approvalId);
            boolean expired = latest != null && latest.getExpiresAt() != null
                    && latest.getExpiresAt().isBefore(now);
            throw new BizException(expired ? ErrorCode.APPROVAL_EXPIRED : ErrorCode.APPROVAL_ALREADY_DECIDED);
        }
        entity.setStatus(status);
        entity.setDecidedBy(user);
        entity.setDecidedAt(now);
        entity.setComment(comment);
        log.info("审批决策：approval={} status={} by={}", approvalId, status, user);
        return entity;
    }

    /**
     * 超时清理：把过期的 PENDING 置为 EXPIRED，并返回**被置为过期的那些单子**。
     *
     * <p>返回实体是为了让调用方继续把"审批超时"这个结论推给 agent——
     * 图还挂在 interrupt 上，没人唤醒就会一直占着 checkpoint 和会话锁。</p>
     */
    public List<ApprovalRequestEntity> expireOverdue() {
        LocalDateTime now = now();
        List<ApprovalRequestEntity> overdue = mapper.selectList(
                Wrappers.<ApprovalRequestEntity>lambdaQuery()
                        .eq(ApprovalRequestEntity::getStatus, "PENDING")
                        .le(ApprovalRequestEntity::getExpiresAt, now));
        if (overdue.isEmpty()) {
            return List.of();
        }
        mapper.expireOverdue(now);
        log.info("审批超时自动拒绝：{} 条", overdue.size());
        return overdue;
    }

    private static String trim(String text, int max) {
        if (text == null) {
            return null;
        }
        return text.length() <= max ? text : text.substring(0, max);
    }

    private static LocalDateTime now() {
        return LocalDateTime.now(ZoneOffset.UTC);
    }
}
