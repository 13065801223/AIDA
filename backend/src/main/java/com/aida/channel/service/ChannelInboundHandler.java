package com.aida.channel.service;

import com.aida.channel.store.ChannelMessageEntity;
import com.aida.chat.service.ConversationService;
import com.aida.chat.store.ChatSessionEntity;
import com.aida.run.service.RunService;
import com.aida.taskbus.TaskHandler;
import com.aida.taskbus.TaskMessage;
import com.aida.taskbus.TaskSubscriber;
import com.aida.taskbus.TaskTopics;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

import java.util.List;
import java.util.Map;

/**
 * {@code im.inbound} 的消费侧：把一条已落库的远程指令变成一次 run。
 *
 * <p>为什么不在收到消息时同步起 run：</p>
 * <ul>
 *   <li>agent 没起来、模型没配、会话被占用，这些都应该重试而不是把错误回给用户；</li>
 *   <li>TaskBus 已经带了重试 + 死信 + 重启恢复，复用它比自己写一套轻；</li>
 *   <li>电脑睡眠时消息先落 PENDING，唤醒后由 TaskBus 按序补跑 —— 这就是"离线队列"。</li>
 * </ul>
 */
@Component
public class ChannelInboundHandler implements TaskSubscriber {

    private static final Logger log = LoggerFactory.getLogger(ChannelInboundHandler.class);

    private final ChannelMessageService messages;
    private final ConversationService conversations;
    private final RunService runService;
    private final ObjectMapper objectMapper;

    public ChannelInboundHandler(ChannelMessageService messages, ConversationService conversations,
                                 RunService runService, ObjectMapper objectMapper) {
        this.messages = messages;
        this.conversations = conversations;
        this.runService = runService;
        this.objectMapper = objectMapper;
    }

    @Override
    public String topic() {
        return TaskTopics.IM_INBOUND;
    }

    @Override
    public TaskHandler handler() {
        return this::handle;
    }

    private void handle(TaskMessage message) throws Exception {
        Map<String, Object> payload = objectMapper.readValue(message.payload(),
                new TypeReference<Map<String, Object>>() {
                });
        String messageId = String.valueOf(payload.getOrDefault("messageId", ""));
        if (messageId.isBlank()) {
            log.warn("im.inbound 缺 messageId，跳过：task={}", message.id());
            return;
        }
        ChannelMessageEntity msg = messages.require(messageId);
        if (!"PENDING".equals(msg.getStatus())) {
            // 至少一次语义：重复投递时已经处理过就直接返回
            log.info("im.inbound 重复消费已忽略：message={} status={}", messageId, msg.getStatus());
            return;
        }
        String userId = msg.getUserId();
        if (userId == null || userId.isBlank()) {
            log.warn("im.inbound 缺 userId，无法起 run：message={}", messageId);
            messages.markFailed(messageId, 80001);
            return;
        }
        String sessionId = ensureSession(msg, userId);
        try {
            // 技能不支持远程指定：远程入口选不了"这一轮用哪个手册"，一律只给目录
            RunService.StartResult result = runService.start(sessionId, msg.getContent(),
                    List.of(), List.of(), userId, "im-" + messageId);
            messages.markProcessing(messageId, sessionId, result.runId());
            log.info("远程指令已起 run：channel={} message={} run={} session={}",
                    msg.getChannel(), messageId, result.runId(), sessionId);
        } catch (RuntimeException ex) {
            messages.markFailed(messageId, 30004);
            throw ex; // 交给 TaskBus 重试
        }
    }

    /** 同一 peer 复用一个会话：远程对话的价值在于"接着上次说"，不是每次新开。 */
    private String ensureSession(ChannelMessageEntity msg, String userId) {
        ChannelMessageEntity last = messages.lastByPeer(msg.getChannel(), msg.getPeerId());
        if (last != null && last.getSessionId() != null && !last.getSessionId().isBlank()) {
            try {
                conversations.requireSession(last.getSessionId(), userId);
                return last.getSessionId();
            } catch (RuntimeException ignored) {
                // 会话被删了就新建一个
            }
        }
        ChatSessionEntity session = conversations.createSession(userId,
                titleFor(msg.getChannel(), msg.getPeerId()), msg.getChannel());
        return session.getId();
    }

    private static String titleFor(String channel, String peerId) {
        String label = "WECHAT".equalsIgnoreCase(channel) ? "微信" : "QQ";
        String tail = peerId != null && peerId.length() > 6
                ? peerId.substring(peerId.length() - 6) : "unknown";
        return label + "：" + tail;
    }
}
