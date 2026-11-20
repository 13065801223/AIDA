package com.aida.taskbus;

import com.aida.config.AidaProperties;
import com.aida.taskbus.store.TaskMessageStore;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.data.redis.core.StringRedisTemplate;

/**
 * 按 {@code aida.taskbus.type} 选实现（SPEC §2.2 的 {@code TaskBus} 抽象）。
 *
 * <p>三种取值：{@code redis}（dev）/ {@code inprocess}（desktop、单测）/
 * {@code rabbitmq}（server，M4 接入，现在选它会启动失败）。</p>
 */
@Configuration
public class TaskBusConfiguration {

    private static final Logger log = LoggerFactory.getLogger(TaskBusConfiguration.class);

    @Bean
    public TaskBus taskBus(TaskMessageStore store, AidaProperties props, ObjectMapper objectMapper,
                           org.springframework.beans.factory.ObjectProvider<StringRedisTemplate> redisProvider) {
        String type = props.getTaskbus().getType() == null ? "redis"
                : props.getTaskbus().getType().trim().toLowerCase();
        switch (type) {
            case "inprocess" -> {
                log.info("TaskBus 使用进程内实现（desktop / 单测）");
                return new InProcessTaskBus(store, props, objectMapper);
            }
            case "rabbitmq" -> {
                log.error("TaskBus=rabbitmq 尚未接入（M4）。当前请把 AIDA_TASKBUS_TYPE 设为 redis 或 inprocess。");
                throw new IllegalStateException("taskbus.type=rabbitmq 尚未接入（M4）");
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
}
