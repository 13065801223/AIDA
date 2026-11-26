package com.aida.taskbus;

import com.aida.config.AidaProperties;
import com.aida.taskbus.store.TaskMessageStore;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.amqp.core.AmqpAdmin;
import org.springframework.amqp.core.Binding;
import org.springframework.amqp.core.FanoutExchange;
import org.springframework.amqp.core.Queue;
import org.springframework.amqp.rabbit.core.RabbitTemplate;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.data.redis.core.StringRedisTemplate;

/**
 * 按 {@code aida.taskbus.type} 选实现（SPEC §2.2 的 {@code TaskBus} 抽象）。
 *
 * <p>三种取值：{@code redis}（dev）/ {@code inprocess}（desktop、单测）/
 * {@code rabbitmq}（server，M4 已接入）。选 rabbitmq 但连不上时**启动失败**，
 * 不静默降级（ADR-0003 §6）。</p>
 */
@Configuration
public class TaskBusConfiguration {

    private static final Logger log = LoggerFactory.getLogger(TaskBusConfiguration.class);

    @Bean
    public TaskBus taskBus(TaskMessageStore store, AidaProperties props, ObjectMapper objectMapper,
                           ObjectProvider<StringRedisTemplate> redisProvider,
                           ObjectProvider<RabbitTemplate> rabbitProvider,
                           ObjectProvider<AmqpAdmin> amqpAdminProvider) {
        String type = props.getTaskbus().getType() == null ? "redis"
                : props.getTaskbus().getType().trim().toLowerCase();
        switch (type) {
            case "inprocess" -> {
                log.info("TaskBus 使用进程内实现（desktop / 单测）");
                return new InProcessTaskBus(store, props, objectMapper);
            }
            case "rabbitmq" -> {
                RabbitTemplate rabbit = rabbitProvider.getIfAvailable();
                AmqpAdmin admin = amqpAdminProvider.getIfAvailable();
                if (rabbit == null || admin == null) {
                    throw new IllegalStateException(
                            "taskbus.type=rabbitmq 但 RabbitTemplate/AmqpAdmin 不可用（检查 spring.rabbitmq 配置）");
                }
                declareTopology(admin);
                RabbitMqBus bus = new RabbitMqBus(store, props, objectMapper, rabbit);
                bus.verifyConnection();
                log.info("TaskBus 使用 RabbitMQ（exchange={} queue={}），状态仍在 task_message 表",
                        RabbitMqBus.EXCHANGE, RabbitMqBus.QUEUE);
                return bus;
            }
            default -> {
                StringRedisTemplate redis = redisProvider.getIfAvailable();
                if (redis == null) {
                    throw new IllegalStateException(
                            "taskbus.type=redis 但 StringRedisTemplate 不可用（检查 spring.data.redis 配置）");
                }
                log.info("TaskBus 使用 Redis Stream（key 前缀 {}）", props.getTaskbus().getKeyPrefix());
                return new RedisStreamBus(store, props, objectMapper, redis);
            }
        }
    }

    /** fanout：多个 topic 共用一个信号队列，反正内容不重要。 */
    private void declareTopology(AmqpAdmin admin) {
        admin.declareExchange(new FanoutExchange(RabbitMqBus.EXCHANGE, true, false));
        admin.declareQueue(new Queue(RabbitMqBus.QUEUE, true));
        admin.declareBinding(new Binding(RabbitMqBus.QUEUE, Binding.DestinationType.QUEUE,
                RabbitMqBus.EXCHANGE, "", null));
    }
}
