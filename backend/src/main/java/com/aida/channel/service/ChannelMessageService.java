package com.aida.channel.service;

import com.aida.channel.store.ChannelMessageEntity;
import com.aida.channel.store.ChannelMessageMapper;
import com.aida.common.Ulid;
import com.baomidou.mybatisplus.core.toolkit.Wrappers;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DataAccessException;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.stereotype.Service;

import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.List;

/**
 * 入站/出站消息的持久化：去重、幂等、状态流转。
 *
 * <p>去重靠唯一索引（channel + external_msg_id）作为最终防线；插入前先查一次是
 * 为了**双方言一致**：MySQL 的唯一键冲突会被 Spring 翻成 {@code DuplicateKeyException}，
 * 而 SQLite（xerial）翻出来的是 {@code UncategorizedSQLException}（错误码 19），
 * 只 catch 前者会在桌面版变成 500。见 {@link #isDuplicate}。</p>
 */
@Service
public class ChannelMessageService {

    private static final Logger log = LoggerFactory.getLogger(ChannelMessageService.class);

    private static final int CONTENT_LIMIT = 8000;

    private final ChannelMessageMapper mapper;

    public ChannelMessageService(ChannelMessageMapper mapper) {
        this.mapper = mapper;
    }

    /** @return 新消息；重复消息返回 null（调用方按幂等处理） */
    public ChannelMessageEntity enqueue(String userId, String channel, String accountId, String peerId,
                                        String externalMsgId, String clientMsgId, String content) {
        if (externalMsgId != null && !externalMsgId.isBlank() && existsByExternal(channel, externalMsgId)) {
            log.info("重复消息已忽略：channel={} externalMsgId={} clientMsgId={}", channel, externalMsgId, clientMsgId);
            return null;
        }
        ChannelMessageEntity entity = new ChannelMessageEntity();
        entity.setId(Ulid.next());
        entity.setUserId(userId);
        entity.setChannel(channel);
        entity.setAccountId(accountId == null ? "" : accountId);
        entity.setPeerId(peerId);
        entity.setDirection("IN");
        entity.setExternalMsgId(blankToNull(externalMsgId));
        entity.setClientMsgId(blankToNull(clientMsgId));
        entity.setContent(truncate(content));
        entity.setStatus("PENDING");
        entity.setCreatedAt(now());
        entity.setUpdatedAt(now());
        try {
            mapper.insert(entity);
            return entity;
        } catch (DataAccessException ex) {
            if (!isDuplicate(ex)) {
                throw ex;
            }
            log.info("重复消息已忽略（唯一键冲突）：channel={} externalMsgId={} clientMsgId={}",
                    channel, externalMsgId, clientMsgId);
            return null;
        }
    }

    /** 白名单外的消息也落一条 DROPPED，用于事后审计"谁在敲门"。 */
    public void recordDropped(String channel, String accountId, String peerId, String externalMsgId,
                              String content) {
        if (externalMsgId != null && !externalMsgId.isBlank() && existsByExternal(channel, externalMsgId)) {
            return;
        }
        ChannelMessageEntity entity = new ChannelMessageEntity();
        entity.setId(Ulid.next());
        entity.setChannel(channel);
        entity.setAccountId(accountId == null ? "" : accountId);
        entity.setPeerId(peerId == null ? "" : peerId);
        entity.setDirection("IN");
        entity.setExternalMsgId(blankToNull(externalMsgId));
        entity.setContent(truncate(content));
        entity.setStatus("DROPPED");
        entity.setCreatedAt(now());
        entity.setUpdatedAt(now());
        try {
            mapper.insert(entity);
        } catch (DataAccessException ex) {
            if (!isDuplicate(ex)) {
                throw ex;
            }
            // 同一 msgId 重复投递，忽略即可
        }
    }

    /** 同一渠道下这个外部消息 id 是否已经落过库（含逻辑删除行，唯一索引仍然生效）。 */
    private boolean existsByExternal(String channel, String externalMsgId) {
        Long count = mapper.selectCount(Wrappers.<ChannelMessageEntity>lambdaQuery()
                .eq(ChannelMessageEntity::getChannel, channel)
                .eq(ChannelMessageEntity::getExternalMsgId, externalMsgId));
        return count != null && count > 0;
    }

    /**
     * 判断是否唯一键冲突：MySQL 抛 {@link DuplicateKeyException}，
     * SQLite 抛 {@code UncategorizedSQLException}（message 含 UNIQUE constraint failed）。
     */
    private static boolean isDuplicate(Throwable error) {
        for (Throwable current = error; current != null; current = current.getCause()) {
            if (current instanceof DuplicateKeyException) {
                return true;
            }
            String message = current.getMessage();
            if (message != null && (message.contains("UNIQUE constraint failed")
                    || message.contains("Duplicate entry"))) {
                return true;
            }
        }
        return false;
    }

    public ChannelMessageEntity require(String id) {
        ChannelMessageEntity row = mapper.selectById(id);
        if (row == null) {
            throw new IllegalArgumentException("消息不存在：" + id);
        }
        return row;
    }

    public void markProcessing(String id, String sessionId, String runId) {
        ChannelMessageEntity patch = new ChannelMessageEntity();
        patch.setId(id);
        patch.setSessionId(sessionId);
        patch.setRunId(runId);
        patch.setStatus("PROCESSING");
        patch.setUpdatedAt(now());
        mapper.updateById(patch);
    }

    public void markDone(String id) {
        ChannelMessageEntity patch = new ChannelMessageEntity();
        patch.setId(id);
        patch.setStatus("DONE");
        patch.setUpdatedAt(now());
        mapper.updateById(patch);
    }

    public void markFailed(String id, int errorCode) {
        ChannelMessageEntity patch = new ChannelMessageEntity();
        patch.setId(id);
        patch.setStatus("FAILED");
        patch.setErrorCode(errorCode);
        patch.setUpdatedAt(now());
        mapper.updateById(patch);
    }

    public List<ChannelMessageEntity> recent(String channel, int limit, String userId) {
        return mapper.selectList(Wrappers.<ChannelMessageEntity>lambdaQuery()
                .eq(userId != null && !userId.isBlank(), ChannelMessageEntity::getUserId, userId)
                .eq(channel != null && !channel.isBlank(), ChannelMessageEntity::getChannel, channel)
                .orderByDesc(ChannelMessageEntity::getCreatedAt)
                .last("LIMIT " + Math.max(1, Math.min(limit, 100))));
    }

    /** 找该 peer 最近一条成功起过 run 的消息，用于复用会话。 */
    public ChannelMessageEntity lastByPeer(String channel, String peerId) {
        return mapper.selectOne(Wrappers.<ChannelMessageEntity>lambdaQuery()
                .eq(ChannelMessageEntity::getChannel, channel)
                .eq(ChannelMessageEntity::getPeerId, peerId)
                .isNotNull(ChannelMessageEntity::getSessionId)
                .orderByDesc(ChannelMessageEntity::getCreatedAt)
                .last("LIMIT 1"));
    }

    /** run → 原始入站消息（审批挂起时据此找回 peerId）。 */
    public ChannelMessageEntity findByRunId(String runId) {
        if (runId == null || runId.isBlank()) {
            return null;
        }
        return mapper.selectOne(Wrappers.<ChannelMessageEntity>lambdaQuery()
                .eq(ChannelMessageEntity::getRunId, runId)
                .orderByDesc(ChannelMessageEntity::getCreatedAt)
                .last("LIMIT 1"));
    }

    private static String blankToNull(String value) {
        return value == null || value.isBlank() ? null : value;
    }

    private static String truncate(String content) {
        if (content == null) {
            return "";
        }
        return content.length() <= CONTENT_LIMIT ? content : content.substring(0, CONTENT_LIMIT);
    }

    private static LocalDateTime now() {
        return LocalDateTime.now(ZoneOffset.UTC);
    }
}
