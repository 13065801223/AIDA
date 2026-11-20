package com.aida.taskbus;

/**
 * 一条待处理任务。
 *
 * @param id       消息 id（ULID）
 * @param topic    主题
 * @param payload  JSON 文本，由处理器自行反序列化（总线不认识业务结构）
 * @param attempts 已被领取次数（含本次），1 表示第一次处理
 */
public record TaskMessage(String id, String topic, String payload, int attempts) {
}
