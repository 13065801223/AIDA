package com.aida.taskbus;

/**
 * 一个"订阅关系"：主题 + 处理器。
 *
 * <p>用接口而不是注解扫描：订阅关系是显式的，启动日志里能看到谁订了什么，
 * 不需要猜"这个 @Component 到底被谁调用了"。</p>
 */
public interface TaskSubscriber {

    String topic();

    TaskHandler handler();
}
