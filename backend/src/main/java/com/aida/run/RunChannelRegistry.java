package com.aida.run;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 内存态 run 通道注册表：run 结束后保留一段时间，供断线重连补发。
 */
@Component
public class RunChannelRegistry {

    private static final Logger log = LoggerFactory.getLogger(RunChannelRegistry.class);

    /** 结束后保留时长，超过则移出内存（此后只能从 run_event 表补发）。 */
    private static final long RETAIN_MS = 30L * 60 * 1000;

    private final Map<String, RunChannel> channels = new ConcurrentHashMap<>();

    public RunChannel create(String runId) {
        RunChannel channel = new RunChannel(runId);
        channels.put(runId, channel);
        return channel;
    }

    public RunChannel find(String runId) {
        return channels.get(runId);
    }

    /** 活跃通道快照（心跳任务用：只给还没结束的 run 续心跳）。 */
    public java.util.Collection<RunChannel> active() {
        return channels.values();
    }

    @Scheduled(fixedDelay = 5L * 60 * 1000, initialDelay = 5L * 60 * 1000)
    public void evictExpired() {
        long now = System.currentTimeMillis();
        int before = channels.size();
        channels.entrySet().removeIf(e -> {
            RunChannel c = e.getValue();
            return c.isClosed() && now - c.createdAt() > RETAIN_MS;
        });
        int removed = before - channels.size();
        if (removed > 0) {
            log.debug("evicted {} finished run channels, remain={}", removed, channels.size());
        }
    }
}
