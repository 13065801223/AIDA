package com.aida.common.event;

import java.util.Map;

/**
 * run 事件出口（common 里的接口，实现由 run feature 提供）。
 *
 * <p>为什么放 common：permission 需要在审批单落库的同一刻把
 * {@code tool.approval_required} 推给前端，但 ADR-0001 不允许 feature 依赖
 * 另一个 feature 的内部实现。用接口倒置依赖，两边都只认 common。</p>
 *
 * <p>实现方必须容忍"run 不在本进程"的情况（进程重启后内存通道已销毁），
 * 此时静默丢弃即可——前端会通过 {@code /approvals?status=PENDING} 兜底。</p>
 */
public interface RunEventPublisher {

    void publish(String runId, String type, Map<String, Object> data);
}
