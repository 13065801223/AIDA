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
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * 任务投递循环：唯一一处"领取 → 处理 → ack/retry"。
 *
 * <p>四点刻意设计：</p>
 * <ol>
 *   <li><b>启动先重排</b>：进程被杀时停在 PROCESSING 的消息必须先回队列，
 *       否则它们既不会被重试、也不会进死信，等于永久丢失；</li>
 *   <li><b>按主题串行、跨主题并行</b>：同一 topic 的处理器在一个专属单线程里排队执行
 *       （避免定时任务同时触发两个 run 撞会话锁），但 500MB PDF 的解析不会把
 *       调度派发线程堵住——M2 时这里是同步执行，M3 的长任务必须挪走；</li>
 *   <li><b>在飞即跳过</b>：某个主题还有一批没跑完时不再领取，避免把未来得及执行的
 *       消息提前标成 PROCESSING（那会让租约回收把它们再发一遍）；</li>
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
    private final Map<String, ExecutorService> executors = new LinkedHashMap<>();
    private final Map<String, AtomicBoolean> busy = new LinkedHashMap<>();

    public TaskBusWorker(TaskBus bus, TaskMessageStore store, AidaProperties props,
                         List<TaskSubscriber> subscribers) {
        this.bus = bus;
        this.store = store;
        this.props = props;
        AtomicInteger seq = new AtomicInteger();
        for (TaskSubscriber subscriber : subscribers) {
            handlers.put(subscriber.topic(), subscriber.handler());
            busy.put(subscriber.topic(), new AtomicBoolean(false));
            executors.put(subscriber.topic(), Executors.newSingleThreadExecutor(runnable -> {
                Thread thread = new Thread(runnable,
                        "aida-bus-" + subscriber.topic() + "-" + seq.incrementAndGet());
                thread.setDaemon(true);
                return thread;
            }));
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
            AtomicBoolean flag = busy.get(topic);
            if (flag == null || !flag.compareAndSet(false, true)) {
                // 上一批还在跑：不抢同一个主题，等它把队列排空
                continue;
            }
            TaskHandler handler = entry.getValue();
            executors.get(topic).submit(() -> {
                try {
                    // 一次 dispatch 内排空队列，但最多 32 批：给自投自收的主题留出让出点
                    for (int round = 0; round < 32; round++) {
                        List<TaskMessage> batch = bus.poll(topic, batchSize);
                        if (batch.isEmpty()) {
                            break;
                        }
                        for (TaskMessage message : batch) {
                            handleOne(topic, handler, message);
                        }
                    }
                } catch (Exception ex) {
                    log.warn("任务循环异常：topic={} err={}", topic, ex.toString());
                } finally {
                    flag.set(false);
                }
            });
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
