package com.aida.common.event;

/**
 * 审批单创建事件（进程内）。
 *
 * <p>为什么用事件而不是让 permission 直接调 channel：ADR-0001 要求 feature 之间
 * 不穿透内部实现。审批只声明"有一张待审批单产生了、入口是什么"，
 * 谁关心谁自己订阅 —— 目前是 IM 远程入口关心（要生成一次性口令）。</p>
 */
public record ApprovalCreatedEvent(String runId, String approvalId, String toolName,
                                   String inputDigest, String entry) {
}
