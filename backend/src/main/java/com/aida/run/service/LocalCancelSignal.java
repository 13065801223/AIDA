package com.aida.run.service;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;

import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 进程内取消信号（desktop）。
 *
 * <p>桌面版没有 Redis，但后端与 agent 在同一台机器上：真正的取消由
 * {@code AgentClient.cancelRun} 的 HTTP 调用完成。这里保留一份内存标记，
 * 只是为了让"同一 JVM 里其它需要判断取消状态的组件"有一个一致入口，
 * 语义与 Redis 版一致（runId 不复用，标记 1 小时后自然过期）。</p>
 */
@Component
@ConditionalOnProperty(name = "aida.run.cancel-store", havingValue = "memory")
public class LocalCancelSignal implements CancelSignal {

    private static final Logger log = LoggerFactory.getLogger(LocalCancelSignal.class);

    private static final long TTL_MS = 3_600_000L;

    private final Map<String, Long> marks = new ConcurrentHashMap<>();

    @Override
    public void mark(String runId) {
        if (runId == null || runId.isBlank()) {
            return;
        }
        long now = System.currentTimeMillis();
        marks.entrySet().removeIf(entry -> entry.getValue() < now);
        marks.put(runId, now + TTL_MS);
        log.info("已记录取消信号（进程内）：run={}", runId);
    }

    /** 供排障/单测使用：这个 run 是否在有效期内被标记过。 */
    public boolean isMarked(String runId) {
        Long expireAt = marks.get(runId);
        return expireAt != null && expireAt >= System.currentTimeMillis();
    }
}
