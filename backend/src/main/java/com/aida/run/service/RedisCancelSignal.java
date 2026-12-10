package com.aida.run.service;

import com.aida.config.AidaProperties;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Component;

import java.time.Duration;

/**
 * Redis 实现的取消信号（dev / server）。
 *
 * <p>为什么取消不能只靠内部 HTTP：{@code POST /runs/{id}/cancel} 打到 agent 只能
 * 取消"这个 agent 进程里当前活着的 task"。后端重启后内存里的 run 与 agent 的
 * task 已经对不上号，此时唯一还成立的通道是共享存储。Redis 只是传递"别做了"，
 * run 的终态仍由 agent 上报 {@code run.outcome} 决定——它才是唯一真相源。</p>
 *
 * <p>写失败不能阻塞取消流程：HTTP 那条路仍然会打一次，本地状态照常收敛。</p>
 */
@Component
@ConditionalOnProperty(name = "aida.run.cancel-store", havingValue = "redis", matchIfMissing = true)
public class RedisCancelSignal implements CancelSignal {

    private static final Logger log = LoggerFactory.getLogger(RedisCancelSignal.class);

    /** 标记保留 1 小时：runId 不会复用，残留无副作用，比"读后删除"更安全。 */
    private static final Duration TTL = Duration.ofHours(1);

    private final StringRedisTemplate redis;
    private final AidaProperties props;

    public RedisCancelSignal(StringRedisTemplate redis, AidaProperties props) {
        this.redis = redis;
        this.props = props;
    }

    @Override
    public void mark(String runId) {
        if (runId == null || runId.isBlank()) {
            return;
        }
        try {
            redis.opsForValue().set(key(runId), "1", TTL);
            log.info("已写入取消信号：run={} key={}", runId, key(runId));
        } catch (Exception ex) {
            log.warn("写入取消信号失败（仍会尝试内部 HTTP 取消）：run={} err={}", runId, ex.toString());
        }
    }

    private String key(String runId) {
        String prefix = props.getRun().getCancelKeyPrefix();
        return (prefix == null || prefix.isBlank() ? "aida:cancel" : prefix) + ":" + runId;
    }
}
