package com.aida.run;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.Condition;
import java.util.concurrent.locks.ReentrantLock;

/**
 * 单条 run 的事件通道：生产端（agent 桥接线程）追加事件，消费端（SSE 线程）按 seq 顺序消费。
 *
 * <p>内存里只保留一份有序事件表，既是实时推流的来源，也是同进程内的补发来源；
 * 跨进程/重启的补发由 {@code run_event} 表兜底。</p>
 */
public class RunChannel {

    /** 单 run 事件上限，防止异常流把内存打满。 */
    private static final int MAX_EVENTS = 20_000;

    private final String runId;
    private final long createdAt = System.currentTimeMillis();
    private final List<RunEvent> events = new ArrayList<>();
    private final ReentrantLock lock = new ReentrantLock();
    private final Condition changed = lock.newCondition();

    private volatile boolean closed = false;
    private volatile String status = "RUNNING";

    public RunChannel(String runId) {
        this.runId = runId;
    }

    public String runId() {
        return runId;
    }

    public long createdAt() {
        return createdAt;
    }

    public String status() {
        return status;
    }

    public boolean isClosed() {
        return closed;
    }

    public RunEvent publish(String type, java.util.Map<String, Object> data) {
        lock.lock();
        try {
            if (events.size() >= MAX_EVENTS) {
                throw new IllegalStateException("run " + runId + " 事件数超过上限 " + MAX_EVENTS);
            }
            RunEvent event = new RunEvent(events.size() + 1L, type, data);
            events.add(event);
            changed.signalAll();
            return event;
        } finally {
            lock.unlock();
        }
    }

    public void close(String terminalStatus) {
        lock.lock();
        try {
            this.status = terminalStatus;
            this.closed = true;
            changed.signalAll();
        } finally {
            lock.unlock();
        }
    }

    /**
     * 只改状态、不关闭通道。
     *
     * <p>审批挂起时用：图已经停下，但这次 run 没结束——SSE 订阅者要继续挂着等
     * 审批恢复后的 token，所以通道保持打开，只把状态位切成 WAITING_APPROVAL。</p>
     */
    public void setStatus(String status) {
        lock.lock();
        try {
            this.status = status;
            changed.signalAll();
        } finally {
            lock.unlock();
        }
    }

    public long lastSeq() {
        lock.lock();
        try {
            return events.size();
        } finally {
            lock.unlock();
        }
    }

    public List<RunEvent> snapshotAfter(long seq) {
        lock.lock();
        try {
            int from = (int) Math.max(0, Math.min(seq, events.size()));
            return List.copyOf(events.subList(from, events.size()));
        } finally {
            lock.unlock();
        }
    }

    /**
     * 等待 seq 之后的下一条事件；超时返回 null（调用方据此发心跳）。
     */
    public RunEvent awaitNext(long seq, long timeoutMs) throws InterruptedException {
        long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMs);
        lock.lock();
        try {
            while (events.size() <= seq && !closed) {
                long remain = deadline - System.nanoTime();
                if (remain <= 0) {
                    return null;
                }
                changed.awaitNanos(remain);
            }
            if (events.size() <= seq) {
                return null;
            }
            return events.get((int) seq);
        } finally {
            lock.unlock();
        }
    }
}
