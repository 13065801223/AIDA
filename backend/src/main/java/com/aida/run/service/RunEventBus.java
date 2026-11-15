package com.aida.run.service;

import com.aida.common.event.RunEventPublisher;
import com.aida.run.RunChannel;
import com.aida.run.RunChannelRegistry;
import com.aida.run.RunEvent;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

import java.util.Map;

/**
 * run 事件总线：内存通道（实时推流 + 本进程补发） + {@link RunEventWriter}（跨重启补发）。
 *
 * <p>同时实现 {@link RunEventPublisher}，让 permission feature 能在审批单落库的
 * 同一刻把 {@code tool.approval_required} 推进来，而不必依赖 run 的内部实现
 * （ADR-0001 的依赖方向要求）。</p>
 */
@Component
public class RunEventBus implements RunEventPublisher {

    private static final Logger log = LoggerFactory.getLogger(RunEventBus.class);

    private final RunChannelRegistry registry;
    private final RunEventWriter writer;

    public RunEventBus(RunChannelRegistry registry, RunEventWriter writer) {
        this.registry = registry;
        this.writer = writer;
    }

    @Override
    public void publish(String runId, String type, Map<String, Object> data) {
        RunChannel channel = registry.find(runId);
        if (channel == null) {
            // 进程重启后内存通道已销毁：事件无法补发到前端，但审批单已在库里，
            // 前端可通过 /approvals?status=PENDING 拿到（这是刻意的兜底路径）
            log.debug("run 通道不存在，丢弃实时事件：run={} type={}", runId, type);
            return;
        }
        RunEvent event = channel.publish(type, data);
        writer.append(runId, event);
    }

    /** 供 RunService 在收尾时把缓冲落干净（前端重连要能立刻补到）。 */
    public void flush(String runId) {
        writer.flushRun(runId);
    }
}
