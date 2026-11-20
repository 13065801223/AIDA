package com.aida.taskbus;

import com.aida.config.AidaProperties;
import com.aida.taskbus.store.TaskMessageStore;
import com.fasterxml.jackson.databind.ObjectMapper;

import java.util.List;
import java.util.Map;

/**
 * RabbitMQ 实现占位（server profile，M4 才接入）。
 *
 * <p>为什么现在写：{@code TaskBus} 抽象是否成立，唯一的检验标准是"换一个实现要不要
 * 改业务代码"。把桩先摆在这里，M4 只需要填 {@code signal}/{@code poll} 两处。</p>
 *
 * <p>为什么桩不静默降级：配置里选了 rabbitmq 却跑着 Redis，是最难排查的一类问题。
 * 这里直接抛错，由 {@code TaskBusConfiguration} 在启动时失败，逼配置回到真实状态。</p>
 */
public class RabbitMqBus extends AbstractDbTaskBus {

    public RabbitMqBus(TaskMessageStore store, AidaProperties props, ObjectMapper objectMapper) {
        super(store, props, objectMapper);
    }

    @Override
    public String publish(String topic, String dedupKey, Map<String, Object> payload) {
        throw new UnsupportedOperationException(
                "taskbus.type=rabbitmq 尚未接入（计划 M4）。当前请使用 redis 或 inprocess。");
    }

    @Override
    public List<TaskMessage> poll(String topic, int max) {
        throw new UnsupportedOperationException(
                "taskbus.type=rabbitmq 尚未接入（计划 M4）。当前请使用 redis 或 inprocess。");
    }
}
