package com.aida.taskbus;

import java.util.List;
import java.util.Map;

/**
 * 任务消息总线（SPEC §2.2）。
 *
 * <p>抽象只覆盖"投递 + 确认"这五件事，不泄漏任何中间件细节：</p>
 * <ul>
 *   <li>{@link #publish}：投一条任务，返回消息 id；同 topic + dedupKey 重复投递只落一条；</li>
 *   <li>{@link #subscribe}：注册某 topic 的处理器（由 {@code TaskBusWorker} 驱动）；</li>
 *   <li>{@link #ack}：处理成功，落终态；</li>
 *   <li>{@link #retry}：处理失败，按退避重投；超过上限时**实现方负责**转死信并返回 true；</li>
 *   <li>{@link #deadLetter}：显式放弃（不可重试的错误），进死信等人工处理。</li>
 * </ul>
 *
 * <p><b>持久化不由实现方负责</b>：消息一律先落 {@code task_message} 表，
 * 实现方只决定"怎么被更快地唤醒"。这样即使 Redis 丢了数据、或者换 RabbitMQ，
 * 也不会出现"服务重启后任务凭空消失"。</p>
 */
public interface TaskBus {

    /**
     * 投递一条任务。
     *
     * @param dedupKey 可空；非空时在 topic 内去重（仅对未终结的消息生效）
     * @return 消息 id
     */
    String publish(String topic, String dedupKey, Map<String, Object> payload);

    void subscribe(String topic, TaskHandler handler);

    void ack(TaskMessage message);

    /** @return true 表示已转死信，false 表示还会重试 */
    boolean retry(TaskMessage message, String error);

    void deadLetter(TaskMessage message, String error);

    /**
     * 领取一批到期的任务。实现方可以在内部用 Stream/内存队列唤醒，
     * 但**必须**回落到数据库扫描，否则进程重启后到期任务永远不会被捡起来。
     */
    List<TaskMessage> poll(String topic, int max);

    /**
     * 续租：长任务（500MB PDF 解析）处理期间定时调用，避免被 {@code leaseSec}
     * 判成"进程崩溃留下的孤儿"而重复领取。
     *
     * <p>默认空实现：内存实现没有租约概念。</p>
     */
    default void heartbeat(TaskMessage message) {
        // no-op
    }
}
