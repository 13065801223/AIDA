package com.aida.taskbus;

import com.aida.config.AidaProperties;
import com.aida.taskbus.store.TaskMessageStore;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 落库 + 领取 + 重试策略的公共实现；子类只负责"唤醒"。
 *
 * <p>之所以把重试/死信放在这里而不是 worker：不同实现（Redis / 进程内 / 未来的
 * RabbitMQ）在"重试几次算死信"这件事上必须完全一致，否则换实现就是换行为。</p>
 */
public abstract class AbstractDbTaskBus implements TaskBus {

    private static final Logger log = LoggerFactory.getLogger(AbstractDbTaskBus.class);

    protected final TaskMessageStore store;
    protected final AidaProperties props;
    protected final ObjectMapper objectMapper;
    private final Map<String, TaskHandler> handlers = new ConcurrentHashMap<>();

    protected AbstractDbTaskBus(TaskMessageStore store, AidaProperties props, ObjectMapper objectMapper) {
        this.store = store;
        this.props = props;
        this.objectMapper = objectMapper;
    }

    // ------------------------------------------------------------------ 投递

    @Override
    public String publish(String topic, String dedupKey, Map<String, Object> payload) {
        String json;
        try {
            json = objectMapper.writeValueAsString(payload == null ? Map.of() : payload);
        } catch (Exception ex) {
            throw new IllegalArgumentException("任务负载无法序列化：" + ex.getMessage(), ex);
        }
        String id = store.enqueue(topic, dedupKey, json);
        try {
            signal(topic, id);
        } catch (Exception ex) {
            // 唤醒失败不影响正确性：worker 的数据库轮询会在一个周期内捡起它
            log.warn("任务唤醒失败（不影响投递，等下一轮扫描）：topic={} id={} err={}",
                    topic, id, ex.toString());
        }
        log.info("任务已投递：topic={} id={} dedup={}", topic, id, dedupKey);
        return id;
    }

    /** 实现方的"有新消息了"通知。默认无操作（纯轮询也正确）。 */
    protected void signal(String topic, String messageId) {
        // no-op
    }

    @Override
    public void subscribe(String topic, TaskHandler handler) {
        handlers.put(topic, handler);
        log.info("已注册任务处理器：topic={} handler={}", topic, handler.getClass().getSimpleName());
    }

    protected TaskHandler handlerOf(String topic) {
        return handlers.get(topic);
    }

    // ------------------------------------------------------------------ 确认

    @Override
    public void ack(TaskMessage message) {
        store.ack(message.id());
    }

    @Override
    public boolean retry(TaskMessage message, String error) {
        int maxAttempts = Math.max(1, props.getTaskbus().getMaxAttempts());
        if (message.attempts() >= maxAttempts) {
            deadLetter(message, error);
            return true;
        }
        int backoff = Math.max(1, props.getTaskbus().getBackoffSec());
        LocalDateTime next = LocalDateTime.now(ZoneOffset.UTC).plusSeconds((long) backoff * message.attempts());
        store.retry(message.id(), error, next);
        log.warn("任务失败，{}s 后重试（第 {}/{} 次）：id={} err={}",
                backoff * message.attempts(), message.attempts(), maxAttempts, message.id(), error);
        return false;
    }

    @Override
    public void deadLetter(TaskMessage message, String error) {
        store.dead(message.id(), error);
        log.error("任务进入死信：id={} topic={} attempts={} err={}",
                message.id(), message.topic(), message.attempts(), error);
    }

    @Override
    public List<TaskMessage> poll(String topic, int max) {
        return store.claim(topic, max, props.getTaskbus().getLeaseSec());
    }

    @Override
    public void heartbeat(TaskMessage message) {
        store.heartbeat(message.id());
    }
}
