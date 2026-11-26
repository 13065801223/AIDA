package com.aida.taskbus;

import com.aida.config.AidaProperties;
import com.aida.taskbus.store.TaskMessageStore;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.amqp.core.Message;
import org.springframework.amqp.rabbit.core.RabbitTemplate;

import java.util.List;

/**
 * RabbitMQ 实现（server profile）：只做唤醒，状态仍在库（ADR-0003）。
 *
 * <p>与 Redis Stream 实现的差别只在 {@code signal}/{@code poll} 两处：</p>
 * <ul>
 *   <li>{@code signal} 往 fanout 交换机发一条 {@code messageId}；</li>
 *   <li>{@code poll} 先把队列里的信号尽量消费掉（读到即丢弃，内容不重要），
 *       再按 {@code next_attempt_at <= now} 从库里条件抢占。</li>
 * </ul>
 *
 * <p>"只当信号"这一点必须记住：看到队列里有消息，不代表这条任务还没被别人处理；
 * 是否需要处理只由库里的 status 决定。</p>
 */
public class RabbitMqBus extends AbstractDbTaskBus {

    private static final Logger log = LoggerFactory.getLogger(RabbitMqBus.class);

    public static final String EXCHANGE = "aida.taskbus";
    public static final String QUEUE = "aida.taskbus.signal";

    private final RabbitTemplate rabbit;

    public RabbitMqBus(TaskMessageStore store, AidaProperties props, ObjectMapper objectMapper,
                       RabbitTemplate rabbit) {
        super(store, props, objectMapper);
        this.rabbit = rabbit;
    }

    @Override
    protected void signal(String topic, String messageId) {
        rabbit.convertAndSend(EXCHANGE, "", messageId);
    }

    @Override
    public List<TaskMessage> poll(String topic, int max) {
        drainSignals();
        return super.poll(topic, max);
    }

    /** 把积压的信号读掉（最多 200 条），避免队列无限堆积。 */
    private void drainSignals() {
        for (int i = 0; i < 200; i++) {
            try {
                Message message = rabbit.receive(QUEUE);
                if (message == null) {
                    return;
                }
            } catch (RuntimeException ex) {
                log.warn("RabbitMQ 信号读取失败（退化为纯轮询）：{}", ex.toString());
                return;
            }
        }
    }

    /** 启动自检：配置选了 rabbitmq 但连不上时必须失败，不能静默降级（ADR-0003 §6）。 */
    public void verifyConnection() {
        try {
            rabbit.execute(channel -> {
                channel.queueDeclarePassive(QUEUE);
                return null;
            });
        } catch (RuntimeException ex) {
            throw new IllegalStateException("taskbus.type=rabbitmq 但 RabbitMQ 不可用：" + ex.getMessage(), ex);
        }
    }
}
