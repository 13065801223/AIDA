package com.aida.channel.service;

import com.aida.channel.store.ChannelOtpEntity;
import com.aida.channel.store.ChannelOtpMapper;
import com.aida.common.Ulid;
import com.baomidou.mybatisplus.core.toolkit.Wrappers;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

import java.time.LocalDateTime;
import java.time.ZoneOffset;

/**
 * 远程审批的一次性口令 challenge。
 *
 * <p>规则（任务卡）：TTL 120s、单次有效、错 3 次锁定。这里只管 challenge 的生命周期，
 * PIN 校验交给 {@link ChannelAccountService}，审批决策交给 {@code ApprovalService}——
 * 三段职责分开，任何一段出问题都不会互相污染。</p>
 */
@Service
public class ChannelOtpService {

    private static final Logger log = LoggerFactory.getLogger(ChannelOtpService.class);

    public static final int TTL_SECONDS = 120;
    public static final int MAX_ATTEMPTS = 3;

    private final ChannelOtpMapper mapper;

    public ChannelOtpService(ChannelOtpMapper mapper) {
        this.mapper = mapper;
    }

    /** 为一次待审批创建 challenge；同一 peer 旧的 PENDING 先置 EXPIRED，避免多单并存。 */
    public ChannelOtpEntity create(String userId, String channel, String peerId,
                                   String approvalId, String runId) {
        LocalDateTime now = LocalDateTime.now(ZoneOffset.UTC);
        expirePending(channel, peerId, now);
        ChannelOtpEntity entity = new ChannelOtpEntity();
        entity.setId(Ulid.next());
        entity.setUserId(userId);
        entity.setChannel(channel);
        entity.setPeerId(peerId);
        entity.setApprovalId(approvalId);
        entity.setRunId(runId);
        entity.setStatus("PENDING");
        entity.setAttempts(0);
        entity.setExpiresAt(now.plusSeconds(TTL_SECONDS));
        entity.setCreatedAt(now);
        entity.setUpdatedAt(now);
        mapper.insert(entity);
        log.info("口令 challenge 已创建：channel={} approval={} ttl={}s", channel, approvalId, TTL_SECONDS);
        return entity;
    }

    /** 取当前 peer 最新一条未过期的 PENDING；超时的顺手置 EXPIRED。 */
    public ChannelOtpEntity findPending(String channel, String peerId) {
        ChannelOtpEntity row = mapper.selectOne(Wrappers.<ChannelOtpEntity>lambdaQuery()
                .eq(ChannelOtpEntity::getChannel, channel)
                .eq(ChannelOtpEntity::getPeerId, peerId)
                .eq(ChannelOtpEntity::getStatus, "PENDING")
                .orderByDesc(ChannelOtpEntity::getCreatedAt)
                .last("LIMIT 1"));
        if (row == null) {
            return null;
        }
        if (row.getExpiresAt() != null && row.getExpiresAt().isBefore(LocalDateTime.now(ZoneOffset.UTC))) {
            mark(row.getId(), "EXPIRED");
            return null;
        }
        return row;
    }

    public void mark(String id, String status) {
        ChannelOtpEntity patch = new ChannelOtpEntity();
        patch.setId(id);
        patch.setStatus(status);
        patch.setUpdatedAt(LocalDateTime.now(ZoneOffset.UTC));
        mapper.updateById(patch);
    }

    /** 记录一次失败；返回失败后的累计次数。 */
    public int recordFailure(String id, int currentAttempts) {
        int next = currentAttempts + 1;
        ChannelOtpEntity patch = new ChannelOtpEntity();
        patch.setId(id);
        patch.setAttempts(next);
        patch.setStatus(next >= MAX_ATTEMPTS ? "LOCKED" : "PENDING");
        patch.setUpdatedAt(LocalDateTime.now(ZoneOffset.UTC));
        mapper.updateById(patch);
        if (next >= MAX_ATTEMPTS) {
            log.warn("口令连续失败 {} 次，已锁定：otp={}", next, id);
        }
        return next;
    }

    private void expirePending(String channel, String peerId, LocalDateTime now) {
        mapper.update(null, Wrappers.<ChannelOtpEntity>lambdaUpdate()
                .eq(ChannelOtpEntity::getChannel, channel)
                .eq(ChannelOtpEntity::getPeerId, peerId)
                .eq(ChannelOtpEntity::getStatus, "PENDING")
                .set(ChannelOtpEntity::getStatus, "EXPIRED")
                .set(ChannelOtpEntity::getUpdatedAt, now));
    }
}
