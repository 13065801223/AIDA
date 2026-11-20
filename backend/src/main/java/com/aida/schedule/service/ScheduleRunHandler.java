package com.aida.schedule.service;

import com.aida.taskbus.TaskHandler;
import com.aida.taskbus.TaskMessage;
import com.aida.taskbus.TaskSubscriber;
import com.aida.taskbus.TaskTopics;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

import java.util.Map;

/**
 * {@code run.start} 主题的处理器：把 TaskBus 消息翻译成"启动一次 run"。
 *
 * <p>这一步是定时任务的**执行侧**，与扫描侧（{@link ScheduledTaskJob}）分开：
 * 扫描只负责"到点了、投出去"，执行失败由 TaskBus 重试与死信兜底，
 * 不会把扫描线程拖住，也不会让一条坏任务挡住后面所有任务。</p>
 */
@Component
public class ScheduleRunHandler implements TaskSubscriber {

    private static final Logger log = LoggerFactory.getLogger(ScheduleRunHandler.class);

    private final ScheduleService scheduleService;
    private final ObjectMapper objectMapper;

    public ScheduleRunHandler(ScheduleService scheduleService, ObjectMapper objectMapper) {
        this.scheduleService = scheduleService;
        this.objectMapper = objectMapper;
    }

    @Override
    public String topic() {
        return TaskTopics.RUN_START;
    }

    @Override
    public TaskHandler handler() {
        return this::handle;
    }

    private void handle(TaskMessage message) throws Exception {
        Map<String, Object> payload = objectMapper.readValue(
                message.payload(), new TypeReference<Map<String, Object>>() {
                });
        String taskId = String.valueOf(payload.getOrDefault("taskId", ""));
        String trigger = String.valueOf(payload.getOrDefault("trigger", "CRON"));
        if (taskId.isBlank()) {
            // 负载不完整属于"重试也没用"，直接抛出让 TaskBus 记一次失败；
            // 三次之后进死信，人工可见，不会被静默吞掉。
            throw new IllegalArgumentException("run.start 负载缺少 taskId：" + message.payload());
        }
        String runId = scheduleService.dispatch(taskId, trigger);
        log.info("任务已执行：task={} run={} trigger={} msg={}", taskId, runId, trigger, message.id());
    }
}
