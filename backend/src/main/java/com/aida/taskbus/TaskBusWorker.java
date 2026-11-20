package com.aida.taskbus;

import com.aida.config.AidaProperties;
import com.aida.taskbus.store.TaskMessageStore;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 任务投递循环：唯一一处"领取 → 处理 → ack/retry"。
 *
 * <p>三点刻意设计：</p>
 * <ol>
 *   <li><b>启动先重排</b>：进程被杀时停在 PROCESSING 的消息必须先回队列，
 *       否则它们既不会被重试、也不会进死信，等于永久丢失；</li>
 *   <li><b>按主题串行</b>：同一个 topic 的处理器在本机是串行的（一个扫描线程），
 *       避免"定时任务同时触发两个 run 撞会话锁"；</li>
 *   <li><b>处理异常不外抛</b>：一条任务失败不能影响同批其它任务，更不能让
 *       调度线程停摆。</li>
 * </ol>
 */
@Component
public class TaskBusWorker {

    private static final Logger log = LoggerFactory.getLogger(TaskBusWorker.class);

    private final TaskBus bus;
    private final TaskMessageStore store;
    private final AidaProperties props;
    private final Map<String, TaskHandler> handlers = new LinkedHashMap<>();

    public TaskBusWorker(TaskBus bus, TaskMessageStore store, AidaProperties props,
                         List<TaskSubscriber> subscribers) {
        this.bus = bus;
        this.store = store;
        this.props = props;
        for (TaskSubscriber subscriber : subscribers) {
            handlers.put(subscriber.topic(), subscriber.handler());
            bus.subscribe(subscriber.topic(), subscriber.handler());
        }
        log.info("TaskBus 已注册 {} 个主题：{}", handlers.size(), handlers.keySet());
    }

    @EventListener(ApplicationReadyEvent.class)
    public void requeueOnStartup() {
        int requeued = store.requeueUnfinished();
        if (requeued > 0) {
            log.warn("启动恢复：{} 条未完成任务已重新排队", requeued);
        }
        log.info("TaskBus 现状：待处理 {} 条，死信 {} 条",
                store.countByStatus(TaskMessageStore.PENDING), store.countByStatus(TaskMessageStore.DEAD));
    }

    @Scheduled(fixedDelayString = "${aida.taskbus.poll-ms:1000}")
    public void dispatch() {
        int batchSize = Math.max(1, props.getTaskbus().getBatchSize());
        for (Map.Entry<String, TaskHandler> entry : handlers.entrySet()) {
            String topic = entry.getKey();
            List<TaskMessage> batch;
            try {
                batch = bus.poll(topic, batchSize);
            } catch (Exception ex) {
                log.warn("领取任务失败：topic={} err={}", topic, ex.toString());
                continue;
            }
            for (TaskMessage message : batch) {
                handleOne(topic, entry.getValue(), message);
            }
        }
    }

    private void handleOne(String topic, TaskHandler handler, TaskMessage message) {
        long startedAt = System.nanoTime();
        try {
            handler.handle(message);
            bus.ack(message);
            log.info("任务完成：topic={} id={} attempts={} cost={}ms", topic, message.id(),
                    message.attempts(), (System.nanoTime() - startedAt) / 1_000_000);
        } catch (Exception ex) {
            String error = ex.getClass().getSimpleName() + ": " + ex.getMessage();
            try {
                boolean dead = bus.retry(message, error);
                if (dead) {
                    log.error("任务转死信：topic={} id={} err={}", topic, message.id(), error);
                }
            } catch (Exception retryEx) {
                log.error("任务重试登记失败（将等待租约回收）：id={} err={}", message.id(), retryEx.toString());
            }
        }
    }
}
