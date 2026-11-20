package com.aida.taskbus;

/**
 * 任务处理器。实现类应该是幂等的：同一条消息可能因为"处理成功但 ack 失败"
 * 而再次投递（至少一次语义），重复执行不能产生重复副作用。
 */
@FunctionalInterface
public interface TaskHandler {

    void handle(TaskMessage message) throws Exception;
}
