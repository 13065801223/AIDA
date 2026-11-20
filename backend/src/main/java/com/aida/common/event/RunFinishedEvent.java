package com.aida.common.event;

/**
 * run 进入终态（COMPLETED / FAILED / CANCELLED）时发出的进程内事件。
 *
 * <p>为什么用事件而不是让 run 直接调 schedule：ADR-0001 要求 feature 之间不穿透
 * 内部实现。run 只声明"我结束了"，谁关心谁自己订阅——定时任务关心（要回写
 * last_status），M4 的微信入口也会关心（要回推消息）。</p>
 */
public record RunFinishedEvent(String runId, String sessionId, String status) {
}
