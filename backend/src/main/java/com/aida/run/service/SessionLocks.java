package com.aida.run.service;

import org.springframework.stereotype.Component;

import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Semaphore;

/**
 * 会话级互斥：同一会话同一时刻只允许一个 run（任务卡验收 5）。
 *
 * <p>用 {@link Semaphore} 而不是 {@code ReentrantLock}：锁在 HTTP 线程上获取，
 * 却要在 relay 线程上释放，ReentrantLock 不允许跨线程 unlock，Semaphore 可以。</p>
 *
 * <p>非阻塞 {@code tryAcquire}：并发的第二条消息应该立刻收到
 * {@code RUN_BUSY}，而不是在前端转圈等前一条跑完。</p>
 */
@Component
public class SessionLocks {

    private final Map<String, Semaphore> locks = new ConcurrentHashMap<>();

    public boolean tryAcquire(String sessionId) {
        Semaphore semaphore = locks.computeIfAbsent(sessionId, key -> new Semaphore(1));
        return semaphore.tryAcquire();
    }

    public void release(String sessionId) {
        Semaphore semaphore = locks.get(sessionId);
        if (semaphore == null) {
            return;
        }
        // 防御性：只有确实持有时才释放，避免非法状态让信号量越界
        if (semaphore.availablePermits() == 0) {
            semaphore.release();
        }
        if (semaphore.availablePermits() > 0 && semaphore.getQueueLength() == 0) {
            locks.remove(sessionId, semaphore);
        }
    }

    public boolean isBusy(String sessionId) {
        Semaphore semaphore = locks.get(sessionId);
        return semaphore != null && semaphore.availablePermits() == 0;
    }

    /**
     * 会话当前是否已被某个 run 占着。
     *
     * <p>审批挂起期间锁**不释放**（图还挂在同一个 thread_id 上，再起一个 run 会撞
     * checkpoint），所以恢复时不能再抢一次锁——这里用来判断"是延续占用还是重启后重新占用"。</p>
     */
    public boolean isHeld(String sessionId) {
        return isBusy(sessionId);
    }
}
