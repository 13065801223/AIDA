package com.aida.schedule.service;

import jakarta.annotation.PreDestroy;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;

/**
 * 定时任务扫描器：**精确一次性唤醒 + 15s 兜底轮询**。
 *
 * <p>为什么不是纯轮询：用户写 {@code 0 9 * * *} 期望 9:00:00 触发，15 秒轮询会让它
 * 落在 9:00:00–9:00:15 之间的任意时刻。做法是每次扫描后算出"距最近一个 next_run_at
 * 还有多久"，用单线程定时器在那一刻精确唤醒一次；15 秒的 {@code @Scheduled} 仍然保留，
 * 用来兜住三件事：定时器线程异常、外部直接改库、机器休眠唤醒后时间跳变。</p>
 *
 * <p>为什么不用 {@code TaskScheduler.schedule()} 注册所有任务：注册在内存里的调度器
 * 一重启就没了，而定时任务必须持久化（关电脑、重启后端之后还要继续跑）。现在的口径是
 * "数据在库里，内存里只留一个最近的一次性闹钟"。</p>
 */
@Component
public class ScheduledTaskJob {

    private static final Logger log = LoggerFactory.getLogger(ScheduledTaskJob.class);

    private final ScheduleService scheduleService;
    private final ScheduledExecutorService timer =
            Executors.newSingleThreadScheduledExecutor(r -> {
                Thread thread = new Thread(r, "aida-schedule-timer");
                thread.setDaemon(true);
                return thread;
            });

    private volatile ScheduledFuture<?> pending;
    /** 已排定闹钟的目标时刻（epoch millis），-1 表示没排。 */
    private volatile long armedAt = -1L;

    public ScheduledTaskJob(ScheduleService scheduleService) {
        this.scheduleService = scheduleService;
    }

    /** 兜底轮询：同时负责"重启后重新对表"。 */
    @Scheduled(fixedDelayString = "${aida.schedule.scan-ms:15000}",
            initialDelayString = "${aida.schedule.initial-delay-ms:20000}")
    public void scan() {
        fire();
        armNext();
    }

    private void fire() {
        try {
            int fired = scheduleService.scanDue();
            if (fired > 0) {
                log.info("定时任务扫描：本轮触发 {} 个", fired);
            }
        } catch (Exception ex) {
            // 扫描线程不能因为一条脏数据停摆（定时任务停摆是最难发现的一类故障）
            log.error("定时任务扫描失败，将在下一轮重试：{}", ex.toString(), ex);
        }
    }

    /** 按最近一个 next_run_at 排一次精确唤醒；已有更早的闹钟就不重排。 */
    private void armNext() {
        long delay = scheduleService.millisToNextDue();
        if (delay < 0) {
            cancelPending();
            return;
        }
        long target = System.currentTimeMillis() + delay;
        long current = armedAt;
        if (pending != null && !pending.isDone() && current > 0 && current <= target) {
            return; // 已经有一个不晚于目标的闹钟
        }
        cancelPending();
        armedAt = target;
        pending = timer.schedule(this::onAlarm, Math.max(1, delay), TimeUnit.MILLISECONDS);
    }

    private void onAlarm() {
        armedAt = -1L;
        fire();
        armNext();
    }

    private void cancelPending() {
        ScheduledFuture<?> current = pending;
        if (current != null && !current.isDone()) {
            current.cancel(false);
        }
        pending = null;
        armedAt = -1L;
    }

    @PreDestroy
    public void shutdown() {
        cancelPending();
        timer.shutdownNow();
    }
}
