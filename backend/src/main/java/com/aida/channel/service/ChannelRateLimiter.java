package com.aida.channel.service;

import org.springframework.stereotype.Service;

import java.util.ArrayDeque;
import java.util.Deque;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 令牌桶限频（每个 peer 每分钟 N 条）。
 *
 * <p>用进程内滑动窗口而不是 Redis：AIDA 是单实例（dev/server 一台，desktop 一个进程），
 * 多一次 Redis 往返换不来正确性收益；将来多实例时再把实现换成 Redis 计数器即可，
 * 接口不变。</p>
 */
@Service
public class ChannelRateLimiter {

    private static final int DEFAULT_LIMIT_PER_MINUTE = 30;

    private final Map<String, Deque<Long>> buckets = new ConcurrentHashMap<>();

    /** @return true 表示允许，false 表示超限 */
    public boolean tryAcquire(String channel, String peerId) {
        return tryAcquire(channel, peerId, DEFAULT_LIMIT_PER_MINUTE);
    }

    public boolean tryAcquire(String channel, String peerId, int limitPerMinute) {
        String key = channel + ":" + peerId;
        long now = System.currentTimeMillis();
        long windowStart = now - 60_000L;
        Deque<Long> bucket = buckets.computeIfAbsent(key, k -> new ArrayDeque<>());
        synchronized (bucket) {
            while (!bucket.isEmpty() && bucket.peekFirst() < windowStart) {
                bucket.pollFirst();
            }
            if (bucket.size() >= limitPerMinute) {
                return false;
            }
            bucket.addLast(now);
            return true;
        }
    }
}
