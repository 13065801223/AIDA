package com.aida.chat.service;

import com.aida.chat.store.ChatMessageEntity;
import com.aida.chat.store.ChatMessageMapper;
import com.aida.chat.store.ChatSessionEntity;
import com.aida.chat.store.ChatSessionMapper;
import com.aida.common.BizException;
import com.aida.common.ErrorCode;
import com.aida.common.OwnershipGuard;
import com.aida.common.Ulid;
import com.aida.common.softdelete.SoftDeleteService;
import com.aida.common.softdelete.SoftDeleteTable;
import com.aida.permission.domain.PermissionMode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.baomidou.mybatisplus.core.toolkit.Wrappers;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.List;

/**
 * 会话与消息读写。
 *
 * <p>两条纪律：</p>
 * <ul>
 *   <li>删除一律走 {@link SoftDeleteService}（ADR-0002），删会话时连带把它下面的
 *       消息一起标记，同一个事务里完成，避免"会话没了消息还在列表里"；</li>
 *   <li>消息 seq 在会话内单调递增，历史分页与 agent 回放都按 seq 排序，
 *       不使用 created_at 排序（同一毫秒可能多条）。</li>
 * </ul>
 */
@Service
public class ConversationService {

    private static final Logger log = LoggerFactory.getLogger(ConversationService.class);

    /** 会话标题取首条用户消息前 N 个字符。 */
    private static final int TITLE_MAX = 40;

    private final ChatSessionMapper sessionMapper;
    private final ChatMessageMapper messageMapper;
    private final SoftDeleteService softDeleteService;
    private final ObjectMapper objectMapper;

    public ConversationService(ChatSessionMapper sessionMapper, ChatMessageMapper messageMapper,
                               SoftDeleteService softDeleteService, ObjectMapper objectMapper) {
        this.sessionMapper = sessionMapper;
        this.messageMapper = messageMapper;
        this.softDeleteService = softDeleteService;
        this.objectMapper = objectMapper;
    }

    // ------------------------------------------------------------------ 会话

    public List<ChatSessionEntity> listSessions(String userId, int limit) {
        return sessionMapper.selectList(Wrappers.<ChatSessionEntity>lambdaQuery()
                .eq(ChatSessionEntity::getUserId, userId)
                .eq(ChatSessionEntity::getArchived, false)
                .orderByDesc(ChatSessionEntity::getLastMessageAt)
                .orderByDesc(ChatSessionEntity::getCreatedAt)
                .last("LIMIT " + Math.max(1, Math.min(limit, 200))));
    }

    public ChatSessionEntity createSession(String userId, String title, String entry) {
        LocalDateTime now = now();
        ChatSessionEntity entity = new ChatSessionEntity();
        entity.setId(Ulid.next());
        entity.setUserId(userId);
        entity.setTitle(trim(title, 200));
        entity.setEntry(entry == null ? "WEB" : entry);
        entity.setStatus("ACTIVE");
        entity.setArchived(false);
        entity.setCreatedAt(now);
        entity.setUpdatedAt(now);
        sessionMapper.insert(entity);
        return entity;
    }

    public ChatSessionEntity requireSession(String sessionId, String userId) {
        ChatSessionEntity entity = sessionMapper.selectById(sessionId);
        if (entity == null) {
            throw new BizException(ErrorCode.SESSION_NOT_FOUND);
        }
        // 多用户阶段这里就是隔离边界：存在但不是你的 → 403（不是 404，
        // 因为"没这个会话"和"不是你的会话"对排障是两件事）
        OwnershipGuard.check(userId, entity.getUserId(), "会话");
        return entity;
    }

    @Transactional
    public void deleteSession(String sessionId, String userId, String operator) {
        requireSession(sessionId, userId);
        softDeleteService.markDeleted(SoftDeleteTable.CHAT_SESSION, sessionId, operator);
        List<ChatMessageEntity> messages = messageMapper.selectList(
                Wrappers.<ChatMessageEntity>lambdaQuery().eq(ChatMessageEntity::getSessionId, sessionId));
        for (ChatMessageEntity message : messages) {
            softDeleteService.markDeleted(SoftDeleteTable.CHAT_MESSAGE, message.getId(), operator);
        }
        log.info("会话已软删：session={} 连带消息 {} 条", sessionId, messages.size());
    }

    public void touchSession(String sessionId, String titleIfEmpty) {
        ChatSessionEntity entity = sessionMapper.selectById(sessionId);
        if (entity == null) {
            return;
        }
        entity.setLastMessageAt(now());
        entity.setUpdatedAt(now());
        if (titleIfEmpty != null && (entity.getTitle() == null || entity.getTitle().isBlank())) {
            entity.setTitle(trim(titleIfEmpty, TITLE_MAX));
        }
        sessionMapper.updateById(entity);
    }

    // ------------------------------------------------------------------ 权限档位（M5-P1）

    /**
     * 读会话的权限档位；会话不存在返回 STRICT（判定链上宁可更严）。
     *
     * <p>刻意不缓存：档位是安全边界，用户刚改完就该在**下一次工具调用**生效。
     * 一次工具调用多一次主键查询，代价可以忽略（会话页一次也就几条）。</p>
     */
    public String permissionModeOf(String sessionId) {
        if (sessionId == null || sessionId.isBlank()) {
            return PermissionMode.STRICT.name();
        }
        ChatSessionEntity entity = sessionMapper.selectById(sessionId);
        if (entity == null || entity.getPermissionMode() == null) {
            return PermissionMode.STRICT.name();
        }
        return PermissionMode.parse(entity.getPermissionMode()).name();
    }

    /** 改会话档位。只允许改自己名下的会话。 */
    public ChatSessionEntity setPermissionMode(String sessionId, String userId, String mode) {
        ChatSessionEntity entity = requireSession(sessionId, userId);
        entity.setPermissionMode(PermissionMode.parse(mode).name());
        entity.setUpdatedAt(now());
        sessionMapper.updateById(entity);
        log.info("会话权限档位已更新：session={} mode={}", sessionId, entity.getPermissionMode());
        return entity;
    }

    // ------------------------------------------------------------------ 任务卡（M5-P3）

    /**
     * 任务卡：本轮的总目标 + 已确认约束。
     *
     * <p>由 agent 在 prepare 阶段抽出、通过 {@code task.card} 事件回传，这里只存不解。
     * 它存在的意义是"压缩之后约束还在"：模型总结会把历史换掉，但任务卡会被
     * 原样拼回压缩后的上下文里（见 agent/compaction.py）。</p>
     */
    public void updateTaskCard(String sessionId, Object taskCard) {
        if (sessionId == null || sessionId.isBlank() || taskCard == null) {
            return;
        }
        String taskCardJson;
        try {
            taskCardJson = objectMapper.writeValueAsString(taskCard);
        } catch (Exception ex) {
            log.warn("任务卡序列化失败，忽略本次更新：session={} err={}", sessionId, ex.toString());
            return;
        }
        if (taskCardJson.isBlank() || "null".equals(taskCardJson)) {
            return;
        }
        ChatSessionEntity entity = sessionMapper.selectById(sessionId);
        if (entity == null) {
            return;
        }
        ChatSessionEntity update = new ChatSessionEntity();
        update.setId(sessionId);
        update.setTaskCard(taskCardJson.length() > 4000 ? taskCardJson.substring(0, 4000) : taskCardJson);
        update.setTaskCardAt(now());
        sessionMapper.updateById(update);
    }

    /** 读任务卡（记忆页展示用）；会话不存在或不是自己的走统一的 403/404。 */
    public ChatSessionEntity taskCardOf(String sessionId, String userId) {
        return requireSession(sessionId, userId);
    }

    // ------------------------------------------------------------------ 消息

    public List<ChatMessageEntity> listMessages(String sessionId, long afterSeq, int limit) {
        return messageMapper.selectList(Wrappers.<ChatMessageEntity>lambdaQuery()
                .eq(ChatMessageEntity::getSessionId, sessionId)
                .gt(ChatMessageEntity::getSeq, afterSeq)
                .orderByAsc(ChatMessageEntity::getSeq)
                .last("LIMIT " + Math.max(1, Math.min(limit, 500))));
    }

    /** 历史回放（给 agent）：按 seq 升序取最近 N 条，只要文本。 */
    public List<ChatMessageEntity> recentHistory(String sessionId, int limit) {
        List<ChatMessageEntity> rows = messageMapper.selectList(
                Wrappers.<ChatMessageEntity>lambdaQuery()
                        .eq(ChatMessageEntity::getSessionId, sessionId)
                        .in(ChatMessageEntity::getRole, List.of("user", "assistant"))
                        .orderByDesc(ChatMessageEntity::getSeq)
                        .last("LIMIT " + Math.max(1, Math.min(limit, 200))));
        // 查询用倒序拿最近的，返回前翻回正序
        return rows.reversed();
    }

    /**
     * 会话最后一条用户消息的文本（重跑用）。
     *
     * <p>重跑不存"原始 prompt"副本：用户消息本身就是唯一的输入记录，
     * 再存一份就有两个真相源，改一处忘一处就会重跑错内容。</p>
     */
    public String lastUserMessage(String sessionId) {
        ChatMessageEntity row = messageMapper.selectOne(Wrappers.<ChatMessageEntity>lambdaQuery()
                .eq(ChatMessageEntity::getSessionId, sessionId)
                .eq(ChatMessageEntity::getRole, "user")
                .orderByDesc(ChatMessageEntity::getSeq)
                .last("LIMIT 1"));
        return row == null ? null : row.getContent();
    }

    public ChatMessageEntity appendMessage(String sessionId, String runId, String role, String content,
                                          String contentType, int tokenIn, int tokenOut) {
        long nextSeq = nextSeq(sessionId);
        ChatMessageEntity entity = new ChatMessageEntity();
        entity.setId(Ulid.next());
        entity.setSessionId(sessionId);
        entity.setRunId(runId);
        entity.setSeq(nextSeq);
        entity.setRole(role);
        entity.setContent(content == null ? "" : content);
        entity.setContentType(contentType == null ? "text" : contentType);
        entity.setTokenIn(tokenIn);
        entity.setTokenOut(tokenOut);
        entity.setCreatedAt(now());
        messageMapper.insert(entity);
        return entity;
    }

    private long nextSeq(String sessionId) {
        ChatMessageEntity last = messageMapper.selectOne(Wrappers.<ChatMessageEntity>lambdaQuery()
                .eq(ChatMessageEntity::getSessionId, sessionId)
                .orderByDesc(ChatMessageEntity::getSeq)
                .last("LIMIT 1"));
        return last == null || last.getSeq() == null ? 1L : last.getSeq() + 1;
    }

    private static String trim(String text, int max) {
        if (text == null) {
            return "";
        }
        String compact = text.strip();
        return compact.length() <= max ? compact : compact.substring(0, max);
    }

    private static LocalDateTime now() {
        return LocalDateTime.now(ZoneOffset.UTC);
    }
}
