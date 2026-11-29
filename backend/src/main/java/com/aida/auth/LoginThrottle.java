package com.aida.auth;

import com.aida.common.BizException;
import com.aida.common.ErrorCode;
import org.springframework.stereotype.Component;

import java.util.ArrayDeque;
import java.util.Deque;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 登录限流（SPEC §8.3：5 次/分钟/IP）。
 *
 * <p>为什么做在进程内而不是 Redis：桌面版没有 Redis，而登录是单机低并发操作；
 * server 版多实例时最坏结果是"每实例 5 次/分钟"，仍挡得住脚本撞库。
 * 换成 Redis 计数器属于部署优化，不是正确性前提。</p>
 *
 * <p>失败才计数、成功即清零：正常用户输错一次不该被越攒越多的计数拖住。</p>
 */
@Component
public class LoginThrottle {

    private static final int MAX_ATTEMPTS = 5;
    private static final long WINDOW_MS = 60_000L;
    /** 超过这么多 key 就整体清空：限流器本身不能成为内存泄漏点。 */
    private static final int MAX_KEYS = 10_000;

    private final Map<String, Deque<Long>> buckets = new ConcurrentHashMap<>();

    public void check(String key) {
        Deque<Long> hits = buckets.get(key);
        if (hits == null) {
            return;
        }
        long now = System.currentTimeMillis();
        int count;
        synchronized (hits) {
            prune(hits, now);
            count = hits.size();
        }
        if (count >= MAX_ATTEMPTS) {
            throw new BizException(ErrorCode.RATE_LIMITED, "登录尝试过于频繁，请 1 分钟后再试");
        }
    }

    public void onFailure(String key) {
        if (buckets.size() > MAX_KEYS) {
            buckets.clear();
        }
        Deque<Long> hits = buckets.computeIfAbsent(key, k -> new ArrayDeque<>());
        long now = System.currentTimeMillis();
        synchronized (hits) {
            prune(hits, now);
            hits.addLast(now);
        }
    }

    public void onSuccess(String key) {
        buckets.remove(key);
    }

    private void prune(Deque<Long> hits, long now) {
        while (!hits.isEmpty() && now - hits.peekFirst() > WINDOW_MS) {
            hits.pollFirst();
        }
    }
}
